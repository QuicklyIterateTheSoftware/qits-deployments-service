package eu.wohlben.qits.deployments.deployments.control;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.api.SuiteBearers;
import eu.wohlben.qits.deployments.deployments.control.SpecSource.DeploymentSpec;
import eu.wohlben.qits.deployments.deployments.control.SpecSource.DeploymentSpec.ResourceSpec;
import eu.wohlben.qits.deployments.deployments.entity.PdResource;
import eu.wohlben.qits.deployments.deployments.persistence.PdResourceRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The database move end to end (qits-2175): a release provisions a claim, the operator's door moves
 * it through a redeploy of the live version, the read surface shows the move, and the next release
 * moves an override back to what the spec says.
 *
 * <p>Package-local, the {@code PdApplicationScaleTest} shape: the door answers 202 and the work runs
 * on the deploy worker, so every assertion waits on {@link DeployService#awaitIdle()}.
 */
@QuarkusTest
class PdDatabaseMoveFlowTest {

  private static final String MOVES = "/deployments/api/database-moves";

  @Inject FakeDeploymentDriver driver;
  @Inject FakeSpecSource specs;
  @Inject FakeResourceProvisioner provisioner;
  @Inject FakeDatabaseContainers containers;
  @Inject FakeIdpClientProvisioner idp;
  @Inject DeployService deployService;
  @Inject DatabaseMoves databaseMoves;
  @Inject PdResourceRepository resources;

  @BeforeEach
  void reset() {
    driver.reset();
    specs.reset();
    provisioner.reset();
    containers.reset();
    idp.reset();
    databaseMoves.streamForTest(null);
  }

  /** A spec declaring one postgres resource {@code db} on its conventional database. */
  private static DeploymentSpec declaring(DeploymentDriver.Exposure exposure) {
    return declaring(exposure, List.of(new ResourceSpec("db", null)));
  }

  /** A spec declaring exactly {@code resources}. */
  private static DeploymentSpec declaring(
      DeploymentDriver.Exposure exposure, List<ResourceSpec> resources) {
    return new DeploymentSpec(
        false,
        null,
        null,
        null,
        resources,
        List.of(),
        null,
        null,
        null,
        8080,
        null,
        false,
        null,
        null,
        null,
        null,
        null,
        null,
        exposure,
        null,
        null);
  }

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
        .body(Map.of("runId", "run-dbmove", "repoId", application, "version", version))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
    deployService.awaitIdle();
  }

  private static List<String> details(String environmentId) {
    return given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .get("/deployments/api/deployments?environmentId=" + environmentId)
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getList("deployments.detail");
  }

  private static List<String> statuses(String environmentId) {
    return given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .get("/deployments/api/deployments?environmentId=" + environmentId)
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getList("deployments.status");
  }

  private PdResource claim(String application, String environment) {
    return QuarkusTransaction.requiringNew()
        .call(() -> resources.findOne(application, environment, "db").orElseThrow());
  }

  private static JsonPath move(String id) {
    return given()
        .header("Authorization", SuiteBearers.bearer("dbmove-agent", "qits:agent"))
        .when()
        .get(MOVES + "/" + id)
        .then()
        .statusCode(200)
        .extract()
        .jsonPath();
  }

  @Test
  void anAgentMovesALiveApplicationsDatabaseToThePrivateServerAndTheNextReleaseMovesItBack()
      throws Exception {
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-app-" + token;
    String database = "qits_dbmv_app_" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    driver.scriptRunningImage(environment + "-qits-oci-postgresql-private", "registry.example/qits/pg:1");

    release(application, "2026.101.120000");
    assertEquals(List.of("ACTIVE"), statuses(environmentId));
    assertEquals("public", claim(application, environment).server);
    String password = claim(application, environment).password;
    driver.scriptDeclaredReplicas(environment + "-" + application, 1);

    // The agent's door: an override of the spec, which says public.
    JsonPath accepted =
        given()
            .header("Authorization", SuiteBearers.bearer("dbmove-agent", "qits:agent"))
            .contentType(ContentType.JSON)
            .body(Map.of("application", application, "server", "private"))
            .when()
            .post(MOVES)
            .then()
            .statusCode(202)
            .extract()
            .jsonPath();
    String id = accepted.getString("move.id");
    assertEquals("QUEUED", accepted.getString("move.state"));
    assertEquals("OPERATOR", accepted.getString("move.origin"));
    assertEquals("private", accepted.getString("move.targetServer"));
    assertEquals(database, accepted.getString("move.targetDatabase"));
    assertEquals("public", accepted.getString("move.specServer"));
    assertTrue(
        accepted.getString("note").contains("moves it back to public/" + database),
        accepted.getString("note"));
    assertEquals("dbmove-agent", accepted.getString("move.requestedBy"));

    deployService.awaitIdle();

    JsonPath moved = move(id);
    assertEquals("MOVED", moved.getString("move.state"));
    assertEquals(5L, moved.getLong("move.sourceRows"));
    assertEquals(5L, moved.getLong("move.targetRows"));
    assertNotNull(moved.getString("move.dropAfter"));
    assertTrue(moved.getString("move.keptDatabase").startsWith(database + "_moved_"));
    // Between the servers it is a dump streamed into a restore (qits-2808): one container, on the
    // source's network and the target's, and no volume.
    assertEquals(1, containers.shots(DatabaseContainers.STREAM).size());
    assertEquals(List.of(), containers.shots("extract"));
    assertEquals(List.of(), containers.shots("ingest"));
    assertEquals(List.of(), containers.createdVolumes());
    assertEquals(List.of(), containers.shots("rename"));
    assertNull(moved.get("note"));
    PdResource onPrivate = claim(application, environment);
    assertEquals("private", onPrivate.server);
    assertEquals(password, onPrivate.password);
    // The redeploy is what hands the service the new address.
    assertEquals(List.of("ACTIVE", "DECOMMISSIONED"), statuses(environmentId));
    DeploymentDriver.ServiceSpec redeployed = driver.applied().get(driver.applied().size() - 1);
    assertEquals(
        "jdbc:postgresql://" + environment + "-qits-oci-postgresql-private:5432/" + database,
        redeployed.resources().get(0).value("URL"));

    List<String> listed =
        given()
            .header("Authorization", SuiteBearers.bearer("dbmove-agent", "qits:agent"))
            .queryParam("application", application)
            .when()
            .get(MOVES)
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("moves.id");
    assertEquals(List.of(id), listed);

    // Asked again for where it already is: an answer, not a 202.
    given()
        .header("Authorization", SuiteBearers.operator())
        .contentType(ContentType.JSON)
        .body(Map.of("application", application, "server", "private"))
        .when()
        .post(MOVES)
        .then()
        .statusCode(409);

    // The next release follows its spec again: public, by a deployment's own move.
    release(application, "2026.102.120000");
    assertEquals("ACTIVE", statuses(environmentId).get(0));
    assertEquals("public", claim(application, environment).server);
    List<Map<String, Object>> all =
        given()
            .header("Authorization", SuiteBearers.operator())
            .queryParam("application", application)
            .when()
            .get(MOVES)
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("moves");
    assertEquals(2, all.size());
    assertEquals("DEPLOYMENT", all.get(0).get("origin"));
    assertEquals("MOVED", all.get(0).get("state"));
    assertEquals("private", all.get(0).get("sourceServer"));
  }

  /** The URL the newest applied service spec was handed for its one resource. */
  private String lastBoundUrl() {
    DeploymentDriver.ServiceSpec applied = driver.applied().get(driver.applied().size() - 1);
    return applied.resources().get(0).value("URL");
  }

  private static JsonPath requestMove(Map<String, Object> body) {
    return given()
        .header("Authorization", SuiteBearers.bearer("dbmove-agent", "qits:agent"))
        .contentType(ContentType.JSON)
        .body(body)
        .when()
        .post(MOVES)
        .then()
        .statusCode(202)
        .extract()
        .jsonPath();
  }

  @Test
  void anOverrideToAnotherNameOnTheSameServerIsProvisionedThereAndTheNextReleaseMovesItBack()
      throws Exception {
    // Live on 2026-11-13 (qits-orchestrator): the override switched the claim, then provisioning's
    // backstop compared it with the SPEC's database, refused, and left the service stopped.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-o-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-ovr-" + token;
    String database = "qits_dbmv_ovr_" + token;
    String override = "qits_dbmv_held_" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    assertEquals(database, claim(application, environment).databaseName);
    String password = claim(application, environment).password;
    driver.scriptDeclaredReplicas(environment + "-" + application, 1);

    JsonPath accepted = requestMove(Map.of("application", application, "database", override));
    String id = accepted.getString("move.id");
    assertEquals("public", accepted.getString("move.targetServer"));
    assertEquals(override, accepted.getString("move.targetDatabase"));
    assertTrue(
        accepted.getString("note").contains("moves it back to public/" + database),
        accepted.getString("note"));
    deployService.awaitIdle();

    JsonPath renamed = move(id);
    assertEquals("MOVED", renamed.getString("move.state"));
    // Two names on one server (qits-2193): renamed in place — no dump, no restore, no kept copy.
    assertEquals(List.of(), containers.shots("extract"));
    assertEquals(List.of(), containers.shots("ingest"));
    assertEquals(1, containers.shots("rename").size());
    assertTrue(
        containers.shots("rename").get(0).script().contains("ALTER DATABASE " + database + " RENAME TO " + override + ";"));
    assertNull(renamed.get("move.keptDatabase"));
    assertNull(renamed.get("move.dropAfter"));
    assertNull(renamed.get("move.sourceRows"));
    assertEquals(DatabaseMoves.RENAMED_IN_PLACE, renamed.getString("move.detail"));
    PdResource held = claim(application, environment);
    assertEquals("public", held.server);
    assertEquals(override, held.databaseName);
    assertEquals(password, held.password);
    // The redeploy provisioned the override and went live on it.
    assertEquals(List.of("ACTIVE", "DECOMMISSIONED"), statuses(environmentId));
    assertEquals(
        "jdbc:postgresql://" + environment + "-qits-oci-postgresql:5432/" + override,
        lastBoundUrl());

    // The next release follows its spec: the override is moved back to the spec's name.
    release(application, "2026.102.120000");
    assertEquals("ACTIVE", statuses(environmentId).get(0));
    PdResource back = claim(application, environment);
    assertEquals(database, back.databaseName);
    assertEquals(password, back.password);
    assertEquals(
        "jdbc:postgresql://" + environment + "-qits-oci-postgresql:5432/" + database,
        lastBoundUrl());
  }

  @Test
  void aRedeployThatFailsBeforeTheStopMovesNothingAndStopsNothing() throws Exception {
    // qits-2249: the pull runs BEFORE the move's stop, so an image the registry will not hand over
    // is no reason to have stopped a service — the move never starts and the door's row is refused.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-p-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-pull-" + token;
    String database = "qits_dbmv_pull_" + token;
    String override = "qits_dbmv_pulled_" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    String service = environment + "-" + application;
    driver.scriptDeclaredReplicas(service, 1);

    driver.scriptPull(
        new DeploymentDriver.PullResult(DeploymentDriver.PullOutcome.ERROR, "registry unreachable"));
    String id = requestMove(Map.of("application", application, "database", override)).getString("move.id");
    deployService.awaitIdle();

    assertEquals("REFUSED", move(id).getString("move.state"));
    assertEquals(database, claim(application, environment).databaseName);
    assertEquals(List.of("FAILED", "ACTIVE"), statuses(environmentId));
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:" + service)), driver.calls().toString());
    assertEquals(List.of(), containers.shots("rename"));
  }

  @Test
  void aRenameInPlaceWhoseDeploymentNeverConvergesIsRenamedBackAndThePreviousVersionRestored()
      throws Exception {
    // qits-2249 (a): the move switched, the redeploy applied its spec naming the moved database,
    // and the service never converged. The deployer renames the database back, switches the claim
    // back, re-applies the last ACTIVE deployment's spec on the source — and only then says FAILED.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-f-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-fail-" + token;
    String database = "qits_dbmv_fail_" + token;
    String override = "qits_dbmv_away_" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    String service = environment + "-" + application;
    String activeId = driver.applied().get(driver.applied().size() - 1).deploymentId();
    String password = claim(application, environment).password;
    driver.scriptDeclaredReplicas(service, 1);

    driver.scriptConvergence(DeploymentDriver.Convergence.failed("container still starting after 120s"));
    String away = requestMove(Map.of("application", application, "database", override)).getString("move.id");
    deployService.awaitIdle();

    // The database is back under its source name, and the claim on it.
    JsonPath rolledBack = move(away);
    assertEquals("ABORTED", rolledBack.getString("move.state"));
    assertTrue(rolledBack.getString("move.detail").startsWith("rolled back after the switch"), rolledBack.getString("move.detail"));
    assertNull(rolledBack.get("move.dropAfter"));
    List<DatabaseContainers.OneShot> renames = containers.shots("rename");
    assertEquals(2, renames.size(), "the rename, then the rename back");
    assertTrue(renames.get(1).script().contains("ALTER DATABASE " + override + " RENAME TO " + database + ";"), renames.get(1).script());
    assertFalse(renames.get(1).script().contains("DROP DATABASE"), "a rename back never drops");
    PdResource back = claim(application, environment);
    assertEquals(database, back.databaseName);
    assertEquals(database, back.roleName);
    assertEquals(password, back.password);
    // The failed spec named the moved database; the restore is the last ACTIVE deployment's, on the
    // source, at the replicas the move stopped.
    List<DeploymentDriver.ServiceSpec> applied = driver.applied();
    DeploymentDriver.ServiceSpec failed = applied.get(applied.size() - 2);
    DeploymentDriver.ServiceSpec restored = applied.get(applied.size() - 1);
    assertEquals(
        "jdbc:postgresql://" + environment + "-qits-oci-postgresql:5432/" + override,
        failed.resources().get(0).value("URL"));
    assertEquals(activeId, restored.deploymentId());
    assertEquals("2026.101.120000", restored.version());
    assertEquals(
        "jdbc:postgresql://" + environment + "-qits-oci-postgresql:5432/" + database,
        restored.resources().get(0).value("URL"));
    assertEquals(OptionalInt.of(1), driver.declaredReplicasOf(service));
    // ...and only then FAILED, saying it was rolled back; the version that served is still ACTIVE.
    assertEquals(List.of("FAILED", "ACTIVE"), statuses(environmentId));
    String detail = details(environmentId).get(0);
    assertTrue(detail.startsWith("[rolled back:"), detail);
    assertTrue(detail.contains(service + " restored from its last ACTIVE deployment " + activeId), detail);
    assertTrue(detail.contains("container still starting after 120s"), detail);

    // The door sees past the FAILED row to the deployment that served, and the same move, asked
    // again with a service that converges, goes through.
    driver.scriptConvergence(DeploymentDriver.Convergence.converged(List.of()));
    JsonPath again = requestMove(Map.of("application", application, "database", override));
    deployService.awaitIdle();
    assertEquals("MOVED", move(again.getString("move.id")).getString("move.state"));
    assertEquals(override, claim(application, environment).databaseName);
    List<String> after = statuses(environmentId);
    assertEquals("ACTIVE", after.get(0));
    assertEquals(3, after.size());
  }

  @Test
  void aCopyWhoseMovedResourceCannotBeProvisionedRestoresTheKeptSourceAndScalesTheServiceBack()
      throws Exception {
    // qits-2249 (b): a copy onto the private server switched, then provisioning the moved resource
    // there failed. Nothing was applied, so the service still has its original spec: the kept source
    // is renamed back and re-opened, the claim switched back, the target dropped, the service scaled
    // back to the replicas it ran.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-c-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-copy-" + token;
    String database = "qits_dbmv_copy_" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    driver.scriptRunningImage(environment + "-qits-oci-postgresql-private", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    String service = environment + "-" + application;
    String password = claim(application, environment).password;
    int appliedBefore = driver.applied().size();
    driver.scriptDeclaredReplicas(service, 1);

    containers.script("provision", shot -> new DatabaseContainers.Outcome(2, "FATAL: the private postgres is full", false));
    String id = requestMove(Map.of("application", application, "server", "private")).getString("move.id");
    deployService.awaitIdle();

    JsonPath rolledBack = move(id);
    assertEquals("ABORTED", rolledBack.getString("move.state"));
    assertTrue(rolledBack.getString("move.detail").startsWith("rolled back after the switch"), rolledBack.getString("move.detail"));
    String kept = rolledBack.getString("move.keptDatabase");
    assertTrue(kept.startsWith(database + "_moved_"), kept);
    List<String> admin = containers.shots("admin").stream().map(DatabaseContainers.OneShot::script).toList();
    assertTrue(
        admin.stream().anyMatch(sql -> sql.contains("ALTER DATABASE " + kept + " RENAME TO " + database + "'")
            && sql.contains("ALTER DATABASE " + kept + " WITH ALLOW_CONNECTIONS true")
            && sql.contains("GRANT CONNECT ON DATABASE " + database + " TO " + database)),
        admin.toString());
    assertTrue(
        admin.stream().anyMatch(sql -> sql.contains("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)")),
        "the copy on the private server is dropped: " + admin);
    PdResource back = claim(application, environment);
    assertEquals("public", back.server);
    assertEquals(database, back.databaseName);
    assertEquals(password, back.password);
    // Nothing was applied, so the original spec is still the service's: a scale is the whole restore.
    assertEquals(appliedBefore, driver.applied().size());
    List<String> calls = driver.calls();
    assertTrue(calls.indexOf("scale:" + service + "=0") < calls.lastIndexOf("scale:" + service + "=1"), calls.toString());
    assertEquals(OptionalInt.of(1), driver.declaredReplicasOf(service));
    assertEquals(List.of("FAILED", "ACTIVE"), statuses(environmentId));
    String detail = details(environmentId).get(0);
    assertTrue(detail.startsWith("[rolled back:"), detail);
    assertTrue(detail.contains(service + " scaled back to 1 on its original spec"), detail);
    assertTrue(detail.contains("[resource provisioning failed:"), detail);
  }

  @Test
  void aServiceWhoseOwnIdpClientNeedsItselfIsNeverAskedWhileItsMoveHasItStopped() throws Exception {
    // qits-2249: on 2026-11-14 qits-idp's deploy scaled idp to 0 for its move and then asked the
    // stopped idp for its own client. Everything no move touches is provisioned BEFORE the stop.
    // The fake idp here answers only while this application's service runs — the idp's own shape —
    // and the name is not qits-idp, so it is the ORDER that is held, not idp's own shortcut.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-i-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-idp-" + token;
    String override = "qits_dbmv_idpmoved_" + token;
    specs.script(
        application,
        declaring(
            DeploymentDriver.Exposure.PUBLIC,
            List.of(new ResourceSpec("db", null), new ResourceSpec("idp", null, ResourceSpec.Type.IDP_CLIENT))));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    String service = environment + "-" + application;
    driver.scriptDeclaredReplicas(service, 1);
    idp.scriptReachable(() -> driver.declaredReplicasOf(service).orElse(1) > 0);
    int checksBefore = idp.presenceChecks().size();

    String id = requestMove(Map.of("application", application, "database", override)).getString("move.id");
    deployService.awaitIdle();

    assertEquals("MOVED", move(id).getString("move.state"));
    assertEquals(List.of("ACTIVE", "DECOMMISSIONED"), statuses(environmentId));
    assertEquals(checksBefore + 1, idp.presenceChecks().size(), "asked once, while it still ran");
    DeploymentDriver.ServiceSpec redeployed = driver.applied().get(driver.applied().size() - 1);
    assertEquals(
        List.of("db", "idp"),
        redeployed.resources().stream().map(DeploymentDriver.ResourceBinding::name).toList(),
        "the bindings keep the file's order across the two halves");
    assertEquals(
        "jdbc:postgresql://" + environment + "-qits-oci-postgresql:5432/" + override,
        redeployed.resources().get(0).value("URL"));
  }

  @Test
  void theDoorAnswers409WhileTheTargetServerIsNotDeployed() throws Exception {
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-d-" + token;
    createDesignatedEnvironment(environment);
    String application = "dbmv-defer-" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");

    String refusal =
        given()
            .header("Authorization", SuiteBearers.operator())
            .contentType(ContentType.JSON)
            .body(Map.of("application", application, "server", "private"))
            .when()
            .post(MOVES)
            .then()
            .statusCode(409)
            .extract()
            .asString();
    assertTrue(
        refusal.contains("deferred: the private postgres is not deployed in " + environment),
        refusal);
    assertEquals("public", claim(application, environment).server);
  }

  /** A bare claim row, the {@code DatabaseMovesTest} shape, for a neighbour this test never deploys. */
  private void seedClaim(String application, String environment, String database, String server) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdResource row = new PdResource();
              row.id = UUID.randomUUID().toString();
              row.applicationName = application;
              row.environmentName = environment;
              row.resourceName = "db";
              row.resourceType = "postgresql";
              row.databaseName = database;
              row.roleName = database;
              row.password = "irrelevant";
              row.server = server;
              row.createdAt = java.time.Instant.now();
              resources.persist(row);
            });
  }

  @Test
  void theDoorIgnoresAClaimOnAnotherServerButRefusesOneOnTheTargetServer() throws Exception {
    // qits-2261: the door's own "already provisioned" check is now scoped to the target server and
    // this tier — the same two filters `refusal(Planned)` already applied — because each tier/server
    // is its own postgres, so a same-named claim anywhere else clashes with nothing. The belt behind
    // it, ResourceProvisioning.ensurePostgres (`sharesServer`), was narrowed the same way, so the
    // move this door queues now goes all the way through rather than rolling back at provisioning.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-n-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-nbr-" + token;
    String database = "qits_dbmv_nbr_" + token;
    String freeElsewhere = "qits_dbmv_free_" + token;
    String heldHere = "qits_dbmv_held_" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    assertEquals(database, claim(application, environment).databaseName);
    driver.scriptDeclaredReplicas(environment + "-" + application, 1);

    // A neighbour's claim of the SAME name, but on the OTHER server of this same tier: no clash.
    seedClaim("dbmv-nbr-private-" + token, environment, freeElsewhere, "private");

    JsonPath accepted = requestMove(Map.of("application", application, "database", freeElsewhere));
    assertFalse(accepted.getString("note") != null && accepted.getString("note").contains("already provisioned for"));
    assertEquals(freeElsewhere, accepted.getString("move.targetDatabase"));
    deployService.awaitIdle();

    // The move went all the way through: same server, so a rename in place — no dump, no restore —
    // and the claim now names the target database. The neighbour's own claim is untouched.
    JsonPath moved = move(accepted.getString("move.id"));
    assertEquals("MOVED", moved.getString("move.state"));
    assertEquals(List.of(), containers.shots("extract"));
    assertEquals(List.of(), containers.shots("ingest"));
    assertEquals(1, containers.shots("rename").size());
    assertEquals(freeElsewhere, claim(application, environment).databaseName);
    assertEquals(List.of("ACTIVE", "DECOMMISSIONED"), statuses(environmentId));
    assertEquals(
        freeElsewhere, claim("dbmv-nbr-private-" + token, environment).databaseName);
    driver.scriptDeclaredReplicas(environment + "-" + application, 1);

    // A neighbour's claim of a different name, on the TARGET server of this SAME tier: refused.
    seedClaim("dbmv-nbr-public-" + token, environment, heldHere, "public");

    String refusal =
        given()
            .header("Authorization", SuiteBearers.bearer("dbmove-agent", "qits:agent"))
            .contentType(ContentType.JSON)
            .body(Map.of("application", application, "database", heldHere))
            .when()
            .post(MOVES)
            .then()
            .statusCode(409)
            .extract()
            .asString();
    assertTrue(
        refusal.contains("`" + heldHere + "` is already provisioned for dbmv-nbr-public-" + token),
        refusal);
    assertEquals(freeElsewhere, claim(application, environment).databaseName);
  }

  @Test
  void aSwitchARestartCutShortBeforeV24IsFinishedAndConfirmedByThePlacesLiveDeployment()
      throws Exception {
    // A row the release before qits-2249 left SWITCHING names no deployment: the restart finishes
    // the switch and judges it by the place's newest deployment — ACTIVE here, so the move is
    // MOVED and nothing is redeployed. (A deployment that did not go live rolls it back:
    // PdDatabaseMoveRecoveryTest.)
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbmv-s-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = "dbmv-switch-" + token;
    String database = "qits_dbmv_switch_" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PRIVATE));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    driver.scriptRunningImage(environment + "-qits-oci-postgresql-private", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    assertEquals("private", claim(application, environment).server);
    // Stage what a restart mid-switch leaves: the source still public, the row SWITCHING.
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove row =
                  new eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = application;
              row.environmentName = environment;
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = database;
              row.targetServer = "private";
              row.targetDatabase = database;
              row.keptDatabase = database + "_moved_202601010000";
              row.origin = eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.SWITCHING;
              row.serviceName = environment + "-" + application;
              row.serviceReplicas = 1;
              row.createdAt = java.time.Instant.now();
              row.persist();
            });
    int appliedBefore = driver.applied().size();

    databaseMoves.settleInterrupted(true);
    deployService.awaitIdle();

    JsonPath settled = move(id);
    assertEquals("MOVED", settled.getString("move.state"));
    assertNotNull(settled.getString("move.dropAfter"), "the retention starts when it is confirmed");
    assertEquals(appliedBefore, driver.applied().size(), "nothing to redeploy: the place is live");
    assertEquals(List.of("ACTIVE"), statuses(environmentId));
  }

  // --- the space check and the abort (qits-2243) ---------------------------------------------------

  private static final long GIB = 1L << 30;

  /** A live application holding {@code db} on the public server, its service running one replica. */
  private String[] liveApplication(String prefix) throws Exception {
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = prefix + "-" + token;
    String environmentId = createDesignatedEnvironment(environment);
    String application = prefix + "-app-" + token;
    specs.script(application, declaring(DeploymentDriver.Exposure.PUBLIC));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    driver.scriptRunningImage(environment + "-qits-oci-postgresql-private", "registry.example/qits/pg:1");
    release(application, "2026.101.120000");
    driver.scriptDeclaredReplicas(environment + "-" + application, 1);
    return new String[] {environment, environmentId, application, token};
  }

  @Test
  void aMoveThatDoesNotFitIsRefusedTheDeploymentFailsAndTheServiceKeepsRunningOnTheSource()
      throws Exception {
    String[] live = liveApplication("dbsp");
    String environment = live[0];
    String application = live[2];
    String database = claim(application, environment).databaseName;
    containers.script("size", shot -> FakeDatabaseContainers.sized(19 * GIB));
    containers.script("space", shot -> FakeDatabaseContainers.dataOnly("/dev/sda1", 150 * GIB, 22 * GIB));

    String id =
        // Between the servers: only a copy is measured (a same-server move is a rename, qits-2193).
        requestMove(Map.of("application", application, "server", "private"))
            .getString("move.id");
    deployService.awaitIdle();

    JsonPath refused = move(id);
    assertEquals("REFUSED", refused.getString("move.state"));
    String detail = refused.getString("move.detail");
    assertTrue(detail.contains("it is 19.0 GiB"), detail);
    // Streamed (qits-2808): one copy, 1.1 × 19 GiB + 5 GiB = 25.9 GiB, against 22 GiB free.
    assertTrue(detail.contains("22.0 GiB free where the copy needs 25.9 GiB"), detail);
    assertEquals(19 * GIB, refused.getLong("move.sourceBytes"));
    assertEquals(22 * GIB, refused.getLong("move.targetFreeBytes"));
    assertNull(refused.get("move.volumeFreeBytes"), "a stream has no volume to measure");
    assertEquals(List.of(), containers.createdVolumes());
    // The deployment failed naming it, and nothing stopped: the service runs on the source.
    List<Map<String, Object>> rows =
        given()
            .header("Authorization", SuiteBearers.operator())
            .when()
            .get("/deployments/api/deployments?environmentId=" + live[1])
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("deployments");
    assertEquals("FAILED", rows.get(0).get("status"));
    assertTrue(String.valueOf(rows.get(0).get("detail")).contains("free space first"), rows.toString());
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")), driver.calls().toString());
    assertTrue(containers.shots(DatabaseContainers.STREAM).isEmpty());
    assertEquals(database, claim(application, environment).databaseName);
    assertEquals("public", claim(application, environment).server);
  }

  @Test
  void anAbortKillsTheRunningStreamAndTheServiceComesBackOnTheSource() throws Exception {
    String[] live = liveApplication("dbab");
    String environment = live[0];
    String application = live[2];
    String database = claim(application, environment).databaseName;
    java.util.concurrent.CountDownLatch killed = new java.util.concurrent.CountDownLatch(1);
    containers.onKill(killed::countDown);
    containers.script(
        DatabaseContainers.STREAM,
        shot -> {
          try {
            killed.await(30, java.util.concurrent.TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return new DatabaseContainers.Outcome(-1, "the container was removed", false);
        });

    String id =
        requestMove(Map.of("application", application, "server", "private"))
            .getString("move.id");
    long deadline = System.currentTimeMillis() + 15_000;
    while (!"INGESTING".equals(move(id).getString("move.state"))) {
      assertTrue(System.currentTimeMillis() < deadline, "the stream never started");
      Thread.sleep(50);
    }

    JsonPath asked =
        given()
            .header("Authorization", SuiteBearers.bearer("dbmove-operator", "qits:admin"))
            .when()
            .post(MOVES + "/" + id + "/abort")
            .then()
            .statusCode(202)
            .extract()
            .jsonPath();
    assertEquals(id, asked.getString("move.id"));
    assertEquals("INGESTING", asked.getString("move.state"));
    deployService.awaitIdle();

    JsonPath aborted = move(id);
    assertEquals("ABORTED", aborted.getString("move.state"));
    assertEquals("aborted by dbmove-operator", aborted.getString("move.detail"));
    assertEquals(List.of(id), containers.killed());
    assertTrue(
        driver.calls().contains("scale:" + environment + "-" + application + "=1"),
        driver.calls().toString());
    // The stream created the target, so the abort dropped it, as after a failed ingest.
    assertTrue(
        containers.shots("admin").stream().anyMatch(shot -> shot.script().contains("DROP DATABASE IF EXISTS " + database)),
        "the target was dropped");
    assertEquals(database, claim(application, environment).databaseName);
    assertEquals("FAILED", statuses(live[1]).get(0));

    // Ended: asked again, a conflict.
    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .post(MOVES + "/" + id + "/abort")
        .then()
        .statusCode(409);
  }

  /** A move row in {@code state}, written straight to the table. */
  private static String staged(eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState state) {
    String id = UUID.randomUUID().toString();
    String token = id.substring(0, 8);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove row =
                  new eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = "dbab-staged-" + token;
              row.environmentName = "dbab-staged-" + token;
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = "qits_dbab_staged_" + token;
              row.targetServer = "private";
              row.targetDatabase = "qits_dbab_staged_" + token;
              row.origin = eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove.Origin.OPERATOR;
              row.state = state;
              row.createdAt = java.time.Instant.now();
              row.persist();
            });
    return id;
  }

  private static void settle(String id) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove
                    .<eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove>findById(id)
                    .state =
                    eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.MOVED);
  }

  @Test
  void theAbortDoorAnswersWhatItCannotAbort() {
    String abort = MOVES + "/%s/abort";
    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .post(String.format(abort, UUID.randomUUID()))
        .then()
        .statusCode(404);
    for (var state :
        List.of(
            eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.QUEUED,
            eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.MOVED,
            eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.REFUSED,
            eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.SWITCHING,
            eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.SWITCHED,
            eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.ROLLING_BACK)) {
      String id = staged(state);
      try {
        String answer =
            given()
                .header("Authorization", SuiteBearers.operator())
                .when()
                .post(String.format(abort, id))
                .then()
                .statusCode(409)
                .extract()
                .asString();
        if (state.switched()
            && state != eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.MOVED) {
          assertTrue(answer.contains("past its switch"), answer);
        }
      } finally {
        settle(id);
      }
    }
    assertEquals(List.of(), containers.killed(), "nothing was killed for a refusal");
    // The operator levers' roles: never a plain agent, never a machine.
    String running = staged(eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState.QUEUED);
    try {
      given()
          .header("Authorization", SuiteBearers.bearer("dbmove-agent", "qits:agent"))
          .when()
          .post(String.format(abort, running))
          .then()
          .statusCode(403);
      given()
          .header("Authorization", SuiteBearers.platform())
          .when()
          .post(String.format(abort, running))
          .then()
          .statusCode(403);
    } finally {
      settle(running);
    }
  }

  @Test
  void theDeployersOwnDeployHandsItsMoveToItsSuccessorAndStopsNothing() throws Exception {
    // qits-2209: qits-deployments goes private. Its own deploy cannot stop itself, so it hands both
    // moves to the successor: the self-update carries bindings to the private server and the moves.
    String token = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String environment = "dbself-" + token;
    createDesignatedEnvironment(environment);
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", "registry.example/qits/pg:1");
    driver.scriptRunningImage(environment + "-qits-oci-postgresql-private", "registry.example/qits/pg:1");
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              for (String[] claim :
                  List.of(
                      new String[] {"db", "qits_deployments"},
                      new String[] {"eventstream", "qits_deployments_eventstream"})) {
                PdResource row = new PdResource();
                row.id = UUID.randomUUID().toString();
                row.applicationName = "qits-deployments";
                row.environmentName = environment;
                row.resourceName = claim[0];
                row.resourceType = "postgresql";
                row.databaseName = claim[1];
                row.roleName = claim[1];
                row.password = "the-deployers-own-password";
                row.server = "public";
                row.createdAt = java.time.Instant.now();
                resources.persist(row);
              }
            });
    specs.script(
        "qits-deployments",
        declaring(
            DeploymentDriver.Exposure.PRIVATE,
            List.of(new ResourceSpec("db", null), new ResourceSpec("eventstream", "qits_deployments_eventstream"))));
    driver.scriptApply(
        new DeploymentDriver.ApplyResult(DeploymentDriver.ApplyOutcome.HANDED_OFF, "the swarm manager arbitrates"));

    release("qits-deployments", "2026.101.120000");

    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")), driver.calls().toString());
    assertTrue(provisioner.requests().isEmpty(), "neither database is provisioned: the successor makes them");
    assertEquals(
        List.of("check", "check"),
        containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList(),
        "nothing extracted or ingested by the running deployer");
    DeploymentDriver.ServiceSpec spec = driver.applied().get(driver.applied().size() - 1);
    assertEquals(2, spec.resources().size());
    for (DeploymentDriver.ResourceBinding binding : spec.resources()) {
      assertTrue(binding.value("URL").startsWith("jdbc:postgresql://" + environment + "-qits-oci-postgresql-private:5432/"));
      assertEquals("the-deployers-own-password", binding.value("PASSWORD"));
      SelfMove.Step step = SelfMove.Step.parse(binding.value(SelfMove.SUFFIX));
      assertEquals(binding.name(), step.resource());
      assertEquals(DatabaseServer.PUBLIC, step.sourceServer());
      assertEquals(DatabaseServer.PRIVATE, step.targetServer());
    }
    // The claims stay where the data is until a process bound elsewhere boots.
    assertEquals("public", claim("qits-deployments", environment).server);
  }

  @Test
  void theDoorRefusesWhatItCanTellIsWrongBeforeQueueingAnything() {
    createDesignatedEnvironment("dbmv-r-" + UUID.randomUUID().toString().substring(0, 8));
    given()
        .header("Authorization", SuiteBearers.operator())
        .contentType(ContentType.JSON)
        .body(Map.of("server", "private"))
        .when()
        .post(MOVES)
        .then()
        .statusCode(400);
    given()
        .header("Authorization", SuiteBearers.operator())
        .contentType(ContentType.JSON)
        .body(Map.of("application", "qits-deployments"))
        .when()
        .post(MOVES)
        .then()
        .statusCode(409);
    given()
        .header("Authorization", SuiteBearers.operator())
        .contentType(ContentType.JSON)
        .body(Map.of("application", "dbmv-nobody-" + UUID.randomUUID().toString().substring(0, 8)))
        .when()
        .post(MOVES)
        .then()
        .statusCode(404);
    given()
        .header("Authorization", SuiteBearers.operator())
        .contentType(ContentType.JSON)
        .body(Map.of("application", "dbmv-any", "server", "elsewhere"))
        .when()
        .post(MOVES)
        .then()
        .statusCode(400);
    // A machine bearer may not stop an application as a side effect of holding a service token.
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("application", "dbmv-any"))
        .when()
        .post(MOVES)
        .then()
        .statusCode(403);
    given()
        .header("Authorization", SuiteBearers.bearer("dbmove-agent", "qits:agent"))
        .when()
        .get(MOVES + "/" + UUID.randomUUID())
        .then()
        .statusCode(404);
  }
}
