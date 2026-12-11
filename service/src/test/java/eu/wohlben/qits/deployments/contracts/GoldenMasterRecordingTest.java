package eu.wohlben.qits.deployments.contracts;

import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.deployments.api.SuiteBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * <b>Records qits-deployments' provider golden masters</b> — {@code golden-masters/} at the repository
 * root, the source of the published golden-master artifact consumers write their pacts against.
 *
 * <p>For each (state, operation) pair in {@link #INTERACTIONS} it runs the state ({@link
 * ProviderStates}), calls the endpoint through REST-assured as the caller that door is for ({@code
 * SuiteBearers.forRequest}), keeps
 * only the list entries the state created, freezes ids, instants and unique tokens ({@link
 * Freezer}) and renders {@code golden-masters/<state-slug>/<operationId>.json}; then it renders
 * {@code golden-masters/index.json} describing all of them.
 *
 * <p>It <b>compares by default</b> and fails with a unified diff per differing file — including a
 * committed {@code .json} no interaction produces any more. {@code -Dgolden.update=true} (or {@code
 * QITS_GOLDEN_UPDATE=true}) rewrites instead, and deletes such stale files; see {@link
 * GoldenFiles}.
 */
@QuarkusTest
class GoldenMasterRecordingTest {

  static final int FORMAT_VERSION = 1;
  static final String PROVIDER = "qits-deployments";

  /**
   * One recorded interaction.
   *
   * @param listFilteredTo the array (a {@code $.a.b} path) reduced to the entries the state created,
   *     or null — the index's {@code frozen.listFilteredTo}
   * @param sortedBy for an array the provider answers in no guaranteed order: {@code
   *     <$.path-to-array>:<field.path in each entry>}, sorted by that field's (seed-fixed) value
   *     before freezing, so ids are numbered in a stable order. Null when the order is the
   *     provider's own.
   * @param requestBody the JSON a write sends, recorded unexpanded into the index as the
   *     operation's {@code body} so a consumer's pact sends the same; null for a read and for a
   *     write whose operation takes no body (the served openapi says which, and the recording fails
   *     on a mismatch). A string value that is exactly {@code "{param}"} is expanded from the
   *     state's params.
   */
  record Interaction(
      String state,
      String operationId,
      String method,
      String path,
      Map<String, String> query,
      int status,
      String listFilteredTo,
      String sortedBy,
      List<String> dropped,
      String requestBody) {

    /** A read, or a body-less write. */
    Interaction(
        String state,
        String operationId,
        String method,
        String path,
        Map<String, String> query,
        int status,
        String listFilteredTo,
        String sortedBy,
        List<String> dropped) {
      this(state, operationId, method, path, query, status, listFilteredTo, sortedBy, dropped, null);
    }

    /** An interaction with no query and nothing dropped. */
    Interaction(
        String state,
        String operationId,
        String method,
        String path,
        int status,
        String listFilteredTo,
        String sortedBy) {
      this(state, operationId, method, path, Map.of(), status, listFilteredTo, sortedBy, List.of());
    }
  }

  /** A write that sends {@code body}, with no query and nothing filtered. */
  static Interaction write(
      String state, String operationId, String method, String path, int status, String body) {
    return new Interaction(
        state, operationId, method, path, Map.of(), status, null, null, List.of(), body);
  }

