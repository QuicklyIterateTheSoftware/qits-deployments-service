package eu.wohlben.qits.deployments.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.deployments.testdb.EmbeddedPg;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The whole service as it is <b>packaged</b> — the fast-jar under {@code mvn verify
 * -DskipITs=false}, the GraalVM binary under {@code mvn verify -Dnative}. The assertions are chosen
 * for what a native build can silently lose rather than for API coverage (that is the
 * {@code @QuarkusTest} suite's job):
 *
 * <ul>
 *   <li>the routes are where the config says — {@code quarkus.rest.path} and {@code
 *       quarkus.http.non-application-root-path} are build-time settings baked into the artifact;
 *   <li>the shipped datasource <b>expression</b> resolves and connects, and {@code
 *       db/platformdeployments/migration/} survived as a resource — migrations are loaded by
 *       scanning a classpath location, exactly the shape native-image drops, and the claim reaches
 *       every table the component has, since one request writes the topology and another writes a
 *       deployment row;
 *   <li>both domains round-trip through Hibernate/Panache in the packaged process, in one
 *       transaction each. That is a claim the ancestors could not make: a deployment row and the
 *       topology it names lived in two databases behind an HTTP call.
 * </ul>
 *
 * <p><b>The segment moved to {@code /deployments} on 2026-09-26, and the retired one is a
 * 404.</b> {@code /platform-deployments} was rewritten onto the live prefix for one release by an
 * {@code api/LegacyPrefixReroute} filter; that class is gone. {@code quarkus.rest.path} and {@code
 * quarkus.http.non-application-root-path} are build-time settings baked into the artifact, so
 * nothing else here can check them.
 *
 * <p>No deployment is driven here: that needs a swarm, and the packaged process carries the real
 * {@link eu.wohlben.qits.deployments.swarmhost.SwarmDeploymentDriver}. The container
 * runtime is pointed at a binary that does not exist, which exercises the best-effort seam (an
 * environment must exist even when docker is unreachable) and keeps this IT free of host side
 * effects.
 */
@QuarkusIntegrationTest
@TestProfile(PdPackagedSurfaceIT.PackagedWithIdp.class)
public class PdPackagedSurfaceIT {

  private static final String SEGMENT = "/deployments";

  /** The retired spelling. Nothing serves it; a path under it is a 404. */
  private static final String LEGACY_SEGMENT = "/platform-deployments";

  /**
   * Hands the launched artifact its databases the way a deployment does — as the generic resource
   * triples, not as the datasource keys. The environments jar ships {@code
   * jdbc.url=${QITS_RESOURCE_DB_URL}} and its two siblings and the qits-eventstream jar ships the
   * same three over {@code QITS_RESOURCE_EVENTSTREAM_*}, so supplying the variables leaves the
   * <b>shipped</b> expressions themselves under test (the AUTO_SERVER lesson from qits-ci, applied
   * to what replaced that URL). Expression expansion reads the whole config, and these overrides
   * reach the launched process as system properties, so the same six names resolve.
   *
   * <p><b>Both are mandatory, which is itself the claim.</b> Neither jar's expressions have a
   * default behind them, so a packaged process missing either triple dies at Flyway naming what is
   * absent rather than opening a store nobody meant — and this IT is the only place that boots the
   * shipped artifact and would find out.
   *
   * <p>The databases are an embedded postgres this JVM starts. <b>Their urls travel through system
   * properties rather than static fields</b>: a test profile is instantiated in more than one
   * classloader, so a field written by one copy is not the field the other reads, while the process
   * has exactly one property table.
   */
  public static class PackagedUnderTarget implements QuarkusTestProfile {

    /** Where the urls are parked for whichever copy of this class is asked second. */
    private static final String URL_PROPERTY = "qits.test.packaged-it.db-url";

    private static final String EVENTSTREAM_URL_PROPERTY =
        "qits.test.packaged-it.eventstream-url";

    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "QITS_RESOURCE_DB_URL", databaseUrl(URL_PROPERTY, "pd_packaged_it"),
          "QITS_RESOURCE_DB_USERNAME", EmbeddedPg.USER,
          "QITS_RESOURCE_DB_PASSWORD", EmbeddedPg.PASSWORD,
          // The bus client's store, and this IT is where its shipped expressions are exercised
          // too. It is not optional: the jar's three keys have no defaults, so a packaged process
          // started without this triple dies at Flyway naming what is missing — which is the
          // refuse-to-boot stance, and the reason .config/qits/deployments.yml declares the
          // resource. Dark or not, the datasource opens and migrates.
          "QITS_RESOURCE_EVENTSTREAM_URL",
              databaseUrl(EVENTSTREAM_URL_PROPERTY, "pd_eventstream_packaged_it"),
          "QITS_RESOURCE_EVENTSTREAM_USERNAME", EmbeddedPg.USER,
          "QITS_RESOURCE_EVENTSTREAM_PASSWORD", EmbeddedPg.PASSWORD,
          // No docker on purpose: every driver call must degrade to a warning, never a failure.
          "qits.deployments.container-runtime", "docker-absent-for-this-it",
          // The packaged process runs the PROD profile, where the machine-token gate now ships ON
          // (the live value, qits-765). This IT's posture is gate-off — PackagedWithIdp turns the
          // tenant on against a mock idp without it — so it is stated here rather than inherited.
          // StoryProfile below is the gate-on twin and sets the key the other way.
          "qits.auth.machine.required", "false",
          // The platform's domain, which the prod profile's peer addresses are expressions over
          // (https://<host>.qits.${QITS_DOMAIN}, epic qits-428) and which has no default there: a
          // packaged process without it refuses to start naming the key.
          "QITS_DOMAIN", "dev.localhost:8080",
          // The packaged process is the prod profile, where qits-trust-core polls qits-certificates
          // at https://certificates.qits.${QITS_DOMAIN} (qits-2633): dark here, like %test.
          "qits.trust.enabled", "false");
    }

    /**
     * The parking trick itself, {@code protected} so a subclass in another package can reuse it
     * rather than copy it.
     *
     * <p>{@code stories.support.StoryProfile} needs databases of its OWN — the story catalogue
     * writes tiers, services and deployment rows, and sharing a database with this IT would make
     * each suite's assertions depend on whether the other ran. What it must not have of its own is a
     * second copy of the two-classloader workaround, which is the thing that is easy to get subtly
     * wrong; so the names are the subclass's and the mechanism stays here.
     */
    protected static synchronized String databaseUrl(String property, String database) {
      String recorded = System.getProperty(property);
      if (recorded != null) {
        return recorded;
      }
      // localhost resolves for the launched process too — it is a child of this JVM on this host.
      String url = EmbeddedPg.url(database);
      System.setProperty(property, url);
      return url;
    }
  }

  @Test
  public void theBareSegmentIsA404() {
    given().when().get(SEGMENT).then().statusCode(404);
    given().when().get(SEGMENT + "/").then().statusCode(404);
  }

  @Test
  public void aPathUnderTheRetiredPrefixIsA404() {
    for (String path :
        List.of(
            LEGACY_SEGMENT + "/api/environments",
            LEGACY_SEGMENT + "/api/nope",
            LEGACY_SEGMENT + "/q/health/ready")) {
      given().when().get(path).then().statusCode(404);
    }
  }

  @Test
  public void aMistypedMachinePathIsA404() {
    // qits-ci's intake swallows delivery failures at debug, so a mistyped path must be a plain 404.
    given().when().get(SEGMENT + "/api/nope").then().statusCode(404);
    given().when().get(SEGMENT + "/q/health/nope").then().statusCode(404);
  }

  @Test
  public void theReadinessEndpointIsWhereTheDeploymentLooksForIt() {
    // The path this component's own health gate curls for a peer, at the address the deployment
    // convention assumes — under quarkus.http.non-application-root-path, not the rest path. It is
    // also the path the health-path convention derives for this very service's name, which is what
    // makes a self-deployment gate on something that exists.
    given()
        .when()
        .get(SEGMENT + "/q/health/ready")
        .then()
        .statusCode(200)
        .body("status", org.hamcrest.Matchers.equalTo("UP"));
  }

  @Test
  public void theApiDocumentAndItsUiAreServedUnderTheGatewaySegment() {
    // Both live under quarkus.http.non-application-root-path, which sits OUTSIDE quarkus.rest.path
    // and carries the segment on its own; at / they would be unreachable through qits-gateway.
    given().when().get(SEGMENT + "/q/openapi").then().statusCode(200);
    given().when().get(SEGMENT + "/q/swagger-ui/").then().statusCode(200);
  }

  /**
   * {@link PackagedUnderTarget} with the shipped OIDC tenant on against a {@link MockIdp}, so every
   * caller's bearer is validated the way a deployment validates it. The machine gate stays off: this
   * IT is about the surface, and {@code StoryProfile} is where the gate is under test.
   */
  public static class PackagedWithIdp extends PackagedUnderTarget {

    @Override
    public Map<String, String> getConfigOverrides() {
      MockIdp idp = MockIdp.ensureStarted();
      Map<String, String> overrides = new java.util.LinkedHashMap<>(super.getConfigOverrides());
      overrides.put("quarkus.oidc.tenant-enabled", "true");
      overrides.put("quarkus.oidc.auth-server-url", idp.baseUrl());
      return Map.copyOf(overrides);
    }
  }

  /**
   * The identity a call on this surface has to carry: a bearer this run's idp minted.
   *
   * <p>Every endpoint here carries a {@code @RolesAllowed} and has done since the surface was
   * closed, so an anonymous request is a 401 whatever else is right about the artifact. The
   * forward-auth pair qits-auth-core read leaves it with qits-1338 (epic qits-543, qits-1362), so a
   * caller presents a bearer the shipped tenant validates ({@link PackagedWithIdp}), for a machine
   * as for a signed-in person.
   *
   * <p><b>Nothing here is a claim about authorization</b> — the three doors and the fact that the
   * two role sets do not overlap are {@code MachineGuardEnforcedTest}'s and {@code
   * stories.refusals.AccessRefusalIT}'s, both of which run with the gate ON and real tokens. What
   * this IT needs is to get past the annotation so it can assert what it is actually about: the
   * baked-in route prefixes, the shipped datasource expressions and the migrations. So each call
   * states the ONE role its own door names — never both at once, which would be a caller the
   * platform does not have.
   */
  private static RequestSpecification as(String role) {
    return given()
        .header(
            "Authorization",
            "Bearer "
                + MockIdp.attach()
                    .token()
                    .subject("packaged-surface-it")
                    .audience("qits-platform")
                    .groups(role)
                    .mint());
  }

  /** {@code given()} carrying the machine role the writes and the intake name. */
  private static RequestSpecification machine() {
    return as("qits:system");
  }

  /** …and the person's role every read of this surface names. */
  private static RequestSpecification person() {
    return as("qits:admin");
  }

  @Test
  public void thePublicClaimTableIsServedAndReadBack() {
    // Release 2026.1206.234738 answered 500 here on every call in the binary while every JVM test
    // was green: the table hash and the stored body go through a plain ObjectMapper, so the records
    // it binds must be in ApiWireReflection. The first call builds, hashes and stores the table;
    // the second reads the stored body back and compares hashes; the third is the ETag path.
    String version =
        machine()
            .when()
            .get(SEGMENT + "/api/public-claims")
            .then()
            .statusCode(200)
            .body("claims", org.hamcrest.Matchers.empty())
            .body("refused", org.hamcrest.Matchers.empty())
            .extract()
            .header("ETag");
    machine()
        .when()
        .get(SEGMENT + "/api/public-claims")
        .then()
        .statusCode(200)
        .header("ETag", version)
        .body("version", org.hamcrest.Matchers.notNullValue());
    machine()
        .header("If-None-Match", version)
        .when()
        .get(SEGMENT + "/api/public-claims")
        .then()
        .statusCode(304);
  }

  @Test
  public void theResolverDriftReportIsServed() {
    // A new response record (qits-3256): it is serialized by the build-time Jackson analysis only
    // when ApiWireReflection names it. No docker here, so the report lists no service and says why.
    person()
        .when()
        .get(SEGMENT + "/api/resolver-drift")
        .then()
        .statusCode(200)
        .body("services", org.hamcrest.Matchers.empty())
        .body("why", org.hamcrest.Matchers.containsString("could not list"))
        .body("resolverApplications", org.hamcrest.Matchers.notNullValue());
  }

  @Test
  public void theReleaseIntakeIsAtTheAddressAReplayPostsTo() {
    // The manual door is fire-and-forget: a wrong path raises no error on either side and
    // deployments simply never happen, so the address is asserted from the artifact. An empty body
    // must reach @Valid — a 400 proves the resource, not the router's 404.
    machine()
        .contentType(ContentType.JSON)
        .body("{}")
        .when()
        .post(SEGMENT + "/api/events/software-released")
        .then()
        .statusCode(400);
  }

  @Test
  public void bothDomainsRoundTripAgainstTheShippedSchema() {
    // One request writes the topology (pd_environment, pd_service, pd_service_link) and the next
    // writes execution history (pd_deployment) — so a migration that did not make it into the
    // artifact shows up here, whichever table it was for.
    String environmentId =
        machine()
            .contentType(ContentType.JSON)
            // The entry tier: a release lands in the designated platform environment.
            .body(Map.of("name", "packaged-env", "platform", true))
            .when()
            .post(SEGMENT + "/api/environments")
            .then()
            .statusCode(201)
            .extract()
            .path("environment.id");

    person()
        .when()
        .get(SEGMENT + "/api/environments")
        .then()
        .statusCode(200)
        .body("environments.name", org.hamcrest.Matchers.hasItem("packaged-env"));

    // This process has no git host, so the spec read fails and resolution falls back to what the
    // catalogue already holds — the only path that reaches a deployment row here, and one that
    // needs the topology and the history in one transaction.
    machine()
        .contentType(ContentType.JSON)
        .body(
            Map.of(
                "deploymentTarget", "ENVIRONMENT",
                "availableOnEnv", false,
                "environmentIds", List.of(environmentId)))
        .when()
        .put(SEGMENT + "/api/services/packaged-repo")
        .then()
        .statusCode(201);

    machine()
        .contentType(ContentType.JSON)
        .body(
            Map.of(
                "runId", "6f31a0c4-1c2b-4f7a-9b03-2ee45c1f8d61",
                "repoId", "packaged-repo",
                "version", "2026.903.193059"))
        .when()
        .post(SEGMENT + "/api/events/software-released")
        .then()
        .statusCode(202);

    // The whole event runs on the worker, registration included, so the row appears a moment after
    // the 202 rather than during it.
    long deadline = System.currentTimeMillis() + 30_000;
    String runId = null;
    while (runId == null && System.currentTimeMillis() < deadline) {
      runId =
          person()
              .when()
              .get(SEGMENT + "/api/deployments?environmentId=" + environmentId)
              .then()
              .statusCode(200)
              .extract()
              .path("deployments[0].runId");
      if (runId == null) {
        try {
          Thread.sleep(100);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }
    assertEquals("6f31a0c4-1c2b-4f7a-9b03-2ee45c1f8d61", runId);
  }
}
