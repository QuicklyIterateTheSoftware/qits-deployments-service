package eu.wohlben.qits.deployments.deployments.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import eu.wohlben.qits.deployments.api.SuiteBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The direct-access keys through a whole deployment (qits-3258, qits-3259, qits-3260): the public
 * certificate a {@code tls: wildcard} service is handed, the restore paths keeping the keys, and a
 * taken-over port going back to its owner.
 */
@QuarkusTest
public class PdDirectAccessDeployTest {

  @Inject FakeDeploymentDriver driver;
  @Inject FakeSpecSource specs;
  @Inject FakeResourceProvisioner provisioner;
  @Inject FakeIdpClientProvisioner idpProvisioner;
  @Inject FakeProjectDirectory projectDirectory;
  @Inject FakePublicCertificateSource certificates;
  @Inject ProjectSlugs projectSlugs;
  @Inject DeployService deployService;
  @Inject PublishOwners owners;

  private static final PublicCertificateSource.Held HELD =
      new PublicCertificateSource.Held(
          "4a1f0c3be2d95e7781c0aa3d2f6b91e0",
          List.of("dev.localhost:8080", "*.qits.dev.localhost:8080"),
          "-----BEGIN CERTIFICATE-----\nchain\n-----END CERTIFICATE-----\n",
          "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n");

  @BeforeEach
  void reset() {
    driver.reset();
    specs.reset();
    provisioner.reset();
    idpProvisioner.reset();
    projectDirectory.reset();
    projectSlugs.reset();
    certificates.reset();
  }

  @Test
  public void aTlsWildcardServiceIsHandedTheCertificateAndItsNames() {
    String environmentId = createEnvironment("cert-held");
    certificates.hold(HELD);
    script("repo-cert-held", "routes: /held\nhost: held\ntls: wildcard\ncertificate_reload: restart\n");

    postRelease("run-cert-held", "repo-cert-held", "2026.1207.100000");
    awaitSettled(environmentId, 1, "ACTIVE");

    DeploymentDriver.ServiceSpec spec = driver.applied().get(0);
    DeploymentDriver.ResourceBinding certificate = binding(spec, "certificate");
    assertEquals(HELD.chainPem(), certificate.value("PEM"));
    assertEquals(HELD.keyPem(), certificate.value("KEY"));
    assertEquals(HELD.serial(), certificate.value("SERIAL"));
    assertEquals(List.of("held.qits.dev.localhost:8080"), spec.access().servedHosts());
    assertTrue(spec.access().restartsForCertificate());
  }

  @Test
  public void aColdBootDeploysWithoutACertificate() {
    // qits-3261 case b: no service holds a certificate yet, so qits-certificates may not exist.
    String environmentId = createEnvironment("cert-none");
    script("repo-cert-none", "routes: /none\nhost: none\ntls: wildcard\n");

    postRelease("run-cert-none", "repo-cert-none", "2026.1207.100001");
    awaitSettled(environmentId, 1, "ACTIVE");

    DeploymentDriver.ServiceSpec spec = driver.applied().get(0);
    assertNull(bindingOrNull(spec, "certificate"), "no certificate held: none handed");
    assertTrue(spec.access().tlsWildcard(), "still labelled, so the first certificate redeploys it");
    assertEquals(1, certificates.fetches());
    assertFalse(spec.access().restartsForCertificate(), "memory is the default");
  }

  @Test
  public void aCertificateThatCannotBeFetchedFailsTheDeploymentAndChangesNothing() {
    // qits-3261: no volume fallback. A certificate is handed out on this platform, so this is no
    // cold boot.
    String environmentId = createEnvironment("cert-fails");
    driver.scriptLabelledServices(List.of(holder("dev-other", "4a1f")));
    script("repo-cert-fails", "routes: /fails\nhost: fails\ntls: wildcard\n");

    postRelease("run-cert-fails", "repo-cert-fails", "2026.1208.100000");
    awaitSettled(environmentId, 1, "FAILED");

    assertEquals(List.of(), driver.applied(), "nothing applied: the running service stays");
    String detail = String.valueOf(rows(environmentId).get(0).get("detail"));
    assertTrue(detail.contains("certificate unavailable"), detail);
    assertTrue(detail.contains("503"), detail);
  }