  /**
   * What the consumers on the estate call (ticket qits-1149, rounds 1 and 2): the environments
   * (qits-deployments-frontend, qits-bootstrap-cli), one tier's deployments (qits-bootstrap-cli),
   * the release intake (qits-bootstrap-cli, qits-projects-service), a release's deployment requests
   * (qits-projects-service), the image pins (qits-artifacts' and qits-orchestrator's GC) and the
   * service-client claims (qits-orchestrator's GC). Instance-wide lists keep only the state's own
   * entries. A query value may name a state param as {@code {param}}.
   */
  static final List<Interaction> INTERACTIONS =
      List.of(
          new Interaction(
              ProviderStates.AN_ENVIRONMENT,
              "listEnvironments",
              "GET",
              "/deployments/api/environments",
              200,
              "$.environments",
              null),
          new Interaction(
              ProviderStates.AN_ENVIRONMENT,
              "getEnvironment",
              "GET",
              "/deployments/api/environments/{environmentId}",
              200,
              null,
              null),
          new Interaction(
              ProviderStates.AN_APPLICATION_DEPLOYED,
              "listDeployments",
              "GET",
              "/deployments/api/deployments",
              Map.of("environmentId", "{environmentId}"),
              200,
              null,
              null,
              List.of()),
          new Interaction(
              ProviderStates.AN_APPLICATION_DEPLOYED,
              "listPins",
              "GET",
              "/deployments/api/pins",
              200,
              "$.pins",
              null),
          new Interaction(
              ProviderStates.AN_APPLICATION_DEPLOYED,
              "listDeploymentRequests",
              "GET",
              "/deployments/api/deployment-requests",
              Map.of("repoId", "{repoId}", "version", "{version}"),
              200,
              null,
              null,
              List.of()),
          // qits-2296: a release with a variant, listed WITH it — the main row names the variant,
          // and the variant's own row is beside it.
          new Interaction(
              ProviderStates.A_RELEASE_WITH_A_VARIANT,
              "listDeploymentRequests",
              "GET",
              "/deployments/api/deployment-requests",
              Map.of("repoId", "{repoId}", "version", "{version}", "includeVariants", "true"),
              200,
              null,
              null,
              List.of()),
          // qits-2315: one project's requests — every pending one plus the newest settled — as the
          // landing app's project page reads them, and a project with none.
          new Interaction(
              ProviderStates.A_PROJECT_WITH_DEPLOYMENT_REQUESTS,
              "listDeploymentRequests",
              "GET",
              "/deployments/api/deployment-requests",
              Map.of("projectId", "{projectId}"),
              200,
              null,
              null,
              List.of()),
          new Interaction(
              ProviderStates.A_PROJECT_WITH_NO_DEPLOYMENT_REQUESTS,
              "listDeploymentRequests",
              "GET",
              "/deployments/api/deployment-requests",
              Map.of("projectId", "{projectId}"),
              200,
              null,
              null,
              List.of()),
          // qits-2323: the landing app's by-release page, empty state — a repoId/version pair
          // nothing in the database carries.
          new Interaction(
              ProviderStates.A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS,
              "listDeploymentRequests",
              "GET",
              "/deployments/api/deployment-requests",
              Map.of("repoId", "{repoId}", "version", "{version}", "includeVariants", "true"),
              200,
              null,
              null,
              List.of()),
          // qits-2323: the landing app's by-release redirect, one release deployed through a MET
          // gate — exactly one row, the main application only, no variants.
          new Interaction(
              ProviderStates.A_RELEASE_WITH_ONE_DEPLOYMENT_REQUEST,
              "listDeploymentRequests",
              "GET",
              "/deployments/api/deployment-requests",
              Map.of("repoId", "{repoId}", "version", "{version}", "includeVariants", "true"),
              200,
              null,
              null,
              List.of()),
          new Interaction(
              ProviderStates.THE_PLATFORM_ENVIRONMENT,
              "listEnvironments",
              "GET",
              "/deployments/api/environments",
              200,
              "$.environments",
              null),
          write(
              ProviderStates.THE_PLATFORM_ENVIRONMENT,
              "updateEnvironment",
              "PATCH",
              "/deployments/api/environments/{environmentId}",
              200,
              "{\"platform\":true}"),
          write(
              ProviderStates.NO_ENVIRONMENT_OF_THE_NAME,
              "createEnvironment",
              "POST",
              "/deployments/api/environments",
              201,
              "{\"name\":\"{environmentName}\",\"network\":\"{network}\",\"platform\":true}"),
          write(
              ProviderStates.A_RELEASED_VERSION,
              "softwareReleased",
              "POST",
              "/deployments/api/events/software-released",
              202,
              "{\"repoId\":\"{repoId}\",\"projectId\":\"{projectId}\",\"repoName\":\"{repoName}\","
                  + "\"application\":\"{application}\",\"version\":\"{version}\"}"),
          new Interaction(
              ProviderStates.AN_APPLICATION_WITH_A_ROLLBACK,
              "listPins",
              "GET",
              "/deployments/api/pins",
              200,
              "$.pins",
              null),
          // qits-2779: the delivery desk's rollback of one application to its earlier served version.
          write(
              ProviderStates.AN_APPLICATION_WITH_A_ROLLBACK,
              "rollbackApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/rollback",
              202,
              "{\"version\":\"{version}\",\"reason\":\"the newer version answers 500\"}"),
          new Interaction(
              ProviderStates.AN_APPLICATION_HOLDING_A_SERVICE_CLIENT,
              "listIdpClientClaims",
              "GET",
              "/deployments/api/claims/idp-clients",
              200,
              "$.claims",
              null),
          // qits-1924: every remaining operation, each in a state of its own, so the eight states
          // above (which consumers pin) keep their files byte for byte.
          new Interaction(
              ProviderStates.AN_APPLICATION_WITH_SETTINGS,
              "listSettings",
              "GET",
              "/deployments/api/settings",
              Map.of("application", "{application}", "environment", "{environment}"),
              200,
              null,
              null,
              List.of()),
          write(
              ProviderStates.AN_APPLICATION_WITH_SETTINGS,
              "putSetting",
              "PUT",
              "/deployments/api/settings/{application}/{environment}/{key}",
              200,
              "{\"value\":\"debug\",\"secret\":false}"),
          new Interaction(
              ProviderStates.AN_APPLICATION_WITH_SETTINGS,
              "deleteSetting",
              "DELETE",
              "/deployments/api/settings/{application}/{environment}/{key}",
              204,
              null,
              null),
          new Interaction(
              ProviderStates.AN_APPLICATION_WITH_CHANGED_SETTINGS,
              "previewSettings",
              "GET",
              "/deployments/api/settings/preview/{application}/{environment}",
              200,
              null,
              null),
          new Interaction(
              ProviderStates.A_DEPLOYMENT_REQUEST,
              "getDeploymentRequest",
              "GET",
              "/deployments/api/deployment-requests/{id}",
              200,
              null,
              null),
          // qits-2268: a request held for manual approval, and the approval the CLI's `qits
          // deployments requests approve` sends.
          new Interaction(
              ProviderStates.A_HELD_DEPLOYMENT_REQUEST,
              "getDeploymentRequest",
              "GET",
              "/deployments/api/deployment-requests/{id}",
              200,
              null,
              null),
          new Interaction(
              ProviderStates.A_HELD_DEPLOYMENT_REQUEST,
              "approveDeploymentRequest",
              "POST",
              "/deployments/api/deployment-requests/{id}/approve",
              200,
              null,
              null),
          // qits-2271: a held request a person declines, with a note — the CLI's `qits
          // deployments requests decline`.
          new Interaction(
              ProviderStates.A_HELD_DEPLOYMENT_REQUEST_FOR_DECLINE,
              "getDeploymentRequest",
              "GET",
              "/deployments/api/deployment-requests/{id}",
              200,
              null,
              null),
          write(
              ProviderStates.A_HELD_DEPLOYMENT_REQUEST_FOR_DECLINE,
              "declineDeploymentRequest",
              "POST",
              "/deployments/api/deployment-requests/{id}/decline",
              200,
              "{\"note\":\"the change is wrong\"}"),
          new Interaction(
              ProviderStates.AN_APPLICATION_RUNNING,
              "listApplications",
              "GET",
              "/deployments/api/applications",
              200,
              "$.applications",
              null),
          write(
              ProviderStates.AN_APPLICATION_RUNNING,
              "scaleApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/scale",
              202,
              "{\"replicas\":1}"),
          new Interaction(
              ProviderStates.AN_APPLICATION_RUNNING,
              "restartApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/restart",
              202,
              null,
              null),
          // qits-2249: the break-glass start — the newest ACTIVE version on the current claims.
          new Interaction(
              ProviderStates.AN_APPLICATION_RUNNING,
              "startApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/start",
              202,
              null,
              null),
          // qits-3185: the serving version deployed again with its current settings.
          new Interaction(
              ProviderStates.AN_APPLICATION_RUNNING,
              "redeployApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/redeploy",
              202,
              null,
              null),
          new Interaction(
              ProviderStates.AN_APPLICATION_RUNNING,
              "retireApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/retire",
              202,
              null,
              null),
          write(
              ProviderStates.AN_APPLICATION_WITH_A_FAILED_DEPLOYMENT,
              "decommissionApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/decommission",
              200,
              "{}"),
          // qits-3629: a name never deployed is purged when the body names a repository.
          write(
              ProviderStates.AN_APPLICATION_NEVER_DEPLOYED,
              "decommissionApplication",
              "POST",
              "/deployments/api/applications/{applicationId}/decommission",
              200,
              "{\"repositories\":[\"{repositoryName}\"]}"),
          new Interaction(
              ProviderStates.A_DECOMMISSIONED_APPLICATION,
              "listDecommissions",
              "GET",
              "/deployments/api/applications/{applicationId}/decommissions",
              200,
              null,
              null),
          new Interaction(
              ProviderStates.A_SERVICE_LINKED_INTO_AN_ENVIRONMENT,
              "listServices",
              "GET",
              "/deployments/api/services",
              200,
              "$.services",
              null),
          new Interaction(
              ProviderStates.A_SERVICE_LINKED_INTO_AN_ENVIRONMENT,
              "listEnvironmentLinks",
              "GET",
              "/deployments/api/environments/{environmentId}/links",
              200,
              "$.services",
              null),
          write(
              ProviderStates.A_SERVICE_LINKED_INTO_AN_ENVIRONMENT,
              "upsertService",
              "PUT",
              "/deployments/api/services/{serviceName}",
              200,
              "{\"availableOnEnv\":true,\"healthPath\":\"/q/health\","
                  + "\"environmentIds\":[\"{environmentId}\"]}"),
          new Interaction(
              ProviderStates.A_SERVICE_LINKED_INTO_AN_ENVIRONMENT,
              "deleteService",
              "DELETE",
              "/deployments/api/services/{serviceName}",
              204,
              null,
              null),
          new Interaction(
              ProviderStates.AN_ENVIRONMENT_TO_TEAR_DOWN,
              "deleteEnvironment",
              "DELETE",
              "/deployments/api/environments/{environmentId}",
              204,
              null,
              null),
          // qits-2175: the database move's three doors, for the CLI's `qits deployments database`.
          write(
              ProviderStates.AN_APPLICATION_HOLDING_A_DATABASE,
              "moveDatabase",
              "POST",
              "/deployments/api/database-moves",
              202,
              "{\"application\":\"{application}\",\"resource\":\"{resource}\","
                  + "\"server\":\"private\"}"),
          new Interaction(
              ProviderStates.A_FINISHED_DATABASE_MOVE,
              "listDatabaseMoves",
              "GET",
              "/deployments/api/database-moves",
              Map.of("application", "{application}"),
              200,
              null,
              null,
              List.of()),
          new Interaction(
              ProviderStates.A_FINISHED_DATABASE_MOVE,
              "getDatabaseMove",
              "GET",
              "/deployments/api/database-moves/{id}",
              200,
              null,
              null),
          // qits-2243: the operator's abort of a running move.
          new Interaction(
              ProviderStates.A_RUNNING_DATABASE_MOVE,
              "abortDatabaseMove",
              "POST",
              "/deployments/api/database-moves/{id}/abort",
              202,
              null,
              null),
          // qits-2523: the egress grant table qits-egress polls, with one route and empty.
          new Interaction(
              ProviderStates.AN_EGRESS_GRANT_TABLE_WITH_ONE_ROUTE,
              "getEgressGrants",
              "GET",
              "/deployments/api/egress-grants",
              200,
              null,
              null),
          new Interaction(
              ProviderStates.AN_EMPTY_EGRESS_GRANT_TABLE,
              "getEgressGrants",
              "GET",
              "/deployments/api/egress-grants",
              200,
              null,
              null),
          // qits-3262: the public claim table qits-public polls, with one claim.
          new Interaction(
              ProviderStates.A_PUBLIC_CLAIM_TABLE_WITH_ONE_CLAIM,
              "getPublicClaims",
              "GET",
              "/deployments/api/public-claims",
              200,
              null,
              null),
          // qits-2659: a project's route beside the application's, principal and cookie inject.
          new Interaction(
              ProviderStates.AN_EGRESS_GRANT_TABLE_WITH_A_PROJECT_ROUTE,
              "getEgressGrants",
              "GET",
              "/deployments/api/egress-grants",
              200,
              null,
              null),
          // qits-2215: the last split check, clean and with a bridged service.
          new Interaction(
              ProviderStates.A_CLEAN_SPLIT,
              "getSplitCheck",
              "GET",
              "/deployments/api/split-check",
              200,
              null,
              null),
          new Interaction(
              ProviderStates.A_BRIDGED_SERVICE,
              "getSplitCheck",
              "GET",
              "/deployments/api/split-check",
              200,
              null,
              null),
          // qits-3256: the resolver drift report, one service matching and one drifting.
          new Interaction(
              ProviderStates.A_PRIVATE_SERVICE_WHOSE_RESOLVERS_DRIFT,
              "getResolverDrift",
              "GET",
              "/deployments/api/resolver-drift",
              200,
              null,
              null),
          // qits-3270: the alignment answers the report before the move, 202.
          write(
              ProviderStates.A_PRIVATE_SERVICE_WHOSE_RESOLVERS_DRIFT,
              "alignResolvers",
              "POST",
              "/deployments/api/resolver-drift/align",
              202,
              null),
          // qits-3743: whether a repository has any active deployments or pending requests.
          new Interaction(
              ProviderStates.AN_APPLICATION_DEPLOYED,
              "getRepositoryActiveDeployments",
              "GET",
              "/deployments/api/repositories/{repoId}/active",
              200,
              null,
              null),
          new Interaction(
              ProviderStates.A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS,
              "getRepositoryActiveDeployments",
              "GET",
              "/deployments/api/repositories/{repoId}/active",
              200,
              null,
              null),
          // Recorded by GatedGoldenMasterRecordingTest: only a gated application answers 401.
          write(
              ProviderStates.THE_MACHINE_GATE_IS_ON,
              "softwareReleased",
              "POST",
              "/deployments/api/events/software-released",
              401,
              "{}"));

