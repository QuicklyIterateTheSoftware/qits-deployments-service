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

  // --- qits-3261: a host is one application's, decided here before the apply --------------------

  /** A live service of {@code app} in environment {@code environment}, at {@code host}. */
  private static DeploymentDriver.LabelledService live(
      String environment, String app, String exposure, String host, String route) {
    return new DeploymentDriver.LabelledService(
        environment + "-" + app,
        Map.of(
            DeploymentDriver.APP_NAME_LABEL, app,
            DeploymentDriver.EXPOSURE_LABEL, exposure,
            DeploymentDriver.ROUTES_LABEL, route,
            DeploymentDriver.HOSTS_LABEL, host));
  }

  private void assertRefused(String environmentId, String... named) {
    Map<String, Object> deployment = onlyDeployment(environmentId);
    assertEquals("FAILED", deployment.get("status"), deployment.toString());
    String detail = String.valueOf(deployment.get("detail"));
    for (String expected : named) {
      assertTrue(detail.contains(expected), "`" + expected + "` in: " + detail);
    }
    assertTrue(detail.contains("nothing was changed"), detail);
    assertEquals(List.of(), driver.applied(), "nothing was applied");
  }

  @Test
  void aHostAnotherApplicationHoldsInTheSameEnvironmentIsRefused() throws Exception {
    // The edge's rule (RouteTables: "The <env> host `h` is published by both A and B").
    String environmentId = createEnvironment("rt-host-clash");
    driver.scriptLabelledServices(
        List.of(live("rt-host-clash", "qits-rt-i", "private", "rtj", "/qits-rt-i")));

    releaseRouted("qits-rt-j", "rtj");

    assertRefused(environmentId, "rt-host-clash host `rtj`", "both qits-rt-i and qits-rt-j");
  }

  @Test
  void aPublicAndAPrivateClaimOfOneHostClashToo() throws Exception {
    // qits-dns serves both tables' hosts, and would answer only one of them.
    String environmentId = createEnvironment("rt-cross-clash");
    driver.scriptLabelledServices(
        List.of(live("rt-cross-clash", "qits-rt-pub", "public", "rtx", "/qits-rt-pub")));

    releaseRouted("qits-rt-x", "rtx");

    assertRefused(environmentId, "both qits-rt-pub and qits-rt-x");
  }

  @Test
  void theSameHostInAnotherEnvironmentIsAllowed() throws Exception {
    String environmentId = createEnvironment("rt-host-here");
    driver.scriptLabelledServices(
        List.of(live("rt-host-elsewhere", "qits-rt-o", "private", "rtk", "/qits-rt-o")));

    releaseRouted("qits-rt-k", "rtk");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
  }

  @Test
  void aRedeployOfTheSameApplicationIsAllowed() throws Exception {
    String environmentId = createEnvironment("rt-host-redeploy");
    driver.scriptLabelledServices(
        List.of(live("rt-host-redeploy", "qits-rt-l", "private", "rtl", "/qits-rt-l")));

    releaseRouted("qits-rt-l", "rtl");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
  }

  @Test
  void aClashThatIsAlreadyThereDoesNotStopARedeploy() throws Exception {
    // The edge's rule: a table refused with or without the deployment is not its doing.
    String environmentId = createEnvironment("rt-host-old-clash");
    driver.scriptLabelledServices(
        List.of(
            live("rt-host-old-clash", "qits-rt-m", "private", "rtm", "/qits-rt-m"),
            live("rt-host-old-clash", "qits-rt-n", "private", "rtm", "/qits-rt-n")));

    releaseRouted("qits-rt-m", "rtm");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
  }

  @Test
  void theSameRouteOnAnotherHostIsAllowed() throws Exception {
    // The host picks the application, so a path is unique within its application only
    // (qits-3133: the Go githost published /githost beside the Java one, on a second host).
    String environmentId = createEnvironment("rt-route-shared");
    driver.scriptLabelledServices(
        List.of(live("rt-route-shared", "qits-rt-q", "private", "rtq", "/qits-rt-r")));

    releaseRouted("qits-rt-r", "rtr");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
  }

  @Test
  void aVariantMayNotTakeItsMainApplicationsHost() throws Exception {
    // A variant is an application of its own name; the edge never let two names share a host.
    String environmentId = createEnvironment("rt-host-variant");
    driver.scriptLabelledServices(
        List.of(live("rt-host-variant", "qits-rt-v", "private", "rtv", "/qits-rt-v")));

    releaseRouted("qits-rt-v-mirror", "rtv");

    assertRefused(environmentId, "both qits-rt-v and qits-rt-v-mirror");
  }

  @Test
  void aHostThatIsAnEnvironmentNameIsRefused() throws Exception {
    // <env>.<project> is that environment's door; a host of the same label would hide it.
    createEnvironment("rt-hidden");
    String environmentId = createEnvironment("rt-host-door");

    releaseRouted("qits-rt-door", "rt-hidden");

    assertRefused(environmentId, "`rt-hidden`", "environment name");
  }

  @Test
  void aPlatformNameIsItsOwnApplicationsOnly() throws Exception {
    String environmentId = createEnvironment("rt-host-platform");

    releaseRouted("qits-rt-p", "idp");

    assertRefused(environmentId, "qits-idp's platform name", "qits-rt-p");
  }

  @Test
  void aVariantRedeploysItsOwnHost() throws Exception {
    // Its own name and host, beside its main application's: the same application again.
    String environmentId = createEnvironment("rt-variant-own");
    driver.scriptLabelledServices(
        List.of(
            live("rt-variant-own", "qits-rt-w", "private", "rtw", "/qits-rt-w"),
            live("rt-variant-own", "qits-rt-w-mirror", "private", "rtwm", "/qits-rt-w-mirror")));

    releaseRouted("qits-rt-w-mirror", "rtwm");

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
  }

  @Test
  void aRoutedServiceMayNotTakeAPublicNameThatHasNoRoutes() throws Exception {
    // qits-public (qits-3523) is isolated with a host and no routes, so it is in no route table;
    // qits-dns still answers its name, so the host is still its own.
    String environmentId = createEnvironment("rt-public-name");
    driver.scriptLabelledServices(
        List.of(
            new DeploymentDriver.LabelledService(
                "rt-public-name-qits-rt-pubname",
                Map.of(
                    DeploymentDriver.APP_NAME_LABEL, "qits-rt-pubname",
                    DeploymentDriver.EXPOSURE_LABEL, "isolated",
                    DeploymentDriver.HOSTS_LABEL, "rtpn",
                    DeploymentDriver.PUBLIC_NAME_LABEL, "true"))));

    releaseRouted("qits-rt-taker", "rtpn");

    assertRefused(environmentId, "both qits-rt-pubname and qits-rt-taker");
  }

  @Test
  void aPublicNameWithoutRoutesMayNotTakeARoutedHost() throws Exception {
    String environmentId = createEnvironment("rt-public-name-new");
    driver.scriptLabelledServices(
        List.of(live("rt-public-name-new", "qits-rt-held", "private", "rthn", "/qits-rt-held")));

    release(
        "qits-rt-newname", "host: rthn\npublic_name: true\nexposure: isolated\n", "2026.1207.1");

    assertRefused(environmentId, "both qits-rt-held and qits-rt-newname");
  }

  // --- qits-3261: a private service still routed through the edge ---------------------------------

  @Test
  void aPrivateServiceOnTheEdgeStillDeploysAndSaysItDependsOnThePrivateEdge() throws Exception {
    // What happens to an application that never moved to `ingress: direct`: the deployment goes
    // through (ACTIVE), its routes land in the stored private table only, nothing is pushed to any
    // edge, and the deployer WARNs once per deployment naming qits-3261.
    String environmentId = createEnvironment("rt-edge-left");
    List<String> lines = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    java.util.logging.Logger logger =
        java.util.logging.Logger.getLogger(DeployService.class.getName());
    java.util.logging.Handler handler =
        new java.util.logging.Handler() {
          @Override
          public void publish(java.util.logging.LogRecord record) {
            lines.add(
                record.getLevel().getName()
                    + " "
                    + record.getMessage()
                    + " "
                    + java.util.Arrays.toString(record.getParameters()));
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(handler);
    try {
      releaseRouted("qits-rt-left", "rtleft");
    } finally {
      logger.removeHandler(handler);
    }

    assertEquals("ACTIVE", onlyDeployment(environmentId).get("status"));
    assertEquals(1, driver.applied().size());
    assertTrue(
        lines.stream()
            .anyMatch(
                line ->
                    line.startsWith("WARN")
                        && line.contains("rt-edge-left-qits-rt-left")
                        && line.contains("ingress: edge")
                        && line.contains("qits-3261")),
        "a WARN names the service: " + lines);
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
    release(
        application,
        "routes: /" + application + "\nhost: " + host + "\nexposure: private\n",
        "2026.1207.1");
  }

  /** Release {@code application} at {@code version} with {@code yaml} as its deployments.yml. */
  private void release(String application, String yaml, String version) throws Exception {
    specs.script(
        application, DeploymentSpecParser.parse(yaml, "deployments.yml of " + application));
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("runId", "run-" + application, "repoId", application, "version", version))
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
