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
  public void aCertificateThatCannotBeFetchedNeverHoldsTheDeployment() {
    String environmentId = createEnvironment("cert-none");
    script("repo-cert-none", "routes: /none\nhost: none\ntls: wildcard\n");

    postRelease("run-cert-none", "repo-cert-none", "2026.1207.100001");
    awaitSettled(environmentId, 1, "ACTIVE");

    DeploymentDriver.ServiceSpec spec = driver.applied().get(0);
    assertNull(bindingOrNull(spec, "certificate"), "no certificate held: none handed");
    assertEquals(1, certificates.fetches());
    assertFalse(spec.access().restartsForCertificate(), "memory is the default");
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
  public void aPrivateEdgeRestoreKeepsTheDirectAccessKeys() {
    // The restore after a failed recreate of the private edge built its spec without the keys, so
    // the update took the certificate mount and the labels off and published a port the gateway
    // had taken back onto the edge (qits-3260 review).
    String environmentId = createEnvironment("restore-keys");
    script(
        "repo-restore-keys",
        "application: qits-edge-private\nroutes: /edge\nhost: edge\ntls: wildcard\n");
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
    // The original owner was never deployed here: nothing to redeploy, the row waits for it.
    awaitSettled(environmentId, 2, "ACTIVE");
    assertEquals(
        Map.of("47812/udp", "repo-drop-edge", "47813/udp", "repo-drop-gw"),
        owners.ownersIn(environmentId));
    assertEquals(Set.of("47813/udp"), owners.takenFrom(environmentId, "repo-drop-edge"));
    assertEquals(Set.of("47812/udp"), owners.heldBy(environmentId, "repo-drop-edge"));
  }

  // --- helpers ---------------------------------------------------------------------------------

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
