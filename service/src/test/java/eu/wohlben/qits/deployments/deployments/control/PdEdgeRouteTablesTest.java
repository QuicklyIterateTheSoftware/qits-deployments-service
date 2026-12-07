package eu.wohlben.qits.deployments.deployments.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
 * The route tables stored and pushed (epic qits-2174, task qits-2198), off {@link
 * FakeDeploymentDriver}'s scripted labels and {@link FakeEdgeRouteClient}: the version rule against
 * the real table, the three push triggers, the "same version, no push" pass, and a push that fails
 * without failing anything.
 */
@QuarkusTest
class PdEdgeRouteTablesTest {

  private static final Instant T1 = Instant.parse("2026-11-13T09:20:00Z");

  @Inject EdgeRouteTables tables;
  @Inject EdgeRoutePusher pusher;
  @Inject FakeDeploymentDriver driver;
  @Inject FakeEdgeRouteClient edges;
  @Inject DeployService deployService;
  @Inject FakeSpecSource specs;

  @BeforeEach
  void reset() throws Exception {
    deployService.awaitIdle();
    driver.reset();
    edges.reset();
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
  void aNewVersionIsPushedToItsEdgeAndAnUnchangedOneIsNot() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-e", "private", "rte")));

    pusher.refresh();
    assertEquals(1, edges.pushesTo("private").size());
    assertEquals(
        tables.storedRow("private").orElseThrow().body,
        edges.pushesTo("private").get(0).table(),
        "the push carries the stored table verbatim");

    pusher.refresh();
    assertEquals(1, edges.pushesTo("private").size(), "an unchanged table is not pushed again");
  }

  @Test
  void thePublicEdgeIsNeverPushedNorRead() {
    // qits-3262 T8: the public table is still built, but nothing goes to node.<domain>.
    driver.scriptLabelledServices(List.of(routed("qits-rt-n", "public", "rtn")));

    pusher.refresh();
    pusher.afterDeploy("qits-edge");
    pusher.observe();

    assertTrue(tables.storedRow("public").isPresent(), "the public table is still built");
    assertEquals(0, edges.pushesTo("public").size());
    assertEquals(0, edges.readsOf("public"));
  }

  @Test
  void anEdgesOwnDeployPushesItsTableEvenWhenNothingChanged() {
    pusher.refresh();
    edges.reset();

    pusher.afterDeploy("qits-edge");
    assertEquals(List.of(), edges.pushes(), "the public edge's deploy pushes nothing (qits-3262)");

    pusher.afterDeploy("qits-edge-private");
    assertEquals(1, edges.pushesTo("private").size());
    assertEquals(0, edges.pushesTo("overlay").size(), "the tunnel edge's deploy is not the overlay's");

    pusher.afterDeploy("qits-edge-overlay");
    assertEquals(1, edges.pushesTo("overlay").size());
    assertEquals(1, edges.pushesTo("private").size(), "nor the overlay's the tunnel edge's");
    assertEquals(
        tables.storedRow("private").orElseThrow().body,
        edges.pushesTo("overlay").get(0).table(),
        "the overlay edge is sent the private table, verbatim");

    pusher.afterDeploy("qits-ci");
    assertEquals(2, edges.pushes().size(), "another application's deploy pushes nothing unchanged");
  }

  @Test
  void aNewPrivateVersionIsPushedToBothPrivateKindEdges() {
    // qits-2304: two tables, three targets — the private table goes to qits-edge-private and to
    // qits-edge-overlay, the same body, and no third row is stored for it.
    driver.scriptLabelledServices(List.of(routed("qits-rt-o", "private", "rto")));

    pusher.refresh();

    String body = tables.storedRow("private").orElseThrow().body;
    assertEquals(1, edges.pushesTo("private").size());
    assertEquals(1, edges.pushesTo("overlay").size());
    assertEquals(body, edges.pushesTo("private").get(0).table());
    assertEquals(body, edges.pushesTo("overlay").get(0).table());
    assertTrue(tables.storedRow("overlay").isEmpty(), "the overlay edge is a target, not a table");
    assertEquals(version("private"), edges.held("overlay").orElseThrow());
  }

  @Test
  void anOverlayEdgeNotDeployedYetFailsNothingAndIsCaughtUpOnceItAnswers() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-p", "private", "rtp")));
    edges.failWith("overlay", "no such host: dev-qits-edge-overlay");

    assertDoesNotThrow(() -> pusher.refresh());
    assertEquals(1, edges.pushesTo("private").size(), "the tunnel edge is pushed regardless");
    assertEquals(version("private"), edges.held("private").orElseThrow());
    assertDoesNotThrow(() -> pusher.observe());
    assertDoesNotThrow(() -> pusher.afterDeploy("qits-ci"));

