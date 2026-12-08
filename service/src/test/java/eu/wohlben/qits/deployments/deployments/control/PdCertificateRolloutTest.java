package eu.wohlben.qits.deployments.deployments.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.deployments.api.SuiteBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code certificate_reload: restart} (qits-3258 G2.1): which services a {@code CertificateIssued}
 * or {@code CertificateExpiring} redeploys, read off their labels.
 */
@QuarkusTest
public class PdCertificateRolloutTest {

  @Inject FakeDeploymentDriver driver;
  @Inject CertificateRollout rollout;

  private final List<String> redeployed = Collections.synchronizedList(new ArrayList<>());
  private static String environmentId;

  @BeforeEach
  void setUp() {
    driver.reset();
    redeployed.clear();
    rollout.useQueue(
        (application, tier, description) -> {
          redeployed.add(application);
          return "2026.1207.1";
        });
    rollout.useClock(
        java.time.Clock.offset(
            java.time.Clock.systemUTC(), java.time.Duration.ofDays(redeployedRuns++)));
    if (environmentId == null) {
      environmentId =
          given()
              .header("Authorization", SuiteBearers.platform())
              .contentType(ContentType.JSON)
              .body(Map.of("name", "cert-rollout", "platform", true))
              .when()
              .post("/deployments/api/environments")
              .then()
              .statusCode(201)
              .extract()
              .path("environment.id");
    }
  }

  // Each test runs a day later on the rollout's clock, so no dedupe crosses tests.
  private static int redeployedRuns = 1;

  @AfterEach
  void tearDown() {
    rollout.useQueue(null);
    rollout.useClock(java.time.Clock.systemUTC());
    driver.reset();
  }

  private DeploymentDriver.LabelledService service(
      String application, String reload, String serial, String hosts) {
    return service(application, reload, serial, hosts, false);
  }

  private DeploymentDriver.LabelledService service(
      String application, String reload, String serial, String hosts, boolean tls) {
    Map<String, String> labels = new HashMap<>();
    if (tls) {
      labels.put(DeploymentDriver.TLS_LABEL, "wildcard");
    }
    labels.put(DeploymentDriver.APP_NAME_LABEL, application);
    labels.put(DeploymentDriver.ENVIRONMENT_LABEL, environmentId);
    if (reload != null) {
      labels.put(DeploymentDriver.CERTIFICATE_RELOAD_LABEL, reload);
    }
    if (serial != null) {
      labels.put(DeploymentDriver.CERTIFICATE_SERIAL_LABEL, serial);
    }
    if (hosts != null) {
      labels.put(DeploymentDriver.SERVED_HOSTS_LABEL, hosts);
    }
    return new DeploymentDriver.LabelledService("dev-" + application, labels);
  }

  @Test
  public void aNewNameRedeploysOnlyTheServiceThatServesIt() {
    driver.scriptLabelledServices(
        List.of(
            service("landing", "restart", "aa", "acme.wohlben.eu"),
            service("covered", "restart", "aa", "x.qits.wohlben.eu"),
            service("memory", null, "aa", "acme.wohlben.eu")));
    rollout.issued(
        new CertificateRollout.Issued(
            "bb",
            "aa",
            List.of("wohlben.eu", "*.qits.wohlben.eu"),
            List.of("wohlben.eu"),
            List.of(),
            false));
    // Nothing either serves is newly covered: `acme.wohlben.eu` is not, `x.qits` was before.
    assertEquals(List.of(), redeployed);

    rollout.issued(
        new CertificateRollout.Issued(
            "cc",
            "aa",
            List.of("wohlben.eu", "*.qits.wohlben.eu", "acme.wohlben.eu"),
            List.of("acme.wohlben.eu"),
            List.of(),
            false));
    assertEquals(List.of("landing"), redeployed);
  }

