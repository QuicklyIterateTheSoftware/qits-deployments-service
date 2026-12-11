package eu.wohlben.qits.deployments.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

import eu.wohlben.qits.deployments.deployments.control.DeployService;
import eu.wohlben.qits.deployments.deployments.control.DeploymentSpecParser;
import eu.wohlben.qits.deployments.deployments.control.FakeDeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.FakeSpecSource;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdOwedRelease;
import eu.wohlben.qits.id.Ids;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /deployments/api/repositories/{repositoryName}/active} (qits-3743): verifies that a
 * repository's active deployments and pending deployment requests are reported accurately across
 * live, in-flight, retired/decommissioned, custom {@code application:} overrides, and held-request
 * states, and that {@code qits:system} is admitted.
 */
@QuarkusTest
public class PdRepositoryActiveApiTest {

  private static final String BASE = "/deployments/api";
  private static final String V1 = "2026.1201.100000";
  private static final String V2 = "2026.1201.110000";

  @Inject FakeDeploymentDriver driver;
  @Inject FakeSpecSource specs;
  @Inject DeployService deployService;

  @BeforeEach
  void reset() {
    driver.reset();
    specs.reset();
  }

  @Test
  public void repositoryWithNoDeploymentsIsNotActive() {
    String repo = "repo-never-deployed-" + shortToken();

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(BASE + "/repositories/" + repo + "/active")
        .then()
        .statusCode(200)
        .body("repository", equalTo(repo))
        .body("active", equalTo(false))
        .body("applications", empty())
        .body("pendingRequests", empty());
  }

  @Test
  public void repositoryWithActiveDeploymentReportsApplicationEnvironmentAndStatus() {
    String token = shortToken();
    String envName = "act-live-" + token;
    String repo = "repo-active-" + token;
    createEnvironment(envName);

    announceAndSettle(Map.of("repoId", repo, "repoName", repo, "version", V1));

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(BASE + "/repositories/" + repo + "/active")
        .then()
        .statusCode(200)
        .body("repository", equalTo(repo))
        .body("active", equalTo(true))
        .body("applications", hasSize(1))
        .body("applications[0].applicationName", equalTo(repo))
        .body("applications[0].environmentName", equalTo(envName))
        .body("applications[0].status", equalTo("ACTIVE"))
        .body("pendingRequests", empty());
  }

  @Test
  public void repositoryWhoseDeploymentIsRetiredToDecommissionedIsNotActive() {
    String token = shortToken();
    String envName = "act-retired-" + token;
    String repo = "repo-retired-" + token;
    String envId = createEnvironment(envName);

    announceAndSettle(Map.of("repoId", repo, "repoName", repo, "version", V1));

    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .post(BASE + "/applications/" + envId + ":" + repo + "/retire")
        .then()
        .statusCode(202);
    awaitIdle();

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(BASE + "/repositories/" + repo + "/active")
        .then()
        .statusCode(200)
        .body("repository", equalTo(repo))
        .body("active", equalTo(false))
        .body("applications", empty())
        .body("pendingRequests", empty());
  }

  @Test
  public void repositoryWithQueuedOrStartingOrSpecUnreadableOrScaledToZeroDeploymentIsActive() {
    String token = shortToken();
    String envName = "act-states-" + token;
    String envId = createEnvironment(envName);

    for (PdDeploymentStatus status :
        new PdDeploymentStatus[] {
          PdDeploymentStatus.QUEUED,
          PdDeploymentStatus.STARTING,
          PdDeploymentStatus.SPEC_UNREADABLE,
          PdDeploymentStatus.SCALED_TO_ZERO
        }) {
      String repo = "repo-" + status.name().toLowerCase().replace('_', '-') + "-" + token;
      insertDeployment(repo, envId, status);

      given()
          .header("Authorization", SuiteBearers.platform())
          .when()
          .get(BASE + "/repositories/" + repo + "/active")
          .then()
          .statusCode(200)
          .body("repository", equalTo(repo))
          .body("active", equalTo(true))
          .body("applications", hasSize(1))
          .body("applications[0].applicationName", equalTo(repo))
          .body("applications[0].environmentName", equalTo(envName))
          .body("applications[0].status", equalTo(status.name()));
    }
  }

  @Test
  public void repositoryWithUnsettledHeldDeploymentRequestIsActive() {
    String token = shortToken();
    String envName = "act-held-" + token;
    String repo = "repo-held-" + token;
    createEnvironment(envName);

    announceAndSettle(
        Map.of(
            "repoId", repo,
            "repoName", repo,
            "version", V1,
            "deployHold", true,
            "releaseRequestQualifiedId", repo + "-rr-1"));

    String requestId =
        given()
            .header("Authorization", SuiteBearers.platform())
            .when()
            .get(BASE + "/repositories/" + repo + "/active")
            .then()
            .statusCode(200)
            .body("repository", equalTo(repo))
            .body("active", equalTo(true))
            .body("applications", empty())
            .body("pendingRequests", hasSize(1))
            .body("pendingRequests[0].id", notNullValue())
            .body("pendingRequests[0].applicationName", equalTo(repo))
            .body("pendingRequests[0].environmentName", equalTo(envName))
            .body("pendingRequests[0].status", equalTo("HELD"))
            .extract()
            .path("pendingRequests[0].id");

    // Once declined, the request is settled and the repository is no longer active.
    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .post(BASE + "/deployment-requests/" + requestId + "/decline")
        .then()
        .statusCode(200);

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(BASE + "/repositories/" + repo + "/active")
        .then()
        .statusCode(200)
        .body("active", equalTo(false))
        .body("applications", empty())
        .body("pendingRequests", empty());
  }