  /** The headers a gated interaction sends: a bearer no idp issued. */
  static final Map<String, String> GATED_HEADERS =
      Map.of("Authorization", "Bearer not-an-idp-token");

  /** Whether {@link GatedGoldenMasterRecordingTest} records this interaction instead of this test. */
  static boolean gated(Interaction interaction) {
    return ProviderStates.GATED.contains(interaction.state());
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern TEMPLATE_PARAM = Pattern.compile("\\{([^}]+)}");

  /** A {@code {param}} in a request body: a whole JSON string value. */
  private static final Pattern BODY_PARAM = Pattern.compile("\"\\{([A-Za-z][A-Za-z0-9]*)}\"");

  @Inject ProviderStates states;

  /**
   * The committed index's frozen params, slug → param → frozen value: what pins a param's frozen id
   * numbers ({@link Freezer#seed(Map, Map)}), read once before recording.
   */
  private Map<String, Map<String, String>> committedParams = Map.of();

  @Test
  void goldenMastersMatchTheProvider() throws IOException {
    Path dir = GoldenFiles.repositoryRoot().resolve("golden-masters");
    boolean update = GoldenFiles.updating();
    List<String> failures = new ArrayList<>();
    Set<String> written = new TreeSet<>();

    // slug -> recorded state, sorted by slug; operations sorted by operationId below
    Map<String, ObjectNode> indexStates = new TreeMap<>();
    Map<String, Map<String, ObjectNode>> indexOperations = new TreeMap<>();

    committedParams = committedParams(dir.resolve("index.json"));
    Set<String> takesBody = operationsTakingABody();
    for (Interaction interaction : INTERACTIONS) {
      if ((interaction.requestBody() != null) != takesBody.contains(interaction.operationId())) {
        failures.add(
            interaction.operationId()
                + (interaction.requestBody() != null
                    ? " takes no request body, but the recording sends one: record null."
                    : " takes a request body, but the recording sends none."));
      }
      // A gated answer is checked by the gated test; here only its index entry is built.
      Recorded recorded = gated(interaction) ? recordGated(interaction) : record(interaction);
      String slug = ProviderStates.slug(interaction.state());
      String file = slug + "/" + interaction.operationId() + ".json";

      ObjectNode state = indexStates.get(slug);
      if (state == null) {
        state = JsonNodeFactory.instance.objectNode();
        state.put("name", interaction.state());
        state.put("slug", slug);
        state.set("params", recorded.params());
        state.set("dependsOn", JsonNodeFactory.instance.arrayNode());
        indexStates.put(slug, state);
      } else if (!state.get("params").equals(recorded.params())) {
        failures.add("State '" + interaction.state() + "' froze to different params per operation");
      }

      ObjectNode operation = JsonNodeFactory.instance.objectNode();
      operation.put("operationId", interaction.operationId());
      operation.put("method", interaction.method());
      operation.put("path", interaction.path());
      if (!interaction.query().isEmpty()) {
        ObjectNode query = operation.putObject("query");
        new TreeMap<>(interaction.query()).forEach(query::put);
      }
      if (interaction.requestBody() != null) {
        operation.set("body", JSON.readTree(interaction.requestBody()));
      }
      if (gated(interaction)) {
        ObjectNode headers = operation.putObject("headers");
        new TreeMap<>(GATED_HEADERS).forEach(headers::put);
      }
      operation.put("status", interaction.status());
      operation.put("file", file);
      ObjectNode frozen = operation.putObject("frozen");
      frozen.set("ids", strings(recorded.freezer().idPaths()));
      frozen.set("instants", strings(recorded.freezer().instantPaths()));
      frozen.set("strings", strings(recorded.freezer().stringPaths()));
      if (interaction.listFilteredTo() == null) {
        frozen.putNull("listFilteredTo");
      } else {
        frozen.put("listFilteredTo", interaction.listFilteredTo());
      }
      if (indexOperations
              .computeIfAbsent(slug, k -> new TreeMap<>())
              .put(interaction.operationId(), operation)
          != null) {
        failures.add("Duplicate interaction " + file);
      }

      written.add(file);
      if (!gated(interaction)) {
        check(dir.resolve(file), GoldenJson.render(recorded.body()), update, failures);
      }
    }

    ObjectNode index = JsonNodeFactory.instance.objectNode();
    index.put("formatVersion", FORMAT_VERSION);
    index.put("provider", PROVIDER);
    ArrayNode stateArray = index.putArray("states");
    indexStates.forEach(
        (slug, state) -> {
          ArrayNode operations = state.putArray("operations");
          indexOperations.get(slug).values().forEach(operations::add);
          stateArray.add(state);
        });
    written.add("index.json");
    check(dir.resolve("index.json"), GoldenJson.render(index), update, failures);

    for (String stale : committedJson(dir)) {
      if (written.contains(stale)) {
        continue;
      }
      if (update) {
        Files.delete(dir.resolve(stale));
      } else {
        failures.add(
            dir.resolve(stale)
                + " is committed but no interaction records it any more — rerun with"
                + " -Dgolden.update=true to delete it.");
      }
    }

    if (!failures.isEmpty()) {
      throw new AssertionError(String.join("\n\n", failures));
    }
  }

  private static void check(Path golden, String actual, boolean update, List<String> failures) {
    String failure = GoldenFiles.check(golden, actual, update, UnaryOperator.identity());
    if (failure != null) {
      failures.add(failure);
    }
  }

  /** One interaction's frozen answer, its frozen params and what was frozen where. */
  record Recorded(JsonNode body, ObjectNode params, Freezer freezer) {}

  private Recorded record(Interaction interaction) throws IOException {
    ProviderStates.Setup setup = states.setUp(interaction.state());
    try {
      // A recorded call names its caller rather than leaning on a forward-auth dev user (epic
      // qits-543, qits-1362); the header is sent, not recorded, so the golden master stays the
      // consumer's shape.
      return call(
          interaction,
          setup,
          Map.of(
              "Authorization",
              SuiteBearers.forRequest(
                  interaction.method(), interaction.path())),
          committedParams.getOrDefault(ProviderStates.slug(interaction.state()), Map.of()));
    } finally {
      states.cleanUp();
    }
  }

  /** A gated interaction's index entry: its state's params, and the 401's empty answer. */
  private Recorded recordGated(Interaction interaction) {
    ProviderStates.Setup setup = states.setUp(interaction.state());
    try {
      return frozen(
          NullNode.getInstance(),
          interaction,
          setup,
          committedParams.getOrDefault(ProviderStates.slug(interaction.state()), Map.of()));
    } finally {
      states.cleanUp();
    }
  }

  /** Calls the interaction against the running application, in a state already set up. */
  static Recorded call(
      Interaction interaction,
      ProviderStates.Setup setup,
      Map<String, String> headers,
      Map<String, String> committedParams)
      throws IOException {
    Map<String, String> params = setup.params();

    var request = given().headers(headers).queryParams(expandAll(interaction.query(), params));
    if (interaction.requestBody() != null) {
      request =
          request
              .contentType("application/json")
              .body(expand(interaction.requestBody(), params, BODY_PARAM));
    } else {
      // As a body-less call is sent: RestAssured would otherwise add a form content type.
      request = request.noContentType();
    }
    Response response =
        request.when().request(interaction.method(), expand(interaction.path(), params));
    String raw = response.asString();
    if (response.statusCode() != interaction.status()) {
      throw new AssertionError(
          interaction.method()
              + " "
              + interaction.path()
              + " in state '"
              + interaction.state()
              + "' answered "
              + response.statusCode()
              + ", expected "
              + interaction.status()
              + ": "
              + raw);
    }
    // An answer with no body (the intake's 202) is recorded as null: there is nothing to bind.
    JsonNode body = raw.isBlank() ? NullNode.getInstance() : JSON.readTree(raw);
    if (body.isObject()) {
      interaction.dropped().forEach(((ObjectNode) body)::remove);
    }
    return frozen(body, interaction, setup, committedParams);
  }

  /** The answer reduced and frozen, with the state's params frozen the same way. */
  static Recorded frozen(
      JsonNode body,
      Interaction interaction,
      ProviderStates.Setup setup,
      Map<String, String> committedParams) {
    Map<String, String> params = setup.params();
    // An entry is the state's own when it mentions an id the state created or a unique token: a
    // pin carries only the application's name, and the name is where the token is. Other params
    // (a version) are shared by every state's entries, so they select nothing.
    List<String> mine = new ArrayList<>();
    params.values().stream().filter(v -> Freezer.UUID.matcher(v).matches()).forEach(mine::add);
    mine.addAll(setup.uniqueTokens());
    body = recordable(body, interaction, mine, setup.uniqueTokens());

    Freezer freezer =
        new Freezer().seed(params, committedParams).uniqueTokens(setup.uniqueTokens());
    ObjectNode frozenParams = JsonNodeFactory.instance.objectNode();
    params.forEach((k, v) -> frozenParams.put(k, freezer.freezeParam(v)));
    return new Recorded(freezer.freeze(body), frozenParams, freezer);
  }

  /**
   * The answer reduced to what the state controls: the {@code listFilteredTo} array keeps only the
   * entries mentioning an id the state created (its param values), and a {@code sortedBy} array is
   * put in seed order — by the field's value with the state's unique tokens blanked out, since a
   * random token would otherwise decide where its entry sorts. Package-private for the machinery
   * test.
   */
  static JsonNode recordable(
      JsonNode body,
      Interaction interaction,
      Collection<String> createdIds,
      Collection<String> uniqueTokens) {
    JsonNode out = body.deepCopy();
    if (interaction.listFilteredTo() != null) {
      ArrayNode list = array(out, interaction.listFilteredTo());
      ArrayNode kept = JsonNodeFactory.instance.arrayNode();
      for (JsonNode entry : list) {
        String text = entry.toString();
        if (createdIds.stream().anyMatch(text::contains)) {
          kept.add(entry);
        }
      }
      list.removeAll();
      list.addAll(kept);
    }
    if (interaction.sortedBy() != null) {
      String[] parts = interaction.sortedBy().split(":", 2);
      ArrayNode list = array(out, parts[0]);
      List<JsonNode> entries = new ArrayList<>();
      list.forEach(entries::add);
      String[] field = parts[1].split("\\.");
      entries.sort(
          Comparator.comparing(
              entry -> {
                JsonNode node = entry;
                for (String f : field) {
                  node = node.path(f);
                }
                String key = node.asText();
                for (String token : uniqueTokens) {
                  key = key.replace(token, "");
                }
                return key;
              }));
      list.removeAll();
      list.addAll(entries);
    }
    return out;
  }

  /** The array at a {@code $.a.b} path — the only JSONPath shape the table uses. */
  private static ArrayNode array(JsonNode root, String path) {
    if (!path.startsWith("$.")) {
      throw new IllegalArgumentException("Only $.a.b paths are supported: " + path);
    }
    JsonNode node = root;
    for (String segment : path.substring(2).split("\\.")) {
      node = node.path(segment);
    }
    if (!node.isArray()) {
      throw new IllegalStateException(path + " is not an array in " + root);
    }
    return (ArrayNode) node;
  }

  private static Map<String, String> expandAll(Map<String, String> query, Map<String, String> params) {
    Map<String, String> out = new TreeMap<>();
    query.forEach((k, v) -> out.put(k, expand(v, params)));
    return out;
  }

  private static String expand(String template, Map<String, String> params) {
    return expand(template, params, TEMPLATE_PARAM);
  }

  private static String expand(String template, Map<String, String> params, Pattern param) {
    Matcher m = param.matcher(template);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String value = params.get(m.group(1));
      if (value == null) {
        throw new IllegalStateException(
            "Path " + template + " names {" + m.group(1) + "}, which the state does not return");
      }
      String replacement =
          param == BODY_PARAM ? JsonNodeFactory.instance.textNode(value).toString() : value;
      m.appendReplacement(out, Matcher.quoteReplacement(replacement));
    }
    m.appendTail(out);
    return out.toString();
  }