  @Test
  public void servicesThatCannotBeListedAreNoColdBoot() {
    String environmentId = createEnvironment("cert-unlisted");
    driver.scriptLabelledServices(null);
    script("repo-cert-unlisted", "routes: /unlisted\nhost: unlisted\ntls: wildcard\n");

    postRelease("run-cert-unlisted", "repo-cert-unlisted", "2026.1208.100001");
    awaitSettled(environmentId, 1, "FAILED");

    assertEquals(List.of(), driver.applied());
  }

  @Test
  public void qitsCertificatesKeepsTheCertificateItHoldsWhenItCannotAnswer() {
    // qits-3261 case a: qits-certificates is stop-first and is the source. Its own deployment
    // hands the serial its live service holds, whose secrets swarm still has.
    String environmentId = createEnvironment("cert-self");
    certificates.hold(HELD);
    script(
        "repo-cert-self",
        "application: qits-certificates-goservice\nroutes: /certificates\nhost: certificates\n"
            + "tls: wildcard\nupdate_order: stop-first\ncertificate_reload: restart\n");
    postRelease("run-cert-self-1", "repo-cert-self", "2026.1208.100002");
    awaitSettled(environmentId, 1, "ACTIVE");
    String alias = driver.applied().get(0).wireAlias();

    certificates.reset();
    driver.scriptLabelledServices(List.of(holder(alias, HELD.serial()), holder("dev-other", "77")));
    postRelease("run-cert-self-2", "repo-cert-self", "2026.1208.100003");
    awaitSettled(environmentId, 2, "ACTIVE");

    DeploymentDriver.ServiceSpec redeployed = driver.applied().get(1);
    DeploymentDriver.ResourceBinding certificate = binding(redeployed, "certificate");
    assertTrue(certificate.isHeldCertificate(), "no chain or key: the secrets that exist");
    assertEquals(HELD.serial(), certificate.value("SERIAL"));
  }

  @Test
  public void qitsCertificatesHoldingNothingDeploysWithoutOne() {
    // A cold boot of qits-certificates itself, or one deployed without a certificate before.
    String environmentId = createEnvironment("cert-self-none");
    driver.scriptLabelledServices(List.of(holder("dev-other", "77")));
    // The same repository as above: an application belongs to one repository.
    script(
        "repo-cert-self",
        "application: qits-certificates-goservice\nroutes: /certificates\nhost: certificates\n"
            + "tls: wildcard\nupdate_order: stop-first\n");

    postRelease("run-cert-self-none", "repo-cert-self", "2026.1208.100004");
    awaitSettled(environmentId, 1, "ACTIVE");

    assertNull(bindingOrNull(driver.applied().get(0), "certificate"));
  }

  @Test
  public void aRestoreKeepsTheHeldCertificateWhenTheFetchFails() {
    // qits-3261 case c: the deploy fetched; the restore after it cannot, and keeps what is held.
    String environmentId = createEnvironment("restore-held");
    certificates.hold(HELD);
    // The resolver's failed deployment is rolled back by the deployer (isPrivateEdge).
    script("repo-restore-held", "application: qits-dns\nroutes: /rh\nhost: rh\ntls: wildcard\n");
    postRelease("run-restore-held-1", "repo-restore-held", "2026.1208.100005");
    awaitSettled(environmentId, 1, "ACTIVE");
    String alias = driver.applied().get(0).wireAlias();

    driver.scriptLabelledServices(List.of(holder(alias, HELD.serial())));
    certificates.holdFor(HELD, 1);
    driver.scriptConvergences(DeploymentDriver.Convergence.failed("never healthy"));
    postRelease("run-restore-held-2", "repo-restore-held", "2026.1208.100006");
    awaitSettled(environmentId, 2, null);

    List<DeploymentDriver.ServiceSpec> applied = driver.applied();
    assertEquals(3, applied.size(), "first deploy, failed deploy, restore: " + applied);
    assertFalse(binding(applied.get(1), "certificate").isHeldCertificate(), "the deploy fetched");
    DeploymentDriver.ResourceBinding restored = binding(applied.get(2), "certificate");
    assertTrue(restored.isHeldCertificate(), "the restore keeps the held one");
    assertEquals(HELD.serial(), restored.value("SERIAL"));
  }

  private static DeploymentDriver.LabelledService holder(String service, String serial) {
    return new DeploymentDriver.LabelledService(
        service,
        Map.of(
            DeploymentDriver.TLS_LABEL, "wildcard",
            DeploymentDriver.CERTIFICATE_SERIAL_LABEL, serial));
  }

