package eu.wohlben.qits.deployments.deployments.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.api.SuiteBearers;
import eu.wohlben.qits.deployments.deployments.dto.EdgeRouteTableDto;
import eu.wohlben.qits.deployments.deployments.entity.PdEdgeRouteTable;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The route tables stored (epic qits-2174, task qits-2198), off {@link FakeDeploymentDriver}'s
 * scripted labels: the version rule against the real table, and the rebuild after a deployment.
 * Nothing is pushed to or asked of an edge any more (qits-3261), so no deployment fails over a
 * table, and the edge variants deploy like any application.
 */
@QuarkusTest
class PdEdgeRouteTablesTest {

  private static final Instant T1 = Instant.parse("2026-11-13T09:20:00Z");

  @Inject EdgeRouteTables tables;
  @Inject FakeDeploymentDriver driver;
  @Inject DeployService deployService;
  @Inject FakeSpecSource specs;

  @BeforeEach
  void reset() throws Exception {
    deployService.awaitIdle();
    driver.reset();
    specs.reset();
    deleteTables();
  }

  private static void deleteTables() {
    QuarkusTransaction.requiringNew().run(() -> PdEdgeRouteTable.deleteAll());
  }

  private static DeploymentDriver.LabelledService routed(String app, String exposure, String host) {
    return new DeploymentDriver.LabelledService(
        "dev-" + app,
        Map.of(
            DeploymentDriver.APP_NAME_LABEL, app,
            DeploymentDriver.EXPOSURE_LABEL, exposure,
            DeploymentDriver.ROUTES_LABEL, "/" + app,
            DeploymentDriver.HOSTS_LABEL, host));
  }

  private long version(String edge) {
    return tables.storedRow(edge).orElseThrow().version;
  }

  private EdgeRouteTableDto table(String edge) {
    return EdgeRouteTableDto.of(tables.storedRow(edge).orElseThrow(), EdgeRouteTables.mapper());
  }

  @Test
  void aChangedTableGetsANewVersionAndAnUnchangedOneKeepsIt() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-a", "public", "rta")));

    assertEquals(List.of("public", "private"), tables.rebuild(T1));
    assertEquals(T1.toEpochMilli(), version("public"));
    assertEquals(T1.toEpochMilli(), version("private"));
    assertEquals("qits-rt-a", table("public").applications().get(0).application());

    // Unchanged content: no new version, however much later it is rebuilt.
    assertEquals(List.of(), tables.rebuild(T1.plusSeconds(3600)));
    assertEquals(T1.toEpochMilli(), version("public"));

    // Changed content on a clock BEHIND the stored version: one above it, never below.
    driver.scriptLabelledServices(
        List.of(routed("qits-rt-a", "public", "rta"), routed("qits-rt-b", "public", "rtb")));
    assertEquals(List.of("public"), tables.rebuild(T1.minusSeconds(3600)));
    assertEquals(T1.toEpochMilli() + 1, version("public"));
    assertEquals(T1.toEpochMilli(), version("private"), "the private table did not change");
  }

  @Test
  void aLostTableRowStillNeverAnswersBelowWhatAnEdgeHolds() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-c", "private", "rtc")));
    tables.rebuild(T1);
    long held = version("private");

    // The deployer's database is lost: the next build is floored at the epoch millis of now.
    deleteTables();
    Instant later = T1.plusSeconds(60);
    tables.rebuild(later);

    assertEquals(later.toEpochMilli(), version("private"));
    assertTrue(version("private") > held);
    assertEquals(
        List.of(new EdgeRouteTableDto.Withdrawn("dev", "qits-rt-c", "rtc", "private")),
        table("public").withdrawn());
  }

  @Test
  void aRuntimeThatCannotBeReadChangesNoTable() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-d", "public", "rtd")));
    tables.rebuild(T1);
    driver.scriptLabelledServices(null);

    assertEquals(List.of(), tables.rebuild(T1.plusSeconds(1)));
    assertEquals(1, table("public").applications().size(), "the routes are not withdrawn");
  }

  @Test
  void aDeploymentRebuildsTheTablesAndIsNeverFailedOverThem() throws Exception {
    // Before qits-3261 the private edge was asked about the table first, and a refusal failed the
    // deployment before its apply. Now the table is only rebuilt and stored.
    String environmentId = createEnvironment("edge-rt-rebuilt");
    driver.scriptLabelledServices(
        List.of(routed("qits-rt-h", "private", "rth"), routed("qits-rt-i", "private", "rth")));

    releaseRouted("qits-rt-h", "rth");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
    assertEquals(1, driver.applied().size());
    assertTrue(driver.labelReads() >= 1, "the deployment rebuilt the route tables");
    assertEquals(
        List.of("qits-rt-h", "qits-rt-i"),
        table("private").applications().stream()
            .map(EdgeRouteTableDto.Application::application)
            .sorted()
            .toList(),
        "the stored table is what the private edge reads at its start");
  }

  @Test
  void theEdgeVariantsStillDeploy() throws Exception {
    // qits-3261 ships before the variants are retired: their deployments must still go through.
    for (String variant : List.of("qits-edge-private", "qits-edge-overlay")) {
      String environmentId = createEnvironment("edge-rt-" + variant);
      specs.script(
          variant,
          DeploymentSpecParser.parse("exposure: private\n", "deployments.yml of " + variant));
      given()
          .header("Authorization", SuiteBearers.platform())
          .contentType(ContentType.JSON)
          .body(Map.of("runId", "run-" + variant, "repoId", variant, "version", "2026.1208.1"))
          .when()
          .post("/deployments/api/events/software-released")
          .then()
          .statusCode(202);
      deployService.awaitIdle();

      assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"), variant);
    }
  }

  /** Release {@code application}, served privately at {@code /<application>} on host {@code host}. */
  private void releaseRouted(String application, String host) throws Exception {
    specs.script(
        application,
        DeploymentSpecParser.parse(
            "routes: /" + application + "\nhost: " + host + "\nexposure: private\n",
            "deployments.yml of " + application));
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("runId", "run-" + application, "repoId", application, "version", "2026.1207.1"))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
    deployService.awaitIdle();
  }

  private static Map<String, Object> onlyDeployment(String environmentId) {
    List<Map<String, Object>> deployments =
        given()
            .header("Authorization", SuiteBearers.operator())
            .when()
            .get("/deployments/api/deployments?environmentId=" + environmentId)
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("deployments");
    assertEquals(1, deployments.size(), deployments.toString());
    return deployments.get(0);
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
}