  /** The operationIds whose operation declares a request body, read off the served openapi. */
  private static Set<String> operationsTakingABody() throws IOException {
    JsonNode paths =
        JSON.readTree(
                given()
                    .when()
                    .get("/deployments/q/openapi?format=json")
                    .then()
                    .statusCode(200)
                    .extract()
                    .asString())
            .path("paths");
    Set<String> ids = new TreeSet<>();
    paths.forEach(
        path ->
            path.forEach(
                operation -> {
                  if (operation.has("operationId") && operation.has("requestBody")) {
                    ids.add(operation.get("operationId").asText());
                  }
                }));
    return ids;
  }

  private static ArrayNode strings(List<String> values) {
    ArrayNode out = JsonNodeFactory.instance.arrayNode();
    values.forEach(out::add);
    return out;
  }

  /**
   * slug → frozen params of every state in the committed index ({@code states[].slug}, {@code
   * states[].params}); empty when there is no index yet.
   */
  static Map<String, Map<String, String>> committedParams(Path index) throws IOException {
    if (!Files.isRegularFile(index)) {
      return Map.of();
    }
    Map<String, Map<String, String>> out = new TreeMap<>();
    for (JsonNode state : JSON.readTree(index.toFile()).path("states")) {
      Map<String, String> params = new TreeMap<>();
      state.path("params").fields().forEachRemaining(p -> params.put(p.getKey(), p.getValue().asText()));
      out.put(state.path("slug").asText(), params);
    }
    return out;
  }

  /** Every committed {@code .json} under the directory, relative and {@code /}-separated. */
  private static List<String> committedJson(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(dir)) {
      return files
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .map(p -> dir.relativize(p).toString().replace('\\', '/'))
          .sorted()
          .toList();
    }
  }
}
