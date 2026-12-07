package eu.wohlben.qits.deployments.swarmhost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import eu.wohlben.qits.deployments.deployments.control.AccessShape;
import eu.wohlben.qits.deployments.deployments.control.DeclaredShape;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver.ApplyOutcome;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver.ConvergenceOutcome;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver.ServiceSpec;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver.UpdateOrder;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver.Exposure;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * The take-over and the stuck-update repair against a real docker swarm (qits-3259): the real
 * {@link SwarmDeploymentDriver} and the real {@code docker} CLI, never a scripted one.
 *
 * <p><b>Opt-in.</b> Runs only with {@code -Dqits.docker-it=true} and a local docker whose swarm is
 * active on a manager; otherwise every test is skipped, so CI never runs it:
 *
 * <pre>
 * ./mvnw -pl service test -Dtest=SwarmDeploymentDriverDockerTest -Dqits.docker-it=true \
 *     -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * <p>Everything it makes is named {@code qitsit-}: the services, the overlay network and the image
 * {@code qitsit-sleeper:1}, built from the local {@code alpine:3} (no pull). One exception: the
 * shared volume {@code qits-edge-private-wireguard}, because only a name on the shared-volume list
 * takes the shared-mount path. It is removed at the end only if this test created it. Services are
 * removed after each case, the network, image and volume after the class, also on failure.
 *
 * <p>The tests play {@code DeployService}'s part by hand: apply, wait for the verdict, and on a
 * failure ask {@link SwarmDeploymentDriver#undoTakeOver}; on success {@link
 * SwarmDeploymentDriver#tookOverSettled}. A yielder getting a port back is its own redeploy, which
 * is what {@code DeployService.givePortsBack} queues.
 */
@Tag("docker")
@EnabledIfSystemProperty(named = "qits.docker-it", matches = "true")
@TestMethodOrder(MethodOrderer.MethodName.class)
class SwarmDeploymentDriverDockerTest {

  private static final String PREFIX = "qitsit-";
  private static final String TIER = "qitsit";
  private static final String NETWORK = PREFIX + "net";
  private static final String IMAGE = PREFIX + "sleeper:1";
  private static final String SHARED_VOLUME = "qits-edge-private-wireguard";
  private static final String MOUNT_TARGET = "/import/edge-wireguard";
  private static final String YIELDER = "yielder";
  private static final String TAKER = "taker";
  private static final String VARIANT = "variant";
  private static final String PORT = "47999";
  private static final String VARIANT_PORT = "47998";
  private static final Duration VERDICT = Duration.ofSeconds(120);

  private static boolean volumeCreatedHere;
  private static Path scratch;

  private SwarmDeploymentDriver driver;

  @BeforeAll
  static void localSwarmAndImage() throws IOException {
    Run info = docker("info", "--format", "{{.Swarm.LocalNodeState}} {{.Swarm.ControlAvailable}}");
    assumeTrue(
        info.code == 0 && info.out.strip().equals("active true"),
        "needs a local docker whose swarm is active on a manager: " + info.out);
    scratch = Files.createTempDirectory(Path.of("target"), "qitsit-");
    Path dockerfile = scratch.resolve("Dockerfile");
    Files.writeString(
        dockerfile,
        "FROM alpine:3\n"
            + "CMD [\"sh\", \"-c\", \"trap 'exit 0' TERM; while true; do sleep 1; done\"]\n");
    Run built =
        docker("build", "--pull=false", "-q", "-t", IMAGE, "-f", dockerfile.toString(), scratch.toString());
    assumeTrue(built.code == 0, "could not build " + IMAGE + " from the local alpine:3: " + built.out);
    volumeCreatedHere = docker("volume", "inspect", SHARED_VOLUME).code != 0;
    if (volumeCreatedHere) {
      docker("volume", "create", SHARED_VOLUME);
    }
  }

  @AfterAll
  static void removeEverything() {
    removeServices();
    docker("network", "rm", NETWORK);
    if (volumeCreatedHere) {
      docker("volume", "rm", "-f", SHARED_VOLUME);
    }
    docker("image", "rm", "-f", IMAGE);
  }

  @BeforeEach
  void freshDriver() throws IOException {
    removeServices();
    driver = new SwarmDeploymentDriver();
    Config empty =
        new SmallRyeConfigBuilder()
            .withSources(new PropertiesConfigSource(Map.of(), "docker-it", 100))
            .build();
    driver.extrasSource = (application, environmentName) -> empty;
    driver.runtime = "docker";
    driver.healthIntervalSeconds = 1;
    driver.healthRetries = 2;
    driver.healthStartPeriodSeconds = 2;
    driver.selfMoveTimeout = Duration.ofMinutes(1);
    driver.updateMonitorSeconds = 3;
    driver.flatNetwork = NETWORK;
    driver.privateNetwork = PREFIX + "private";
    driver.privateNetworkSubnet = "10.239.0.0/24";
    driver.outputMaxChars = 65536;
    driver.platformDomain = Optional.empty();
    driver.qitsPort = 8080;
    driver.privateEdgeApplication = PREFIX + "no-edge";
    driver.resolverApplications = Optional.of(List.of(PREFIX + "no-edge"));
    Path resolv = scratch.resolve("resolv.conf");
    Files.writeString(resolv, "nameserver 127.0.0.11\n");
    driver.resolvConf = resolv.toString();
    driver.dockerConfigDir = Optional.empty();
  }

  @AfterEach
  void removeTheServices() {
    removeServices();
  }

  // --- the cases ---------------------------------------------------------------------------------

  /** a. The taker gets the yielder's host-mode UDP port and a foreign shared mount. */
  @Test
  void a_theTakerTakesThePortAndTheYielderRunsWithout() {
    deployed(yielder());

    ServiceSpec taker = taker(true, "true");
    assertEquals(ApplyOutcome.APPLIED, driver.apply(taker).outcome());
    assertEquals(ConvergenceOutcome.CONVERGED, driver.awaitConverged(name(TAKER), VERDICT).outcome());
    driver.tookOverSettled(taker);

    settled(name(TAKER), name(YIELDER));
    assertEquals(List.of(PORT + ":" + PORT + "/udp host"), ports(name(TAKER)));
    assertEquals(List.of(), ports(name(YIELDER)));
    assertTrue(mounts(name(TAKER)).contains(SHARED_VOLUME + "->" + MOUNT_TARGET), mounts(name(TAKER)));
    assertEquals(1, running(name(TAKER)));
    assertEquals(1, running(name(YIELDER)));
    assertEquals(0, pending(name(TAKER)) + pending(name(YIELDER)));
    assertEquals("completed", updateState(name(YIELDER)), "the yield is a completed update");
    report("a", name(TAKER), name(YIELDER));
  }

  /** b. The way back: the taker at its standby spec, then the yielder's own redeploy. */
  @Test
  void b_theStandbyTakerGivesThePortAndTheMountBack() {
    deployed(yielder());
    ServiceSpec taker = taker(true, "true");
    driver.apply(taker);
    driver.awaitConverged(name(TAKER), VERDICT);
    driver.tookOverSettled(taker);

    deployed(standbyTaker());
    // DeployService.givePortsBack queues this: the yielder at its own spec, nothing yielded.
    deployed(yielder());

    awaitTrue(() -> running(name(TAKER)) == 1 && running(name(YIELDER)) == 1, "one task each");
    assertEquals(List.of(), ports(name(TAKER)));
    assertTrue(!mounts(name(TAKER)).contains(SHARED_VOLUME), mounts(name(TAKER)));
    assertEquals(List.of(PORT + ":" + PORT + "/udp host"), ports(name(YIELDER)));
    assertEquals(1, running(name(TAKER)));
    assertEquals(1, running(name(YIELDER)));
    assertEquals(0, pending(name(TAKER)) + pending(name(YIELDER)));
    assertEquals("completed", updateState(name(TAKER)));
    assertEquals("completed", updateState(name(YIELDER)));
    report("b", name(TAKER), name(YIELDER));
  }

  /** c1. A taker created by the take-over that never becomes healthy is removed. */
  @Test
  void c1_aCreatedTakerThatNeverGetsHealthyIsRemovedAndTheYielderRolledBack() {
    deployed(yielder());

    ServiceSpec taker = taker(true, "false");
    assertEquals(ApplyOutcome.APPLIED, driver.apply(taker).outcome());
    DeploymentDriver.Convergence verdict = driver.awaitConverged(name(TAKER), VERDICT);
    assertTrue(!verdict.converged(), String.valueOf(verdict));
    DeploymentDriver.TakeOverUndo undo = driver.undoTakeOver(taker).orElseThrow();
    System.out.println("[docker-it c1] verdict: " + verdict.outcome() + " " + verdict.detail());
    System.out.println("[docker-it c1] undo: " + undo.sentence());

    awaitTrue(() -> !exists(name(TAKER)), "the created taker is removed");
    awaitTrue(() -> updateState(name(YIELDER)).equals("rollback_completed"), "the yielder rolled back");
    awaitTrue(() -> running(name(YIELDER)) == 1 && pending(name(YIELDER)) == 0, "one running task");
    assertEquals(List.of(PORT + ":" + PORT + "/udp host"), ports(name(YIELDER)));
    report("c1", name(TAKER), name(YIELDER));
  }

  /**
   * c2. A standby taker the take-over would give a mount: the live service lacks the declared
   * volume, so the driver RECREATES it rather than updating it, and the undo removes it. What brings
   * it back is DeployService's restoreTaker, which redeploys its last ACTIVE (standby) spec; played
   * here by hand.
   */
  @Test
  void c2_aStandbyTakerThatNeverGetsHealthyIsRemovedThenRestoredAndTheYielderRolledBack() {
    deployed(yielder());
    deployed(standbyTaker());

    ServiceSpec taker = taker(true, "false");
    assertEquals(ApplyOutcome.APPLIED, driver.apply(taker).outcome());
    DeploymentDriver.Convergence verdict = driver.awaitConverged(name(TAKER), VERDICT);
    assertTrue(!verdict.converged(), String.valueOf(verdict));
    DeploymentDriver.TakeOverUndo undo = driver.undoTakeOver(taker).orElseThrow();
    System.out.println("[docker-it c2] verdict: " + verdict.outcome() + " " + verdict.detail());
    System.out.println("[docker-it c2] undo: " + undo.sentence());

    awaitTrue(() -> !exists(name(TAKER)), "the recreated taker is removed");
    awaitTrue(() -> updateState(name(YIELDER)).equals("rollback_completed"), "the yielder rolled back");
    awaitTrue(() -> running(name(YIELDER)) == 1 && pending(name(YIELDER)) == 0, "one running yielder");
    assertEquals(List.of(PORT + ":" + PORT + "/udp host"), ports(name(YIELDER)));
    report("c2-undone", name(TAKER), name(YIELDER));

    deployed(standbyTaker());
    assertEquals(List.of(), ports(name(TAKER)), "the restored taker holds no port");
    assertEquals(1, running(name(TAKER)));
    assertEquals(List.of(PORT + ":" + PORT + "/udp host"), ports(name(YIELDER)));
    report("c2-restored", name(TAKER), name(YIELDER));
  }

  /**
   * d. A yield that answers 0 and removes nothing — the 2026-12-07 short-form defect, simulated by
   * a CLI that does not run the yield — is refused at once, and the taker is never made.
   */
  @Test
  void d_aYieldThatLeavesThePortIsRefusedAndTheTakerIsNotMade() {
    deployed(yielder());
    // A second spec on record, so `service rollback` has something to go back to.
    deployed(yielder());
    report("d-before", name(YIELDER));
    driver.scriptCli(
        (argv, timeout) -> {
          boolean yield =
              argv.contains("--publish-rm") && argv.getLast().equals(name(YIELDER));
          return yield
              ? new eu.wohlben.qits.containers.driver.docker.ContainerProcess.Result(0, name(YIELDER) + "\n", false, false)
              : realCli(argv, timeout);
        });

    DeploymentDriver.ApplyResult applied = driver.apply(taker(true, "true"));

    System.out.println("[docker-it d] " + applied.outcome() + ": " + applied.detail());
    assertEquals(ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("still publishes"), applied.detail());
    assertTrue(!exists(name(TAKER)), "the taker is not made");
    awaitTrue(() -> running(name(YIELDER)) == 1 && pending(name(YIELDER)) == 0, "one running yielder");
    assertEquals(List.of(PORT + ":" + PORT + "/udp host"), ports(name(YIELDER)));
    report("d", name(TAKER), name(YIELDER));
  }

  /**
   * e. A variant stuck in a start-first update — a second task Pending on its own host port —
   * redeployed alone at stop-first: it settles to its declared order and grace, one task, the port.
   */
  @Test
  void e_aStuckStartFirstVariantSettlesToStopFirst() {
    ServiceSpec stuck = variant(UpdateOrder.START_FIRST, Duration.ofSeconds(2));
    deployed(stuck);
    Run update = docker("service", "update", "--detach", "--env-add", "STUCK=1", name(VARIANT));
    assertEquals(0, update.code, update.out);
    awaitTrue(() -> pending(name(VARIANT)) == 1, "the start-first task is Pending on the port");
    System.out.println(
        "[docker-it e] before: " + updateState(name(VARIANT)) + ", tasks " + tasks(name(VARIANT)));

    ServiceSpec declared = variant(UpdateOrder.STOP_FIRST, Duration.ofSeconds(10));
    assertEquals(ApplyOutcome.APPLIED, driver.apply(declared).outcome());
    DeploymentDriver.Convergence verdict = driver.awaitConverged(name(VARIANT), VERDICT);

    assertEquals(ConvergenceOutcome.CONVERGED, verdict.outcome(), verdict.detail());
    awaitTrue(() -> running(name(VARIANT)) == 1 && pending(name(VARIANT)) == 0, "one task");
    assertEquals("completed", updateState(name(VARIANT)));
    assertEquals("stop-first", inspect(name(VARIANT), "{{.Spec.UpdateConfig.Order}}"));
    assertEquals("10s", inspect(name(VARIANT), "{{.Spec.TaskTemplate.ContainerSpec.StopGracePeriod}}"));
    assertEquals(List.of(VARIANT_PORT + ":" + VARIANT_PORT + "/udp host"), ports(name(VARIANT)));
    report("e", name(VARIANT));
  }

  // --- specs -------------------------------------------------------------------------------------

  private static String name(String application) {
    return TIER + "-" + application;
  }

  private static ServiceSpec spec(
      String application,
      List<String> publishes,
      List<DeploymentDriver.VolumeMount> volumes,
      String healthCmd,
      UpdateOrder order,
      Duration grace,
      String variant,
      AccessShape access) {
    return new ServiceSpec(
        "qitsit-env",
        TIER,
        PREFIX + application + "-id",
        application,
        PREFIX + application + "-" + System.nanoTime(),
        "abc1234",
        "2026.1207.1",
        PREFIX + application,
        name(application),
        List.of(NETWORK),
        IMAGE,
        null,
        healthCmd,
        true,
        order,
        DeploymentDriver.PublishMode.HOST,
        List.of(),
        volumes,
        grace,
        new DeclaredShape(List.of(), publishes, List.of(), List.of(), List.of(), 1, null),
        null,
        false,
        Exposure.PUBLIC,
        variant,
        Map.of(),
        null,
        null,
        access);
  }

  /** Stop-first, as qits-edge-private declares it: a host port has one binder per node. */
  private static ServiceSpec yielder() {
    return spec(
        YIELDER, List.of(PORT + ":" + PORT + "/udp"), List.of(), "true", UpdateOrder.STOP_FIRST,
        Duration.ofSeconds(2), null, AccessShape.NONE);
  }

  private static ServiceSpec taker(boolean takes, String healthCmd) {
    return spec(
        TAKER,
        List.of(PORT + ":" + PORT + "/udp"),
        List.of(new DeploymentDriver.VolumeMount(SHARED_VOLUME, MOUNT_TARGET, true, true)),
        healthCmd,
        UpdateOrder.STOP_FIRST,
        Duration.ofSeconds(2),
        null,
        takes ? AccessShape.NONE.withTakesOverPublishesFrom(YIELDER) : AccessShape.NONE);
  }

  private static ServiceSpec standbyTaker() {
    return spec(
        TAKER, List.of(), List.of(), "true", UpdateOrder.STOP_FIRST, Duration.ofSeconds(2), null,
        AccessShape.NONE);
  }

  private static ServiceSpec variant(UpdateOrder order, Duration grace) {
    return spec(
        VARIANT, List.of(VARIANT_PORT + ":" + VARIANT_PORT + "/udp"), List.of(), "true", order,
        grace, VARIANT, AccessShape.NONE);
  }

  private void deployed(ServiceSpec spec) {
    DeploymentDriver.ApplyResult applied = driver.apply(spec);
    assertEquals(ApplyOutcome.APPLIED, applied.outcome(), applied.detail());
    DeploymentDriver.Convergence verdict = driver.awaitConverged(spec.wireAlias(), VERDICT);
    assertEquals(ConvergenceOutcome.CONVERGED, verdict.outcome(), verdict.detail());
  }

  // --- observing the swarm -----------------------------------------------------------------------

  private static List<String> ports(String service) {
    return lines(inspect(service, SwarmDeploymentDriver.SPEC_PORTS_FORMAT));
  }

  private static String mounts(String service) {
    return inspect(
        service, "{{range .Spec.TaskTemplate.ContainerSpec.Mounts}}{{.Source}}->{{.Target}} {{end}}");
  }

  private static String healthCmd(String service) {
    String test = inspect(service, "{{json .Spec.TaskTemplate.ContainerSpec.Healthcheck.Test}}");
    return test.contains("\"false\"") ? "false" : test.contains("\"true\"") ? "true" : test;
  }

  private static String updateState(String service) {
    return inspect(service, "{{if .UpdateStatus}}{{.UpdateStatus.State}}{{end}}");
  }

  private static boolean exists(String service) {
    return docker("service", "inspect", service).code == 0;
  }

  private static List<String> tasks(String service) {
    return lines(
        docker("service", "ps", "--filter", "desired-state=running", "--format", "{{.CurrentState}}|{{.Error}}", service)
            .out);
  }

  private static int running(String service) {
    return (int) tasks(service).stream().filter(task -> task.startsWith("Running")).count();
  }

  private static int pending(String service) {
    return (int) tasks(service).stream().filter(task -> task.startsWith("Pending")).count();
  }

  private static String inspect(String service, String format) {
    Run run = docker("service", "inspect", "--format", format, service);
    return run.code == 0 ? run.out.strip() : "(no service)";
  }

  /** Waits for both to have settled: no update running, one running task, nothing Pending. */
  private static void settled(String... services) {
    for (String service : services) {
      awaitTrue(
          () -> !updateState(service).equals("updating") && running(service) == 1 && pending(service) == 0,
          service + " settles");
    }
  }

  private static void report(String label, String... services) {
    for (String service : services) {
      System.out.printf(
          "[docker-it %s] %s: exists=%s update=%s ports=%s mounts=[%s] tasks=%s%n",
          label,
          service,
          exists(service),
          updateState(service),
          exists(service) ? ports(service) : List.of(),
          exists(service) ? mounts(service) : "",
          exists(service) ? tasks(service) : List.of());
    }
  }

  private static void awaitTrue(BooleanSupplier condition, String what) {
    long deadline = System.nanoTime() + VERDICT.toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for: " + what);
      }
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted waiting for: " + what);
      }
    }
  }

  private static List<String> lines(String text) {
    return Arrays.stream(text.split("\n")).map(String::strip).filter(line -> !line.isEmpty()).toList();
  }

  // --- the docker CLI ----------------------------------------------------------------------------

  private static void removeServices() {
    Run listed = docker("service", "ls", "--filter", "name=" + PREFIX, "--format", "{{.Name}}");
    List<String> ours = lines(listed.out).stream().filter(n -> n.startsWith(PREFIX)).toList();
    if (ours.isEmpty()) {
      return;
    }
    List<String> argv = new ArrayList<>(List.of("service", "rm"));
    argv.addAll(ours);
    docker(argv.toArray(String[]::new));
    awaitTrue(
        () -> lines(docker("ps", "-aq", "--filter", "label=com.docker.swarm.service.name").out).stream()
            .noneMatch(id -> containerOfOurs(id)),
        "the removed services' containers are gone");
  }

  private static boolean containerOfOurs(String id) {
    return inspectContainerService(id).startsWith(PREFIX);
  }

  private static String inspectContainerService(String id) {
    return docker("inspect", "--format", "{{index .Config.Labels \"com.docker.swarm.service.name\"}}", id)
        .out
        .strip();
  }

  private static eu.wohlben.qits.containers.driver.docker.ContainerProcess.Result realCli(
      List<String> argv, Duration timeout) {
    Run run = exec(argv, timeout);
    return new eu.wohlben.qits.containers.driver.docker.ContainerProcess.Result(run.code, run.out, run.code == -1, false);
  }

  private record Run(int code, String out) {}

  private static Run docker(String... args) {
    List<String> argv = new ArrayList<>(List.of("docker"));
    argv.addAll(List.of(args));
    return exec(argv, Duration.ofMinutes(2));
  }

  private static Run exec(List<String> argv, Duration timeout) {
    try {
      Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
      byte[] out = process.getInputStream().readAllBytes();
      if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        return new Run(-1, new String(out, StandardCharsets.UTF_8));
      }
      return new Run(process.exitValue(), new String(out, StandardCharsets.UTF_8));
    } catch (IOException e) {
      return new Run(-1, e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Run(-1, "interrupted");
    }
  }
}