  @Test
  public void repositoryDeployingUnderDifferentApplicationNameIsResolvedViaOwedReleaseAndRequests() {
    String token = shortToken();
    String envName = "act-override-" + token;
    String repoId = UUID.randomUUID().toString();
    String repoName = "custom-repo-" + token;
    String appName = "custom-app-" + token;
    String envId = createEnvironment(envName);

    specs.script(
        repoName,
        DeploymentSpecParser.parse(
            "application: " + appName + "\n", "deployments.yml of " + repoName));
    announceAndSettle(
        Map.of(
            "repoId", repoId,
            "repoName", repoName,
            "version", V1));

    // Also verify a repository linked ONLY through pd_owed_release resolves its application name.
    String owedOnlyRepo = "owed-repo-" + token;
    String owedOnlyApp = "owed-app-" + token;
    insertOwedRelease(owedOnlyRepo, owedOnlyApp);
    insertDeployment(owedOnlyApp, envId, PdDeploymentStatus.ACTIVE);

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(BASE + "/repositories/" + repoName + "/active")
        .then()
        .statusCode(200)
        .body("repository", equalTo(repoName))
        .body("active", equalTo(true))
        .body("applications", hasSize(1))
        .body("applications[0].applicationName", equalTo(appName))
        .body("applications[0].environmentName", equalTo(envName))
        .body("applications[0].status", equalTo("ACTIVE"));

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(BASE + "/repositories/" + owedOnlyRepo + "/active")
        .then()
        .statusCode(200)
        .body("repository", equalTo(owedOnlyRepo))
        .body("active", equalTo(true))
        .body("applications", hasSize(1))
        .body("applications[0].applicationName", equalTo(owedOnlyApp))
        .body("applications[0].environmentName", equalTo(envName))
        .body("applications[0].status", equalTo("ACTIVE"));
  }

  @Test
  public void failedAttemptAfterActiveDeploymentStillReportsActive() {
    String token = shortToken();
    String envName = "act-failed-after-" + token;
    String repo = "repo-failed-after-" + token;
    String envId = createEnvironment(envName);

    insertDeployment(repo, envId, PdDeploymentStatus.ACTIVE);
    insertDeployment(repo, envId, PdDeploymentStatus.FAILED);

    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(BASE + "/repositories/" + repo + "/active")
        .then()
        .statusCode(200)
        .body("active", equalTo(true))
        .body("applications", hasSize(1))
        .body("applications[0].applicationName", equalTo(repo))
        .body("applications[0].environmentName", equalTo(envName))
        .body("applications[0].status", equalTo("ACTIVE"));
  }

  @Test
  public void allPermittedRolesMayReadRepositoryActiveStatus() {
    String repo = "repo-roles-" + shortToken();
    for (String role :
        new String[] {
          "qits:system",
          "qits:admin",
          "qits:admin-agent",
          "qits:desk-admin",
          "qits:desk",
          "qits:agent"
        }) {
      given()
          .header("Authorization", SuiteBearers.bearer("caller-" + role, role))
          .when()
          .get(BASE + "/repositories/" + repo + "/active")
          .then()
          .statusCode(200)
          .body("repository", equalTo(repo))
          .body("active", equalTo(false));
    }
  }

  private String createEnvironment(String name) {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("name", name, "platform", true))
        .when()
        .post(BASE + "/environments")
        .then()
        .statusCode(201)
        .extract()
        .path("environment.id");
  }

  private void announceAndSettle(Map<String, Object> body) {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(body)
        .when()
        .post(BASE + "/events/software-released")
        .then()
        .statusCode(202);
    awaitIdle();
  }

  private void awaitIdle() {
    try {
      deployService.awaitIdle();
    } catch (Exception e) {
      throw new AssertionError("worker did not go idle", e);
    }
  }

  private static void insertDeployment(
      String applicationName, String environmentId, PdDeploymentStatus status) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeployment row = new PdDeployment();
              row.id = Ids.newId().toString();
              row.applicationName = applicationName;
              row.environmentId = environmentId;
              row.version = V2;
              row.status = status;
              row.createdAt = Instant.now();
              row.persist();
            });
  }

  private static void insertOwedRelease(String repoName, String applicationName) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdOwedRelease row = new PdOwedRelease();
              row.id = Ids.newId().toString();
              row.eventId = Ids.newId().toString();
              row.applicationName = applicationName;
              row.version = V1;
              row.packageName = "qits/" + applicationName;
              row.repoId = Ids.newId().toString();
              row.repoName = repoName;
              row.acceptedAt = Instant.now();
              row.attempts = 1;
              row.settledAt = Instant.now();
              row.outcome = "DISCHARGED";
              row.persist();
            });
  }

  private static String shortToken() {
    return UUID.randomUUID().toString().substring(0, 8);
  }
}
