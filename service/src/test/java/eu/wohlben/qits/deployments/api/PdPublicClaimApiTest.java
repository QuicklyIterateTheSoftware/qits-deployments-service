package eu.wohlben.qits.deployments.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import eu.wohlben.qits.deployments.deployments.control.DeployService;
import eu.wohlben.qits.deployments.deployments.control.FakeDeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.FakeSpecSource;
import eu.wohlben.qits.deployments.deployments.control.SpecSource;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicClaimTable;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicDeclaration;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /deployments/api/public-claims} (qits-3262), through the release path: a release whose
 * {@code public.yml} claims a prefix is in the table once ACTIVE, a malformed file still deploys and
 * is listed refused, the ETag is the version and answers 304, and only qits:system, operators and
 * agents read it.
 */
@QuarkusTest
class PdPublicClaimApiTest {

  private static final String PATH = "/deployments/api/public-claims";

  @Inject FakeDeploymentDriver driver;
  @Inject FakeSpecSource specs;
  @Inject DeployService deployService;

  @BeforeEach
  void reset() throws Exception {
    deployService.awaitIdle();
    driver.reset();
    specs.reset();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdPublicDeclaration.deleteAll();
              PdPublicClaimTable.deleteAll();
            });
  }

  @Test
  void anActiveReleaseClaimsWhatItsFileDeclaresAndTheEtagIsTheVersion() {
    String token = token();
    String environmentId = createEnvironment("public-" + token);
    String application = "public-app-" + token;
    specs.scriptText(
        application, SpecSource.PUBLIC_PATH, "version: 1\nclaims:\n  - prefix: /pub/" + token + "\n");
    release(application, "2026.1210.101500");
    awaitActive(environmentId);

    Response response =
        given().header("Authorization", SuiteBearers.platform()).when().get(PATH);
    assertEquals(200, response.statusCode(), response.asString());
    JsonPath table = response.jsonPath();
    assertEquals("\"" + table.getLong("version") + "\"", response.header("ETag"));
    assertEquals(
        Map.of(
            "principal", "application:" + application,
            "application", application,
            "environment", "public-" + token,
            "deployedVersion", "2026.1210.101500",
            "prefix", "/pub/" + token),
        table.getMap("claims[0]"));

    given()
        .header("Authorization", SuiteBearers.platform())
        .header("If-None-Match", response.header("ETag"))
        .when()
        .get(PATH)
        .then()
        .statusCode(304);
  }

  @Test
  void aMalformedFileStillDeploysAndIsListedRefused() {
    String token = token();
    String environmentId = createEnvironment("public-bad-" + token);
    String application = "public-bad-" + token;
    specs.scriptText(application, SpecSource.PUBLIC_PATH, "version: 1\nclaims:\n  - prefix: /q\n");
    release(application, "2026.1210.101501");
    awaitActive(environmentId);

    JsonPath table =
        given()
            .header("Authorization", SuiteBearers.operator())
            .when()
            .get(PATH)
            .then()
            .statusCode(200)
            .extract()
            .jsonPath();
    assertEquals(List.of(), table.getList("claims"));
    assertEquals("application:" + application, table.getString("refused[0].principal"));
    assertTrue(table.getString("refused[0].reason").contains("reserved"), table.prettify());
  }

  @Test
  void qitsPublicAnOperatorAndAnAgentReadItAndNobodyElse() {
    for (String bearer :
        List.of(
            SuiteBearers.platform(),
            SuiteBearers.operator(),
            SuiteBearers.bearer("an-agent-reading-claims", "qits:agent"))) {
      given().header("Authorization", bearer).when().get(PATH).then().statusCode(200);
    }
    given().when().get(PATH).then().statusCode(401);
    given()
        .header("Authorization", SuiteBearers.bearer("a-desk", "qits:desk"))
        .when()
        .get(PATH)
        .then()
        .statusCode(403);
  }

  private static String token() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
  }

  private static String createEnvironment(String name) {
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

  private static void release(String repoId, String version) {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("runId", "run-public", "repoId", repoId, "version", version))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
  }

  private static void awaitActive(String environmentId) {
    long deadline = System.currentTimeMillis() + 15_000;
    List<String> statuses = List.of();
    while (System.currentTimeMillis() < deadline) {
      statuses =
          given()
              .header("Authorization", SuiteBearers.operator())
              .when()
              .get("/deployments/api/deployments?environmentId=" + environmentId)
              .then()
              .statusCode(200)
              .extract()
              .jsonPath()
              .getList("deployments.status");
      if (statuses.equals(List.of("ACTIVE"))) {
        return;
      }
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    fail("the deployment into " + environmentId + " never went ACTIVE: " + statuses);
  }
}