    // It is deployed: its own deploy pushes it, and so would the next pass.
    edges.clearFailure("overlay");
    pusher.observe();
    assertEquals(version("private"), edges.held("overlay").orElseThrow());
    assertEquals(1, edges.pushesTo("private").size(), "the private edge held it all along");
  }

  @Test
  void aPassPushesToAnEdgeThatReportsAnOlderVersionAndNotToOneThatReportsTheSame() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-f", "private", "rtf")));
    pusher.refresh();
    edges.reset();

    // Every edge holds what was pushed: the pass reads each and pushes nothing.
    edges.reportHeld("private", version("private"));
    edges.reportHeld("overlay", version("private"));
    pusher.observe();
    assertEquals(0, edges.readsOf("public"), "the public edge is not read (qits-3262)");
    assertEquals(1, edges.readsOf("private"));
    assertEquals(1, edges.readsOf("overlay"), "the overlay edge is asked on its own");
    assertEquals(List.of(), edges.pushes());

    // The private edge was redeployed onto an older table.
    edges.reportHeld("private", version("private") - 1);
    pusher.observe();
    assertEquals(1, edges.pushesTo("private").size());
    assertEquals(0, edges.pushesTo("overlay").size(), "the overlay edge still holds the version");
  }

  @Test
  void aFailedPushNeitherThrowsNorStopsTheOtherEdgeAndTheNextPassRetries() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-g", "private", "rtg")));
    edges.failWith("private", "connection refused");

    assertDoesNotThrow(() -> pusher.refresh());
    assertEquals(1, edges.pushesTo("private").size());
    assertEquals(1, edges.pushesTo("overlay").size(), "the other edge is pushed regardless");
    assertDoesNotThrow(() -> pusher.observe());

    edges.clearFailure("private");
    pusher.observe();
    assertEquals(
        version("private"),
        edges.held("private").orElseThrow(),
        "the pass after the outage delivers the stored version");
  }

  @Test
  void aFailedPushDoesNotFailTheDeploymentThatTriggeredIt() throws Exception {
    String environmentId = createEnvironment("edge-rt-push-fails");
    driver.scriptLabelledServices(List.of(routed("qits-rt-h", "private", "rth")));
    edges.failWith("private", "connection refused");
    edges.failWith("overlay", "connection refused");

    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("runId", "run-edge-rt", "repoId", "repo-edge-rt", "version", "2026.1115.1"))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
    deployService.awaitIdle();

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
    assertEquals(1, deployments.size());
    assertEquals("ACTIVE", deployments.get(0).get("status"));
    assertTrue(driver.labelReads() >= 1, "the deployment rebuilt the route tables");
    assertTrue(edges.pushesTo("private").size() >= 1, "and tried to push the new version");
  }

  // --- qits-3186: the edge is asked before the apply, and what each edge holds is reported -----

  /**
   * Release {@code application}, served privately at {@code /<application>} and on host {@code
   * host}: the private table is the one the edges are sent (qits-3262).
   */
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

  @Test
  void aDeploymentTheEdgeWouldRefuseTheTableForFailsBeforeItsApply() throws Exception {
    String environmentId = createEnvironment("edge-rt-refused");
    driver.scriptLabelledServices(List.of(routed("qits-rt-i", "private", "rti")));
    tables.rebuild(T1);
    String reason = "The edge-rt-refused host `rtj` is published by both qits-rt-i and qits-rt-j.";
    edges.refuseTablesContaining("private", "qits-rt-j", reason);

    releaseRouted("qits-rt-j", "rtj");

    Map<String, Object> deployment = onlyDeployment(environmentId);
    assertEquals("FAILED", deployment.get("status"));
    assertTrue(
        String.valueOf(deployment.get("detail")).contains(reason),
        "the edge's reason is the deployment's: " + deployment);
    assertEquals(List.of(), driver.applied(), "nothing was applied");
    assertTrue(
        edges.checks().stream().anyMatch(check -> check.edge().equals("private")),
        "the private edge was asked");
    assertEquals(
        List.of(),
        edges.checks().stream().filter(check -> check.edge().equals("public")).toList(),
        "the public edge is sent no table, so it is not asked (qits-3262)");
  }

  @Test
  void aTableTheEdgeAlreadyRefusesWithoutTheDeploymentDoesNotFailIt() throws Exception {
    String environmentId = createEnvironment("edge-rt-already");
    driver.scriptLabelledServices(List.of(routed("qits-rt-k", "private", "rtk")));
    tables.rebuild(T1);
    // Some other application's clash: every table naming qits-rt-k is refused, the stored one too.
    edges.refuseTablesContaining("private", "qits-rt-k", "someone else's clash");

    releaseRouted("qits-rt-l", "rtl");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
  }

  @Test
  void anEdgeThatCannotBeAskedDoesNotFailTheDeployment() throws Exception {
    String environmentId = createEnvironment("edge-rt-unasked");
    edges.failWith("private", "404 from an edge without the door");
    edges.failWith("overlay", "connection refused");

    releaseRouted("qits-rt-m", "rtm");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void anEdgeBehindOrRefusingTheStoredTableIsUnhealthy() {
    driver.scriptLabelledServices(List.of(routed("qits-rt-n", "private", "rtn")));
    pusher.refresh();
    Map<String, Object> level = status();
    assertEquals(true, level.get("healthy"), level.toString());

    // The private edge reports an older table than the stored one: BEHIND, until a push lands.
    edges.reportHeld("private", version("private") - 1);
    edges.failWith("private", "connection refused");
    pusher.observe();
    assertEquals("UNREACHABLE", target(status(), "private").get("state"));
    edges.clearFailure("private");
    edges.refuseTablesContaining("private", "qits-rt-n", "a rule of the edge's");
    pusher.observe();
    Map<String, Object> refused = status();
    assertEquals(false, refused.get("healthy"), refused.toString());
    Map<String, Object> privateEdge = target(refused, "private");
    assertEquals("REFUSED", privateEdge.get("state"));
    assertEquals("a rule of the edge's", privateEdge.get("reason"));
    assertEquals(false, privateEdge.get("healthy"));
    assertEquals(
        List.of("private", "overlay"),
        ((List<Map<String, Object>>) refused.get("targets"))
            .stream().map(entry -> entry.get("target")).toList(),
        "the public edge is sent no table, so it is not reported (qits-3262)");
  }

  private static Map<String, Object> status() {
    return given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .get("/deployments/api/edge-routes")
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getMap("$");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> target(Map<String, Object> status, String target) {
    return ((List<Map<String, Object>>) status.get("targets"))
        .stream()
            .filter(entry -> target.equals(entry.get("target")))
            .findFirst()
            .orElseThrow();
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
