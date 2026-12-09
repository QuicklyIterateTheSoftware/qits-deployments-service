package eu.wohlben.qits.deployments.pacts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.artifactshost.ArtifactPurges;
import eu.wohlben.qits.deployments.artifactshost.HttpArtifactPurge;
import eu.wohlben.qits.deployments.deployments.control.ArtifactPurge;
import eu.wohlben.qits.deployments.deployments.control.IdpClientProvisioner;
import eu.wohlben.qits.deployments.deployments.control.RepositoryRef;
import eu.wohlben.qits.deployments.deployments.control.EdgeRouteClient;
import eu.wohlben.qits.deployments.deployments.control.EgressGrantClient;
import eu.wohlben.qits.deployments.deployments.control.ProjectDirectory;
import eu.wohlben.qits.deployments.deployments.control.SpecSource;
import eu.wohlben.qits.deployments.edgehost.EdgeRouteClients;
import eu.wohlben.qits.deployments.edgehost.HttpEdgeRouteClient;
import eu.wohlben.qits.deployments.egresshost.EgressGrantClients;
import eu.wohlben.qits.deployments.egresshost.HttpEgressGrantClient;
import eu.wohlben.qits.deployments.certificateshost.HttpPublicCertificateSource;
import eu.wohlben.qits.deployments.certificateshost.PublicCertificateSources;
import eu.wohlben.qits.deployments.deployments.control.PublicCertificateSource;
import eu.wohlben.qits.deployments.githost.GitHostSources;
import eu.wohlben.qits.deployments.githost.GitHostSpecSource;
import eu.wohlben.qits.deployments.githost.IdpGitHostBearer;
import eu.wohlben.qits.deployments.idphost.HttpIdpClientProvisioner;
import eu.wohlben.qits.deployments.idphost.IdpStub;
import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.deployments.projectshost.HttpHoldIssueDesk;
import eu.wohlben.qits.deployments.projectshost.HttpProjectDirectory;
import eu.wohlben.qits.deployments.deployments.control.HoldIssueDesk;
import eu.wohlben.qits.deployments.projectshost.ProjectDirectories;
import eu.wohlben.qits.certificates.client.CertificatesApi;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import io.quarkus.oidc.OidcConfigurationMetadata;
import io.quarkus.oidc.runtime.JsonWebKeySet;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * <b>Every JSON REST call qits-deployments-service makes to another qits service</b> (ticket
 * qits-1149), as {@code qits-pact-consumer} rows: one {@link ConsumerPact} per provider, and for
 * each row the call this repository's real client makes against the pact mock server.
 *
 * <ul>
 *   <li>{@link #IDP} — {@code HttpIdpClientProvisioner}'s four service-client calls, the two
 *       reads quarkus-oidc makes at startup (the discovery document and the JWKS), and the
 *       client-credentials mint quarkus-oidc-client makes for {@code IdpGitHostBearer} (qits-1331);
 *   <li>{@link #GITHOST} — {@code GitHostSpecSource}'s blob reads of {@code deployments.yml}:
 *       name-addressed when the release carries the name pair, id-addressed when it does not, with
 *       no fallback between them (qits-883), each presenting this service's own bearer; and {@code
 *       HttpProjectDirectory}'s reads of each project's wrapper and a repository's name, for the
 *       projects' egress grants (qits-2659, from the githost since qits-3387);
 *   <li>{@link #ARTIFACTS} — {@code HttpArtifactPurge}'s purge of a decommissioned application's
 *       published artifacts (qits-1941);
 *   <li>{@link #EDGE} — {@code HttpEdgeRouteClient}'s push of a route table to an edge, its read
 *       of the version the edge holds (epic qits-2174) and its check of a table before a
 *       deployment's apply (qits-3186);
 *   <li>{@link #EGRESS} — {@code HttpEgressGrantClient}'s push of the egress grant table to
 *       qits-egress and its read of the version qits-egress holds (epic qits-2523);
 *   <li>{@link #CERTIFICATES} — {@code HttpPublicCertificateSource}'s read of the public
 *       certificate a {@code tls: wildcard} deployment is handed (qits-3258);
 *   <li>{@link #PROJECTS} — {@code HttpProjectDirectory}'s read of the projects, for the projects'
 *       egress grants (qits-2659), and {@code HttpHoldIssueDesk}'s release request read and issue
 *       writes (qits-2803).
 * </ul>
 *
 * <p>The bus library qits-eventstream owns its catch-up and publish pact, so no events row is here.
 * qits-configuration's contract (the resolved read and the declaration POST) went with that
 * service (qits-1393); the token mint that authorised it came back for the git host (qits-1331).
 */
public final class Contracts {

  private Contracts() {}

  /** The consumer, as every pact names it: this repository. */
  public static final String CONSUMER = "qits-deployments-service";

  /**
   * One row and the call that proves the client asks and understands it.
   *
   * @param client the class under {@code service/src/main/java} that makes the call, or null for a
   *     call the framework makes (quarkus-oidc's tenant reads); {@code ClientCallGuardTest} holds
   *     every public method of every client class to a row
   * @param method the public method of {@code client} that makes it
   * @param alongside rows the same call goes on to make against the same mock server, for a call
   *     that makes more than one request for one answer
   * @param call null for a row whose client exists only inside the application — the token mint,
   *     whose test is {@code IdpTokenMintPactTest}, a {@code @QuarkusTest} of its own
   */
  public record Check(
      GoldenInteraction row,
      Class<?> client,
      String method,
      List<GoldenInteraction> alongside,
      ConsumerPact.Call call) {

    static Check of(Class<?> client, String method, GoldenInteraction row, ConsumerPact.Call call) {
      return new Check(row, client, method, List.of(), call);
    }

    static Check framework(GoldenInteraction row, ConsumerPact.Call call) {
      return new Check(row, null, "quarkus-oidc tenant", List.of(), call);
    }

    /** A call qits-certificates-client makes for the service's TLS listener (qits-3258). */
    static Check library(GoldenInteraction row, ConsumerPact.Call call) {
      return new Check(row, null, "qits-certificates-client holder", List.of(), call);
    }

    /** A call qits-ingress-core's gate makes; {@code IngressIdpPactTest} runs it with IdpCalls. */
    static Check gate(GoldenInteraction row) {
      return new Check(row, null, GATE, List.of(), null);
    }

    Check then(GoldenInteraction next) {
      List<GoldenInteraction> all = new java.util.ArrayList<>(alongside);
      all.add(next);
      return new Check(row, client, method, all, call);
    }

    /** Every row this check's call makes, in the order it makes them. */
    public List<GoldenInteraction> rows() {
      List<GoldenInteraction> all = new java.util.ArrayList<>(List.of(row));
      all.addAll(alongside);
      return all;
    }
  }

  /** One provider's pact and the call for each of its rows. */
  public record Contract(ConsumerPact pact, List<Check> checks) {

    static Contract of(GoldenMasters masters, Check... checks) {
      List<Check> all = List.of(checks);
      // distinct: two client methods may make one recorded request (the spec read and the egress
      // declaration's read are the same blob GET, epic qits-2523), and a pact holds a row once.
      List<GoldenInteraction> rows = all.stream().map(Check::row).distinct().toList();
      for (Check check : all) {
        if (!rows.containsAll(check.alongside())) {
          throw new IllegalArgumentException(
              check.row().description() + " goes on to a row no check of its own holds");
        }
      }
      return new Contract(ConsumerPact.of(CONSUMER, masters, rows), all);
    }
  }

  // --- qits-idp --------------------------------------------------------------------------------

  static final GoldenMasters IDP_MASTERS = GoldenMasters.of("qits-idp-service", "qits-idp");

  static final String A_DATABASE_SERVICE_CLIENT = "a database service client";
  static final String NO_SERVICE_CLIENT = "no service client with the given id";
  static final String A_PUBLISHED_SIGNING_KEY = "a published signing key";

  static final String A_PEER_CALLER = "a service client calling its peers";

  /** The {@code qits} oidc client's token request: Basic client auth, the platform audience. */
  static final GoldenInteraction TOKEN_MINT =
      GoldenInteraction.of(Trigger.event("SoftwareRelease"), A_PEER_CALLER, "issueToken")
          .header("Authorization", "{authorization}")
          .consumes("access_token", "expires_in");

  /** The discovery read, whose {@code issuer} the pact binds by value: see {@link PactFileTest}. */
  static final GoldenInteraction DISCOVERY =
      GoldenInteraction.of(
              Trigger.event("StartupEvent"), A_PUBLISHED_SIGNING_KEY, "getOpenIdConfiguration")
          .consumes("issuer", "jwks_uri", "token_endpoint");

  // --- qits-ingress-core's gate (qits-3260), made only with tls: wildcard -----------------------

  /** The {@link Check#method} of the gate's rows. */
  static final String GATE = "qits-ingress-core gate";

  /** A caller's Basic client id and secret, relayed verbatim to {@code POST /idp/token}. */
  static final GoldenInteraction GATE_GRANT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a Basic client id and secret)"),
              "a service client with the system role",
              "issueToken")
          .header("Authorization", "{authorization}")
          .consumes("access_token");

  /** A {@code qits_tok_} value, asked about with this service's own client. */
  static final GoldenInteraction GATE_INTROSPECT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a qits_tok_ value)"),
              "a commissioned token",
              "introspectToken")
          .header("Authorization", "{authorization}")
          .consumes("accessToken", "expiresIn");

  /** idp's refusal of a deleted token: only the status is read. */
  static final GoldenInteraction GATE_INTROSPECT_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a deleted qits_tok_ value)"),
              "a commissioned token that was deleted",
              "introspectToken")
          .header("Authorization", "{authorization}");

  /** A browser's {@code qits-session} cookie on a session path (swagger-ui, the API document). */
  static final GoldenInteraction GATE_SESSION =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (a session cookie)"),
              "a signed-in person",
              "introspectSession")
          .header("Authorization", "{authorization}")
          .consumes("userId", "expiresAt");

  /** idp's answer for a session it does not know: only the status is read. */
  static final GoldenInteraction GATE_SESSION_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (an unknown cookie)"),
              "no session with the given token",
              "introspectSession")
          .header("Authorization", "{authorization}");

  /** The adapter, presenting the caller the state's {@code authorization} param names. */
  private static IdpClientProvisioner idp(String url, Map<String, String> params) {
    String basic = params.get("authorization").substring("Basic ".length());
    String[] pair = new String(Base64.getDecoder().decode(basic), StandardCharsets.UTF_8).split(":", 2);
    return IdpStub.adapterAt(url + "/idp/api/service-clients", pair[0], pair[1]);
  }

  private static GoldenInteraction serviceClients(String state, String operationId) {
    return GoldenInteraction.of(Trigger.event("SoftwareRelease"), state, operationId)
        .header("Authorization", "{authorization}");
  }

  private static String get(String url) throws Exception {
    HttpResponse<String> answer =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create(url)).header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(200, answer.statusCode(), url);
    return answer.body();
  }

  public static final Contract IDP =
      Contract.of(
          IDP_MASTERS,
          Check.of(
              HttpIdpClientProvisioner.class,
              "databaseClientPresent",
              serviceClients(A_DATABASE_SERVICE_CLIENT, "getServiceClient").consumes("source"),
              (url, recorded) ->
                  assertTrue(idp(url, recorded.params()).databaseClientPresent(recorded.params().get("clientId")))),
          Check.of(
              HttpIdpClientProvisioner.class,
              "databaseClientPresent",
              serviceClients(NO_SERVICE_CLIENT, "getServiceClient"),
              (url, recorded) ->
                  assertFalse(idp(url, recorded.params()).databaseClientPresent(recorded.params().get("clientId")))),
          Check.of(
              HttpIdpClientProvisioner.class,
              "create",
              serviceClients(NO_SERVICE_CLIENT, "createServiceClient").consumes("secret"),
              (url, recorded) ->
                  assertTrue(idp(url, recorded.params()).create(recorded.params().get("clientId")).ok())),
          Check.of(
              HttpIdpClientProvisioner.class,
              "create",
              serviceClients(A_DATABASE_SERVICE_CLIENT, "createServiceClient"),
              (url, recorded) ->
                  assertTrue(idp(url, recorded.params()).create(recorded.params().get("clientId")).conflict())),
          Check.of(
              HttpIdpClientProvisioner.class,
              "rotate",
              serviceClients(A_DATABASE_SERVICE_CLIENT, "rotateServiceClientSecret").consumes("secret"),
              (url, recorded) ->
                  assertTrue(idp(url, recorded.params()).rotate(recorded.params().get("clientId")).ok())),
          Check.of(
              HttpIdpClientProvisioner.class,
              "rotate",
              serviceClients(NO_SERVICE_CLIENT, "rotateServiceClientSecret"),
              (url, recorded) ->
                  assertFalse(idp(url, recorded.params()).rotate(recorded.params().get("clientId")).ok())),
          // The retirement's delete reads the status alone: 2xx (and 404) is done.
          Check.of(
              HttpIdpClientProvisioner.class,
              "delete",
              serviceClients(A_DATABASE_SERVICE_CLIENT, "deleteServiceClient"),
              (url, recorded) ->
                  assertTrue(idp(url, recorded.params()).delete(recorded.params().get("clientId")).ok())),
          // quarkus-oidc reads the discovery document at startup, as quarkus-oidc parses it.
          Check.framework(
              DISCOVERY,
              (url, recorded) -> {
                OidcConfigurationMetadata metadata =
                    new OidcConfigurationMetadata(new JsonObject(get(url + recorded.path())));
                assertEquals(
                    IDP_MASTERS.json(A_PUBLISHED_SIGNING_KEY, "getOpenIdConfiguration").path("issuer").asText(),
                    metadata.getIssuer());
                assertNotNull(metadata.getJsonWebKeySetUri());
                assertNotNull(metadata.getTokenUri());
              }),
          // ...then the keys at the jwks_uri it names, and finds the signing key by kid.
          Check.framework(
              GoldenInteraction.of(Trigger.event("StartupEvent"), A_PUBLISHED_SIGNING_KEY, "getJwks")
                  .consumes(
                      "keys[].kid", "keys[].kty", "keys[].n", "keys[].e", "keys[].alg", "keys[].use"),
              (url, recorded) -> {
                JsonWebKeySet keys = new JsonWebKeySet(get(url + recorded.path()));
                assertNotNull(keys.getKeyWithId(recorded.params().get("kid")), "the state's signing key");
              }),
          // quarkus-oidc-client's client-credentials grant, the bearer GitHostSpecSource presents to
          // qits-githost (qits-1331). Its client exists only inside the application, so
          // IdpTokenMintPactTest runs it.
          new Check(TOKEN_MINT, IdpGitHostBearer.class, "token", List.of(), null),
          Check.gate(GATE_GRANT),
          Check.gate(GATE_INTROSPECT),
          Check.gate(GATE_INTROSPECT_REFUSED),
          Check.gate(GATE_SESSION),
          Check.gate(GATE_SESSION_REFUSED));

  // --- qits-githost ----------------------------------------------------------------------------

  static final GoldenMasters GITHOST_MASTERS = GoldenMasters.of("qits-githost-goservice", "qits-githost");

  static final String DECLARING_DEPLOYMENTS = "a repository declaring its deployments";
  static final String DECLARING_NO_DEPLOYMENTS = "a repository declaring no deployments";
  static final String UNNAMED_DECLARING_DEPLOYMENTS = "an unnamed repository declaring its deployments";
  static final String A_PROJECT_WITH_A_WRAPPER = "a project with a wrapper repository";
  static final String A_PROJECT_WITH_REPOSITORY_ROWS = "a project with repository rows";

  /**
   * One blob read. A release reads the spec at the released tag; the recordings read them at
   * {@code main}, and the rev is a provider-state value, so the pact sends whichever the state names.
   * No body is recorded for a blob (it is the file's raw bytes), so a 200 row reads the status and,
   * for the spec, the {@code Git-Commit-Sha} the deployment records.
   */
  private static GoldenInteraction blob(String state, String operationId) {
    return GoldenInteraction.of(Trigger.event("SoftwareRelease"), state, operationId);
  }

  private static final GoldenInteraction SPEC_BY_NAME =
      blob(DECLARING_DEPLOYMENTS, "getBlob").readsHeader("Git-Commit-Sha");
  private static final GoldenInteraction SPEC_BY_ID =
      blob(DECLARING_DEPLOYMENTS, "getBlobById").readsHeader("Git-Commit-Sha");
  private static final GoldenInteraction NO_SPEC_BY_NAME = blob(DECLARING_NO_DEPLOYMENTS, "getBlob");
  private static final GoldenInteraction NO_SPEC_BY_ID = blob(DECLARING_NO_DEPLOYMENTS, "getBlobById");
  private static final GoldenInteraction UNNAMED_SPEC_BY_ID =
      blob(UNNAMED_DECLARING_DEPLOYMENTS, "getBlobById").readsHeader("Git-Commit-Sha");

  private static RepositoryRef byName(Map<String, String> params) {
    return new RepositoryRef(params.get("repositoryId"), params.get("projectId"), params.get("repoName"));
  }

  private static RepositoryRef byId(Map<String, String> params) {
    return RepositoryRef.ofId(params.get("repositoryId"));
  }

  private static void declared(SpecSource.SpecRead read, GoldenMasters.Operation recorded) {
    assertTrue(read.declared(), "the repository carries the spec");
    assertEquals(recorded.responseHeader("Git-Commit-Sha"), read.commitSha(), "the commit the rev resolved to");
  }

  public static final Contract GITHOST =
      Contract.of(
          GITHOST_MASTERS,
          // A release with the public address reads the spec name-addressed...
          Check.of(
              GitHostSpecSource.class,
              "read",
              SPEC_BY_NAME,
              (url, recorded) ->
                  declared(GitHostSources.at(url).read(byName(recorded.params()), recorded.params().get("rev")), recorded)),
          // ...and one without it (an older publisher, the adoption sweep) id-addressed.
          Check.of(
              GitHostSpecSource.class,
              "read",
              SPEC_BY_ID,
              (url, recorded) ->
                  declared(GitHostSources.at(url).read(byId(recorded.params()), recorded.params().get("rev")), recorded)),
          // A name-addressed 404 is believed at once, with no id request (qits-883).
          Check.of(
              GitHostSpecSource.class,
              "read",
              NO_SPEC_BY_NAME,
              (url, recorded) ->
                  assertFalse(
                      GitHostSources.at(url).read(byName(recorded.params()), recorded.params().get("rev")).declared(),
                      "a name-addressed 404 is no spec at once")),
          Check.of(
              GitHostSpecSource.class,
              "read",
              NO_SPEC_BY_ID,
              (url, recorded) ->
                  assertFalse(
                      GitHostSources.at(url).read(byId(recorded.params()), recorded.params().get("rev")).declared(),
                      "an id-addressed 404 is no spec at once")),
          Check.of(
              GitHostSpecSource.class,
              "read",
              UNNAMED_SPEC_BY_ID,
              (url, recorded) ->
                  declared(GitHostSources.at(url).read(byId(recorded.params()), recorded.params().get("rev")), recorded)),
          // The egress declaration's read (epic qits-2523) is the same blob request answered as
          // text: a 200 is the file's content, a 404 no file. It replays the spec read's rows, since
          // the request differs from them only in the path.
          Check.of(
              GitHostSpecSource.class,
              "readText",
              SPEC_BY_NAME,
              (url, recorded) ->
                  assertTrue(
                      GitHostSources.at(url)
                          .readText(byName(recorded.params()), recorded.params().get("rev"), recorded.params().get("path"))
                          .isPresent(),
                      "a 200 blob is the file's text")),
          // The project grants' read of a wrapper's file (qits-2659) is that request again, read
          // with the commit the rev resolved to.
          Check.of(
              GitHostSpecSource.class,
              "readTextAt",
              SPEC_BY_NAME,
              (url, recorded) ->
                  assertEquals(
                      recorded.responseHeader("Git-Commit-Sha"),
                      GitHostSources.at(url)
                          .readTextAt(byName(recorded.params()), recorded.params().get("rev"), recorded.params().get("path"))
                          .orElseThrow(() -> new AssertionError("a 200 blob is the file"))
                          .commitSha(),
                      "the commit the rev resolved to")),
          Check.of(
              GitHostSpecSource.class,
              "readTextAt",
              NO_SPEC_BY_NAME,
              (url, recorded) ->
                  assertFalse(
                      GitHostSources.at(url)
                          .readTextAt(byName(recorded.params()), recorded.params().get("rev"), recorded.params().get("path"))
                          .isPresent(),
                      "a 404 blob is no file")),
          Check.of(
              GitHostSpecSource.class,
              "readText",
              NO_SPEC_BY_NAME,
              (url, recorded) ->
                  assertFalse(
                      GitHostSources.at(url)
                          .readText(byName(recorded.params()), recorded.params().get("rev"), recorded.params().get("path"))
                          .isPresent(),
                      "a 404 blob is no file")),
          // A project's wrapper, its name off the entry of the same id (qits-3387: the githost
          // owns the repository rows).
          Check.of(
              HttpProjectDirectory.class,
              "wrapperOf",
              projectsRow(A_PROJECT_WITH_A_WRAPPER, "listProjectRepositoryRecords")
                  .consumes(
                      "wrapper.repositoryId", "entries[].repository.id", "entries[].repository.name")
                  .anyLength("entries"),
              (url, recorded) -> {
                ProjectDirectory.Wrapper wrapper =
                    ProjectDirectories.githostAt(url)
                        .wrapperOf(recorded.params().get("projectId"))
                        .orElseThrow(() -> new AssertionError("the wrapper is read"));
                assertEquals(recorded.params().get("wrapperRepositoryId"), wrapper.repositoryId());
                assertEquals(
                    GITHOST_MASTERS
                        .json(A_PROJECT_WITH_A_WRAPPER, "listProjectRepositoryRecords")
                        .path("wrapper")
                        .path("repositoryId")
                        .asText(),
                    wrapper.repositoryId());
              }),
          // A repository's name, when the listing did not carry the wrapper's.
          Check.of(
              HttpProjectDirectory.class,
              "repositoryName",
              projectsRow(A_PROJECT_WITH_REPOSITORY_ROWS, "getRepositoryRecord")
                  .consumes("repository.name"),
              (url, recorded) ->
                  assertEquals(
                      GITHOST_MASTERS
                          .json(A_PROJECT_WITH_REPOSITORY_ROWS, "getRepositoryRecord")
                          .path("repository")
                          .path("name")
                          .asText(),
                      ProjectDirectories.githostAt(url)
                          .repositoryName(recorded.params().get("repositoryId")))));

  // --- qits-artifacts --------------------------------------------------------------------------

  static final GoldenMasters ARTIFACTS_MASTERS =
      GoldenMasters.of("qits-artifacts-service", "qits-artifacts");

  static final String AN_APPLICATION_WITH_PUBLISHED_ARTIFACTS =
      "an application with published artifacts";

  /**
   * The decommission's purge (qits-1941): the application name in the path, the repositories in
   * the body, and the {@code removed} list read whole. Its length is not pinned — a second purge
   * answers it empty, and that is the same contract.
   */
  static final GoldenInteraction PURGE =
      GoldenInteraction.of(
              Trigger.operation("decommissionApplication"),
              AN_APPLICATION_WITH_PUBLISHED_ARTIFACTS,
              "purgeApplication")
          .consumes(
              "removed[].type", "removed[].repository", "removed[].name", "removed[].versions[]")
          .anyLength("removed", "removed[].versions");

  public static final Contract ARTIFACTS =
      Contract.of(
          ARTIFACTS_MASTERS,
          Check.of(
              HttpArtifactPurge.class,
              "purge",
              PURGE,
              (url, recorded) -> {
                List<ArtifactPurge.RemovedArtifact> removed =
                    ArtifactPurges.at(url)
                        .purge(
                            recorded.params().get("application"),
                            List.of(recorded.params().get("repository")));
                // The length is not pinned, so the mock answers one element of the recorded shape;
                // what the client owes is reading every field of it.
                assertFalse(removed.isEmpty(), "the removed list is read");
                for (ArtifactPurge.RemovedArtifact artifact : removed) {
                  assertNotNull(artifact.type(), "type");
                  assertNotNull(artifact.repository(), "repository");
                  assertNotNull(artifact.name(), "name");
                  assertFalse(artifact.versions().isEmpty(), "the versions are read");
                }
              }));

  // --- qits-edge -------------------------------------------------------------------------------

  static final GoldenMasters EDGE_MASTERS = GoldenMasters.of("qits-edge-service", "qits-edge");

  static final String NO_ROUTE_TABLE_HELD = "no route table held";
  static final String A_ROUTE_TABLE_HELD = "a route table held";
  static final String AN_INVALID_PUSH = "no route table held and an invalid push";

  /** The push follows a deployment, which a release triggers; the pass re-pushes on its tick. */
  private static GoldenInteraction pushRow(String state) {
    return GoldenInteraction.of(Trigger.event("SoftwareRelease"), state, "putEdgeRouteTable");
  }

  /** The check runs before a deployment's apply, which a release triggers (qits-3186). */
  private static GoldenInteraction checkRow(String state) {
    return GoldenInteraction.of(Trigger.event("SoftwareRelease"), state, "checkEdgeRouteTable");
  }

  /** The table the recording PUT, sent verbatim: the client never reshapes what it is handed. */
  private static String recordedTable(GoldenMasters.Operation recorded) {
    return recorded.body().toString();
  }

  public static final Contract EDGE =
      Contract.of(
          EDGE_MASTERS,
          // A table newer than what the edge holds is stored: 204, no body.
          Check.of(
              HttpEdgeRouteClient.class,
              "push",
              pushRow(NO_ROUTE_TABLE_HELD),
              (url, recorded) ->
                  assertEquals(
                      new EdgeRouteClient.Stored(),
                      EdgeRouteClients.at(url).push("private", recordedTable(recorded)))),
          // One not above it is answered with the version the edge holds.
          Check.of(
              HttpEdgeRouteClient.class,
              "push",
              pushRow(A_ROUTE_TABLE_HELD).consumes("held"),
              (url, recorded) ->
                  assertEquals(
                      new EdgeRouteClient.Held(
                          EDGE_MASTERS.json(A_ROUTE_TABLE_HELD, "putEdgeRouteTable").path("held").asLong()),
                      EdgeRouteClients.at(url).push("private", recordedTable(recorded)))),
          // An invalid one is refused whole, with the edge's reason.
          Check.of(
              HttpEdgeRouteClient.class,
              "push",
              pushRow(AN_INVALID_PUSH).consumes("error"),
              (url, recorded) ->
                  assertEquals(
                      new EdgeRouteClient.Refused(
                          EDGE_MASTERS.json(AN_INVALID_PUSH, "putEdgeRouteTable").path("error").asText()),
                      EdgeRouteClients.at(url).push("private", recordedTable(recorded)))),
          // A deployment that would change a table asks first (qits-3186): accepted...
          Check.of(
              HttpEdgeRouteClient.class,
              "check",
              checkRow(A_ROUTE_TABLE_HELD),
              (url, recorded) ->
                  assertEquals(
                      new EdgeRouteClient.Accepted(),
                      EdgeRouteClients.at(url).check("private", recordedTable(recorded)))),
          // ...or refused, with the edge's reason, which the deployment is failed with.
          Check.of(
              HttpEdgeRouteClient.class,
              "check",
              checkRow(AN_INVALID_PUSH).consumes("error"),
              (url, recorded) ->
                  assertEquals(
                      new EdgeRouteClient.Refused(
                          EDGE_MASTERS
                              .json(AN_INVALID_PUSH, "checkEdgeRouteTable")
                              .path("error")
                              .asText()),
                      EdgeRouteClients.at(url).check("private", recordedTable(recorded)))),
          // Each observation pass reads the version the edge holds, and pushes when it is older.
          Check.of(
              HttpEdgeRouteClient.class,
              "held",
              GoldenInteraction.of(
                      Trigger.schedule("the deployment observation pass"),
                      A_ROUTE_TABLE_HELD,
                      "getEdgeRouteTable")
                  .consumes("version"),
              (url, recorded) ->
                  assertEquals(
                      java.util.OptionalLong.of(
                          EDGE_MASTERS.json(A_ROUTE_TABLE_HELD, "getEdgeRouteTable").path("version").asLong()),
                      EdgeRouteClients.at(url).held("private"))));

  // --- qits-egress -----------------------------------------------------------------------------

  static final GoldenMasters EGRESS_MASTERS = GoldenMasters.of("qits-egress-service", "qits-egress");

  static final String A_GRANT_TABLE_HELD = "a grant table is held";
  static final String NO_GRANT_TABLE_HELD = "no grant table is held";

  /**
   * The push follows a deployment reaching ACTIVE, which a release triggers; the pass re-pushes on
   * its tick. Every call presents the deployer's own bearer, the one caller the door admits.
   */
  private static GoldenInteraction grantPushRow(String state) {
    return GoldenInteraction.of(Trigger.event("SoftwareRelease"), state, "putGrantTable")
        .header("Authorization", "{authorization}");
  }

  /** Each observation pass reads the version qits-egress holds, and pushes when it differs. */
  private static GoldenInteraction grantReadRow(String state) {
    return GoldenInteraction.of(
            Trigger.schedule("the deployment observation pass"), state, "getGrantTable")
        .header("Authorization", "{authorization}");
  }

  /** The client at the mock's {@code /egress/api}, presenting the state's {@code authorization}. */
  private static HttpEgressGrantClient egress(String url, Map<String, String> params) {
    return EgressGrantClients.at(
        url + "/egress/api", params.get("authorization").substring("Bearer ".length()));
  }

  public static final Contract EGRESS =
      Contract.of(
          EGRESS_MASTERS,
          // The first table qits-egress is handed is stored: 204, no body...
          Check.of(
              HttpEgressGrantClient.class,
              "push",
              grantPushRow(NO_GRANT_TABLE_HELD),
              (url, recorded) ->
                  assertEquals(
                      new EgressGrantClient.Stored(),
                      egress(url, recorded.params()).push(recordedTable(recorded)))),
          // ...and so is one whose version it already holds.
          Check.of(
              HttpEgressGrantClient.class,
              "push",
              grantPushRow(A_GRANT_TABLE_HELD),
              (url, recorded) ->
                  assertEquals(
                      new EgressGrantClient.Stored(),
                      egress(url, recorded.params()).push(recordedTable(recorded)))),
          // The version held, read on each pass...
          Check.of(
              HttpEgressGrantClient.class,
              "heldVersion",
              grantReadRow(A_GRANT_TABLE_HELD).consumes("version"),
              (url, recorded) ->
                  assertEquals(
                      java.util.OptionalLong.of(
                          EGRESS_MASTERS.json(A_GRANT_TABLE_HELD, "getGrantTable").path("version").asLong()),
                      egress(url, recorded.params()).heldVersion())),
          // ...and none: 404, which is what makes the pass push.
          Check.of(
              HttpEgressGrantClient.class,
              "heldVersion",
              grantReadRow(NO_GRANT_TABLE_HELD),
              (url, recorded) ->
                  assertEquals(
                      java.util.OptionalLong.empty(), egress(url, recorded.params()).heldVersion())));

  // --- qits-certificates -----------------------------------------------------------------------

  static final GoldenMasters CERTIFICATES_MASTERS =
      GoldenMasters.of("qits-certificates-service", "qits-certificates");

  static final String A_PUBLIC_CERTIFICATE_IS_HELD = "a public certificate is held";
  static final String NO_PUBLIC_CERTIFICATE_YET = "no public certificate yet";
  static final String A_TEMPORARY_PUBLIC_CERTIFICATE_IS_HELD =
      "a temporary public certificate is held";
  static final String A_HOLDER_OF_THE_CURRENT_CERTIFICATE =
      "a holder of the current public certificate";

  /** What the holder reads of a 200; of a 304 and a 503 it reads only the status. */
  static final String[] HOLDER_READS = {
    "kind", "serial", "certificate", "chain", "key", "temporary", "staging"
  };


  /**
   * A {@code tls: wildcard} deployment reads the public certificate with its key (qits-3258, A1),
   * once per deployment, presenting the deployer's own {@code qits:system} bearer.
   */
  private static GoldenInteraction publicCertificateRow(String state) {
    return GoldenInteraction.of(Trigger.event("SoftwareRelease"), state, "getPublicCertificate")
        .header("Authorization", "{authorization}");
  }

  private static PublicCertificateSource certificates(String url, Map<String, String> params) {
    return PublicCertificateSources.at(
        url + "/certificates/api/public-certificate",
        params.get("authorization").substring("Bearer ".length()));
  }

  public static final Contract CERTIFICATES =
      Contract.of(
          CERTIFICATES_MASTERS,
          // The certificate, its chain and its key: what the service is handed.
          Check.of(
              HttpPublicCertificateSource.class,
              "fetch",
              publicCertificateRow(A_PUBLIC_CERTIFICATE_IS_HELD)
                  .consumes("serial", "names", "chain", "key"),
              (url, recorded) -> {
                PublicCertificateSource.Held held = certificates(url, recorded.params()).fetch();
                assertEquals(recorded.params().get("serial"), held.serial());
                assertFalse(held.names().isEmpty(), "names");
                assertNotNull(held.chainPem(), "chain");
                assertNotNull(held.keyPem(), "key");
              }),
          // None held yet: 503, and the deployment goes on without one.
          Check.of(
              HttpPublicCertificateSource.class,
              "fetch",
              publicCertificateRow(NO_PUBLIC_CERTIFICATE_YET),
              (url, recorded) -> {
                PublicCertificateSource.PublicCertificateException refused =
                    org.junit.jupiter.api.Assertions.assertThrows(
                        PublicCertificateSource.PublicCertificateException.class,
                        () -> certificates(url, recorded.params()).fetch());
                assertTrue(refused.getMessage().contains("503"), refused.getMessage());
              }),
          // The service's own TLS listener (qits-3258): qits-certificates-client's holder asks A1
          // with this service's bearer, and reads the serial, the chain, the key and the two flags.
          Check.library(
              holderRow(A_PUBLIC_CERTIFICATE_IS_HELD).consumes(HOLDER_READS),
              (url, recorded) -> {
                CertificatesApi.Reply reply = holderGet(url, recorded.params(), null);
                assertEquals(200, reply.status());
                assertEquals(recorded.params().get("serial"), reply.answer().serial());
                assertNotNull(reply.answer().key(), "key");
                assertFalse(reply.answer().temporary(), "temporary");
              }),
          Check.library(
              holderRow(A_TEMPORARY_PUBLIC_CERTIFICATE_IS_HELD).consumes(HOLDER_READS),
              (url, recorded) -> {
                CertificatesApi.Reply reply = holderGet(url, recorded.params(), null);
                assertEquals(200, reply.status());
                assertTrue(reply.answer().temporary(), "temporary");
              }),
          Check.library(
              holderRow(A_HOLDER_OF_THE_CURRENT_CERTIFICATE)
                  .header("If-None-Match", "\"{serial}\""),
              (url, recorded) -> {
                String serial = recorded.params().get("serial");
                CertificatesApi.Reply reply = holderGet(url, recorded.params(), "\"" + serial + "\"");
                assertEquals(304, reply.status());
                assertNull(reply.answer());
              }),
          Check.library(
              holderRow(NO_PUBLIC_CERTIFICATE_YET),
              (url, recorded) -> {
                CertificatesApi.Reply reply = holderGet(url, recorded.params(), null);
                assertEquals(503, reply.status());
                assertNull(reply.answer());
              }));

  /** A1 as qits-certificates-client's holder asks it, on its poll (qits-3258). */
  private static GoldenInteraction holderRow(String state) {
    return GoldenInteraction.of(
            Trigger.schedule("qits-certificates-client (PublicCertificateHolder)"),
            state,
            "getPublicCertificate")
        .header("Authorization", "{authorization}");
  }

  /** The library's own request, as its holder makes it. */
  private static CertificatesApi.Reply holderGet(
      String url, Map<String, String> params, String ifNoneMatch) throws Exception {
    String bearer = params.get("authorization").substring("Bearer ".length());
    try (HttpClient client = HttpClient.newHttpClient()) {
      return CertificatesApi.get(
          client,
          URI.create(url + CertificatesApi.PATH),
          bearer,
          ifNoneMatch,
          java.time.Duration.ofSeconds(5));
    }
  }

  // --- qits-projects ---------------------------------------------------------------------------

  static final GoldenMasters PROJECTS_MASTERS =
      GoldenMasters.of("qits-projects-service", "qits-projects");

  static final String TWO_PROJECTS = "two projects exist";

  static final String A_RELEASED_REQUEST_HELD_FOR_A_TICKET =
      "a released request whose deploy is held for a ticket";
  static final String A_PROJECT_WITH_AN_OPEN_ISSUE = "a project with an open issue";

  /**
   * The held deploy's issue (qits-2803): {@code HoldIssues}' pass, nudged when a held request is
   * written, approved or declined, reads the release request, files the issue and resolves it.
   */
  private static GoldenInteraction holdIssueRow(String state, String operationId) {
    return GoldenInteraction.of(Trigger.schedule("the held deploy issue pass"), state, operationId);
  }

  /** Each reconcile tick lists the projects and their wrappers, at most every project poll. */
  private static GoldenInteraction projectsRow(String state, String operationId) {
    return GoldenInteraction.of(
        Trigger.schedule("the deployment observation pass"), state, operationId);
  }

  public static final Contract PROJECTS =
      Contract.of(
          PROJECTS_MASTERS,
          // Every project, by id and slug: the git host's address and the secret namespace.
          Check.of(
              HttpProjectDirectory.class,
              "projects",
              projectsRow(TWO_PROJECTS, "listProjects")
                  .consumes("entries[].project.id", "entries[].project.slug")
                  .anyLength("entries"),
              (url, recorded) -> {
                List<ProjectDirectory.Project> projects =
                    ProjectDirectories.at(url + "/projects/api").projects();
                assertFalse(projects.isEmpty(), "the listing is read");
                for (ProjectDirectory.Project project : projects) {
                  assertNotNull(project.id(), "id");
                  assertNotNull(project.slug(), "slug");
                }
              }),
          // Who held the released request, why (qits-2806), and the first work item it carries.
          Check.of(
              HttpHoldIssueDesk.class,
              "releaseRequest",
              holdIssueRow(A_RELEASED_REQUEST_HELD_FOR_A_TICKET, "getReleaseRequest")
                  .consumes(
                      "request.deployHoldBy",
                      "request.deployHoldReason",
                      "request.items[].workItem.qualifiedId")
                  .anyLength("request.items"),
              (url, recorded) -> {
                HoldIssueDesk.Held held =
                    ProjectDirectories.holdIssuesAt(url + "/projects/api")
                        .releaseRequest(
                            recorded.params().get("repositoryId"),
                            recorded.params().get("requestQualifiedId"))
                        .orElseThrow(() -> new AssertionError("the request is read"));
                assertNotNull(held.holder(), "deployHoldBy");
                assertEquals(
                    PROJECTS_MASTERS
                        .json(A_RELEASED_REQUEST_HELD_FOR_A_TICKET, "getReleaseRequest")
                        .path("request")
                        .path("deployHoldReason")
                        .asText(),
                    held.reason());
                assertEquals(recorded.params().get("qualifiedId"), held.workItem());
              }),
          // The issue, filed as qits:system and related to that work item.
          Check.of(
              HttpHoldIssueDesk.class,
              "open",
              holdIssueRow(A_RELEASED_REQUEST_HELD_FOR_A_TICKET, "createWork")
                  .consumes("qualifiedId"),
              (url, recorded) -> {
                JsonNode body = recorded.body();
                String issue =
                    ProjectDirectories.holdIssuesAt(url + "/projects/api")
                        .open(
                            recorded.params().get("projectId"),
                            body.path("title").asText(),
                            body.path("description").asText(),
                            recorded.params().get("qualifiedId"));
                assertNotNull(issue, "qualifiedId");
              }),
          // Its one-line resolve once the deploy went ahead or will not.
          Check.of(
              HttpHoldIssueDesk.class,
              "resolve",
              holdIssueRow(A_PROJECT_WITH_AN_OPEN_ISSUE, "setWorkStatus").consumes("status"),
              (url, recorded) ->
                  ProjectDirectories.holdIssuesAt(url + "/projects/api")
                      .resolve(
                          recorded.params().get("qualifiedId"),
                          recorded.body().path("reason").asText())));

  /** Every contract this repository holds. */
  public static List<Contract> all() {
    return List.of(IDP, GITHOST, ARTIFACTS, EDGE, EGRESS, CERTIFICATES, PROJECTS);
  }
}