  @Test
  public void aServiceWithoutTlsIsNotAskedAbout() {
    String environmentId = createEnvironment("cert-plain");
    certificates.hold(HELD);
    script("repo-cert-plain", "routes: /plain\nhost: plain\n");

    postRelease("run-cert-plain", "repo-cert-plain", "2026.1207.100002");
    awaitSettled(environmentId, 1, "ACTIVE");

    assertEquals(0, certificates.fetches());
    DeploymentDriver.ServiceSpec spec = driver.applied().get(0);
    assertNull(bindingOrNull(spec, "certificate"));
    assertEquals(List.of(), spec.access().servedHosts());
  }

  @Test
  public void aResolverRestoreKeepsTheDirectAccessKeys() {
    // The restore after a failed recreate (then of the private edge, now of the resolver qits-dns)
    // built its spec without the keys, so the update took the certificate and the labels off
    // (qits-3260 review).
    String environmentId = createEnvironment("restore-keys");
    script(
        "repo-restore-keys",
        "application: qits-dns\nroutes: /edge\nhost: edge\ntls: wildcard\n");
    postRelease("run-restore-1", "repo-restore-keys", "2026.1207.100003");
    awaitSettled(environmentId, 1, "ACTIVE");

    driver.scriptConvergences(DeploymentDriver.Convergence.failed("never healthy"));
    postRelease("run-restore-2", "repo-restore-keys", "2026.1207.100004");
    awaitSettled(environmentId, 2, null);

    List<DeploymentDriver.ServiceSpec> applied = driver.applied();
    assertEquals(3, applied.size(), "first deploy, failed deploy, restore: " + applied);
    DeploymentDriver.ServiceSpec restored = applied.get(2);
    assertTrue(restored.imageRef().contains("2026.1207.100003"), restored.imageRef());
    assertTrue(restored.access().tlsWildcard(), "the restore keeps `tls: wildcard`");
  }

  @Test
  public void aRestoreAfterAFailedDeployHandsTheCertificateLikeADeploy() {
    // qits-3486: restoreLastActive built its bindings from the recorded claims alone, so the
    // restore of a `tls: wildcard` service had no certificate binding and its update removed the
    // secrets qits-tls.crt and qits-tls.key. It now hands what a deploy hands.
    String environmentId = createEnvironment("restore-cert");
    certificates.hold(HELD);
    script(
        "repo-restore-cert",
        "application: qits-dns\nroutes: /edge\nhost: edge\ntls: wildcard\n"
            + "certificate_reload: restart\n");
    postRelease("run-restore-cert-1", "repo-restore-cert", "2026.1208.100000");
    awaitSettled(environmentId, 1, "ACTIVE");

    driver.scriptConvergences(DeploymentDriver.Convergence.failed("never healthy"));
    postRelease("run-restore-cert-2", "repo-restore-cert", "2026.1208.100001");
    awaitSettled(environmentId, 2, null);

    List<DeploymentDriver.ServiceSpec> applied = driver.applied();
    assertEquals(3, applied.size(), "first deploy, failed deploy, restore: " + applied);
    DeploymentDriver.ServiceSpec deployed = applied.get(0);
    DeploymentDriver.ServiceSpec restored = applied.get(2);
    assertTrue(restored.imageRef().contains("2026.1208.100000"), restored.imageRef());
    assertEquals(HELD.serial(), binding(restored, "certificate").value("SERIAL"));
    assertEquals(deployed.resources(), restored.resources(), "the restore hands what a deploy hands");
    assertEquals(deployed.access(), restored.access(), "and states the same direct-access keys");
  }