  @Test
  public void aServiceWithoutACertificateIsRedeployedForAnyNameItServes() {
    driver.scriptLabelledServices(List.of(service("fresh", "restart", null, "fresh.qits.wohlben.eu")));
    rollout.issued(
        new CertificateRollout.Issued(
            "bb", "aa", List.of("*.qits.wohlben.eu"), List.of(), List.of(), false));
    assertEquals(List.of("fresh"), redeployed);
  }

  @Test
  public void aStagingCertificateRedeploysNothing() {
    driver.scriptLabelledServices(List.of(service("fresh", "restart", null, "fresh.qits.wohlben.eu")));
    rollout.issued(
        new CertificateRollout.Issued(
            "bb", "aa", List.of("*.qits.wohlben.eu"), List.of(), List.of(), true));
    assertEquals(List.of(), redeployed);
  }

  @Test
  public void anExpiringSerialRedeploysItsHoldersOnce() {
    driver.scriptLabelledServices(
        List.of(
            service("old", "restart", "00AA", "old.qits.wohlben.eu"),
            service("current", "restart", "bb", "current.qits.wohlben.eu"),
            service("memory", null, "aa", "memory.qits.wohlben.eu")));
    CertificateRollout.Expiring expiring =
        new CertificateRollout.Expiring("application:qits-deployments", "aa", "bb");
    rollout.expiring(expiring);
    rollout.expiring(expiring);
    assertEquals(List.of("old"), redeployed, "serials compare as hex; the second event is a dupe");
  }

  @Test
  public void noNewerSerialRedeploysNothing() {
    driver.scriptLabelledServices(List.of(service("old", "restart", "aa", "old.qits.wohlben.eu")));
    rollout.expiring(new CertificateRollout.Expiring("application:qits-deployments", "aa", "aa"));
    assertEquals(List.of(), redeployed);
  }

  @Test
  public void everyTlsServiceIsRedeployedOnANewSerial() {
    // Its secrets hold the generation it started with (qits-3261).
    driver.scriptLabelledServices(
        List.of(
            service("held", null, "aa", "held.qits.wohlben.eu", true),
            service("current", null, "bb", "current.qits.wohlben.eu", true),
            service("plain", null, null, null, false)));
    CertificateRollout.Issued renewal =
        new CertificateRollout.Issued(
            "bb", "aa", List.of("*.qits.wohlben.eu"), List.of(), List.of(), false);
    rollout.issued(renewal);
    rollout.issued(renewal);
    assertEquals(List.of("held"), redeployed, "once per serial, never the one that holds it");
  }

  @Test
  public void aTlsServiceDeployedWithoutACertificateGetsTheFirstOne() {
    // qits-3261 case b: a cold boot deploys it with no certificate and no serial label.
    driver.scriptLabelledServices(List.of(service("cold", null, null, "cold.qits.wohlben.eu", true)));
    rollout.issued(
        new CertificateRollout.Issued(
            "aa", null, List.of("*.qits.wohlben.eu"), List.of(), List.of(), false));
    assertEquals(List.of("cold"), redeployed);
  }

  @Test
  public void aMemoryServiceIsNotRedeployedOnANewSerial() {
    // qits-3258: `certificate_reload: memory` swaps the new certificate itself.
    driver.scriptLabelledServices(
        List.of(
            service("swaps", "memory", "aa", "swaps.qits.wohlben.eu", true),
            service("unlabelled", null, "aa", "unlabelled.qits.wohlben.eu", true)));
    rollout.issued(
        new CertificateRollout.Issued(
            "bb", "aa", List.of("*.qits.wohlben.eu"), List.of(), List.of(), false));
    assertEquals(List.of("unlabelled"), redeployed);
  }

  @Test
  public void aMemoryServiceIsNotRedeployedForAnExpiringSerial() {
    driver.scriptLabelledServices(
        List.of(
            service("swaps", "memory", "aa", "swaps.qits.wohlben.eu", true),
            service("restarts", "restart", "aa", "restarts.qits.wohlben.eu", true)));
    rollout.expiring(new CertificateRollout.Expiring("application:qits-deployments", "aa", "bb"));
    assertEquals(List.of("restarts"), redeployed);
  }
}
