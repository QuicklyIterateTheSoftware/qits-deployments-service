package eu.wohlben.qits.deployments.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.deployments.deployments.control.DeployService;
import eu.wohlben.qits.deployments.deployments.control.FakeDeploymentDriver;
import eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@code POST /deployments/api/resolver-drift/align} (qits-3270): queued on the deploy worker,
 * answered with the report before the move; a write, so not for an agent.
 */
@QuarkusTest
class PdResolverAlignTest {

  private static final String ALIGN = "/deployments/api/resolver-drift/align";

  @Inject FakeDeploymentDriver driver;
  @Inject DeployService worker;

  @AfterEach
  void reset() {
    driver.reset();
  }

  @Test
  void anOperatorQueuesTheAlignmentAndGetsTheReportBeforeIt() throws Exception {
    driver.scriptResolverDrift(
        new ResolverDriftDto(
            "2026-12-08T00:00:00Z",
            List.of("qits-dns", "qits-edge-overlay", "qits-edge-private"),
            List.of("10.231.0.12", "185.12.64.1"),
            null,
            List.of(
                new ResolverDriftDto.DriftedService(
                    "dev-b", "b", List.of("10.231.0.8", "185.12.64.1"), "rolling"))));

    List<String> verdicts =
        given()
            .header("Authorization", SuiteBearers.operator())
            .when()
            .post(ALIGN)
            .then()
            .statusCode(202)
            .extract()
            .jsonPath()
            .getList("services.verdict");
    worker.awaitIdle();

    assertEquals(List.of("rolling"), verdicts, "the report before the move");
    assertEquals(1, driver.alignments(), "the move ran once, on the worker");
  }

  @Test
  void theSystemMayAlign() throws Exception {
    given().header("Authorization", SuiteBearers.platform()).when().post(ALIGN).then().statusCode(202);
    worker.awaitIdle();
    assertEquals(1, driver.alignments());
  }

  @Test
  void anAgentReadsTheReportButCannotAlign() throws Exception {
    given()
        .header("Authorization", SuiteBearers.bearer("dyn-workspace-agent-align", "qits:agent"))
        .when()
        .post(ALIGN)
        .then()
        .statusCode(403);
    worker.awaitIdle();
    assertEquals(0, driver.alignments());
  }

  @Test
  void aRuntimeWithoutResolversAnswers503() {
    driver.scriptResolverDrift(null);
    given().header("Authorization", SuiteBearers.operator()).when().post(ALIGN).then().statusCode(503);
    assertEquals(0, driver.alignments());
  }
}