  @Test
  public void aTakenOverPortGoesBackWhenTheTakerStopsTakingIt() {
    String environmentId = createEnvironment("ports-back");
    // The original owner, publishing the port.
    script("repo-ports-edge", "update_order: stop-first\npublishes: 47811:47811/udp\npublish_mode: host\n");
    postRelease("run-ports-1", "repo-ports-edge", "2026.1207.110000");
    awaitSettled(environmentId, 1, "ACTIVE");

    // The taker.
    script(
        "repo-ports-gw",
        "update_order: stop-first\npublishes: 47811:47811/udp\npublish_mode: host\n"
            + "takes_over_publishes_from: repo-ports-edge\n");
    postRelease("run-ports-2", "repo-ports-gw", "2026.1207.110001");
    awaitSettled(environmentId, 2, "ACTIVE");
    assertEquals(Map.of("47811/udp", "repo-ports-gw"), owners.ownersIn(environmentId));
    assertEquals(Set.of("47811/udp"), owners.takenFrom(environmentId, "repo-ports-edge"));

    // The taker's standby version: no key, no publish.
    script("repo-ports-gw", "update_order: stop-first\n");
    postRelease("run-ports-3", "repo-ports-gw", "2026.1207.110002");
    // The standby deployment, then the owner's redeploy the deployer queues by itself.
    awaitSettled(environmentId, 4, "ACTIVE");

    List<DeploymentDriver.ServiceSpec> applied = driver.applied();
    DeploymentDriver.ServiceSpec standby = applied.get(2);
    assertEquals("repo-ports-gw", standby.applicationName());
    assertEquals(
        Set.of("47811/udp"), standby.access().heldPorts(), "the standby update removes the port");
    DeploymentDriver.ServiceSpec owner = applied.get(3);
    assertEquals("repo-ports-edge", owner.applicationName(), "the owner is redeployed by itself");
    assertEquals(Set.of("47811/udp"), owner.access().heldPorts(), "its update adds the port back");
    assertEquals(
        List.of("47811:47811/udp"), owner.shape().publishes(), "the port is no longer left out");
    assertEquals(Map.of(), owners.ownersIn(environmentId), "nothing is taken any more");
  }

  @Test
  public void aTakerThatDropsOnlyThePortGivesItBackToo() {
    String environmentId = createEnvironment("ports-drop");
    script(
        "repo-drop-gw",
        "publishes: 47812:47812/udp, 47813:47813/udp\npublish_mode: host\nupdate_order: stop-first\n"
            + "takes_over_publishes_from: repo-drop-edge\n");
    postRelease("run-drop-1", "repo-drop-gw", "2026.1207.120000");
    awaitSettled(environmentId, 1, "ACTIVE");
    assertEquals(
        Map.of("47812/udp", "repo-drop-gw", "47813/udp", "repo-drop-gw"),
        owners.ownersIn(environmentId));

    script(
        "repo-drop-gw",
        "publishes: 47813:47813/udp\npublish_mode: host\nupdate_order: stop-first\n"
            + "takes_over_publishes_from: repo-drop-edge\n");
    postRelease("run-drop-2", "repo-drop-gw", "2026.1207.120001");
    // The original owner was never deployed here (qits-3261): nobody gets the dropped port back,
    // so its record goes. The port the taker still takes over stays its own.
    awaitSettled(environmentId, 2, "ACTIVE");
    assertEquals(Map.of("47813/udp", "repo-drop-gw"), owners.ownersIn(environmentId));
    assertEquals(Set.of("47813/udp"), owners.takenFrom(environmentId, "repo-drop-edge"));
    assertEquals(Set.of(), owners.heldBy(environmentId, "repo-drop-edge"));
  }

  @Test
  public void aTakerKeepsAPortTakenFromARetiredOwner() {
    // qits-3261: qits-edge-private was retired after the gateway took 47812/udp from it.
    String environmentId = takenThenOwnerRetired("ports-retired", 47816);

    // The taker deploys again, still naming the retired owner.
    script(
        "repo-retired-gw",
        "update_order: stop-first\npublishes: 47816:47816/udp\npublish_mode: host\n"
            + "takes_over_publishes_from: repo-retired-edge\n");
    postRelease("run-retired-3", "repo-retired-gw", "2026.1210.100002");
    awaitSettled(environmentId, 3, "ACTIVE");

    DeploymentDriver.ServiceSpec last = driver.applied().getLast();
    assertEquals("repo-retired-gw", last.applicationName());
    assertEquals(List.of("47816:47816/udp"), last.shape().publishes());
    assertEquals(Map.of("47816/udp", "repo-retired-gw"), owners.ownersIn(environmentId));
  }

