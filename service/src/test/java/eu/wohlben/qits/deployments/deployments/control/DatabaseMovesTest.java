package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove;
import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState;
import eu.wohlben.qits.deployments.deployments.entity.PdResource;
import eu.wohlben.qits.deployments.deployments.persistence.PdDatabaseMoveRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdResourceRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * When a deployment moves a database, and what a move does (qits-2175) — {@link
 * DatabaseMoves#beforeProvisioning} driven directly, over {@link FakeDatabaseContainers} and {@link
 * FakeDeploymentDriver}, the {@code ResourceProvisioningTest} shape.
 *
 * <p>Every test uses a tier and an application of its own: the suite shares one database, and the
 * claims are keyed by (application, tier, resource).
 */
@QuarkusTest
class DatabaseMovesTest {

  private static final String PASSWORD = "the-claims-own-password";
  private static final String PUBLIC_IMAGE = "registry.example/qits/qits-oci-postgresql:2026.1.1";
  private static final String PRIVATE_IMAGE = "registry.example/qits/qits-oci-postgresql:2026.1.2";

  @Inject DatabaseMoves moves;
  @Inject ResourceProvisioning provisioning;
  @Inject FakeDatabaseContainers containers;
  @Inject FakeDeploymentDriver driver;
  @Inject FakeResourceProvisioner provisioner;
  @Inject PdResourceRepository resources;
  @Inject PdDatabaseMoveRepository moveRows;

  @BeforeEach
  void reset() {
    containers.reset();
    driver.reset();
    provisioner.reset();
    // The volume copy (qits-2175) is what most of this class pins down; the streamed copy, the
    // shipped default since qits-2808, has its own tests at the end, which switch it back on.
    moves.streamForTest(false);
  }

  @AfterEach
  void configuredCopy() {
    moves.streamForTest(null);
  }

  /** Both servers running in {@code env}, so a container can be given their image. */
  private void serversRunningIn(String env) {
    driver.scriptRunningImage(env + "-qits-oci-postgresql", PUBLIC_IMAGE);
    driver.scriptRunningImage(env + "-qits-oci-postgresql-private", PRIVATE_IMAGE);
  }

