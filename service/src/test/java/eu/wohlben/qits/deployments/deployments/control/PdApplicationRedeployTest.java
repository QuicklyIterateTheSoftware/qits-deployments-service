package eu.wohlben.qits.deployments.deployments.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.api.SuiteBearers;
import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove;
import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.persistence.PdDatabaseMoveRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The redeploy door (qits-3185): {@code POST /deployments/api/applications/{id}/redeploy} deploys
 * one application in one tier again at the version it is serving, through the ordinary deploy path
 * — a new request and deployment row, so the settings are rendered again — and refuses what would
 * race it.
 *
 * <p>The {@link PdApplicationRollbackTest} shape: the door answers 202 and the work runs on the
 * deploy worker, so every assertion about the new row waits on {@link DeployService#awaitIdle()}.
 */
@QuarkusTest
class PdApplicationRedeployTest {

  private static final String APPLICATIONS = "/deployments/api/applications/";
  private static final String V1 = "2026.101.120000";
  private static final String V2 = "2026.102.120000";

  @Inject FakeDeploymentDriver driver;
  @Inject FakeSpecSource specs;
  @Inject FakeResourceProvisioner provisioner;
  @Inject FakeIdpClientProvisioner idp;
  @Inject DeployService deployService;
  @Inject PdDeploymentRepository deploymentRows;
  @Inject PdDeploymentRequestRepository requestRows;
  @Inject PdDatabaseMoveRepository moveRows;

  @BeforeEach
  void reset() {
    driver.reset();
    specs.reset();
    provisioner.reset();
    idp.reset();
  }

  // --- set-up --------------------------------------------------------------------------------------

  private static String createDesignatedEnvironment(String name) {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("name", name, "designated", true))
        .when()
        .post("/deployments/api/environments")
        .then()
        .statusCode(201)
        .extract()
        .path("environment.id");
  }

  private void release(String application, String version) throws Exception {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("runId", "run-redeploy", "repoId", application, "version", version))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
    deployService.awaitIdle();
  }

  private record Place(String environment, String environmentId, String application) {
    String id() {
      return environmentId + ":" + application;
    }
  }

  private Place fresh(String prefix) {
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = prefix + "-" + token;
    return new Place(environment, createDesignatedEnvironment(environment), prefix + "-app-" + token);
  }

  /** An application serving {@link #V1}, in a tier of its own. */
  private Place serving(String prefix) throws Exception {
    Place place = fresh(prefix);
    release(place.application(), V1);
    PdDeployment row = rows(place).get(0);
    assertEquals(PdDeploymentStatus.ACTIVE, row.status, row.detail);
    return place;
  }

  private List<PdDeployment> rows(Place place) {
    return rows(place.application(), place.environmentId());
  }

  private List<PdDeployment> rows(String application, String environmentId) {
    return QuarkusTransaction.requiringNew()
        .call(() -> deploymentRows.listForPlaceNewestFirst(application, environmentId));
  }

  private List<PdDeploymentRequest> requests(Place place) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                requestRows.list(
                    "applicationName = ?1 and environmentId = ?2 order by seq desc",
                    place.application(),
                    place.environmentId()));
  }

  private static ValidatableResponse redeploy(String bearer, String applicationId) {
    return given()
        .header("Authorization", bearer)
        .when()
        .post(APPLICATIONS + applicationId + "/redeploy")
        .then();
  }

  private static ValidatableResponse redeploy(String applicationId) {
    return redeploy(SuiteBearers.operator(), applicationId);
  }

  // --- the happy path ------------------------------------------------------------------------------

  @Test
  void aRedeployDeploysTheServingVersionAgainAsADeploymentOfItsOwn() throws Exception {
    Place place = serving("rd-ok");
    String active = rows(place).get(0).id;
    int requestsBefore = requests(place).size();
    int applied = driver.applied().size();

    JsonPath accepted = redeploy(place.id()).statusCode(202).extract().jsonPath();
    assertEquals(place.id(), accepted.getString("applicationId"));
    assertEquals(place.application(), accepted.getString("applicationName"));
    assertEquals(place.environmentId(), accepted.getString("environmentId"));
    String answered = accepted.getString("deploymentId");
    assertNotEquals(active, answered, "the new deployment, never the ACTIVE row it replaces");
    assertEquals(V1, accepted.getString("version"));
    deployService.awaitIdle();

    List<PdDeployment> rows = rows(place);
    PdDeployment again = rows.get(0);
    assertEquals(answered, again.id, "the 202 names the deployment row the redeploy created");
    assertEquals(PdDeploymentStatus.ACTIVE, again.status, again.detail);
    assertEquals(V1, again.version, "the serving version, not a new one");
    assertNotEquals(active, again.id, "a deployment row of its own");
    assertEquals(PdDeploymentStatus.DECOMMISSIONED, rows.get(1).status, "cut over from the old row");
    assertEquals(applied + 1, driver.applied().size(), "exactly one application deployed");
    assertEquals(place.application(), driver.applied().get(driver.applied().size() - 1).applicationName());
    List<PdDeploymentRequest> requests = requests(place);
    assertEquals(requestsBefore + 1, requests.size(), "a deployment request of its own");
    assertEquals(again.id, requests.get(0).deploymentId);
    assertEquals(V1, requests.get(0).version);

    // A second redeploy is the same door again, and names its own new row.
    String second = redeploy(place.id()).statusCode(202).extract().jsonPath().getString("deploymentId");
    assertNotEquals(again.id, second);
    deployService.awaitIdle();
    assertEquals(second, rows(place).get(0).id);
    assertEquals(PdDeploymentStatus.ACTIVE, rows(place).get(0).status);
    assertEquals(V1, rows(place).get(0).version);
    assertEquals(applied + 2, driver.applied().size());
  }

  @Test
  void aVariantIsRedeployedAloneAndTheMainWithoutItsVariants() throws Exception {
    Place place = fresh("rd-var");
    String main = place.application();
    String variant = main + "-worker";
    specs.script(main, DeploymentSpecParser.parse("variants: worker\n", "deployments.yml of " + main));
    specs.scriptAt(
        main,
        SpecSource.variantPath("worker"),
        DeploymentSpecParser.parseVariant(
            "application: " + variant + "\ninherit_settings: QITS_EDGE_ACME_EMAIL\n",
            "deployments.worker.yml of " + main));
    release(main, V1);
    assertEquals(PdDeploymentStatus.ACTIVE, rows(variant, place.environmentId()).get(0).status);
    int variantRows = rows(variant, place.environmentId()).size();
    int mainRows = rows(main, place.environmentId()).size();

    int applied = driver.applied().size();
    io.restassured.path.json.JsonPath variantAnswer =
        redeploy(place.environmentId() + ":" + variant).statusCode(202).extract().jsonPath();
    assertEquals(List.of(place.environment() + "-" + variant), variantAnswer.getList("services"));
    assertEquals(List.of(), variantAnswer.getList("variantsNotRedeployed"));
    deployService.awaitIdle();
    assertEquals(applied + 1, driver.applied().size(), "the variant alone");
    DeploymentDriver.ServiceSpec redeployed = driver.applied().get(driver.applied().size() - 1);
    assertEquals(variant, redeployed.applicationName());
    // 2026-12-07: alone, the variant inherited from nobody and the real driver refused it.
    assertEquals(main, redeployed.inherited().from(), "it inherits from its main, as in a release");
    assertEquals(List.of("QITS_EDGE_ACME_EMAIL"), redeployed.inherited().keys());
    assertEquals(PdDeploymentStatus.ACTIVE, rows(variant, place.environmentId()).get(0).status);
    assertEquals(variantRows + 1, rows(variant, place.environmentId()).size());
    assertEquals(mainRows, rows(main, place.environmentId()).size(), "the main did not move");

    applied = driver.applied().size();
    io.restassured.path.json.JsonPath mainAnswer =
        redeploy(place.environmentId() + ":" + main).statusCode(202).extract().jsonPath();
    assertEquals(List.of(place.environment() + "-" + main), mainAnswer.getList("services"));
    assertEquals(
        List.of(place.environmentId() + ":" + variant),
        mainAnswer.getList("variantsNotRedeployed"),
        "the answer names the variant it leaves, by the id that redeploys it");
    deployService.awaitIdle();
    assertEquals(applied + 1, driver.applied().size(), "the main alone, without its variant");
    assertEquals(main, driver.applied().get(driver.applied().size() - 1).applicationName());
    assertEquals(PdDeploymentStatus.ACTIVE, rows(main, place.environmentId()).get(0).status);
    assertEquals(variantRows + 1, rows(variant, place.environmentId()).size(), "the variant stayed put");
  }

  @Test
  void aStopFirstApplicationIsRedeployedToo() throws Exception {
    Place place = fresh("rd-sf");
    specs.script(
        place.application(),
        DeploymentSpecParser.parse("update_order: stop-first\n", "deployments.yml of " + place.application()));
    release(place.application(), V1);
    String active = rows(place).get(0).id;
    redeploy(place.id()).statusCode(202);
    deployService.awaitIdle();
    assertNotEquals(active, rows(place).get(0).id);
    assertEquals(PdDeploymentStatus.ACTIVE, rows(place).get(0).status, rows(place).get(0).detail);
  }

  // --- who may ---------------------------------------------------------------------------------------

  @Test
  void theRedeployTakesTheOperatorRolesAndRefusesAnAgentAndAMachine() throws Exception {
    Place place = serving("rd-role");
    redeploy(SuiteBearers.bearer("redeploy-agent", "qits:agent"), place.id()).statusCode(403);
    redeploy(SuiteBearers.platform(), place.id()).statusCode(403);
    for (String role : List.of("qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk")) {
      redeploy(SuiteBearers.bearer("redeploy-" + role, role), place.id()).statusCode(202);
      deployService.awaitIdle();
      assertEquals(PdDeploymentStatus.ACTIVE, rows(place).get(0).status);
    }
  }

  // --- what it refuses -------------------------------------------------------------------------------

  @Test
  void theRedeployAnswersWhatItCannotRedeploy() throws Exception {
    Place place = serving("rd-n");
    redeploy("not-an-id").statusCode(400);
    redeploy("platform:" + place.application()).statusCode(404);
    redeploy(place.environmentId() + ":rd-nobody-" + UUID.randomUUID().toString().substring(0, 8))
        .statusCode(404);
    String self =
        redeploy(place.environmentId() + ":qits-deployments").statusCode(409).extract().asString();
    assertTrue(self.contains("this deployer"), self);

    // No ACTIVE deployment: its serving one failed afterwards.
    String active = rows(place).get(0).id;
    QuarkusTransaction.requiringNew()
        .run(() -> deploymentRows.findById(active).status = PdDeploymentStatus.FAILED);
    String noActive = redeploy(place.id()).statusCode(409).extract().asString();
    assertTrue(noActive.contains("no ACTIVE deployment"), noActive);
  }

  @Test
  void aVersionNoRequestIsOnRecordForIsRefused() throws Exception {
    Place place = serving("rd-req");
    String active = rows(place).get(0).id;
    QuarkusTransaction.requiringNew().run(() -> requestRows.delete("deploymentId = ?1", active));
    String answer = redeploy(place.id()).statusCode(409).extract().asString();
    assertTrue(answer.contains("no release request is on record"), answer);
  }

  @Test
  void theRedeployWaitsForADeploymentInFlightAndForADatabaseMove() throws Exception {
    Place place = serving("rd-q");
    String starting = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeployment row = new PdDeployment();
              row.id = starting;
              row.applicationName = place.application();
              row.environmentId = place.environmentId();
              row.version = V2;
              row.status = PdDeploymentStatus.STARTING;
              row.createdAt = Instant.now();
              deploymentRows.persist(row);
            });
    try {
      String answer = redeploy(place.id()).statusCode(409).extract().asString();
      assertTrue(answer.contains(starting) && answer.contains("STARTING"), answer);
    } finally {
      QuarkusTransaction.requiringNew()
          .run(() -> deploymentRows.findById(starting).status = PdDeploymentStatus.FAILED);
    }

    String move = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = move;
              row.batchId = move;
              row.applicationName = place.application();
              row.environmentName = place.environment();
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = "qits_rd_q_source";
              row.targetServer = "private";
              row.targetDatabase = "qits_rd_q_source";
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.SWITCHED;
              row.createdAt = Instant.now();
              moveRows.persist(row);
            });
    try {
      String answer = redeploy(place.id()).statusCode(409).extract().asString();
      assertTrue(answer.contains(move) && answer.contains("SWITCHED"), answer);
    } finally {
      QuarkusTransaction.requiringNew()
          .run(() -> moveRows.findById(move).state = PdDatabaseMoveState.REFUSED);
    }
  }
}