  @Test
  public void aTakerThatDropsTheKeyAfterItsOwnerRetiredKeepsThePublish() {
    String environmentId = takenThenOwnerRetired("ports-dropkey", 47817);

    // The taker drops `takes_over_publishes_from` but still publishes the port.
    script("repo-dropkey-gw", "update_order: stop-first\npublishes: 47817:47817/udp\npublish_mode: host\n");
    postRelease("run-dropkey-3", "repo-dropkey-gw", "2026.1210.100002");
    awaitSettled(environmentId, 3, "ACTIVE");

    List<DeploymentDriver.ServiceSpec> applied = driver.applied();
    DeploymentDriver.ServiceSpec last = applied.getLast();
    assertEquals("repo-dropkey-gw", last.applicationName(), "the retired owner is not redeployed");
    assertEquals(List.of("47817:47817/udp"), last.shape().publishes(), "the publish is kept");
    assertEquals(
        Map.of("47817/udp", "repo-dropkey-gw"),
        owners.ownersIn(environmentId),
        "the port is the taker's own; the record still keeps a returning owner off it");

    // The next deployment of the taker keeps it too.
    postRelease("run-dropkey-4", "repo-dropkey-gw", "2026.1210.100003");
    awaitSettled(environmentId, 4, "ACTIVE");
    assertEquals(List.of("47817:47817/udp"), driver.applied().getLast().shape().publishes());
    assertEquals(Map.of("47817/udp", "repo-dropkey-gw"), owners.ownersIn(environmentId));

    // Retiring the taker forgets the record: nobody is left to give the port to.
    retire(environmentId, "repo-dropkey-gw");
    assertEquals(Map.of(), owners.ownersIn(environmentId));
  }

  /**
   * {@code repo-<prefix>-edge} publishes {@code port}, {@code repo-<prefix>-gw} takes it over, and
   * the edge is then retired through the retire API. The tier holds two deployment rows after.
   */
  private String takenThenOwnerRetired(String name, int port) {
    String prefix = name.substring("ports-".length());
    String edge = "repo-" + prefix + "-edge";
    String gw = "repo-" + prefix + "-gw";
    String publish = port + ":" + port + "/udp";
    String environmentId = createEnvironment(name);
    script(edge, "update_order: stop-first\npublishes: " + publish + "\npublish_mode: host\n");
    postRelease("run-" + prefix + "-1", edge, "2026.1210.100000");
    awaitSettled(environmentId, 1, "ACTIVE");
    script(
        gw,
        "update_order: stop-first\npublishes: " + publish + "\npublish_mode: host\n"
            + "takes_over_publishes_from: " + edge + "\n");
    postRelease("run-" + prefix + "-2", gw, "2026.1210.100001");
    awaitSettled(environmentId, 2, "ACTIVE");
    assertEquals(Map.of(port + "/udp", gw), owners.ownersIn(environmentId));

    retire(environmentId, edge);
    return environmentId;
  }

  private void retire(String environmentId, String application) {
    given()
        .header("Authorization", SuiteBearers.bearer("pd-operator", "qits:admin"))
        .when()
        .post("/deployments/api/applications/" + environmentId + ":" + application + "/retire")
        .then()
        .statusCode(202);
    try {
      deployService.awaitIdle();
    } catch (Exception e) {
      throw new IllegalStateException("the deploy worker did not drain", e);
    }
  }

  @Test
  public void aFailedTakeOverPutsTheTakersLastActiveSpecBackWithoutThePort() {
    // 2026-12-07: the gateway's take-over failed and both services stayed on their new specs while
    // the record called the previous gateway ACTIVE. Now the take-over is undone and that ACTIVE
    // deployment is what runs again.
    String environmentId = createEnvironment("takeover-fails");
    script("repo-fail-gw", "update_order: stop-first\n");
    postRelease("run-fail-1", "repo-fail-gw", "2026.1207.130000");
    awaitSettled(environmentId, 1, "ACTIVE");

    script(
        "repo-fail-gw",
        "update_order: stop-first\npublishes: 47814:47814/udp, 8085:8080\npublish_mode: host\n"
            + "takes_over_publishes_from: repo-fail-edge\n");
    driver.scriptConvergences(DeploymentDriver.Convergence.failed("never healthy"));
    driver.scriptTakeOverUndo(
        new DeploymentDriver.TakeOverUndo(
            "dev-repo-fail-gw removed, its taken ports with it; dev-repo-fail-edge rolled back to its"
                + " own spec, its ports with it",
            Set.of("47814/udp")));
    postRelease("run-fail-2", "repo-fail-gw", "2026.1207.130001");
    awaitSettled(environmentId, 2, null);

    List<DeploymentDriver.ServiceSpec> applied = driver.applied();
    assertEquals(3, applied.size(), "first deploy, failed take-over, restore: " + applied);
    DeploymentDriver.ServiceSpec restored = applied.get(2);
    assertTrue(restored.imageRef().contains("2026.1207.130000"), restored.imageRef());
    assertNull(restored.access().takesOverPublishesFrom(), "the restore takes nothing over");
    assertEquals(List.of("8085:8080"), restored.shape().publishes(), "the given-back port is out");
    assertTrue(restored.access().yieldedPorts().contains("47814/udp"));
    assertEquals(List.of("repo-fail-gw"), driver.undoneTakeOvers());

    List<Map<String, Object>> rows = rows(environmentId);
    Map<String, Object> failed = rowOf(rows, "2026.1207.130001");
    assertEquals("FAILED", failed.get("status"));
    String detail = String.valueOf(failed.get("detail"));
    assertTrue(detail.contains("take-over undone"), detail);
    assertTrue(detail.contains("was restored"), detail);
    assertEquals("ACTIVE", rowOf(rows, "2026.1207.130000").get("status"), "and it runs again");
    assertEquals(Map.of(), owners.ownersIn(environmentId), "nothing was taken");
  }

