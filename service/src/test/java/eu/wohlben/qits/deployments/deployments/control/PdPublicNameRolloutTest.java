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
 * The {@code public_name} service is redeployed when the claim table or the trust-anchor bundle it
 * was handed is out of date (qits-3523), read off its labels.
 */
@QuarkusTest
public class PdPublicNameRolloutTest {

  private static final String ENVIRONMENT = "public-name-rollout";

  @Inject FakeDeploymentDriver driver;
  @Inject PublicNameRollout rollout;
  @Inject PublicClaimTables tables;

  private final List<String> redeployed = Collections.synchronizedList(new ArrayList<>());
  private static String environmentId;
  private static int day = 1;

  @BeforeEach
  void setUp() {
    driver.reset();
    redeployed.clear();
    rollout.useQueue(
        (application, tier, description) -> {
          redeployed.add(application + ": " + description);
          return "2026.1208.1";
        });
    // Each test a day later on the rollout's clock, so no dedupe crosses tests.
    rollout.useClock(
        java.time.Clock.offset(java.time.Clock.systemUTC(), java.time.Duration.ofDays(day++)));
    if (environmentId == null) {
      environmentId =
          given()
              .header("Authorization", SuiteBearers.platform())
              .contentType(ContentType.JSON)
              .body(Map.of("name", ENVIRONMENT, "platform", true))
              .when()
              .post("/deployments/api/environments")
              .then()
              .statusCode(201)
              .extract()
              .path("environment.id");
    }
  }

  @AfterEach
  void tearDown() {
    rollout.useQueue(null);
    rollout.useClock(java.time.Clock.systemUTC());
    driver.reset();
  }

  /** The digest of the table this environment is handed now. */
  private String current() {
    return PublicClaimTables.digest(PublicClaimTables.forEnvironment(tables.current(), ENVIRONMENT));
  }

  private DeploymentDriver.LabelledService publicName(String claims, String anchors) {
    Map<String, String> labels = new HashMap<>();
    labels.put(DeploymentDriver.APP_NAME_LABEL, "qits-public");
    labels.put(DeploymentDriver.ENVIRONMENT_LABEL, environmentId);
    labels.put(DeploymentDriver.PUBLIC_NAME_LABEL, "true");
    if (claims != null) {
      labels.put(DeploymentDriver.PUBLIC_CLAIMS_LABEL, claims);
    }
    if (anchors != null) {
      labels.put(DeploymentDriver.TRUST_ANCHORS_LABEL, anchors);
    }
    return new DeploymentDriver.LabelledService("dev-qits-public", labels);
  }

  @Test
  public void aServiceHandedWhatIsInForceIsLeftAlone() {
    driver.scriptTrustAnchorsDigest("aa");
    driver.scriptLabelledServices(List.of(publicName(current(), "aa")));

    rollout.check();

    assertEquals(List.of(), redeployed);
  }

  @Test
  public void aChangedTableRedeploysItOnce() {
    driver.scriptTrustAnchorsDigest("aa");
    driver.scriptLabelledServices(List.of(publicName("an-older-table", "aa")));

    rollout.check();
    rollout.check();

    assertEquals(List.of("qits-public: the public claim table changed"), redeployed);
  }

  @Test
  public void aChangedBundleRedeploysIt() {
    driver.scriptTrustAnchorsDigest("bb");
    driver.scriptLabelledServices(List.of(publicName(current(), "aa")));

    rollout.check();

    assertEquals(List.of("qits-public: the trust-anchor bundle changed"), redeployed);
  }

  @Test
  public void noBundleHeldChangesNothing() {
    driver.scriptLabelledServices(List.of(publicName(current(), "aa")));

    rollout.check();

    assertEquals(List.of(), redeployed);
  }

  @Test
  public void aServiceWithoutThePublicNameLabelIsNotATarget() {
    driver.scriptTrustAnchorsDigest("bb");
    Map<String, String> labels = new HashMap<>(publicName("x", "aa").labels());
    labels.remove(DeploymentDriver.PUBLIC_NAME_LABEL);
    driver.scriptLabelledServices(
        List.of(new DeploymentDriver.LabelledService("dev-qits-docs", labels)));

    rollout.check();

    assertEquals(List.of(), redeployed);
  }
}