  private void claim(String application, String env, String name, String database, String server) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdResource row = new PdResource();
              row.id = UUID.randomUUID().toString();
              row.applicationName = application;
              row.environmentName = env;
              row.resourceName = name;
              row.resourceType = "postgresql";
              row.databaseName = database;
              row.roleName = database;
              row.password = PASSWORD;
              row.server = server;
              row.createdAt = Instant.now();
              resources.persist(row);
            });
  }

  private PdResource claimOf(String application, String env, String name) {
    return QuarkusTransaction.requiringNew()
        .call(() -> resources.findOne(application, env, name).orElseThrow());
  }

  private List<PdDatabaseMove> movesOf(String application) {
    return QuarkusTransaction.requiringNew().call(() -> moveRows.listByApplication(application, 50));
  }

  private static List<ResourceProvisioning.Resolved> one(String name, String database) {
    return List.of(new ResourceProvisioning.Resolved(name, database));
  }

  @Test
  void aPinRemovedMovesTheDataRatherThanProvisioningAnEmptyDatabase() {
    // The reproduction the brief opens with: the claim says qits_platform_mvpin, the spec now
    // resolves qits_mvpin. Before qits-2175 provisioning answered with an EMPTY qits_mvpin. Two
    // names on one server: since qits-2193 a rename in place, not a dump and a restore.
    serversRunningIn("mv-a");
    claim("qits-mvpin", "mv-a", "db", "qits_platform_mvpin", "public");
    driver.scriptDeclaredReplicas("mv-a-qits-mvpin", 1);

    moves.beforeProvisioning(
        "qits-mvpin", "mv-a", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvpin"));

    // The service was stopped, the source closed, renamed in place, the claim switched.
    assertTrue(driver.calls().contains("scale:mv-a-qits-mvpin=0"), driver.calls().toString());
    assertEquals(
        List.of("check", "check", "admin", "rename"),
        containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList());
    PdResource claim = claimOf("qits-mvpin", "mv-a", "db");
    assertEquals("qits_mvpin", claim.databaseName);
    assertEquals("qits_mvpin", claim.roleName, "the role follows the database");
    assertEquals("public", claim.server);
    assertEquals(PASSWORD, claim.password, "the credential does not change");

    PdDatabaseMove move = movesOf("qits-mvpin").get(0);
    // Switched, not moved (qits-2249): MOVED is the cutover's word, once the deployment is live.
    assertEquals(PdDatabaseMoveState.SWITCHED, move.state);
    assertEquals(PdDatabaseMove.Origin.DEPLOYMENT, move.origin);
    assertEquals("qits_platform_mvpin", move.sourceDatabase);
    assertEquals("qits_mvpin", move.targetDatabase);
    assertNull(move.keptDatabase, "a rename keeps no copy");
    assertNull(move.dropAfter, "so there is nothing for the retention to drop");
    assertNull(move.sourceCounts, "and nothing to count: it is the same data");
    assertEquals(DatabaseMoves.RENAMED_IN_PLACE, move.detail);
    assertEquals("mv-a-qits-mvpin", move.serviceName);
    assertEquals(1, move.serviceReplicas);
    assertEquals(List.of(), containers.createdVolumes(), "no dump, so no volume");
    // The rename runs on the one server's network, and is given the claim's password as a secret,
    // never in its script, to set again after the role rename.
    DatabaseContainers.OneShot rename = containers.shots("rename").get(0);
    assertEquals("qits-net", rename.network());
    assertEquals(PASSWORD, rename.secrets().get(DatabaseScripts.ROLE_PASSWORD));
    assertFalse(rename.script().contains(PASSWORD));
    assertTrue(rename.script().contains("ALTER DATABASE qits_platform_mvpin RENAME TO qits_mvpin;"), rename.script());
    assertTrue(rename.script().contains("ALTER ROLE qits_platform_mvpin RENAME TO qits_mvpin;"), rename.script());
    assertTrue(rename.script().contains("GRANT CONNECT ON DATABASE qits_mvpin TO qits_mvpin;"), rename.script());

    // ...and provisioning then finds the claim where it now is, with the password it had.
    List<DeploymentDriver.ResourceBinding> bindings =
        provisioning.ensureAll("qits-mvpin", "mv-a", one("db", "qits_mvpin"));
    assertEquals(PASSWORD, provisioner.requests().get(0).storedPassword());
    assertEquals(
        "jdbc:postgresql://mv-a-qits-oci-postgresql:5432/qits_mvpin", bindings.get(0).value("URL"));

    // The sweep has no kept copy to drop.
    containers.reset();
    moves.sweepExpired();
    assertTrue(containers.shots().stream().noneMatch(shot -> shot.script().contains("qits_platform_mvpin")));
  }

  @Test
  void aRenameInPlaceThatFailsIsRenamedBackAndTheServiceScaledBack() {
    serversRunningIn("mv-q");
    claim("qits-mvrnfail", "mv-q", "db", "qits_mvrnfail_old", "public");
    driver.scriptDeclaredReplicas("mv-q-qits-mvrnfail", 1);
    containers.script(
        "rename",
        shot ->
            shot.script().contains("RENAME TO qits_mvrnfail;")
                ? new DatabaseContainers.Outcome(3, "ERROR: database is being accessed by other users", false)
                : new DatabaseContainers.Outcome(0, "", false));

    ResourceException aborted =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvrnfail", "mv-q", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvrnfail")));

    assertTrue(aborted.getMessage().contains("the rename of public/qits_mvrnfail_old"), aborted.getMessage());
    List<DatabaseContainers.OneShot> renames = containers.shots("rename");
    assertEquals(2, renames.size(), "the rename, then the way back");
    String back = renames.get(1).script();
    assertTrue(back.contains("ALTER DATABASE qits_mvrnfail RENAME TO qits_mvrnfail_old;"), back);
    assertTrue(back.contains("GRANT CONNECT ON DATABASE qits_mvrnfail_old TO qits_mvrnfail_old;"), back);
    assertFalse(back.contains("DROP"), "the way back never drops: the target name may hold the data");
    assertEquals(PASSWORD, renames.get(1).secrets().get(DatabaseScripts.ROLE_PASSWORD));
    assertTrue(
        containers.shots("admin").stream().noneMatch(shot -> shot.script().contains("DROP")),
        "nothing is dropped");
    assertEquals("qits_mvrnfail_old", claimOf("qits-mvrnfail", "mv-q", "db").databaseName);
    PdDatabaseMove move = movesOf("qits-mvrnfail").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, move.state);
    assertTrue(driver.calls().contains("scale:mv-q-qits-mvrnfail=1"), driver.calls().toString());
  }

  @Test
  void aSwitchedRenameIsRolledBackOntoItsSourceAndItsServiceHandedBackToStart() {
    // qits-2249: a deployment that failed after its move switched hands the switched rows back.
    serversRunningIn("mv-rb");
    claim("qits-mvrb", "mv-rb", "db", "qits_platform_mvrb", "public");
    driver.scriptDeclaredReplicas("mv-rb-qits-mvrb", 1);
    DatabaseMoves.Prepared prepared =
        moves.prepare("qits-mvrb", "mv-rb", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvrb"));
    assertEquals("qits_mvrb", claimOf("qits-mvrb", "mv-rb", "db").databaseName);

    DatabaseMoves.RolledBack rolledBack = moves.rollBack(prepared.switched(), "provisioning failed");

    assertTrue(rolledBack.complete(), rolledBack.summary());
    assertEquals(java.util.Map.of("mv-rb-qits-mvrb", 1), rolledBack.stopped());
    String back = containers.shots("rename").get(1).script();
    assertTrue(back.contains("ALTER DATABASE qits_mvrb RENAME TO qits_platform_mvrb;"), back);
    assertEquals(PASSWORD, containers.shots("rename").get(1).secrets().get(DatabaseScripts.ROLE_PASSWORD));
    PdResource claim = claimOf("qits-mvrb", "mv-rb", "db");
    assertEquals("qits_platform_mvrb", claim.databaseName);
    assertEquals("qits_platform_mvrb", claim.roleName);
    PdDatabaseMove move = movesOf("qits-mvrb").get(0);
    // Back on its source, and still ROLLING_BACK until the service runs again (qits-2249).
    assertEquals(PdDatabaseMoveState.ROLLING_BACK, move.state);
    assertEquals("rolling back after the switch: provisioning failed", move.detail);
    // The service is not the move's to start: the caller restores it on its original spec.
    assertFalse(driver.calls().contains("scale:mv-rb-qits-mvrb=1"), driver.calls().toString());

    // ...and says when it did, which ends the rollback.
    moves.settleRollback(rolledBack.ids(), null);
    PdDatabaseMove settled = movesOf("qits-mvrb").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, settled.state);
    assertEquals("rolled back after the switch: provisioning failed", settled.detail);
    assertNull(settled.dropAfter);
  }

  @Test
  void aSwitchedRenameThatCannotBeRenamedBackKeepsItsClaimAndHandsNoServiceBack() {
    serversRunningIn("mv-rc");
    claim("qits-mvrc", "mv-rc", "db", "qits_platform_mvrc", "public");
    driver.scriptDeclaredReplicas("mv-rc-qits-mvrc", 1);
    DatabaseMoves.Prepared prepared =
        moves.prepare("qits-mvrc", "mv-rc", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvrc"));
    containers.script("rename", shot -> new DatabaseContainers.Outcome(1, "FATAL: the server is down", false));

    DatabaseMoves.RolledBack rolledBack = moves.rollBack(prepared.switched(), "never converged");

    assertFalse(rolledBack.complete());
    assertEquals(java.util.Map.of(), rolledBack.stopped(), "nothing may start on a source that is not there");
    assertTrue(rolledBack.summary().contains("the rename back of public/qits_mvrc"), rolledBack.summary());
    assertEquals("qits_mvrc", claimOf("qits-mvrc", "mv-rc", "db").databaseName, "the claim stays with the data");
    PdDatabaseMove move = movesOf("qits-mvrc").get(0);
    // Never terminal on a way back that did not run (qits-2249): every settle pass sees it.
    assertEquals(PdDatabaseMoveState.ROLLING_BACK, move.state);
    assertTrue(move.detail.startsWith("rolling back after the switch: never converged\n"), move.detail);
    assertTrue(move.detail.contains("[the rollback is incomplete:"), move.detail);

    // A second attempt that fails again does not grow the detail.
    moves.rollBack(prepared.switched(), "never converged");
    PdDatabaseMove again = movesOf("qits-mvrc").get(0);
    assertEquals(PdDatabaseMoveState.ROLLING_BACK, again.state);
    assertEquals(1, again.detail.split("\\[the rollback is incomplete").length - 1, again.detail);
  }

  @Test
  void anUnexpectedThrowAfterTheStopAbortsTheBatchAndScalesTheServiceBack() {
    // qits-2249: a RuntimeException that is not a failed step of its own — here the admin one-shot
    // that fences the source throws — used to skip the abort and leave the service at zero.
    serversRunningIn("mv-rt");
    claim("qits-mvthrow", "mv-rt", "db", "qits_mvthrow", "public");
    driver.scriptDeclaredReplicas("mv-rt-qits-mvthrow", 1);
    containers.script(
        "admin",
        shot -> {
          if (shot.script().contains("REVOKE CONNECT")) {
            throw new IllegalStateException("the docker CLI vanished");
          }
          return new DatabaseContainers.Outcome(0, "", false);
        });

    ResourceException failed =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvthrow", "mv-rt", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_mvthrow")));

    assertTrue(failed.getMessage().contains("the docker CLI vanished"), failed.getMessage());
    assertTrue(driver.calls().contains("scale:mv-rt-qits-mvthrow=0"), driver.calls().toString());
    assertTrue(driver.calls().contains("scale:mv-rt-qits-mvthrow=1"), "scaled back: " + driver.calls());
    PdDatabaseMove move = movesOf("qits-mvthrow").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, move.state);
    assertTrue(move.detail.startsWith("the move failed unexpectedly"), move.detail);
    assertTrue(
        containers.shots("admin").stream().anyMatch(shot -> shot.script().contains("GRANT CONNECT")),
        "the source re-opened");
    PdResource claim = claimOf("qits-mvthrow", "mv-rt", "db");
    assertEquals("public", claim.server);
    assertEquals("qits_mvthrow", claim.databaseName);
  }

  @Test
  void aRenameBackThatCannotRunKeepsTheServiceStoppedUntilAPassCompletesIt() {
    serversRunningIn("mv-r");
    claim("qits-mvrnowed", "mv-r", "db", "qits_mvrnowed_old", "public");
    driver.scriptDeclaredReplicas("mv-r-qits-mvrnowed", 1);
    // The postgres goes away mid-rename: the answer is lost, and neither the way back nor the
    // re-open gets through.
    containers.script("rename", shot -> new DatabaseContainers.Outcome(-1, "connection refused", true));
    containers.script(
        "admin",
        shot ->
            shot.script().contains("GRANT CONNECT")
                ? new DatabaseContainers.Outcome(2, "connection refused", false)
                : new DatabaseContainers.Outcome(0, "", false));

    assertThrows(
        ResourceException.class,
        () ->
            moves.beforeProvisioning(
                "qits-mvrnowed", "mv-r", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvrnowed")));

    PdDatabaseMove owed = movesOf("qits-mvrnowed").get(0);
    assertEquals(PdDatabaseMoveState.RENAMING, owed.state, "never ABORTED on a way back that did not run");
    assertTrue(owed.detail.contains(DatabaseMoves.RENAME_BACK_OWED), owed.detail);
    assertFalse(driver.calls().contains("scale:mv-r-qits-mvrnowed=1"), "not started on a missing database");
    assertEquals("qits_mvrnowed_old", claimOf("qits-mvrnowed", "mv-r", "db").databaseName);

    // The postgres is back: the next settle pass renames it back and starts the service.
    containers.reset();
    moves.settleInterrupted(false);

    PdDatabaseMove settled = movesOf("qits-mvrnowed").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, settled.state);
    assertTrue(settled.detail.startsWith("the rename of public/qits_mvrnowed_old"), settled.detail);
    assertFalse(settled.detail.contains(DatabaseMoves.RENAME_BACK_OWED), settled.detail);
    assertTrue(
        containers.shots("rename").get(0).script().contains("ALTER DATABASE qits_mvrnowed RENAME TO qits_mvrnowed_old;"));
    assertTrue(driver.calls().contains("scale:mv-r-qits-mvrnowed=1"), driver.calls().toString());
  }

  @Test
  void aRestartAfterTheRenameButBeforeTheSwitchRenamesItBack() {
    serversRunningIn("mv-s");
    claim("qits-mvrnboot", "mv-s", "db", "qits_mvrnboot_old", "public");
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = "qits-mvrnboot";
              row.environmentName = "mv-s";
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = "qits_mvrnboot_old";
              row.targetServer = "public";
              row.targetDatabase = "qits_mvrnboot";
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.VERIFIED;
              row.serviceName = "mv-s-qits-mvrnboot";
              row.serviceReplicas = 2;
              row.createdAt = Instant.now();
              moveRows.persist(row);
            });

    moves.settleInterrupted(true);

    PdDatabaseMove settled = QuarkusTransaction.requiringNew().call(() -> moveRows.findById(id));
    assertEquals(PdDatabaseMoveState.ABORTED, settled.state);
    String back = containers.shots("rename").get(0).script();
    assertTrue(back.contains("ALTER DATABASE qits_mvrnboot RENAME TO qits_mvrnboot_old;"), back);
    assertTrue(containers.shots("admin").stream().noneMatch(shot -> shot.script().contains("DROP")));
    assertEquals("qits_mvrnboot_old", claimOf("qits-mvrnboot", "mv-s", "db").databaseName);
    assertTrue(driver.calls().contains("scale:mv-s-qits-mvrnboot=2"), driver.calls().toString());
  }

  @Test
  void aSameServerCopyARestartInterruptedBeforeThisReleaseIsStillDroppedNotRenamedBack() {
    // A row the dump-and-restore wrote before qits-2193: INGESTING with its source counted. Its
    // target is a partial copy, so the abort drops it as it always did.
    serversRunningIn("mv-t");
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = "qits-mvoldcopy";
              row.environmentName = "mv-t";
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = "qits_platform_mvoldcopy";
              row.targetServer = "public";
              row.targetDatabase = "qits_mvoldcopy";
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.INGESTING;
              row.sourceCounts = "{\"public.items\":3}";
              row.createdAt = Instant.now();
              moveRows.persist(row);
            });

    moves.settleInterrupted(true);

    assertEquals(
        PdDatabaseMoveState.ABORTED,
        QuarkusTransaction.requiringNew().call(() -> moveRows.findById(id)).state);
    assertEquals(List.of(), containers.shots("rename"));
    assertTrue(
        containers.shots("admin").stream()
            .anyMatch(shot -> shot.script().contains("DROP DATABASE IF EXISTS qits_mvoldcopy WITH (FORCE)")));
  }

  @Test
  void anExposureThatBecamePrivateMovesTheDatabaseOntoThePrivateServer() {
    serversRunningIn("mv-b");
    claim("qits-mvpriv", "mv-b", "db", "qits_mvpriv", "public");

    moves.beforeProvisioning(
        "qits-mvpriv", "mv-b", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_mvpriv"));

    PdResource claim = claimOf("qits-mvpriv", "mv-b", "db");
    assertEquals("private", claim.server);
    assertEquals("qits_mvpriv", claim.databaseName);
    // Each container joins exactly the network of the server it talks to — and only that one.
    DatabaseContainers.OneShot extract = containers.shots("extract").get(0);
    DatabaseContainers.OneShot ingest = containers.shots("ingest").get(0);
    assertEquals("qits-net", extract.network());
    assertEquals("mv-b-qits-oci-postgresql", extract.environment().get("PGHOST"));
    assertEquals("qits-private", ingest.network());
    assertEquals("mv-b-qits-oci-postgresql-private", ingest.environment().get("PGHOST"));
    assertEquals(extract.volume(), ingest.volume(), "they share the dump through one volume");
    assertEquals(PUBLIC_IMAGE, ingest.image(), "one image for both: the source server's");
    assertEquals("not-a-real-credential", ingest.secrets().get("PGPASSWORD"));
    // Nothing ran as the service: nothing was scaled when nothing was running.
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")));

    // The binding the next container gets is the private host's.
    List<DeploymentDriver.ResourceBinding> recorded =
        provisioning.recordedBindings("qits-mvpriv", "mv-b");
    assertEquals(
        "jdbc:postgresql://mv-b-qits-oci-postgresql-private:5432/qits_mvpriv",
        recorded.get(0).value("URL"));
  }

  @Test
  void aMoveOntoAServerThatIsNotDeployedIsDeferredAndTheDeploymentUsesTheClaimAsItIs() {
    // The rollout gap: this deployer is live before qits-oci-postgresql-private is. Only the public
    // server runs in mv-o.
    driver.scriptRunningImage("mv-o-qits-oci-postgresql", PUBLIC_IMAGE);
    claim("qits-mvdefer", "mv-o", "db", "qits_platform_mvdefer", "public");
    driver.scriptDeclaredReplicas("mv-o-qits-mvdefer", 1);

    List<ResourceProvisioning.Resolved> effective =
        moves.beforeProvisioning(
            "qits-mvdefer", "mv-o", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_mvdefer"));

    assertEquals(List.of(), containers.shots(), "nothing was asked of any postgres");
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")));
    assertEquals(List.of(), movesOf("qits-mvdefer"));
    assertEquals("qits_platform_mvdefer", effective.get(0).database(), "the claim, as it is");
    PdResource claim = claimOf("qits-mvdefer", "mv-o", "db");
    assertEquals("public", claim.server);
    assertEquals("qits_platform_mvdefer", claim.databaseName);

    // ...and provisioning deploys against it exactly as before the move existed.
    List<DeploymentDriver.ResourceBinding> bindings =
        provisioning.ensureAll("qits-mvdefer", "mv-o", null, DeploymentDriver.Exposure.PRIVATE, effective, null);
    assertEquals(PASSWORD, provisioner.requests().get(0).storedPassword());
    assertEquals(
        "jdbc:postgresql://mv-o-qits-oci-postgresql:5432/qits_platform_mvdefer",
        bindings.get(0).value("URL"));

    // The next deployment after the server exists moves it.
    driver.scriptRunningImage("mv-o-qits-oci-postgresql-private", PRIVATE_IMAGE);
    moves.beforeProvisioning(
        "qits-mvdefer", "mv-o", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_mvdefer"));
    PdResource moved = claimOf("qits-mvdefer", "mv-o", "db");
    assertEquals("private", moved.server);
    assertEquals("qits_mvdefer", moved.databaseName);
  }

  @Test
  void aNewClaimOfAPrivateApplicationStillFailsWhenThePrivateServerIsNotDeployed() {
    driver.scriptRunningImage("mv-p-qits-oci-postgresql", PUBLIC_IMAGE);

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                provisioning.ensureAll(
                    "qits-mvnoprivate", "mv-p", null, DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_mvnoprivate"), null));

    assertTrue(refused.getMessage().contains("private postgres is not deployed"), refused.getMessage());
  }

  @Test
  void aClaimAlreadyWhereTheSpecSaysMovesNothing() {
    serversRunningIn("mv-c");
    claim("qits-mvsame", "mv-c", "db", "qits_mvsame", "public");

    moves.beforeProvisioning(
        "qits-mvsame", "mv-c", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvsame"));

    assertEquals(List.of(), containers.shots());
    assertEquals(List.of(), driver.calls());
    assertEquals(List.of(), movesOf("qits-mvsame"));
  }

  @Test
  void aResourceWithNoClaimIsProvisioningsAndNotAMove() {
    moves.beforeProvisioning(
        "qits-mvnew", "mv-d", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_mvnew"));

    assertEquals(List.of(), containers.shots());
    assertEquals(List.of(), movesOf("qits-mvnew"));
  }

  @Test
  void theDeployersOwnDatabasesAreHandedToItsSuccessorAndNothingStops() {
    // qits-2209: the deployer going private moves both its databases to the private server. It
    // cannot stop itself, so it decides the move and hands it over; nothing stops or copies here.
    serversRunningIn("mv-e");
    claim("qits-deployments", "mv-e", "db", "qits_deployments", "public");
    claim("qits-deployments", "mv-e", "eventstream", "qits_deployments_eventstream", "public");
    driver.scriptDeclaredReplicas("mv-e-qits-deployments", 1);

    DatabaseMoves.Pending pending =
        moves.plan(
            "qits-deployments",
            "mv-e",
            null,
            DeploymentDriver.Exposure.PRIVATE,
            List.of(
                new ResourceProvisioning.Resolved("db", "qits_deployments"),
                new ResourceProvisioning.Resolved("eventstream", "qits_deployments_eventstream")));

    assertEquals(List.of(), pending.planned(), "nothing for this process to run");
    assertEquals(java.util.Set.of("db", "eventstream"), pending.handedOverResources());
    assertEquals(pending.handedOverResources(), pending.movedResources(), "so neither is provisioned");
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")), driver.calls().toString());
    assertEquals(
        List.of("check", "check"),
        containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList(),
        "only the question whether each target is free");
    assertEquals("qits-private", containers.shots().get(0).network());

    List<DeploymentDriver.ResourceBinding> bindings = moves.handOverBindings(pending);
    assertEquals(2, bindings.size());
    DeploymentDriver.ResourceBinding db = bindings.get(0);
    assertEquals("jdbc:postgresql://mv-e-qits-oci-postgresql-private:5432/qits_deployments", db.value("URL"));
    assertEquals("qits_deployments", db.value("USERNAME"));
    assertEquals(PASSWORD, db.value("PASSWORD"), "the credential does not change");
    SelfMove.Step step = SelfMove.Step.parse(db.value(SelfMove.SUFFIX));
    assertEquals(DatabaseServer.PUBLIC, step.sourceServer());
    assertEquals("mv-e-qits-oci-postgresql", step.sourceHost());
    assertEquals("qits-net", step.sourceNetwork());
    assertEquals(DatabaseServer.PRIVATE, step.targetServer());
    assertEquals("qits-private", step.targetNetwork());
    assertEquals(PUBLIC_IMAGE, step.image(), "the source server's image, as a copy uses");
    assertFalse(db.value(SelfMove.SUFFIX).contains(PASSWORD), "no password in the plan");
    assertEquals("eventstream", SelfMove.Step.parse(bindings.get(1).value(SelfMove.SUFFIX)).resource());

    // Nothing switched yet: the claims say where the data is until the successor is bound elsewhere.
    assertEquals("public", claimOf("qits-deployments", "mv-e", "db").server);
    assertEquals(List.of(), movesOf("qits-deployments").stream().filter(r -> "mv-e".equals(r.environmentName)).toList());
  }

  @Test
  void theDeployersOwnMoveOntoADatabaseNoMoveLeftIsRefusedBeforeTheHandOver() {
    serversRunningIn("mv-e2");
    claim("qits-deployments", "mv-e2", "db", "qits_deployments", "public");
    containers.script("check", shot -> FakeDatabaseContainers.described("qits_deployments", ""));

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.plan(
                    "qits-deployments",
                    "mv-e2",
                    null,
                    DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_deployments")));

    assertTrue(refused.getMessage().contains("already exists"), refused.getMessage());
    assertTrue(
        movesOf("qits-deployments").stream()
            .anyMatch(row -> row.state == PdDatabaseMoveState.REFUSED && "mv-e2".equals(row.environmentName)));
  }

  @Test
  void theDeployersOwnLeftoverOfAnEarlierAttemptIsNoRefusal() {
    serversRunningIn("mv-e3");
    claim("qits-deployments", "mv-e3", "db", "qits_deployments", "public");
    containers.script(
        "check", shot -> FakeDatabaseContainers.described("qits_deployments", "qits-self-move:earlier:copying"));

    DatabaseMoves.Pending pending =
        moves.plan(
            "qits-deployments", "mv-e3", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_deployments"));

    assertEquals(java.util.Set.of("db"), pending.handedOverResources());
  }

  @Test
  void aTargetThatAlreadyExistsOnTheTargetServerIsRefused() {
    serversRunningIn("mv-f");
    claim("qits-mvexists", "mv-f", "db", "qits_mvexists_old", "public");
    // qits-2261: postgres prints `qits-exists=true`/`false`, never bare `t`/`f`.
    containers.script("check", shot -> new DatabaseContainers.Outcome(0, "qits-exists=true\n", false));

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvexists",
                    "mv-f",
                    null,
                    DeploymentDriver.Exposure.PUBLIC,
                    one("db", "qits_mvexists")));

    assertTrue(refused.getMessage().contains("already exists"), refused.getMessage());
    assertEquals(List.of("check"), containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList());
    assertEquals("qits_mvexists_old", claimOf("qits-mvexists", "mv-f", "db").databaseName);
    assertTrue(
        driver.calls().stream().noneMatch(call -> call.startsWith("scale:")),
        "refused before anything stops: " + driver.calls());
  }

  @Test
  void theAlreadyProvisionedRefusalIgnoresAClaimOnAnotherServerOrAnotherTier() {
    // qits-2261: each tier has its own servers, so a claim of the same name elsewhere is not this
    // move's own (server, tier) and must not block it.
    serversRunningIn("mv-cl");
    serversRunningIn("mv-cl2");
    claim("qits-mvcl", "mv-cl", "db", "qits_mvcl_old", "public");
    driver.scriptDeclaredReplicas("mv-cl-qits-mvcl", 1);
    claim("qits-mvcl-other-tier", "mv-cl2", "db", "qits_mvcl", "public");
    claim("qits-mvcl-other-server", "mv-cl", "db", "qits_mvcl", "private");

    moves.beforeProvisioning(
        "qits-mvcl", "mv-cl", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvcl"));

    assertEquals("qits_mvcl", claimOf("qits-mvcl", "mv-cl", "db").databaseName);
  }

  @Test
  void theAlreadyProvisionedRefusalFiresForAClaimOnTheTargetServerInTheSameTier() {
    serversRunningIn("mv-cl3");
    claim("qits-mvcl2", "mv-cl3", "db", "qits_mvcl2_old", "public");
    claim("qits-mvcl2-conflict", "mv-cl3", "db", "qits_mvcl2", "public");

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvcl2",
                    "mv-cl3",
                    null,
                    DeploymentDriver.Exposure.PUBLIC,
                    one("db", "qits_mvcl2")));

    assertTrue(refused.getMessage().contains("already provisioned for qits-mvcl2-conflict"), refused.getMessage());
    assertEquals("qits_mvcl2_old", claimOf("qits-mvcl2", "mv-cl3", "db").databaseName);
  }

  /**
   * A finished copy between the servers that kept its source on {@code server} as {@code kept} —
   * still owned there by the source's role, {@code source}, until the retention drops it.
   */
  private void keptCopy(String env, String server, String source, String kept, Instant droppedAt) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = UUID.randomUUID().toString();
              row.batchId = row.id;
              row.applicationName = "qits-earlier-" + env;
              row.environmentName = env;
              row.resourceName = "db";
              row.sourceServer = server;
              row.sourceDatabase = source;
              row.targetServer = "public".equals(server) ? "private" : "public";
              row.targetDatabase = source;
              row.keptDatabase = kept;
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.MOVED;
              row.createdAt = Instant.now().minus(1, ChronoUnit.DAYS);
              row.finishedAt = row.createdAt;
              row.dropAfter = row.createdAt.plus(7, ChronoUnit.DAYS);
              row.droppedAt = droppedAt;
              moveRows.persist(row);
            });
  }

  /** The target server's answer: no target database, and the role {@link DatabaseScripts#role} asks for. */
  private void targetRoleOwning(String... databases) {
    containers.script(
        "check",
        shot ->
            shot.script().contains(DatabaseScripts.ROLE_MARKER)
                ? FakeDatabaseContainers.role(databases)
                : new DatabaseContainers.Outcome(0, DatabaseScripts.EXISTS_MARKER + "f\n", false));
  }

  @Test
  void aRenameInPlaceOntoTheLeftoverRoleOfAKeptCopyTakesTheRoleOver() {
    // qits-2251: `qits_mvto` moved to the private server earlier, its source kept on the public one
    // as qits_mvto_moved_…, still owned by the role qits_mvto. A rename in place onto that name
    // failed on `role "qits_mvto" already exists` after the service had stopped.
    serversRunningIn("mv-to");
    claim("qits-mvto", "mv-to", "db", "qits_platform_mvto", "public");
    driver.scriptDeclaredReplicas("mv-to-qits-mvto", 1);
    keptCopy("mv-to", "public", "qits_mvto", "qits_mvto_moved_202611131726", null);
    targetRoleOwning("qits_mvto_moved_202611131726");

    moves.beforeProvisioning(
        "qits-mvto", "mv-to", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvto"));

    assertEquals(
        List.of("check", "check", "admin", "rename"),
        containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList());
    String asked = containers.shots().get(1).script();
    assertTrue(asked.contains("WHERE o.rolname = 'qits_mvto'"), asked);
    String rename = containers.shots("rename").get(0).script();
    int open = rename.indexOf("ALTER DATABASE qits_mvto_moved_202611131726 WITH ALLOW_CONNECTIONS true;");
    int into = rename.indexOf("\\c qits_mvto_moved_202611131726\n");
    int reassign = rename.indexOf("REASSIGN OWNED BY qits_mvto TO CURRENT_USER;");
    int dropOwned = rename.indexOf("DROP OWNED BY qits_mvto;");
    int back = rename.indexOf("\\c postgres\n");
    int owner = rename.indexOf("ALTER DATABASE qits_mvto_moved_202611131726 OWNER TO CURRENT_USER;");
    int closed = rename.indexOf("ALTER DATABASE qits_mvto_moved_202611131726 WITH ALLOW_CONNECTIONS false;");
    int dropRole = rename.indexOf("DROP ROLE IF EXISTS qits_mvto;");
    int begin = rename.indexOf("BEGIN;");
    assertTrue(
        open > 0 && open < into && into < reassign && reassign < dropOwned && dropOwned < back && back < owner
            && owner < closed && closed < dropRole && dropRole < begin,
        rename);
    assertTrue(rename.contains("ALTER ROLE qits_platform_mvto RENAME TO qits_mvto;"), rename);
    assertFalse(rename.contains("DROP DATABASE"), "the kept copy keeps its name and its retention");

    // Switched, not refused or aborted; MOVED is the cutover's word once qits-2249 lands.
    PdDatabaseMove move = movesOf("qits-mvto").get(0);
    assertFalse(Set.of(PdDatabaseMoveState.REFUSED, PdDatabaseMoveState.ABORTED).contains(move.state), move.detail);
    assertEquals("qits_mvto", claimOf("qits-mvto", "mv-to", "db").databaseName);
    assertEquals("qits_mvto", claimOf("qits-mvto", "mv-to", "db").roleName);
  }

  @Test
  void aRoleThatOwnsNothingAndNobodyClaimsIsDroppedBeforeTheRename() {
    serversRunningIn("mv-tn");
    claim("qits-mvtn", "mv-tn", "db", "qits_platform_mvtn", "public");
    targetRoleOwning();

    moves.beforeProvisioning(
        "qits-mvtn", "mv-tn", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvtn"));

    String rename = containers.shots("rename").get(0).script();
    assertFalse(rename.contains("\\c "), rename);
    assertTrue(rename.indexOf("DROP ROLE IF EXISTS qits_mvtn;") < rename.indexOf("BEGIN;"), rename);
    PdDatabaseMove move = movesOf("qits-mvtn").get(0);
    assertFalse(Set.of(PdDatabaseMoveState.REFUSED, PdDatabaseMoveState.ABORTED).contains(move.state), move.detail);
    assertEquals("qits_mvtn", claimOf("qits-mvtn", "mv-tn", "db").databaseName);
  }

  @Test
  void aRenameInPlaceOntoAClaimedRoleIsRefusedBeforeAnythingStops() {
    serversRunningIn("mv-tc");
    claim("qits-mvtc", "mv-tc", "db", "qits_platform_mvtc", "public");
    driver.scriptDeclaredReplicas("mv-tc-qits-mvtc", 1);
    // Another application's claim on that server whose ROLE is the target name.
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdResource row = new PdResource();
              row.id = UUID.randomUUID().toString();
              row.applicationName = "qits-mvtc-other";
              row.environmentName = "mv-tc";
              row.resourceName = "store";
              row.resourceType = "postgresql";
              row.databaseName = "qits_mvtc_store";
              row.roleName = "qits_mvtc";
              row.password = PASSWORD;
              row.server = "public";
              row.createdAt = Instant.now();
              resources.persist(row);
            });
    targetRoleOwning("qits_mvtc_store");

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvtc", "mv-tc", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvtc")));

    assertTrue(refused.getMessage().contains("the role `qits_mvtc` already exists there"), refused.getMessage());
    assertTrue(refused.getMessage().contains("qits-mvtc-other"), refused.getMessage());
    assertTrue(refused.getMessage().contains("qits_mvtc_store"), refused.getMessage());
    assertEquals(List.of("check", "check"), containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList());
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")), driver.calls().toString());
    PdDatabaseMove row = movesOf("qits-mvtc").get(0);
    assertEquals(PdDatabaseMoveState.REFUSED, row.state);
    assertEquals(refused.getMessage(), row.detail);
    assertEquals("qits_platform_mvtc", claimOf("qits-mvtc", "mv-tc", "db").databaseName);
  }

  @Test
  void aRenameInPlaceOntoARoleOwningADatabaseNoMoveKeptIsRefusedNamingIt() {
    serversRunningIn("mv-tf");
    claim("qits-mvtf", "mv-tf", "db", "qits_platform_mvtf", "public");
    driver.scriptDeclaredReplicas("mv-tf-qits-mvtf", 1);
    keptCopy("mv-tf", "public", "qits_mvtf", "qits_mvtf_moved_202611131726", null);
    // A copy the sweep already dropped is no kept copy any more, and neither is one kept on the
    // other server.
    keptCopy("mv-tf", "public", "qits_mvtf", "qits_mvtf_moved_202611010000", Instant.now());
    keptCopy("mv-tf", "private", "qits_mvtf", "qits_mvtf_moved_202611020000", null);
    targetRoleOwning(
        "qits_mvtf_moved_202611010000",
        "qits_mvtf_moved_202611020000",
        "qits_mvtf_moved_202611131726",
        "qits_mvtf_stranger");

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvtf", "mv-tf", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvtf")));

    String message = refused.getMessage();
    assertTrue(message.contains("the role `qits_mvtf` already exists there and owns"), message);
    assertTrue(
        message.contains(
            "— qits_mvtf_moved_202611010000, qits_mvtf_moved_202611020000, qits_mvtf_stranger are not a copy"),
        message);
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")), driver.calls().toString());
    assertEquals(PdDatabaseMoveState.REFUSED, movesOf("qits-mvtf").get(0).state);
    assertTrue(containers.shots("rename").isEmpty());
  }

  @Test
  void aCountMismatchAbortsRestoresTheSourceAndScalesTheServiceBack() {
    serversRunningIn("mv-g");
    claim("qits-mvbad", "mv-g", "db", "qits_mvbad_old", "public");
    driver.scriptDeclaredReplicas("mv-g-qits-mvbad", 1);
    containers.script(
        "ingest",
        shot -> FakeDatabaseContainers.printing("public.items=2\npublic.flyway_schema_history=2"));

    ResourceException aborted =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvbad",
                    "mv-g",
                    null,
                    DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_mvbad")));

    assertTrue(aborted.getMessage().contains("public.items"), aborted.getMessage());
    assertTrue(aborted.getMessage().contains("3 rows on the source and 2"), aborted.getMessage());
    // The claim never moved...
    PdResource claim = claimOf("qits-mvbad", "mv-g", "db");
    assertEquals("qits_mvbad_old", claim.databaseName);
    assertEquals("public", claim.server, "a copy between the servers: only that one compares");
    // ...the target was dropped and the source re-opened, after the extract and ingest...
    List<String> admin =
        containers.shots("admin").stream().map(DatabaseContainers.OneShot::script).toList();
    assertTrue(
        admin.stream().anyMatch(s -> s.contains("DROP DATABASE IF EXISTS qits_mvbad WITH (FORCE)")),
        admin.toString());
    assertTrue(
        admin.stream().anyMatch(s -> s.contains("GRANT CONNECT ON DATABASE qits_mvbad_old TO qits_mvbad_old")),
        admin.toString());
    assertTrue(admin.stream().noneMatch(s -> s.contains("RENAME TO")), "nothing was renamed");
    // ...and the service came back up on the untouched source.
    List<String> calls = driver.calls();
    assertTrue(calls.contains("scale:mv-g-qits-mvbad=0"), calls.toString());
    assertTrue(calls.contains("scale:mv-g-qits-mvbad=1"), calls.toString());
    assertTrue(calls.indexOf("scale:mv-g-qits-mvbad=0") < calls.indexOf("scale:mv-g-qits-mvbad=1"));
    PdDatabaseMove move = movesOf("qits-mvbad").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, move.state);
    assertTrue(move.detail.contains("public.items"), move.detail);
    assertNotNull(move.targetCounts, "the disagreeing manifest is kept for the reader");
  }

  @Test
  void aFailedIngestAbortsTooAndNoPasswordReachesTheRow() {
    serversRunningIn("mv-h");
    claim("qits-mvfail", "mv-h", "db", "qits_mvfail_old", "public");
    containers.script(
        "ingest",
        shot ->
            new DatabaseContainers.Outcome(
                3,
                DatabaseContainers.redact(
                    "ERROR: role creation refused near '" + PASSWORD + "'", shot.secrets()),
                false));

    ResourceException aborted =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvfail",
                    "mv-h",
                    null,
                    DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_mvfail")));

    assertTrue(aborted.getMessage().contains("exit 3"), aborted.getMessage());
    assertFalse(aborted.getMessage().contains(PASSWORD));
    PdDatabaseMove move = movesOf("qits-mvfail").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, move.state);
    assertFalse(move.detail.contains(PASSWORD), move.detail);
  }

  @Test
  void aRenameWithoutAPinMovesThePredecessorsDatabaseUnderTheSameResourceName() {
    // renamed_from with no claim of its own: the claim is the predecessor's for the same name, and
    // the convention name followed the application — a move, not a refusal and not an empty one.
    serversRunningIn("mv-i");
    claim("qits-mvold", "mv-i", "db", "qits_mvold", "public");
    driver.scriptDeclaredReplicas("mv-i-qits-mvold", 1);

    moves.beforeProvisioning(
        "qits-mvnewname", "mv-i", "qits-mvold", DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvnewname"));

    assertTrue(driver.calls().contains("scale:mv-i-qits-mvold=0"), "the predecessor is what stops");
    PdResource moved =
        QuarkusTransaction.requiringNew().call(() -> resources.listByDatabase("qits_mvnewname").get(0));
    assertEquals("qits-mvold", moved.applicationName, "the transfer is provisioning's, a step later");

    // ...and provisioning transfers it with its password.
    provisioning.ensureAll("qits-mvnewname", "mv-i", "qits-mvold", one("db", "qits_mvnewname"));
    assertEquals(PASSWORD, provisioner.requests().get(0).storedPassword());
    assertEquals("qits-mvnewname", claimOf("qits-mvnewname", "mv-i", "db").applicationName);
  }

  @Test
  void aRenameThatStopsDeclaringAResourceIsStillRefusedBeforeAnythingStops() {
    serversRunningIn("mv-j");
    claim("qits-mvgone", "mv-j", "cache", "qits_mvgone_cache", "public");

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-mvgone2",
                    "mv-j",
                    "qits-mvgone",
                    DeploymentDriver.Exposure.PUBLIC,
                    one("db", "qits_mvgone2")));

    assertTrue(refused.getMessage().contains("`cache`"), refused.getMessage());
    assertEquals(List.of(), containers.shots());
  }

  @Test
  void aMoveARestartInterruptedBeforeTheSwitchIsAbortedAndTheServiceScaledBack() {
    serversRunningIn("mv-k");
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = "qits-mvcrash";
              row.environmentName = "mv-k";
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = "qits_mvcrash";
              row.targetServer = "private";
              row.targetDatabase = "qits_mvcrash";
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.INGESTING;
              row.serviceName = "mv-k-qits-mvcrash";
              row.serviceReplicas = 1;
              row.createdAt = Instant.now();
              moveRows.persist(row);
            });

    moves.settleInterrupted(true);

    PdDatabaseMove settled = QuarkusTransaction.requiringNew().call(() -> moveRows.findById(id));
    assertEquals(PdDatabaseMoveState.ABORTED, settled.state);
    assertTrue(settled.detail.contains("restarted"), settled.detail);
    assertTrue(driver.calls().contains("scale:mv-k-qits-mvcrash=1"), driver.calls().toString());
    DatabaseContainers.OneShot drop = containers.shots("admin").get(0);
    assertEquals("qits-private", drop.network(), "the target is dropped on its own server");
    assertTrue(drop.script().contains("DROP DATABASE IF EXISTS qits_mvcrash"), drop.script());
  }

  @Test
  void theSweepDropsAKeptCopyOnceItsRetentionIsOver() {
    serversRunningIn("mv-l");
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = "qits-mvkept";
              row.environmentName = "mv-l";
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = "qits_mvkept_old";
              row.targetServer = "public";
              row.targetDatabase = "qits_mvkept";
              row.keptDatabase = "qits_mvkept_old_moved_202601010000";
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.MOVED;
              row.createdAt = Instant.now().minus(10, ChronoUnit.DAYS);
              row.finishedAt = row.createdAt;
              row.dropAfter = Instant.now().minus(3, ChronoUnit.DAYS);
              moveRows.persist(row);
            });

    moves.sweepExpired();

    PdDatabaseMove swept = QuarkusTransaction.requiringNew().call(() -> moveRows.findById(id));
    assertNotNull(swept.droppedAt);
    String drop = containers.shots("admin").get(0).script();
    assertTrue(drop.contains("DROP DATABASE IF EXISTS qits_mvkept_old_moved_202601010000"), drop);
    // The name changed and no claim on that server uses the old role, so it goes with the copy.
    assertTrue(drop.contains("DROP ROLE IF EXISTS qits_mvkept_old"), drop);

    containers.reset();
    moves.sweepExpired();
    assertEquals(List.of(), containers.shots(), "a dropped copy is not dropped twice");
  }

  @Test
  void aPrivateClaimIsProvisionedOnThePrivateServerByAContainerOnItsNetworkAlone() {
    serversRunningIn("mv-m");

    List<DeploymentDriver.ResourceBinding> bindings =
        provisioning.ensureAll(
            "qits-mvfresh", "mv-m", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_mvfresh"), null);

    assertEquals(List.of(), provisioner.requests(), "the public server's JDBC seam was not asked");
    DatabaseContainers.OneShot provision = containers.shots("provision").get(0);
    assertEquals("qits-private", provision.network());
    assertEquals(PRIVATE_IMAGE, provision.image());
    assertEquals("mv-m-qits-oci-postgresql-private", provision.environment().get("PGHOST"));
    String fresh = provision.secrets().get(DatabaseScripts.ROLE_PASSWORD);
    assertNotNull(fresh);
    assertEquals("not-a-real-credential", provision.secrets().get("PGPASSWORD"));
    assertFalse(provision.script().contains(fresh), "no password in the script");
    assertFalse(provision.script().contains("not-a-real-credential"));
    assertEquals("private", claimOf("qits-mvfresh", "mv-m", "db").server);
    assertEquals(fresh, bindings.get(0).value("PASSWORD"));
    assertEquals(
        "jdbc:postgresql://mv-m-qits-oci-postgresql-private:5432/qits_mvfresh",
        bindings.get(0).value("URL"));
  }

  @Test
  void aPublicClaimFromAPrivateDeployerIsProvisionedByAContainerOnTheFlatNetwork() {
    // qits-2275: the deployer went private, so JDBC to the public server is unreachable from it.
    serversRunningIn("mv-pp");
    driver.scriptOwnExposure(DeploymentDriver.Exposure.PRIVATE);

    List<DeploymentDriver.ResourceBinding> bindings =
        provisioning.ensureAll(
            "qits-mvpubpriv", "mv-pp", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvpubpriv"), null);

    assertEquals(List.of(), provisioner.requests(), "the JDBC seam was not asked");
    DatabaseContainers.OneShot provision = containers.shots("provision").get(0);
    assertEquals("qits-net", provision.network());
    assertEquals(PUBLIC_IMAGE, provision.image());
    assertEquals("mv-pp-qits-oci-postgresql", provision.environment().get("PGHOST"));
    String fresh = provision.secrets().get(DatabaseScripts.ROLE_PASSWORD);
    assertNotNull(fresh);
    assertEquals("not-a-real-credential", provision.secrets().get("PGPASSWORD"));
    assertFalse(provision.script().contains(fresh), "no password in the script");
    assertEquals("public", claimOf("qits-mvpubpriv", "mv-pp", "db").server);
    assertEquals(fresh, bindings.get(0).value("PASSWORD"));
    assertEquals(
        "jdbc:postgresql://mv-pp-qits-oci-postgresql:5432/qits_mvpubpriv",
        bindings.get(0).value("URL"));
  }

  @Test
  void aPublicClaimFromAPublicDeployerStaysOnJdbc() {
    serversRunningIn("mv-pq");
    driver.scriptOwnExposure(DeploymentDriver.Exposure.PUBLIC);

    provisioning.ensureAll(
        "qits-mvpubpub", "mv-pq", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvpubpub"), null);

    assertEquals(1, provisioner.requests().size());
    assertEquals("mv-pq-qits-oci-postgresql", provisioner.requests().get(0).host());
    assertEquals(List.of(), containers.shots("provision"), "no container for a reachable server");
  }

  @Test
  void aDeployerThatCannotBePlacedProvisionsThePublicServerByContainer() {
    // The read failed or the driver cannot tell: the container works from any network.
    serversRunningIn("mv-pu");
    driver.scriptOwnExposure(null);

    provisioning.ensureAll(
        "qits-mvpubunk", "mv-pu", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvpubunk"), null);

    assertEquals(List.of(), provisioner.requests());
    DatabaseContainers.OneShot provision = containers.shots("provision").get(0);
    assertEquals("qits-net", provision.network());
    assertEquals(PUBLIC_IMAGE, provision.image());
  }

  @Test
  void aPublicServerThatIsNotDeployedIsRefusedNamingIt() {
    driver.scriptOwnExposure(DeploymentDriver.Exposure.PRIVATE);

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                provisioning.ensureAll(
                    "qits-mvpubnone", "mv-pn", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_mvpubnone"), null));

    assertTrue(refused.getMessage().contains("public postgres is not deployed"), refused.getMessage());
    assertEquals(List.of(), containers.shots("provision"));
  }

  @Test
  void aPrivateClaimFromAPrivateDeployerStillGoesThroughAContainerOnQitsPrivate() {
    serversRunningIn("mv-pv");
    driver.scriptOwnExposure(DeploymentDriver.Exposure.PRIVATE);

    provisioning.ensureAll(
        "qits-mvprivpriv", "mv-pv", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_mvprivpriv"), null);

    assertEquals(List.of(), provisioner.requests());
    DatabaseContainers.OneShot provision = containers.shots("provision").get(0);
    assertEquals("qits-private", provision.network());
    assertEquals(PRIVATE_IMAGE, provision.image());
    assertEquals("mv-pv-qits-oci-postgresql-private", provision.environment().get("PGHOST"));
  }

  @Test
  void anOperatorsQueuedMoveARestartLostIsRefusedAtBootButNotOnATick() {
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = "qits-mvqueued";
              row.environmentName = "mv-n";
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = "qits_mvqueued";
              row.targetServer = "private";
              row.targetDatabase = "qits_mvqueued";
              row.origin = PdDatabaseMove.Origin.OPERATOR;
              row.state = PdDatabaseMoveState.QUEUED;
              row.createdAt = Instant.now();
              moveRows.persist(row);
            });

    moves.settleInterrupted(false);
    assertEquals(
        PdDatabaseMoveState.QUEUED,
        QuarkusTransaction.requiringNew().call(() -> moveRows.findById(id)).state,
        "on a tick it is waiting in the queue behind the pass");

    moves.settleInterrupted(true);
    PdDatabaseMove settled = QuarkusTransaction.requiringNew().call(() -> moveRows.findById(id));
    assertEquals(PdDatabaseMoveState.REFUSED, settled.state);
    assertNull(settled.serviceName);
  }

  // --- the space check (qits-2243) -------------------------------------------------------------

  private static final long GIB = 1L << 30;

  @Test
  void theIncidentsMoveIsRefusedBeforeItsServiceStops() {
    // 2026-11-14: 19 GB on a filesystem with 42 GB free, where the dump and the restored copy shared
    // that filesystem and filled it. Since qits-2193 only a move between the servers copies, so the
    // incident's numbers are pinned on one: public -> private, both servers on the node's one disk.
    serversRunningIn("sp-a");
    claim("qits-spmirror", "sp-a", "db", "qits_platform_spmirror", "public");
    driver.scriptDeclaredReplicas("sp-a-qits-spmirror", 1);
    containers.script("size", shot -> FakeDatabaseContainers.sized(19 * GIB));
    containers.script("space", shot -> FakeDatabaseContainers.oneFilesystem(42 * GIB));

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-spmirror", "sp-a", null, DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_spmirror")));

    assertEquals(
        "refusing to move public/qits_platform_spmirror to private/qits_spmirror: it is 19.0 GiB, and"
            + " the target's filesystem has 42.0 GiB free where the dump and the copy need 46.8 GiB"
            + " (qits.deployments.database-move.space-factor 1.1, space-reserve 5 GiB); free space"
            + " first",
        refused.getMessage());
    // Nothing stopped, nothing was copied, the claim is where it was.
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")), driver.calls().toString());
    assertEquals(
        List.of("check", "size", "space"),
        containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList());
    assertEquals("qits_platform_spmirror", claimOf("qits-spmirror", "sp-a", "db").databaseName);
    // The size is asked of the source, the free space of the target with the volume mounted...
    DatabaseContainers.OneShot size = containers.shots("size").get(0);
    assertTrue(size.script().contains("pg_database_size('qits_platform_spmirror')"), size.script());
    DatabaseContainers.OneShot space = containers.shots("space").get(0);
    assertTrue(space.script().contains("COPY qits_df (line) FROM PROGRAM :'qits_df_cmd'"), space.script());
    assertTrue(space.script().contains("df -Pk " + DatabaseContainers.MOUNT), space.script());
    // ...and the volume measured is the move's, removed again on the refusal.
    PdDatabaseMove row = movesOf("qits-spmirror").get(0);
    assertEquals(PdDatabaseMoveState.REFUSED, row.state);
    assertEquals(refused.getMessage(), row.detail);
    assertEquals("qits-dbmove-" + row.id, space.volume());
    assertEquals(List.of("qits-dbmove-" + row.id), containers.createdVolumes());
    assertEquals(List.of("qits-dbmove-" + row.id), containers.removedVolumes());
    assertEquals(19 * GIB, row.sourceBytes);
    assertEquals(42 * GIB, row.targetFreeBytes);
    assertEquals(42 * GIB, row.volumeFreeBytes);
    assertEquals("qits-net", size.network(), "the size is the source server's");
    assertEquals("qits-private", space.network(), "the free space the target server's");
  }

  @Test
  void theSameNumbersOnOneServerAreARenameAndMeasureNothing() {
    // Two names on one server rename in place (qits-2193): no dump, no copy, so no space to need.
    serversRunningIn("sp-f");
    claim("qits-sprename", "sp-f", "db", "qits_platform_sprename", "public");
    driver.scriptDeclaredReplicas("sp-f-qits-sprename", 1);
    containers.script("size", shot -> FakeDatabaseContainers.sized(19 * GIB));
    containers.script("space", shot -> FakeDatabaseContainers.oneFilesystem(42 * GIB));

    moves.beforeProvisioning(
        "qits-sprename", "sp-f", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_sprename"));

    assertEquals(
        List.of("check", "check", "admin", "rename"),
        containers.shots().stream().map(DatabaseContainers.OneShot::purpose).toList());
    assertEquals(List.of(), containers.createdVolumes(), "no volume, early or late");
    PdDatabaseMove row = movesOf("qits-sprename").get(0);
    assertEquals(PdDatabaseMoveState.SWITCHED, row.state);
    assertNull(row.sourceBytes);
    assertNull(row.targetFreeBytes);
    assertNull(row.volumeFreeBytes);
    assertEquals("qits_sprename", claimOf("qits-sprename", "sp-f", "db").databaseName);
  }

  @Test
  void aMixedBatchMeasuresOnlyTheMoveThatCopies() {
    // `db` moves public -> private (a copy), `cache` is renamed on the private server it is on.
    serversRunningIn("sp-g");
    claim("qits-spmixed", "sp-g", "db", "qits_spmixed", "public");
    claim("qits-spmixed", "sp-g", "cache", "qits_platform_spmixed_cache", "private");
    driver.scriptDeclaredReplicas("sp-g-qits-spmixed", 1);

    moves.beforeProvisioning(
        "qits-spmixed",
        "sp-g",
        null,
        DeploymentDriver.Exposure.PRIVATE,
        List.of(
            new ResourceProvisioning.Resolved("db", "qits_spmixed"),
            new ResourceProvisioning.Resolved("cache", "qits_spmixed_cache")));

    assertEquals(1, containers.shots("size").size());
    assertTrue(containers.shots("size").get(0).script().contains("pg_database_size('qits_spmixed')"));
    assertEquals(1, containers.shots("space").size());
    assertEquals(1, containers.createdVolumes().size(), containers.createdVolumes().toString());
    List<PdDatabaseMove> rows = movesOf("qits-spmixed");
    PdDatabaseMove copied = rows.stream().filter(r -> r.resourceName.equals("db")).findFirst().orElseThrow();
    PdDatabaseMove renamed = rows.stream().filter(r -> r.resourceName.equals("cache")).findFirst().orElseThrow();
    assertEquals(PdDatabaseMoveState.SWITCHED, copied.state);
    assertEquals(PdDatabaseMoveState.SWITCHED, renamed.state);
    assertEquals(FakeDatabaseContainers.DEFAULT_SIZE, copied.sourceBytes);
    assertNull(renamed.sourceBytes);
    assertNull(renamed.targetFreeBytes);
    assertNull(renamed.volumeFreeBytes);
    assertEquals(List.of("qits-dbmove-" + copied.id), containers.createdVolumes());
  }

  @Test
  void theSameMoveWithRoomToSpareProceedsAndRecordsWhatItMeasured() {
    serversRunningIn("sp-b");
    claim("qits-spfits", "sp-b", "db", "qits_platform_spfits", "public");
    driver.scriptDeclaredReplicas("sp-b-qits-spfits", 1);
    containers.script("size", shot -> FakeDatabaseContainers.sized(19 * GIB));
    containers.script("space", shot -> FakeDatabaseContainers.oneFilesystem(47 * GIB));

    moves.beforeProvisioning(
        "qits-spfits", "sp-b", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_spfits"));

    PdDatabaseMove row = movesOf("qits-spfits").get(0);
    assertEquals(PdDatabaseMoveState.SWITCHED, row.state);
    assertEquals(19 * GIB, row.sourceBytes);
    assertEquals(47 * GIB, row.targetFreeBytes);
    assertEquals(47 * GIB, row.volumeFreeBytes);
    assertEquals(List.of("qits-dbmove-" + row.id), containers.createdVolumes(), "created once");
    assertEquals("qits_spfits", claimOf("qits-spfits", "sp-b", "db").databaseName);
  }

  @Test
  void separateFilesystemsAreCheckedEachForItsOwnCopy() {
    // The dump volume is on the node's disk, the private server's data directory on another: each
    // needs one copy and the reserve. 10 GiB → 16 GiB each. The volume's 20 GiB fits, the data's 15
    // does not.
    serversRunningIn("sp-c");
    claim("qits-spsplit", "sp-c", "db", "qits_spsplit", "public");
    containers.script("size", shot -> FakeDatabaseContainers.sized(10 * GIB));
    containers.script(
        "space",
        shot ->
            FakeDatabaseContainers.space(
                "/dev/vdb", 100 * GIB, 15 * GIB, "/dev/sda1", 150 * GIB, 20 * GIB));

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-spsplit", "sp-c", null, DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_spsplit")));

    assertTrue(
        refused.getMessage().contains(
            "the target's data directory filesystem has 15.0 GiB free where the copy needs 16.0 GiB"),
        refused.getMessage());
    assertEquals("public", claimOf("qits-spsplit", "sp-c", "db").server);

    // With room on both, the same move proceeds.
    containers.reset();
    containers.script("size", shot -> FakeDatabaseContainers.sized(10 * GIB));
    containers.script(
        "space",
        shot ->
            FakeDatabaseContainers.space(
                "/dev/vdb", 100 * GIB, 17 * GIB, "/dev/sda1", 150 * GIB, 17 * GIB));
    moves.beforeProvisioning(
        "qits-spsplit", "sp-c", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_spsplit"));
    assertEquals("private", claimOf("qits-spsplit", "sp-c", "db").server);
  }

  @Test
  void aBatchsMovesAreSummedOnTheFilesystemTheyShare() {
    // Two databases of 10 GiB moving public -> private, one disk with 40 GiB free: either alone needs
    // 27 GiB and fits; both need 49 GiB and do not.
    serversRunningIn("sp-d");
    claim("qits-sptwo", "sp-d", "db", "qits_platform_sptwo", "public");
    claim("qits-sptwo", "sp-d", "cache", "qits_platform_sptwo_cache", "public");
    driver.scriptDeclaredReplicas("sp-d-qits-sptwo", 1);
    containers.script("size", shot -> FakeDatabaseContainers.sized(10 * GIB));
    containers.script("space", shot -> FakeDatabaseContainers.oneFilesystem(40 * GIB));

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-sptwo",
                    "sp-d",
                    null,
                    DeploymentDriver.Exposure.PRIVATE,
                    List.of(
                        new ResourceProvisioning.Resolved("db", "qits_sptwo"),
                        new ResourceProvisioning.Resolved("cache", "qits_sptwo_cache"))));

    assertTrue(
        refused.getMessage().contains("this batch's 2 dumps and 2 copies (2 moves) need 49.0 GiB"),
        refused.getMessage());
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")));
    List<PdDatabaseMove> rows = movesOf("qits-sptwo");
    assertEquals(2, rows.size());
    assertTrue(rows.stream().allMatch(row -> row.state == PdDatabaseMoveState.REFUSED), rows.toString());
    assertEquals(1, rows.stream().map(row -> row.batchId).distinct().count(), "one batch");
    assertEquals(2, containers.removedVolumes().size(), containers.removedVolumes().toString());
  }

  @Test
  void aMeasureThatFailsRefusesTheMove() {
    serversRunningIn("sp-e");
    claim("qits-spblind", "sp-e", "db", "qits_platform_spblind", "public");
    driver.scriptDeclaredReplicas("sp-e-qits-spblind", 1);
    containers.script("size", shot -> new DatabaseContainers.Outcome(2, "psql: connection refused", false));

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-spblind", "sp-e", null, DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_spblind")));
    assertTrue(
        refused.getMessage().startsWith(
            "could not measure the size of public/qits_platform_spblind, so nothing was moved"),
        refused.getMessage());
    assertTrue(containers.shots("space").isEmpty());

    // A free-space reading nobody can parse refuses the same way.
    containers.reset();
    containers.script("space", shot -> new DatabaseContainers.Outcome(0, "qits-data-df=garbage\n", false));
    ResourceException unread =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-spblind", "sp-e", null, DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_spblind")));
    assertTrue(
        unread.getMessage().contains("could not measure the free space of the private postgres' data"
            + " directory and of the volume qits-dbmove-"),
        unread.getMessage());
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")));
    assertTrue(containers.shots("extract").isEmpty());
    assertEquals("qits_platform_spblind", claimOf("qits-spblind", "sp-e", "db").databaseName);
  }

  // --- the abort (qits-2243) -------------------------------------------------------------------

  @Test
  void anAbortWhileTheServiceDrainsEndsTheMoveAbortedAndScalesItBack() throws Exception {
    // A rename in place (same server) aborted before its rename ran: the ordinary way back.
    serversRunningIn("ab-a");
    claim("qits-abdrain", "ab-a", "db", "qits_platform_abdrain", "public");
    driver.scriptDeclaredReplicas("ab-a-qits-abdrain", 1);
    containers.scriptDrain(DatabaseContainers.Drain.RUNNING);

    java.util.concurrent.CompletableFuture<Throwable> worker =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> {
              try {
                moves.beforeProvisioning(
                    "qits-abdrain", "ab-a", null, DeploymentDriver.Exposure.PUBLIC,
                    one("db", "qits_abdrain"));
                return null;
              } catch (Throwable thrown) {
                return thrown;
              }
            });
    String id = awaitState("qits-abdrain", PdDatabaseMoveState.STOPPING);

    PdDatabaseMove asked = moves.abort(id, "an-operator");
    assertEquals(PdDatabaseMoveState.STOPPING, asked.state);
    Throwable thrown = worker.get(30, java.util.concurrent.TimeUnit.SECONDS);

    assertTrue(thrown instanceof ResourceException, String.valueOf(thrown));
    assertEquals("aborted by an-operator", thrown.getMessage());
    PdDatabaseMove row = QuarkusTransaction.requiringNew().call(() -> moveRows.findById(id));
    assertEquals(PdDatabaseMoveState.ABORTED, row.state);
    assertEquals("aborted by an-operator", row.detail);
    assertTrue(driver.calls().contains("scale:ab-a-qits-abdrain=1"), driver.calls().toString());
    assertEquals(List.of(), containers.createdVolumes(), "a rename measures nothing");
    assertEquals(List.of(id), containers.killed());
    assertTrue(containers.shots("rename").isEmpty(), "nothing was renamed");
    assertEquals("qits_platform_abdrain", claimOf("qits-abdrain", "ab-a", "db").databaseName);

    // Finished now: a second abort is a conflict, not a flag nobody reads.
    assertThrows(
        eu.wohlben.qits.deployments.environments.error.ConflictException.class,
        () -> moves.abort(id, "an-operator"));
  }

  @Test
  void anAbortAskedWhileTheRenameRunsRenamesItBack() {
    // The rename one-shot has run when the worker sees the abort: main's way back (qits-2193).
    serversRunningIn("ab-b");
    claim("qits-abrename", "ab-b", "db", "qits_abrename_old", "public");
    driver.scriptDeclaredReplicas("ab-b-qits-abrename", 1);
    containers.script(
        "rename",
        shot -> {
          if (shot.script().contains("RENAME TO qits_abrename;")) {
            moves.abort(movesOf("qits-abrename").get(0).id, "an-operator");
          }
          return new DatabaseContainers.Outcome(0, "", false);
        });

    ResourceException aborted =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-abrename", "ab-b", null, DeploymentDriver.Exposure.PUBLIC,
                    one("db", "qits_abrename")));

    assertEquals("aborted by an-operator", aborted.getMessage());
    List<DatabaseContainers.OneShot> renames = containers.shots("rename");
    assertEquals(2, renames.size(), "the rename, then the way back");
    assertTrue(
        renames.get(1).script().contains("ALTER DATABASE qits_abrename RENAME TO qits_abrename_old;"),
        renames.get(1).script());
    PdDatabaseMove row = movesOf("qits-abrename").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, row.state);
    assertEquals("aborted by an-operator", row.detail);
    assertEquals("qits_abrename_old", claimOf("qits-abrename", "ab-b", "db").databaseName);
    assertTrue(driver.calls().contains("scale:ab-b-qits-abrename=1"), driver.calls().toString());
  }

  private String awaitState(String application, PdDatabaseMoveState state) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 15_000;
    while (System.currentTimeMillis() < deadline) {
      for (PdDatabaseMove row : movesOf(application)) {
        if (row.state == state) {
          return row.id;
        }
      }
      Thread.sleep(50);
    }
    throw new AssertionError(application + " never reached " + state + ": " + movesOf(application));
  }

  // --- drainWait (qits-2228) -----------------------------------------------------------------

  @Test
  void aLongStopGracePeriodRaisesTheWaitPastTheFixedStopTimeout() {
    // qits-edge-private's own stop_grace_period is 10m; the shipped stop-timeout alone (2m)
    // aborted the move every time while the service was still honouring its own drain.
    assertEquals(
        Duration.ofMinutes(10).plus(Duration.ofSeconds(30)),
        DatabaseMoves.drainWait(Duration.ofMinutes(2), Optional.of(Duration.ofMinutes(10))));
  }

  @Test
  void aShortStopGracePeriodLeavesTheConfiguredStopTimeoutAsTheFloor() {
    assertEquals(
        Duration.ofMinutes(2),
        DatabaseMoves.drainWait(Duration.ofMinutes(2), Optional.of(Duration.ofSeconds(30))));
  }

  @Test
  void anUnreadableGracePeriodIsTreatedAsDockersOwnTenSecondDefault() {
    assertEquals(
        Duration.ofMinutes(2), DatabaseMoves.drainWait(Duration.ofMinutes(2), Optional.empty()));
  }

  // --- the streamed copy (qits-2808) -------------------------------------------------------------

  @Test
  void aMoveBetweenTheServersStreamsTheDumpIntoTheRestoreInOneContainerWithNoVolume() {
    moves.streamForTest(true);
    serversRunningIn("st-a");
    claim("qits-ststream", "st-a", "db", "qits_ststream", "public");
    driver.scriptDeclaredReplicas("st-a-qits-ststream", 1);

    moves.beforeProvisioning(
        "qits-ststream", "st-a", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_ststream"));

    PdResource claim = claimOf("qits-ststream", "st-a", "db");
    assertEquals("private", claim.server);
    assertEquals("qits_ststream", claim.databaseName);
    // One container, on the source's network, joining the target's for the move alone.
    List<DatabaseContainers.OneShot> streams = containers.shots(DatabaseContainers.STREAM);
    assertEquals(1, streams.size());
    DatabaseContainers.OneShot stream = streams.get(0);
    assertEquals("qits-net", stream.network());
    assertEquals(List.of("qits-private"), containers.streamTargets());
    assertNull(stream.volume(), "no dump volume");
    assertNotNull(stream.moveId(), "a step of the move, so an abort can kill it");
    assertEquals("st-a-qits-oci-postgresql", stream.environment().get(DatabaseScripts.SOURCE_HOST));
    assertEquals(
        "st-a-qits-oci-postgresql-private", stream.environment().get(DatabaseScripts.TARGET_HOST));
    assertEquals(PUBLIC_IMAGE, stream.image(), "the source server's image");
    // The passwords are secrets, never in the script.
    assertEquals(PASSWORD, stream.secrets().get(DatabaseScripts.ROLE_PASSWORD));
    assertFalse(stream.script().contains(PASSWORD));
    assertTrue(stream.script().contains("pg_dump -d qits_ststream -Fc"), stream.script());
    assertTrue(stream.script().contains("| pg_restore -d qits_ststream"), stream.script());
    // No extract, no ingest, no volume created, measured or removed.
    assertEquals(List.of(), containers.shots("extract"));
    assertEquals(List.of(), containers.shots("ingest"));
    assertEquals(List.of(), containers.createdVolumes());
    DatabaseContainers.OneShot space = containers.shots("space").get(0);
    assertNull(space.volume());
    assertFalse(space.script().contains(DatabaseScripts.VOLUME_DF_MARKER), space.script());
    // Both manifests were compared and kept.
    PdDatabaseMove row = movesOf("qits-ststream").get(0);
    assertEquals(PdDatabaseMoveState.SWITCHED, row.state);
    assertNotNull(row.sourceCounts);
    assertEquals(row.sourceCounts, row.targetCounts);
    assertNull(row.volumeFreeBytes, "no volume measured");
    assertNotNull(row.targetFreeBytes);
  }

  @Test
  void theShippedStreamDeadlineCoversTheLargestDatabaseAtTheSlowestMeasuredRate() {
    // qits-2747: qits_artifacts, about 19 GB, the largest database to move. The slowest move
    // measured, qits_mirror on 2026-11-28, ran at about 7.6 MB/s end to end (1.76 GB in 3m52s), so
    // 20 GB takes about 44 minutes. The stream must be given that with room to spare, because a
    // deadline that runs out aborts the move only after the whole outage.
    moves.streamForTest(true);
    serversRunningIn("st-d");
    claim("qits-stdeadline", "st-d", "db", "qits_stdeadline", "public");
    driver.scriptDeclaredReplicas("st-d-qits-stdeadline", 1);

    moves.beforeProvisioning(
        "qits-stdeadline", "st-d", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_stdeadline"));

    List<Duration> deadlines = containers.streamTimeouts();
    assertEquals(1, deadlines.size());
    Duration needed = Duration.ofSeconds(20_000_000_000L / 7_600_000L);
    assertTrue(
        deadlines.get(0).compareTo(needed.multipliedBy(2)) >= 0,
        "the stream's deadline " + deadlines.get(0) + " leaves less than twice " + needed);
  }

  @Test
  void aBrokenStreamAbortsLikeAFailedIngestAndLeavesTheSourceServing() {
    moves.streamForTest(true);
    serversRunningIn("st-b");
    claim("qits-stbroken", "st-b", "db", "qits_stbroken_old", "public");
    driver.scriptDeclaredReplicas("st-b-qits-stbroken", 1);
    containers.script(DatabaseContainers.STREAM, shot -> FakeDatabaseContainers.brokenStream());

    ResourceException aborted =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-stbroken",
                    "st-b",
                    null,
                    DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_stbroken")));

    assertTrue(aborted.getMessage().contains("the streamed copy"), aborted.getMessage());
    assertTrue(aborted.getMessage().contains("exit 3"), aborted.getMessage());
    assertTrue(aborted.getMessage().contains(DatabaseScripts.DUMP_FAILED), aborted.getMessage());
    // The claim stayed on the source...
    PdResource claim = claimOf("qits-stbroken", "st-b", "db");
    assertEquals("public", claim.server);
    assertEquals("qits_stbroken_old", claim.databaseName);
    // ...the half-restored target was dropped and the source re-opened...
    List<String> admin =
        containers.shots("admin").stream().map(DatabaseContainers.OneShot::script).toList();
    assertTrue(
        admin.stream().anyMatch(s -> s.contains("DROP DATABASE IF EXISTS qits_stbroken WITH (FORCE)")),
        admin.toString());
    assertTrue(
        admin.stream()
            .anyMatch(s -> s.contains("GRANT CONNECT ON DATABASE qits_stbroken_old TO qits_stbroken_old")),
        admin.toString());
    assertTrue(admin.stream().noneMatch(s -> s.contains("RENAME TO")), "nothing was renamed");
    // ...and the service came back up on it.
    List<String> calls = driver.calls();
    assertTrue(calls.contains("scale:st-b-qits-stbroken=0"), calls.toString());
    assertTrue(calls.contains("scale:st-b-qits-stbroken=1"), calls.toString());
    PdDatabaseMove move = movesOf("qits-stbroken").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, move.state);
    assertNull(move.targetCounts);
  }

  @Test
  void aStreamWhoseCountsDifferAbortsBeforeTheSwitch() {
    moves.streamForTest(true);
    serversRunningIn("st-c");
    claim("qits-stcount", "st-c", "db", "qits_stcount_old", "public");
    driver.scriptDeclaredReplicas("st-c-qits-stcount", 1);
    containers.script(
        DatabaseContainers.STREAM,
        shot ->
            FakeDatabaseContainers.streamed(
                FakeDatabaseContainers.MANIFEST, "public.items=2\npublic.flyway_schema_history=2"));

    ResourceException aborted =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-stcount",
                    "st-c",
                    null,
                    DeploymentDriver.Exposure.PRIVATE,
                    one("db", "qits_stcount")));

    assertTrue(aborted.getMessage().contains("3 rows on the source and 2"), aborted.getMessage());
    assertEquals("public", claimOf("qits-stcount", "st-c", "db").server);
    PdDatabaseMove move = movesOf("qits-stcount").get(0);
    assertEquals(PdDatabaseMoveState.ABORTED, move.state);
    assertNotNull(move.targetCounts, "the disagreeing manifest is kept for the reader");
    assertTrue(driver.calls().contains("scale:st-c-qits-stcount=1"), driver.calls().toString());
  }

  @Test
  void theArtifactsMoveFitsWhenStreamedAndIsRefusedOnlyWhenTheOneCopyDoesNot() {
    moves.streamForTest(true);
    serversRunningIn("st-d");
    claim("qits-stbig", "st-d", "db", "qits_stbig", "public");
    driver.scriptDeclaredReplicas("st-d-qits-stbig", 1);
    // The platform host: 31 GiB on disk, 150 GiB disk. Two copies would need 73.2 GiB; one needs
    // 1.1 × 31 + 5 = 39.1 GiB.
    containers.script("size", shot -> FakeDatabaseContainers.sized(31 * GIB));
    containers.script("space", shot -> FakeDatabaseContainers.dataOnly("/dev/sda1", 150 * GIB, 21 * GIB));

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-stbig", "st-d", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_stbig")));
    assertTrue(
        refused.getMessage().contains("21.0 GiB free where the copy needs 39.1 GiB"), refused.getMessage());
    assertEquals(List.of(), containers.shots(DatabaseContainers.STREAM), "refused before anything stopped");
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")));

    containers.reset();
    containers.script("size", shot -> FakeDatabaseContainers.sized(31 * GIB));
    containers.script("space", shot -> FakeDatabaseContainers.dataOnly("/dev/sda1", 150 * GIB, 40 * GIB));
    moves.beforeProvisioning(
        "qits-stbig", "st-d", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_stbig"));
    assertEquals("private", claimOf("qits-stbig", "st-d", "db").server);
    assertEquals(List.of(), containers.createdVolumes());
  }

  // --- adoption (qits-3244) ---------------------------------------------------------------------

  /**
   * {@code check} answering "exists" for {@code database} on the servers named by network ({@code
   * qits-net} public, {@code qits-private} private), and the defaults for every other check.
   */
  private void existsOn(String database, String... networks) {
    Set<String> on = Set.of(networks);
    containers.script(
        "check",
        shot -> {
          if (shot.script().contains(DatabaseScripts.ROLE_MARKER)) {
            return FakeDatabaseContainers.noRole();
          }
          if (shot.script().contains(DatabaseScripts.DESCRIBE_MARKER)) {
            return FakeDatabaseContainers.absent(shot.script());
          }
          boolean exists = shot.script().contains("'" + database + "'") && on.contains(shot.network());
          return new DatabaseContainers.Outcome(0, DatabaseScripts.EXISTS_MARKER + (exists ? "t" : "f") + "\n", false);
        });
  }

  private Optional<PdResource> findClaim(String application, String env, String name) {
    return QuarkusTransaction.requiringNew().call(() -> resources.findOne(application, env, name));
  }

  @Test
  void anUnclaimedPublicDatabaseOfAPrivateSeedAppIsAdoptedAndMovedRatherThanCreatedEmpty() {
    // The reproduction: a node provisioned before qits-3210 keeps qits_adseed on the public server,
    // the seed twin runs on it, and no claim exists. The first private deploy must move the data.
    serversRunningIn("ad-a");
    existsOn("qits_adseed", "qits-net");
    driver.scriptLiveEnvironment(
        "qits_ad-a-qits-adseed",
        List.of(
            "QITS_RESOURCE_DB_URL=jdbc:postgresql://ad-a-qits-oci-postgresql:5432/qits_adseed",
            "QITS_RESOURCE_DB_USERNAME=qits_adseed",
            "QITS_RESOURCE_DB_PASSWORD=the-seed-password"));

    List<ResourceProvisioning.Resolved> effective =
        moves.beforeProvisioning(
            "qits-adseed", "ad-a", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_adseed"));

    PdResource claim = claimOf("qits-adseed", "ad-a", "db");
    assertEquals("private", claim.server, "adopted on the public server, then moved");
    assertEquals("qits_adseed", claim.databaseName);
    assertEquals("the-seed-password", claim.password, "the role's real password, from the twin");
    assertEquals("qits_adseed", effective.get(0).database());
    PdDatabaseMove move = movesOf("qits-adseed").get(0);
    assertEquals(PdDatabaseMoveState.SWITCHED, move.state);
    assertEquals("public", move.sourceServer);
    assertEquals("private", move.targetServer);
    assertEquals("the-seed-password", containers.shots("ingest").get(0).secrets().get(DatabaseScripts.ROLE_PASSWORD));
    assertTrue(containers.shots("provision").isEmpty(), "a known password rotates nothing");
    // The first check asked the PUBLIC server whether the database was there.
    DatabaseContainers.OneShot asked = containers.shots("check").get(0);
    assertEquals("qits-net", asked.network());
    assertTrue(asked.script().contains("qits_adseed"), asked.script());
  }

  @Test
  void withoutALivePasswordTheAdoptedRoleIsRotatedToTheRecordedOne() {
    serversRunningIn("ad-b");
    existsOn("qits_adrot", "qits-net");

    moves.beforeProvisioning(
        "qits-adrot", "ad-b", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_adrot"));

    PdResource claim = claimOf("qits-adrot", "ad-b", "db");
    assertEquals("private", claim.server);
    List<DatabaseContainers.OneShot> provisions = containers.shots("provision");
    assertEquals(1, provisions.size(), containers.shots().toString());
    DatabaseContainers.OneShot rotate = provisions.get(0);
    assertEquals("qits-net", rotate.network(), "on the server the database lives on");
    assertEquals(claim.password, rotate.secrets().get(DatabaseScripts.ROLE_PASSWORD));
    assertTrue(rotate.script().contains("ALTER ROLE qits_adrot WITH LOGIN PASSWORD"), rotate.script());
    assertFalse(rotate.script().contains(claim.password));
  }

  @Test
  void aDatabaseAnotherClaimOwnsIsNeverAdopted() {
    serversRunningIn("ad-c");
    existsOn("qits_adowned", "qits-net");
    claim("qits-adother", "ad-c", "db", "qits_adowned", "public");

    moves.beforeProvisioning(
        "qits-adowned", "ad-c", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_adowned"));

    assertEquals(List.of(), containers.shots(), "nothing was even asked");
    assertTrue(findClaim("qits-adowned", "ad-c", "db").isEmpty());
    assertEquals(List.of(), movesOf("qits-adowned"));
  }

  @Test
  void anOtherServerThatCannotAnswerRefusesTheDeploymentBeforeAnythingStops() {
    serversRunningIn("ad-d");
    containers.script("check", shot -> new DatabaseContainers.Outcome(2, "connection refused", false));
    driver.scriptDeclaredReplicas("qits_ad-d-qits-adgone", 1);

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-adgone", "ad-d", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_adgone")));

    assertTrue(refused.getMessage().contains("could not ask the public postgres in ad-d"), refused.getMessage());
    assertTrue(refused.getMessage().contains("connection refused"), refused.getMessage());
    assertTrue(findClaim("qits-adgone", "ad-d", "db").isEmpty());
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")));
  }

  @Test
  void nothingIsAdoptedWhenEitherServerIsNotDeployedOrTheDatabaseIsAbsent() {
    // Only the public server runs: the rule's private server is missing, so no move could run.
    driver.scriptRunningImage("ad-e-qits-oci-postgresql", PUBLIC_IMAGE);
    existsOn("qits_adnone", "qits-net");
    moves.beforeProvisioning(
        "qits-adnone", "ad-e", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_adnone"));
    assertEquals(List.of(), containers.shots());
    assertTrue(findClaim("qits-adnone", "ad-e", "db").isEmpty());

    // A public app with no private server: nothing to adopt from.
    moves.beforeProvisioning(
        "qits-adnone", "ad-e", null, DeploymentDriver.Exposure.PUBLIC, one("db", "qits_adnone"));
    assertEquals(List.of(), containers.shots());

    // Both running and the database absent on the other server: one check, nothing recorded.
    serversRunningIn("ad-e");
    existsOn("qits_adnone");
    moves.beforeProvisioning(
        "qits-adnone", "ad-e", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_adnone"));
    assertEquals(1, containers.shots("check").size());
    assertTrue(findClaim("qits-adnone", "ad-e", "db").isEmpty());
  }

  @Test
  void aRefusedAdoptionMoveRecordsNoClaim() {
    // The database is on both servers with no claim: the move's own refusal stops it, and the
    // registry is left exactly as it was.
    serversRunningIn("ad-f");
    existsOn("qits_adboth", "qits-net", "qits-private");

    ResourceException refused =
        assertThrows(
            ResourceException.class,
            () ->
                moves.beforeProvisioning(
                    "qits-adboth", "ad-f", null, DeploymentDriver.Exposure.PRIVATE, one("db", "qits_adboth")));

    assertTrue(refused.getMessage().contains("already exists there"), refused.getMessage());
    assertTrue(findClaim("qits-adboth", "ad-f", "db").isEmpty());
    assertTrue(containers.shots("provision").isEmpty());
    assertTrue(driver.calls().stream().noneMatch(call -> call.startsWith("scale:")));
  }
}