  @Test
  public void aTakeOverThatGoesLiveIsSettled() {
    String environmentId = createEnvironment("takeover-settles");
    script(
        "repo-settle-gw",
        "update_order: stop-first\npublishes: 47815:47815/udp\npublish_mode: host\n"
            + "takes_over_publishes_from: repo-settle-edge\n");
    postRelease("run-settle-1", "repo-settle-gw", "2026.1207.140000");
    awaitSettled(environmentId, 1, "ACTIVE");

    assertEquals(List.of("repo-settle-gw"), driver.settledTakeOvers());
    assertEquals(List.of(), driver.undoneTakeOvers());
  }

  // --- helpers ---------------------------------------------------------------------------------

  private List<Map<String, Object>> rows(String environmentId) {
    return given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .get("/deployments/api/deployments?environmentId=" + environmentId)
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getList("deployments");
  }

  private static Map<String, Object> rowOf(List<Map<String, Object>> rows, String version) {
    return rows.stream()
        .filter(row -> version.equals(row.get("version")) || version.equals(row.get("imageTag")))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no row for " + version + " in " + rows));
  }

  private void script(String repo, String yaml) {
    specs.script(repo, DeploymentSpecParser.parse(yaml, "test"));
  }

  private static DeploymentDriver.ResourceBinding binding(
      DeploymentDriver.ServiceSpec spec, String name) {
    DeploymentDriver.ResourceBinding found = bindingOrNull(spec, name);
    if (found == null) {
      fail("no " + name + " binding in " + spec.resources());
    }
    return found;
  }

  private static DeploymentDriver.ResourceBinding bindingOrNull(
      DeploymentDriver.ServiceSpec spec, String name) {
    return spec.resources().stream().filter(b -> name.equals(b.name())).findFirst().orElse(null);
  }

  private String createEnvironment(String name) {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("name", name, "platform", true))
        .when()
        .post("/deployments/api/environments")
        .then()
        .statusCode(201)
        .extract()
        .path("environment.id");
  }

  private void postRelease(String runId, String repoId, String version) {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("runId", runId, "repoId", repoId, "version", version))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
  }

  /**
   * Waits for {@code count} rows in the tier, none in flight, then for the worker to drain; with
   * {@code status}, the newest row must have it.
   */
  private void awaitSettled(String environmentId, int count, String status) {
    long deadline = System.currentTimeMillis() + 20_000;
    List<Map<String, Object>> rows = List.of();
    while (System.currentTimeMillis() < deadline) {
      rows =
          given()
              .header("Authorization", SuiteBearers.operator())
              .when()
              .get("/deployments/api/deployments?environmentId=" + environmentId)
              .then()
              .statusCode(200)
              .extract()
              .jsonPath()
              .getList("deployments");
      boolean settled =
          rows.size() == count
              && rows.stream()
                  .noneMatch(
                      d -> "QUEUED".equals(d.get("status")) || "STARTING".equals(d.get("status")));
      if (settled) {
        try {
          deployService.awaitIdle();
        } catch (Exception e) {
          throw new IllegalStateException("the deploy worker did not drain", e);
        }
        if (status != null) {
          assertTrue(
              rows.stream().allMatch(d -> List.of(status, "DECOMMISSIONED").contains(d.get("status"))),
              "rows: " + rows);
        }
        return;
      }
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    fail("the tier did not settle at " + count + " rows: " + rows);
  }
}
