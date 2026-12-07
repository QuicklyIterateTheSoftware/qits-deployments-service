package eu.wohlben.qits.deployments.contracts;

import static io.restassured.RestAssured.given;

import eu.wohlben.qits.deployments.api.SuiteBearers;
import eu.wohlben.qits.deployments.deployments.control.ArtifactPurge;
import eu.wohlben.qits.deployments.deployments.control.DeployService;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.DeploymentSpecParser;
import eu.wohlben.qits.deployments.deployments.control.EdgeRoutePusher;
import eu.wohlben.qits.deployments.deployments.control.EdgeRouteTables;
import eu.wohlben.qits.deployments.deployments.control.EgressDeclarations;
import eu.wohlben.qits.deployments.deployments.control.EgressGrantTables;
import eu.wohlben.qits.deployments.deployments.control.FakeArtifactPurge;
import eu.wohlben.qits.deployments.deployments.control.FakeDeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.FakeEdgeRouteClient;
import eu.wohlben.qits.deployments.deployments.control.FakeProjectDirectory;
import eu.wohlben.qits.deployments.deployments.control.FakeSpecSource;
import eu.wohlben.qits.deployments.deployments.control.ProjectEgressGrants;
import eu.wohlben.qits.deployments.deployments.control.RepositoryRef;
import eu.wohlben.qits.deployments.deployments.control.SpecSource;
import eu.wohlben.qits.deployments.deployments.control.SplitCheck;
import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove;
import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdEdgeRouteTable;
import eu.wohlben.qits.deployments.deployments.entity.PdEgressDeclaration;
import eu.wohlben.qits.deployments.deployments.entity.PdEgressGrantTable;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.restassured.http.ContentType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * <b>qits-deployments' provider states</b> (ticket qits-1149): each seeds what one consumer
 * situation needs, through this service's own API as its tests do, and hands back the ids as
 * parameters.
 *
 * <p>Two callers: {@link GoldenMasterRecordingTest} runs a state before recording each operation
 * that names it, and {@link ConsumerPactVerificationTest}'s {@code @State} methods delegate here.
 * Both call {@link #cleanUp()} afterwards.
 *
 * <p>Every name carries a random token, because the suite shares one database and an environment
 * name is unique; the recorder freezes the token. A designated environment cannot be torn down, so
 * the deployed state leaves its environment behind — every list it is read from is filtered to the
 * state's own entries.
 */
@ApplicationScoped
public class ProviderStates {

  public static final String AN_ENVIRONMENT = "an environment";
  public static final String AN_APPLICATION_DEPLOYED = "an application deployed in an environment";
  public static final String THE_PLATFORM_ENVIRONMENT = "the platform environment exists";
  public static final String NO_ENVIRONMENT_OF_THE_NAME = "no environment of the name";
  public static final String A_RELEASED_VERSION = "a released version of a deployable repository";
  public static final String AN_APPLICATION_WITH_A_ROLLBACK =
      "an application serving with a rollback version";
  public static final String AN_APPLICATION_HOLDING_A_SERVICE_CLIENT =
      "an application holding a service client";

  /** Named by qits-platform-access-monorepo's {@code DeploymentsContract} (qits-1924). */
  public static final String AN_APPLICATION_WITH_SETTINGS =
      "an application with settings in an environment";

  /** Named by qits-platform-access-monorepo's {@code DeploymentsContract} (qits-1924). */
  public static final String AN_APPLICATION_WITH_CHANGED_SETTINGS =
      "an application whose settings changed since its deployment";

  public static final String A_DEPLOYMENT_REQUEST = "a deployment request that deployed";

  /**
   * One release HELD for a person's approval (qits-2268): its request {@code UNMET}, unsettled,
   * pointing at no deployment, naming the release request it came from. {@code id} is the request.
   * Named by qits-platform-access-monorepo's {@code qits deployments requests approve} — the approval
   * answers 200 — and by a read of the held request.
   */
  public static final String A_HELD_DEPLOYMENT_REQUEST = "a deployment request held for approval";

  /**
   * One release HELD for a person's answer (qits-2271), the way {@link #A_HELD_DEPLOYMENT_REQUEST}
   * is, but its own: an approval mutates that state, so a decline cannot share it. Its release
   * request is {@link #DECLINE_RELEASE_REQUEST} and its version {@link #DECLINE_VERSION}. {@code id}
   * is the request. Named by qits-platform-access-monorepo's {@code qits deployments requests
   * decline} — the decline answers 200 — and by a read of the held request.
   */
  public static final String A_HELD_DEPLOYMENT_REQUEST_FOR_DECLINE =
      "a deployment request held for decline";
  public static final String AN_APPLICATION_RUNNING = "an application running in an environment";
  public static final String AN_APPLICATION_WITH_A_FAILED_DEPLOYMENT =
      "an application whose only deployment failed";
  public static final String A_DECOMMISSIONED_APPLICATION =
      "an application decommissioned with its artifacts purged";
  public static final String A_SERVICE_LINKED_INTO_AN_ENVIRONMENT =
      "a service linked into an environment";
  public static final String AN_ENVIRONMENT_TO_TEAR_DOWN = "an environment to tear down";

  /**
   * One release whose main file declares {@code variants: private} (qits-1976), both applications
   * deployed ACTIVE in a designated environment: the main {@code contract-app-<token>} and the
   * variant {@code contract-app-<token>-private}, same {@code repoId} and {@code version}. Its main
   * request names {@code variants: ["private"]}, and {@code ?includeVariants=true} lists the
   * variant's request beside it (qits-2296) — what qits-projects reads to wait for a whole release.
   */
  public static final String A_RELEASE_WITH_A_VARIANT = "a release with a variant deployed";

  /**
   * One project's releases (qits-2315), as the landing app's project page reads them through
   * {@code ?projectId=}: one release deployed ACTIVE through a MET gate, announced with priority
   * {@link #PROJECT_PRIORITY}, and a later one of another application HELD at the gate — {@code
   * UNMET}, unsettled, no deployment. Both rows carry {@code projectId}, the state's one param.
   * Newest-first, so the held request is listed first.
   */
  public static final String A_PROJECT_WITH_DEPLOYMENT_REQUESTS =
      "a project with deployment requests";

  /**
   * A project no release of which was ever announced (qits-2315): {@code ?projectId=} answers an
   * empty list, not a 404 — this component holds no project rows. Seeds nothing.
   */
  public static final String A_PROJECT_WITH_NO_DEPLOYMENT_REQUESTS =
      "a project with no deployment requests";

  /**
   * A repoId/version pair nothing in the database carries (qits-2323): the landing app's
   * by-release page, empty state. Seeds nothing; {@code ?repoId=&version=&includeVariants=true}
   * answers an empty list.
   */
  public static final String A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS =
      "a release with no deployment requests";

  /**
   * One release deployed ACTIVE through a MET gate, the main application only — no variant
   * (qits-2323): {@code ?repoId=&version=&includeVariants=true} answers exactly one row, the
   * landing app's by-release redirect. Reuses {@link #aDeploymentRequest()}'s own seeding;
   * {@code deploymentRequestId} is the request that deployed it.
   */
  public static final String A_RELEASE_WITH_ONE_DEPLOYMENT_REQUEST =
      "a release with one deployment request";

  /**
   * One application deployed ACTIVE whose spec declares a postgres resource {@code db}, its claim on
   * the public server, and both postgres servers running in its tier — what an operator's database
   * move (qits-2175) is asked of. Named by qits-platform-access-monorepo's {@code qits deployments
   * database move}.
   */
  public static final String AN_APPLICATION_HOLDING_A_DATABASE =
      "an application holding a database";

  /**
   * One database move that finished: moved from the public server to the private one, both sides'
   * counts equal, the source kept until its retention runs out. Named by the CLI's {@code moves} and
   * {@code move-status}.
   */
  public static final String A_FINISHED_DATABASE_MOVE = "a database move that finished";

  /**
   * One database move EXTRACTING — the step an operator's abort (qits-2243) kills. Named by the
   * CLI's {@code qits deployments database abort}. Clean-up settles the row, so no later restart
   * settle in the suite finds an unfinished move it never started.
   */
  public static final String A_RUNNING_DATABASE_MOVE = "a database move that is running";

  /**
   * Both edges' route tables built (epic qits-2174) from two labelled services: {@code
   * contract-routes-public} (public, host {@code contract-pub}) and {@code contract-routes-private}
   * (private, host {@code contract-priv}) in {@code dev}, at {@link #ROUTE_TABLES_BUILT_AT} — so the
   * version is that instant's epoch millis, every run. {@code edge} is {@code private}: the private
   * edge's fetch at its start is the one consumer of {@code getEdgeRoutes}.
   */
  public static final String TWO_EDGES_WITH_ROUTES = "two edges with routes";

  /**
   * {@link #TWO_EDGES_WITH_ROUTES}'s tables, then pushed to both push targets (qits-3186), the
   * private and the overlay edge, each of which stores the private table it was sent: every target
   * is {@code HEALTHY} at that table's version. What {@code getEdgeRouteStatus} answers once the
   * edges hold what qits-deployments sent them.
   */
  public static final String TWO_EDGES_HOLDING_THEIR_ROUTE_TABLES =
      "two edges holding their route tables";

  /**
   * The egress grant table (epic qits-2523) holding one route: {@code qits-edge}, deployed ACTIVE at
   * {@link #EGRESS_VERSION} in a tier of its own, whose {@code egress.yml} grants {@code hetzner} →
   * {@code https://api.hetzner.cloud} with the secret {@code HETZNER_DNS} injected as a bearer, for
   * GET, POST, PUT and DELETE. Every other declaration is cleared first, and the table is built at
   * {@link #EGRESS_TABLE_BUILT_AT}, so its version is that instant's epoch millis every run.
   */
  public static final String AN_EGRESS_GRANT_TABLE_WITH_ONE_ROUTE =
      "an egress grant table with one route";

  /**
   * The public claim table (qits-3262) holding one claim: {@code qits-onboarding-service}, deployed
   * ACTIVE at {@link #EGRESS_VERSION} in a tier of its own, whose {@code public.yml} claims {@code
   * /onboarding/api/redeem}. Every other public declaration is cleared first, and the table is built
   * at {@link #EGRESS_TABLE_BUILT_AT}, so its version is that instant's epoch millis every run.
   */
  public static final String A_PUBLIC_CLAIM_TABLE_WITH_ONE_CLAIM =
      "a public claim table with one claim";

  /** The egress grant table with no route and no refusal, built at {@link #EGRESS_TABLE_BUILT_AT}. */
  public static final String AN_EMPTY_EGRESS_GRANT_TABLE = "an empty egress grant table";

  /**
   * The egress grant table (qits-2659) holding {@link #AN_EGRESS_GRANT_TABLE_WITH_ONE_ROUTE}'s
   * application route ({@code application:qits-edge}) and one PROJECT route: project {@code
   * projectId} (slug {@link #EGRESS_PROJECT_SLUG}), whose wrapper {@link #EGRESS_WRAPPER} declares
   * {@code portal} → {@code https://portal.example.com} with the secret {@code SESSION} injected as
   * the cookie {@code sid}, for GET and HEAD — granted as {@code principal: "project:<projectId>"},
   * the secret resolved to {@code PROJECT_CONTRACT_SESSION}, at the wrapper's {@code main} commit.
   * Built at {@link #EGRESS_TABLE_BUILT_AT}.
   */
  public static final String AN_EGRESS_GRANT_TABLE_WITH_A_PROJECT_ROUTE =
      "an egress grant table with a project route";

  /** The project the project-route state grants: its id is the state's {@code projectId} param. */
  static final String EGRESS_PROJECT_ID = "6f1d2c3b-4a59-4e68-8d7c-0b1a2c3d4e5f";

  static final String EGRESS_PROJECT_SLUG = "contract";

  static final String EGRESS_WRAPPER = "contract-wrapper";

  static final String EGRESS_WRAPPER_ID = "5e0c1b2a-3948-4d57-9c6b-fa0918273645";

  /** The project-route state's wrapper file. */
  static final String PROJECT_EGRESS_YML =
      """
      version: 1
      routes:
        - name: portal
          target: https://portal.example.com
          secret: SESSION
          inject: cookie:sid
          methods: [GET, HEAD]
      """;

  /** When the egress states build their table: its version is this instant's epoch millis. */
  static final Instant EGRESS_TABLE_BUILT_AT = Instant.parse("2025-11-25T09:00:00Z");

  /** The version the egress state's qits-edge runs. */
  static final String EGRESS_VERSION = "2026.1201.101010";

  /** The egress state's declaration, as qits-edge's repository would carry it. */
  static final String EGRESS_YML =
      """
      version: 1
      routes:
        - name: hetzner
          target: https://api.hetzner.cloud
          secret: HETZNER_DNS
          inject: bearer
          methods: [GET, POST, PUT, DELETE]
      """;

  /**
   * The last split check (qits-2215) found nothing: {@code contract-split-public} on qits-net and
   * {@code contract-split-private} (host {@code contract-split}) on qits-private, each as its
   * placement label says, and the private one answered 404 by the public edge — checked at {@link
   * #SPLIT_CHECKED_AT}.
   */
  public static final String A_CLEAN_SPLIT = "a clean split";

  /**
   * The last split check (qits-2215) found {@code contract-split-public} on both qits-net and
   * qits-private — bridged, and misplaced against its {@code qits-net} label — while the private app
   * was still refused by the public edge.
   */
  public static final String A_BRIDGED_SERVICE = "a bridged service";

  /**
   * The resolver drift report (qits-3256): two private services, {@code contract-match} whose
   * live resolvers are the wanted list and {@code contract-drift} whose VIP moved, so its next
   * deployment updates them by a rolling update.
   */
  public static final String A_PRIVATE_SERVICE_WHOSE_RESOLVERS_DRIFT =
      "a private service whose resolvers drift";

  /** When the split-check states ran their check. */
  static final Instant SPLIT_CHECKED_AT = Instant.parse("2025-11-16T09:30:00Z");

  /** When the route-table state builds its tables: its version is this instant's epoch millis. */
  static final Instant ROUTE_TABLES_BUILT_AT = Instant.parse("2025-11-13T09:20:00Z");

  /**
   * The machine gate is on: a bearer no idp issued answers 401. Only {@code
   * MachineGuardEnforcedProfile} runs the service gated, so only {@link
   * GatedGoldenMasterRecordingTest} and {@link GatedConsumerPactVerificationTest} use this state. It
   * seeds nothing.
   */
  public static final String THE_MACHINE_GATE_IS_ON = "the machine gate is on";

  /** States only a gated application can answer for. */
  public static final Set<String> GATED = Set.of(THE_MACHINE_GATE_IS_ON);

  /** A {@code @PactFilter} regex matching every state except the gated ones. */
  public static final String UNGATED_STATES = "^(?!" + THE_MACHINE_GATE_IS_ON + "$).*";

  /** The release request the held state's release came from. */
  static final String HELD_RELEASE_REQUEST = "contract-app-rr-1";

  /** The release request the decline state's release came from. */
  static final String DECLINE_RELEASE_REQUEST = "contract-app-rr-2";

  /** The released version the decline state holds — distinct from {@link #VERSION}. */
  static final String DECLINE_VERSION = "2026.103.120000";

  /** {@link #A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS}'s {@code repoId} — nothing in the database carries it. */
  static final String NO_DEPLOYMENT_REQUESTS_REPO_ID = "contract-app-no-requests";

  /** {@link #A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS}'s {@code version} — nothing in the database carries it. */
  static final String NO_DEPLOYMENT_REQUESTS_VERSION = "2026.104.120000";

  /** The priority the project state's deployed release was announced with. */
  static final String PROJECT_PRIORITY = "HIGH";

  /** The release request the project state's held release came from. */
  static final String PROJECT_RELEASE_REQUEST = "contract-app-rr-3";

  /** The released version the deployed states ship. */
  static final String VERSION = "2026.101.120000";

  /** The plain setting the settings state seeds; its {@code key} param. */
  static final String PLAIN_SETTING = "LOG_LEVEL";

  /** What the orchestrator double answers the failed-deployment states' release with. */
  static final String CONVERGENCE_FAILURE = "task exited with code 1 before it went healthy";

  /** The version the rollback state ships second, so {@link #VERSION} is its rollback target. */
  static final String NEXT_VERSION = "2026.102.120000";

  /** The image both postgres servers run on the orchestrator double, for the move's containers. */
  static final String POSTGRES_IMAGE = "registry.qits.dev.localhost/qits/qits-oci-postgresql:2026.101.120000";

  /**
   * What a state hands back: its parameters, keys sorted, and its unique tokens.
   *
   * @param params the state's parameters, keys sorted — what a pact {@code @State} method returns.
   *     A UUID's frozen number in a param — the whole value or embedded in it — is sticky to the
   *     committed {@code golden-masters/index.json} ({@link Freezer#seed(Map, Map)}): adding or
   *     removing a param never renumbers the others
   * @param uniqueTokens random tokens the state had to put into names to keep them unique
   */
  public record Setup(Map<String, String> params, List<String> uniqueTokens) {}

  @Inject FakeDeploymentDriver driver;
  @Inject FakeSpecSource specs;
  @Inject FakeArtifactPurge artifacts;
  @Inject DeployService deployService;
  @Inject EdgeRouteTables edgeRouteTables;
  @Inject EdgeRoutePusher edgeRoutePusher;
  @Inject FakeEdgeRouteClient edgeRouteClient;
  @Inject EgressDeclarations egressDeclarations;
  @Inject EgressGrantTables egressGrants;
  @Inject eu.wohlben.qits.deployments.deployments.control.PublicDeclarations publicDeclarations;
  @Inject eu.wohlben.qits.deployments.deployments.control.PublicClaimTables publicClaims;
  @Inject FakeProjectDirectory projectDirectory;
  @Inject ProjectEgressGrants projectGrants;
  @Inject SplitCheck splitCheck;

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();
  private final List<String> removable = Collections.synchronizedList(new ArrayList<>());

  /** Catalogue services a state registered by hand: clean-up deletes them. */
  private final List<String> removableServices = Collections.synchronizedList(new ArrayList<>());

  /** Database moves a state left unfinished: clean-up settles them, the worker never ran them. */
  private final List<String> runningMoves = Collections.synchronizedList(new ArrayList<>());

  /** Environments a release was announced into: clean-up waits for their deployments to finish. */
  private final List<String> settling = Collections.synchronizedList(new ArrayList<>());

  public ProviderStates() {
    states.put(AN_ENVIRONMENT, this::anEnvironment);
    states.put(AN_APPLICATION_DEPLOYED, this::anApplicationDeployed);
    states.put(THE_PLATFORM_ENVIRONMENT, this::thePlatformEnvironment);
    states.put(NO_ENVIRONMENT_OF_THE_NAME, this::noEnvironmentOfTheName);
    states.put(A_RELEASED_VERSION, this::aReleasedVersion);
    states.put(AN_APPLICATION_WITH_A_ROLLBACK, this::anApplicationWithARollback);
    states.put(AN_APPLICATION_HOLDING_A_SERVICE_CLIENT, this::anApplicationHoldingAServiceClient);
    states.put(THE_MACHINE_GATE_IS_ON, this::theMachineGateIsOn);
    states.put(AN_APPLICATION_WITH_SETTINGS, this::anApplicationWithSettings);
    states.put(AN_APPLICATION_WITH_CHANGED_SETTINGS, this::anApplicationWithChangedSettings);
    states.put(A_DEPLOYMENT_REQUEST, this::aDeploymentRequest);
    states.put(A_HELD_DEPLOYMENT_REQUEST, this::aHeldDeploymentRequest);
    states.put(
        A_HELD_DEPLOYMENT_REQUEST_FOR_DECLINE,
        () -> aHeldDeploymentRequest(DECLINE_VERSION, DECLINE_RELEASE_REQUEST));
    states.put(AN_APPLICATION_RUNNING, this::anApplicationRunning);
    states.put(AN_APPLICATION_WITH_A_FAILED_DEPLOYMENT, this::anApplicationWithAFailedDeployment);
    states.put(A_DECOMMISSIONED_APPLICATION, this::aDecommissionedApplication);
    states.put(A_SERVICE_LINKED_INTO_AN_ENVIRONMENT, this::aServiceLinkedIntoAnEnvironment);
    states.put(AN_ENVIRONMENT_TO_TEAR_DOWN, this::anEnvironmentToTearDown);
    states.put(A_RELEASE_WITH_A_VARIANT, this::aReleaseWithAVariant);
    states.put(A_PROJECT_WITH_DEPLOYMENT_REQUESTS, this::aProjectWithDeploymentRequests);
    states.put(A_PROJECT_WITH_NO_DEPLOYMENT_REQUESTS, this::aProjectWithNoDeploymentRequests);
    states.put(A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS, this::aReleaseWithNoDeploymentRequests);
    states.put(A_RELEASE_WITH_ONE_DEPLOYMENT_REQUEST, this::aReleaseWithOneDeploymentRequest);
    states.put(AN_APPLICATION_HOLDING_A_DATABASE, this::anApplicationHoldingADatabase);
    states.put(A_FINISHED_DATABASE_MOVE, this::aFinishedDatabaseMove);
    states.put(A_RUNNING_DATABASE_MOVE, this::aRunningDatabaseMove);
    states.put(TWO_EDGES_WITH_ROUTES, this::twoEdgesWithRoutes);
    states.put(TWO_EDGES_HOLDING_THEIR_ROUTE_TABLES, this::twoEdgesHoldingTheirRouteTables);
    states.put(AN_EGRESS_GRANT_TABLE_WITH_A_PROJECT_ROUTE, this::anEgressGrantTableWithAProjectRoute);
    states.put(AN_EGRESS_GRANT_TABLE_WITH_ONE_ROUTE, this::anEgressGrantTableWithOneRoute);
    states.put(AN_EMPTY_EGRESS_GRANT_TABLE, this::anEmptyEgressGrantTable);
    states.put(A_PUBLIC_CLAIM_TABLE_WITH_ONE_CLAIM, this::aPublicClaimTableWithOneClaim);
    states.put(A_CLEAN_SPLIT, () -> aSplitCheck(false));
    states.put(A_BRIDGED_SERVICE, () -> aSplitCheck(true));
    states.put(A_PRIVATE_SERVICE_WHOSE_RESOLVERS_DRIFT, this::aPrivateServiceWhoseResolversDrift);
  }

  /** Every state name this provider answers for. */
  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  /** Runs the named state; an unknown name is a programming error, not an empty state. */
  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    return setup.get();
  }

  /** {@link #setUp} for a pact {@code @State} method, which returns only the params. */
  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  /**
   * Waits for every announced release to finish deploying, so it cannot land in the next state's
   * environment, then tears down every environment a state created that can be torn down.
   */
  public void cleanUp() {
    List<String> announced;
    synchronized (settling) {
      announced = List.copyOf(settling);
      settling.clear();
    }
    announced.forEach(ProviderStates::drain);
    // A project the egress project-route state listed must not grant routes to the next state or
    // to another suite sharing this application (qits-2659).
    projectDirectory.reset();
    projectGrants.refresh();
    // A scale, a restart or a retirement an interaction queued runs on the deploy worker: let it
    // finish here, so it cannot act on the fakes while the next state seeds.
    awaitIdle();
    List<String> ids;
    synchronized (removable) {
      ids = List.copyOf(removable);
      removable.clear();
    }
    for (String id : ids) {
      given()
          .header("Authorization", SuiteBearers.platform())
          .when().delete("/deployments/api/environments/" + id);
    }
    List<String> services;
    synchronized (removableServices) {
      services = List.copyOf(removableServices);
      removableServices.clear();
    }
    for (String name : services) {
      given()
          .header("Authorization", SuiteBearers.platform())
          .when().delete("/deployments/api/services/" + name);
    }
    List<String> moves;
    synchronized (runningMoves) {
      moves = List.copyOf(runningMoves);
      runningMoves.clear();
    }
    for (String id : moves) {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                PdDatabaseMove row = PdDatabaseMove.findById(id);
                if (row != null) {
                  row.state = PdDatabaseMoveState.ABORTED;
                  row.finishedAt = Instant.now();
                }
              });
    }
  }

  /** See {@link #TWO_EDGES_WITH_ROUTES}: both tables rebuilt from nothing, at a fixed instant. */
  private Setup twoEdgesWithRoutes() {
    awaitIdle();
    driver.reset();
    driver.scriptLabelledServices(
        List.of(
            routed("contract-routes-public", "public", "contract-pub", "platform.Contract:40"),
            routed("contract-routes-private", "private", "contract-priv", null)));
    QuarkusTransaction.requiringNew().run(() -> PdEdgeRouteTable.deleteAll());
    edgeRouteTables.rebuild(ROUTE_TABLES_BUILT_AT);
    Map<String, String> params = new TreeMap<>();
    params.put("edge", EdgeRouteTables.PRIVATE);
    return new Setup(params, List.of());
  }

  /**
   * See {@link #TWO_EDGES_HOLDING_THEIR_ROUTE_TABLES}: {@link #twoEdgesWithRoutes}, then each push
   * target's own edge reaching healthy pushes it the stored table. The fake edge starts empty, so
   * each push is stored and replaces whatever the pusher last observed of that target.
   */
  private Setup twoEdgesHoldingTheirRouteTables() {
    Setup setup = twoEdgesWithRoutes();
    edgeRouteClient.reset();
    edgeRoutePusher.afterDeploy(EdgeRouteTables.PRIVATE_EDGE_APPLICATION);
    edgeRoutePusher.afterDeploy(EdgeRouteTables.OVERLAY_EDGE_APPLICATION);
    return new Setup(new TreeMap<>(), setup.uniqueTokens());
  }

  /**
   * See {@link #AN_EGRESS_GRANT_TABLE_WITH_ONE_ROUTE}. The deployment row is written directly, in a
   * tier clean-up deletes (and its rows with it): a release through the worker would designate the
   * tier, which clean-up cannot delete, and a second run would then find the first run's ACTIVE
   * qits-edge joined to the same declaration. The declaration goes the production way — the fake git
   * host answers the file and {@link EgressDeclarations#record} reads, parses and stores it.
   */
  private Setup anEgressGrantTableWithOneRoute() {
    return new Setup(new TreeMap<>(), List.of(egressEdgeRoute()));
  }

  /**
   * See {@link #AN_EGRESS_GRANT_TABLE_WITH_A_PROJECT_ROUTE}: the one-route state's qits-edge, then a
   * project the fake qits-projects lists, whose wrapper the fake git host answers, read the
   * production way ({@link ProjectEgressGrants#refresh}).
   */
  private Setup anEgressGrantTableWithAProjectRoute() {
    String token = egressEdgeRoute();
    projectDirectory.project(EGRESS_PROJECT_ID, EGRESS_PROJECT_SLUG, EGRESS_WRAPPER_ID, EGRESS_WRAPPER);
    specs.scriptText(EGRESS_WRAPPER, SpecSource.EGRESS_PATH, PROJECT_EGRESS_YML);
    projectGrants.refresh();
    egressGrants.current(EGRESS_TABLE_BUILT_AT);
    Map<String, String> params = new TreeMap<>();
    params.put("projectId", EGRESS_PROJECT_ID);
    return new Setup(params, List.of(token));
  }

  /** The one-route state's body: qits-edge ACTIVE with its hetzner route; the unique token. */
  private String egressEdgeRoute() {
    awaitIdle();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, false);
    removable.add(environmentId);
    clearEgress();
    String application = "qits-edge";
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeployment row = new PdDeployment();
              row.id = UUID.randomUUID().toString();
              row.applicationName = application;
              row.environmentId = environmentId;
              row.version = EGRESS_VERSION;
              row.status = PdDeploymentStatus.ACTIVE;
              row.createdAt = EGRESS_TABLE_BUILT_AT;
              row.finishedAt = EGRESS_TABLE_BUILT_AT;
              row.persist();
            });
    specs.scriptText(application, SpecSource.EGRESS_PATH, EGRESS_YML);
    egressDeclarations.record(RepositoryRef.ofId(application), application, EGRESS_VERSION);
    egressGrants.current(EGRESS_TABLE_BUILT_AT);
    return token;
  }

  /** See {@link #AN_EMPTY_EGRESS_GRANT_TABLE}: no declaration anywhere, the table built from that. */
  private Setup anEmptyEgressGrantTable() {
    awaitIdle();
    clearEgress();
    egressGrants.current(EGRESS_TABLE_BUILT_AT);
    return new Setup(new TreeMap<>(), List.of());
  }

  /**
   * Every egress declaration, every project grant and the stored table, gone: the egress states
   * start from nothing.
   */
  /**
   * See {@link #A_PUBLIC_CLAIM_TABLE_WITH_ONE_CLAIM}: written like the egress state, the declaration
   * read the production way ({@code PublicDeclarations#record}).
   */
  private Setup aPublicClaimTableWithOneClaim() {
    awaitIdle();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, false);
    removable.add(environmentId);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.deployments.deployments.entity.PdPublicDeclaration.deleteAll();
              eu.wohlben.qits.deployments.deployments.entity.PdPublicClaimTable.deleteAll();
            });
    String application = "qits-onboarding-service";
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeployment row = new PdDeployment();
              row.id = UUID.randomUUID().toString();
              row.applicationName = application;
              row.environmentId = environmentId;
              row.version = EGRESS_VERSION;
              row.status = PdDeploymentStatus.ACTIVE;
              row.createdAt = EGRESS_TABLE_BUILT_AT;
              row.finishedAt = EGRESS_TABLE_BUILT_AT;
              row.persist();
            });
    specs.scriptText(
        application, SpecSource.PUBLIC_PATH, "version: 1\nclaims:\n  - prefix: /onboarding/api/redeem\n");
    publicDeclarations.record(
        RepositoryRef.ofId(application), application, EGRESS_VERSION, SpecSource.PUBLIC_PATH);
    publicClaims.current(EGRESS_TABLE_BUILT_AT);
    return new Setup(new TreeMap<>(), List.of(token));
  }

  private void clearEgress() {
    projectDirectory.reset();
    projectGrants.refresh();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdEgressDeclaration.deleteAll();
              PdEgressGrantTable.deleteAll();
            });
  }

  /** See {@link #A_CLEAN_SPLIT} and {@link #A_BRIDGED_SERVICE}: one check, at a fixed instant. */
  private Setup aSplitCheck(boolean bridged) {
    awaitIdle();
    driver.reset();
    splitCheck.forget();
    DeploymentDriver.LabelledService pub =
        placed(routed("contract-split-public", "public", "contract-split-pub", null), "qits-net");
    DeploymentDriver.LabelledService priv =
        placed(routed("contract-split-private", "private", "contract-split", null), "qits-private");
    driver.scriptLabelledServices(List.of(pub, priv));
    driver.scriptAttachedNetworks(
        pub.service(), bridged ? Set.of("qits-net", "qits-private") : Set.of("qits-net"));
    driver.scriptAttachedNetworks(priv.service(), Set.of("qits-private"));
    QuarkusTransaction.requiringNew().run(() -> PdEdgeRouteTable.deleteAll());
    edgeRouteTables.rebuild(SPLIT_CHECKED_AT);
    splitCheck.run(SPLIT_CHECKED_AT);
    return new Setup(new TreeMap<>(), List.of());
  }

  /** See {@link #A_PRIVATE_SERVICE_WHOSE_RESOLVERS_DRIFT}: a report the fake driver answers. */
  private Setup aPrivateServiceWhoseResolversDrift() {
    awaitIdle();
    driver.reset();
    List<String> wanted = List.of("10.231.0.9", "185.12.64.1");
    driver.scriptResolverDrift(
        new eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto(
            SPLIT_CHECKED_AT.toString(),
            List.of("qits-edge-overlay", "qits-edge-private"),
            wanted,
            null,
            List.of(
                new eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto.DriftedService(
                    "dev-contract-drift",
                    "contract-drift",
                    List.of("10.231.0.5", "185.12.64.1"),
                    "rolling"),
                new eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto.DriftedService(
                    "dev-contract-match", "contract-match", wanted, "match"))));
    return new Setup(new TreeMap<>(), List.of());
  }

  private static DeploymentDriver.LabelledService placed(
      DeploymentDriver.LabelledService service, String placement) {
    Map<String, String> labels = new LinkedHashMap<>(service.labels());
    labels.put(DeploymentDriver.PLACEMENT_LABEL, placement);
    return new DeploymentDriver.LabelledService(service.service(), labels);
  }

  private static DeploymentDriver.LabelledService routed(
      String application, String exposure, String host, String navigation) {
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put(DeploymentDriver.APP_NAME_LABEL, application);
    labels.put(DeploymentDriver.EXPOSURE_LABEL, exposure);
    labels.put(DeploymentDriver.HOSTS_LABEL, host);
    labels.put(DeploymentDriver.ROUTES_LABEL, "/" + application);
    labels.put(DeploymentDriver.UPSTREAM_PORT_LABEL, "8080");
    labels.put(DeploymentDriver.API_DOCS_LABEL, "/" + application + "/q/openapi");
    if (navigation != null) {
      labels.put(DeploymentDriver.NAVIGATION_LABEL, navigation);
    }
    return new DeploymentDriver.LabelledService("dev-" + application, labels);
  }

  /** The state's slug: lower-cased, every run of non-alphanumerics replaced by {@code -}. */
  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  // --- the states ------------------------------------------------------------------------------

  /** One environment, not designated, holding no application. */
  private Setup anEnvironment() {
    String token = token();
    String id = createEnvironment("contract-" + token, false);
    removable.add(id);
    Map<String, String> params = new TreeMap<>();
    params.put("environmentId", id);
    return new Setup(params, List.of(token));
  }

  /**
   * One release deployed and settled ACTIVE in a designated environment: a deployment row, its
   * deployment request, and the pin that keeps its image. The application name is also the
   * repository id the release named.
   */
  private Setup anApplicationDeployed() {
    driver.reset();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    String application = "contract-app-" + token;
    release(application, VERSION);
    settle(environmentId, 1);
    Map<String, String> params = new TreeMap<>();
    params.put("applicationName", application);
    params.put("environmentId", environmentId);
    params.put("repoId", application);
    params.put("version", VERSION);
    return new Setup(params, List.of(token));
  }

  /**
   * {@link #A_RELEASE_WITH_A_VARIANT}: a main file naming {@code variants: private}, the variant
   * file naming {@code <application>-private}, one release, and both applications ACTIVE. The main
   * deploys first and the variant after it, so the variant's request is the newer row.
   */
  private Setup aReleaseWithAVariant() {
    driver.reset();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    String application = "contract-app-" + token;
    specs.script(
        application,
        DeploymentSpecParser.parse("variants: private\n", "deployments.yml of " + application));
    specs.scriptAt(
        application,
        SpecSource.variantPath("private"),
        DeploymentSpecParser.parse(
            "application: " + application + "-private\n",
            "deployments.private.yml of " + application));
    release(application, VERSION);
    settleAllActive(environmentId, 2);
    Map<String, String> params = new TreeMap<>();
    params.put("applicationName", application);
    params.put("environmentId", environmentId);
    params.put("repoId", application);
    params.put("version", VERSION);
    return new Setup(params, List.of(token));
  }

  /**
   * {@link #A_PROJECT_WITH_DEPLOYMENT_REQUESTS}: two repositories of one project announced into a
   * designated environment — the first deployed ACTIVE at {@link #PROJECT_PRIORITY}, the second
   * with {@code deployHold}, so it waits at the gate. The project id is a fresh UUID, so no other
   * state's request is listed beside these.
   */
  private Setup aProjectWithDeploymentRequests() {
    driver.reset();
    String token = token();
    String projectId = UUID.randomUUID().toString();
    String environmentId = createEnvironment("contract-" + token, true);
    String deployed = "contract-app-" + token;
    String held = "contract-app-" + token + "-held";
    announce(
        Map.of(
            "runId", "run-contract",
            "repoId", deployed,
            "projectId", projectId,
            "version", VERSION,
            "priority", PROJECT_PRIORITY));
    settle(environmentId, 1);
    announce(
        Map.of(
            "runId", "run-contract",
            "repoId", held,
            "projectId", projectId,
            "version", VERSION,
            "deployHold", true,
            "releaseRequestQualifiedId", PROJECT_RELEASE_REQUEST));
    awaitIdle();
    List<String> gates =
        given()
            .header("Authorization", SuiteBearers.operator())
            .queryParam("projectId", projectId)
            .when()
            .get("/deployments/api/deployment-requests")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("deploymentRequests.qualityGate");
    if (!gates.equals(List.of("UNMET", "MET"))) {
      throw new IllegalStateException(
          "expected a held and a deployed request in the project, got " + gates);
    }
    Map<String, String> params = new TreeMap<>();
    params.put("projectId", projectId);
    return new Setup(params, List.of(token));
  }

  /** {@link #A_PROJECT_WITH_NO_DEPLOYMENT_REQUESTS}: a project id nothing was ever announced in. */
  private Setup aProjectWithNoDeploymentRequests() {
    Map<String, String> params = new TreeMap<>();
    params.put("projectId", UUID.randomUUID().toString());
    return new Setup(params, List.of());
  }

  /**
   * {@link #A_RELEASE_WITH_NO_DEPLOYMENT_REQUESTS}: a repoId/version pair nothing was ever
   * announced for. Fixed rather than tokened, like {@link #VERSION} and its siblings — nothing
   * seeds a row under either value, so no suite run can make one collide.
   */
  private Setup aReleaseWithNoDeploymentRequests() {
    Map<String, String> params = new TreeMap<>();
    params.put("repoId", NO_DEPLOYMENT_REQUESTS_REPO_ID);
    params.put("version", NO_DEPLOYMENT_REQUESTS_VERSION);
    return new Setup(params, List.of());
  }

  /**
   * {@link #A_RELEASE_WITH_ONE_DEPLOYMENT_REQUEST}: {@link #aDeploymentRequest()}'s own seeding —
   * one release deployed and settled ACTIVE, its gate MET — renamed onto this state's params.
   */
  private Setup aReleaseWithOneDeploymentRequest() {
    Setup deployed = aDeploymentRequest();
    Map<String, String> params = new TreeMap<>();
    params.put("repoId", deployed.params().get("applicationName"));
    params.put("version", VERSION);
    params.put("deploymentRequestId", deployed.params().get("id"));
    return new Setup(params, deployed.uniqueTokens());
  }

  /**
   * One environment carrying the platform designation. It cannot be torn down, so it stays behind;
   * every list it is read from is filtered to it.
   */
  private Setup thePlatformEnvironment() {
    String token = token();
    String name = "contract-" + token;
    String id = createEnvironment(name, true);
    Map<String, String> params = new TreeMap<>();
    params.put("environmentId", id);
    params.put("environmentName", name);
    return new Setup(params, List.of(token));
  }

  /**
   * Nothing is created: the params name an environment and a network no row holds yet. The suite
   * shares one database, so other environments exist; none has this name.
   */
  private Setup noEnvironmentOfTheName() {
    String token = token();
    Map<String, String> params = new TreeMap<>();
    params.put("environmentName", "contract-" + token);
    params.put("network", "contract-" + token + "-net");
    return new Setup(params, List.of(token));
  }

  /**
   * A designated environment to deploy into, and the coordinates of a release nobody announced
   * yet: the repository's id, its project and name, the application and the version. The fake git
   * host answers every repository with the default spec, so an announcement of it deploys.
   */
  private Setup aReleasedVersion() {
    driver.reset();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    settling.add(environmentId);
    String application = "contract-app-" + token;
    Map<String, String> params = new TreeMap<>();
    params.put("application", application);
    params.put("projectId", "contract-project-" + token);
    params.put("repoId", UUID.randomUUID().toString());
    params.put("repoName", application);
    params.put("version", VERSION);
    return new Setup(params, List.of(token));
  }

  /**
   * Two releases of one application deployed in turn: {@link #NEXT_VERSION} serves and {@link
   * #VERSION}, decommissioned by it, is what a rollback restores. Its pin holds both, and the
   * rollback door (qits-2779) is asked to put {@code version} back on {@code applicationId}.
   *
   * <p><b>The only application serving anywhere.</b> {@code listPins} answers instance-wide, and
   * the deployed states leave their designated environments behind, so every application an
   * earlier state deployed would answer beside this one — with one sha, where a consumer that binds
   * "a pin carries its serving and its rollback sha" (qits-orchestrator-service's GC) reads two.
   * The state forgets every deployment row before it seeds, so the answer is its own.
   */
  private Setup anApplicationWithARollback() {
    driver.reset();
    QuarkusTransaction.requiringNew().run(() -> PdDeployment.deleteAll());
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    String application = "contract-app-" + token;
    release(application, VERSION);
    settle(environmentId, 1);
    release(application, NEXT_VERSION);
    settle(environmentId, 2);
    // The rollback door (qits-2779) queues a redeploy: clean-up waits for it.
    settling.add(environmentId);
    Map<String, String> params = new TreeMap<>();
    params.put("applicationId", environmentId + ":" + application);
    params.put("applicationName", application);
    params.put("environmentId", environmentId);
    // The rollback target — what the rollback door is asked to put back.
    params.put("version", VERSION);
    return new Setup(params, List.of(token));
  }

  /**
   * One application whose spec declares an {@code idp:client} resource, deployed ACTIVE: the deploy
   * provisioned its service client (through the suite's fake qits-idp) and holds the claim row.
   */
  private Setup anApplicationHoldingAServiceClient() {
    driver.reset();
    String token = token();
    String environmentName = "contract-" + token;
    String environmentId = createEnvironment(environmentName, true);
    String application = "contract-app-" + token;
    specs.script(
        application,
        new SpecSource.DeploymentSpec(
            false,
            null,
            null,
            null,
            List.of(
                new SpecSource.DeploymentSpec.ResourceSpec(
                    "idp", null, SpecSource.DeploymentSpec.ResourceSpec.Type.IDP_CLIENT))));
    release(application, VERSION);
    settle(environmentId, 1);
    Map<String, String> params = new TreeMap<>();
    params.put("applicationName", application);
    params.put("environmentName", environmentName);
    return new Setup(params, List.of(token));
  }

  /** Nothing seeded: what this state stands for is the profile, not a row. */
  private Setup theMachineGateIsOn() {
    return new Setup(Map.of(), List.of());
  }

  /**
   * One application deployed ACTIVE in a designated environment, holding two settings there: a
   * plain one ({@link #PLAIN_SETTING}, the {@code key} param) and a secret one. {@code
   * environment} is the environment's NAME, which is how the settings doors address a place.
   */
  private Setup anApplicationWithSettings() {
    driver.reset();
    String token = token();
    String environment = "contract-" + token;
    String environmentId = createEnvironment(environment, true);
    String application = "contract-app-" + token;
    release(application, VERSION);
    settle(environmentId, 1);
    putSetting(application, environment, PLAIN_SETTING, "info", false);
    putSetting(application, environment, "API_TOKEN", "contract-secret-value", true);
    Map<String, String> params = new TreeMap<>();
    params.put("application", application);
    params.put("environment", environment);
    params.put("key", PLAIN_SETTING);
    return new Setup(params, List.of(token));
  }

  /**
   * One application deployed ACTIVE with three settings, whose live service carries exactly those
   * three; then one setting is added, one changed and one removed. The preview answers one of
   * each, and one unchanged.
   *
   * <p>The live environment is scripted on the suite's orchestrator double under the deployment
   * row's own service name — the name the preview inspects — because the double runs nothing.
   */
  private Setup anApplicationWithChangedSettings() {
    driver.reset();
    String token = token();
    String environment = "contract-" + token;
    String environmentId = createEnvironment(environment, true);
    String application = "contract-app-" + token;
    putSetting(application, environment, "GREETING", "hello", false);
    putSetting(application, environment, PLAIN_SETTING, "info", false);
    putSetting(application, environment, "LEGACY_FLAG", "on", false);
    release(application, VERSION);
    settle(environmentId, 1);
    driver.scriptLiveEnvironment(
        containerNameOf(environmentId),
        List.of("GREETING=hello", PLAIN_SETTING + "=info", "LEGACY_FLAG=on"));
    putSetting(application, environment, "NEW_FLAG", "off", false);
    putSetting(application, environment, PLAIN_SETTING, "debug", false);
    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .delete("/deployments/api/settings/" + application + "/" + environment + "/LEGACY_FLAG")
        .then()
        .statusCode(204);
    Map<String, String> params = new TreeMap<>();
    params.put("application", application);
    params.put("environment", environment);
    return new Setup(params, List.of(token));
  }

  /** One release deployed ACTIVE; {@code id} is the deployment request that deployed it. */
  private Setup aDeploymentRequest() {
    driver.reset();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    String application = "contract-app-" + token;
    release(application, VERSION);
    settle(environmentId, 1);
    List<String> ids =
        given()
            .header("Authorization", SuiteBearers.operator())
            .queryParam("repoId", application)
            .queryParam("version", VERSION)
            .when()
            .get("/deployments/api/deployment-requests")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("deploymentRequests.id");
    if (ids.size() != 1) {
      throw new IllegalStateException("expected one deployment request, got " + ids);
    }
    Map<String, String> params = new TreeMap<>();
    params.put("applicationName", application);
    params.put("environmentId", environmentId);
    params.put("id", ids.get(0));
    return new Setup(params, List.of(token));
  }

  /**
   * One release announced with {@code deployHold}, so its request waits at the gate and nothing is
   * deployed; {@code id} is that request. The deployment an approval queues is on the worker before
   * the door answers, so clean-up's own {@code awaitIdle} waits for it.
   */
  private Setup aHeldDeploymentRequest() {
    return aHeldDeploymentRequest(VERSION, HELD_RELEASE_REQUEST);
  }

  /** {@link #aHeldDeploymentRequest()} at this version, from this release request. */
  private Setup aHeldDeploymentRequest(String version, String releaseRequest) {
    driver.reset();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    String application = "contract-app-" + token;
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(
            Map.of(
                "runId", "run-contract",
                "repoId", application,
                "version", version,
                "deployHold", true,
                "releaseRequestQualifiedId", releaseRequest))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
    awaitIdle();
    List<String> ids =
        given()
            .header("Authorization", SuiteBearers.operator())
            .queryParam("repoId", application)
            .queryParam("version", version)
            .when()
            .get("/deployments/api/deployment-requests")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("deploymentRequests.id");
    if (ids.size() != 1) {
      throw new IllegalStateException("expected one held deployment request, got " + ids);
    }
    Map<String, String> params = new TreeMap<>();
    params.put("applicationName", application);
    params.put("environmentId", environmentId);
    params.put("id", ids.get(0));
    return new Setup(params, List.of(token));
  }

  /**
   * One application deployed ACTIVE in a designated environment: its service runs, so the
   * operator's levers (scale, restart, retire) are accepted. {@code applicationId} is the
   * {@code <environmentId>:<name>} key the levers take. A lever only queues; clean-up waits for the
   * deploy worker to finish it.
   */
  private Setup anApplicationRunning() {
    driver.reset();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    String application = "contract-app-" + token;
    release(application, VERSION);
    settle(environmentId, 1);
    Map<String, String> params = new TreeMap<>();
    params.put("applicationId", environmentId + ":" + application);
    params.put("applicationName", application);
    params.put("environmentId", environmentId);
    return new Setup(params, List.of(token));
  }

  /**
   * One application whose only release failed — the orchestrator never saw its service converge —
   * so nothing is deployed and a decommission is allowed; qits-artifacts (the suite's double) holds
   * one published image of it, which the decommission's purge reports removed.
   */
  private Setup anApplicationWithAFailedDeployment() {
    driver.reset();
    String token = token();
    String environmentId = createEnvironment("contract-" + token, true);
    String application = "contract-app-" + token;
    failedRelease(environmentId, application);
    Map<String, String> params = new TreeMap<>();
    params.put("applicationId", environmentId + ":" + application);
    params.put("applicationName", application);
    params.put("environmentId", environmentId);
    return new Setup(params, List.of(token));
  }

  /** {@link #anApplicationWithAFailedDeployment}, then decommissioned once: one PURGED run. */
  private Setup aDecommissionedApplication() {
    Setup failed = anApplicationWithAFailedDeployment();
    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .post("/deployments/api/applications/" + failed.params().get("applicationId") + "/decommission")
        .then()
        .statusCode(200);
    return failed;
  }

  /**
   * One environment, not designated, and one catalogue service registered by hand and linked into
   * it. Both are torn down afterwards.
   */
  private Setup aServiceLinkedIntoAnEnvironment() {
    String token = token();
    String environmentId = createEnvironment("contract-" + token, false);
    removable.add(environmentId);
    String service = "contract-svc-" + token;
    removableServices.add(service);
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(
            Map.of(
                "availableOnEnv", false,
                "healthPath", "/q/health",
                "environmentIds", List.of(environmentId)))
        .when()
        .put("/deployments/api/services/" + service)
        .then()
        .statusCode(201);
    Map<String, String> params = new TreeMap<>();
    params.put("environmentId", environmentId);
    params.put("serviceName", service);
    return new Setup(params, List.of(token));
  }

  /** One environment, not designated, holding nothing: it can be torn down. */
  private Setup anEnvironmentToTearDown() {
    String token = token();
    String id = createEnvironment("contract-" + token, false);
    removable.add(id);
    Map<String, String> params = new TreeMap<>();
    params.put("environmentId", id);
    return new Setup(params, List.of(token));
  }

  /**
   * {@link #AN_APPLICATION_HOLDING_A_DATABASE}: a release of an application declaring {@code db},
   * settled ACTIVE, with the image of both postgres servers on the orchestrator double so the move
   * an interaction queues can run its containers (the suite's {@code FakeDatabaseContainers}).
   * {@code application} is the application NAME, which is what the move door takes.
   */
  private Setup anApplicationHoldingADatabase() {
    driver.reset();
    String token = token();
    String environment = "contract-" + token;
    String environmentId = createEnvironment(environment, true);
    String application = "contract-app-" + token;
    specs.script(
        application,
        new SpecSource.DeploymentSpec(
            false,
            null,
            null,
            null,
            List.of(new SpecSource.DeploymentSpec.ResourceSpec("db", null))));
    driver.scriptRunningImage(environment + "-qits-oci-postgresql", POSTGRES_IMAGE);
    driver.scriptRunningImage(environment + "-qits-oci-postgresql-private", POSTGRES_IMAGE);
    release(application, VERSION);
    settle(environmentId, 1);
    Map<String, String> params = new TreeMap<>();
    params.put("application", application);
    params.put("environmentName", environment);
    params.put("resource", "db");
    return new Setup(params, List.of(token));
  }

  /**
   * {@link #A_FINISHED_DATABASE_MOVE}: one {@code pd_database_move} row written straight to the
   * table, MOVED, with fixed manifests — the record a move leaves, without staging the five steps
   * that write it (those are {@code DatabaseMovesTest}'s). {@code id} is the move's.
   */
  private Setup aFinishedDatabaseMove() {
    String token = token();
    String application = "contract-app-" + token;
    String database = "qits_contract_app_" + token;
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = application;
              row.environmentName = "contract-" + token;
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = database;
              row.targetServer = "private";
              row.targetDatabase = database;
              row.keptDatabase = database + "_moved_202601010000";
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.MOVED;
              row.sourceCounts = "{\"public.flyway_schema_history\":4,\"public.items\":12}";
              row.targetCounts = row.sourceCounts;
              row.serviceName = "contract-" + token + "-" + application;
              row.serviceReplicas = 1;
              row.createdAt = Instant.now();
              row.startedAt = row.createdAt;
              row.finishedAt = row.createdAt;
              row.dropAfter = row.createdAt.plus(java.time.Duration.ofDays(7));
              row.persist();
            });
    Map<String, String> params = new TreeMap<>();
    params.put("application", application);
    params.put("id", id);
    return new Setup(params, List.of(token));
  }

  /**
   * {@link #A_RUNNING_DATABASE_MOVE}: one {@code pd_database_move} row at {@code EXTRACTING},
   * written straight to the table with what its space check measured — the row an abort is asked
   * of. No worker runs it, so the abort's 202 is the whole interaction. {@code id} is the move's.
   */
  private Setup aRunningDatabaseMove() {
    String token = token();
    String application = "contract-app-" + token;
    String database = "qits_contract_app_" + token;
    String id = UUID.randomUUID().toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = id;
              row.batchId = id;
              row.applicationName = application;
              row.environmentName = "contract-" + token;
              row.resourceName = "db";
              row.sourceServer = "public";
              row.sourceDatabase = database;
              row.targetServer = "private";
              row.targetDatabase = database;
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.EXTRACTING;
              row.serviceName = "contract-" + token + "-" + application;
              row.serviceReplicas = 1;
              row.sourceBytes = 20401094656L;
              row.targetFreeBytes = 64424509440L;
              row.volumeFreeBytes = 64424509440L;
              row.createdAt = Instant.now();
              row.startedAt = row.createdAt;
              row.persist();
            });
    runningMoves.add(id);
    Map<String, String> params = new TreeMap<>();
    params.put("application", application);
    params.put("id", id);
    return new Setup(params, List.of(token));
  }

  /**
   * Announces a release the orchestrator double answers as failed, waits for its row to end
   * FAILED, and publishes one image of the application on the artifacts double.
   */
  private void failedRelease(String environmentId, String application) {
    driver.scriptConvergence(DeploymentDriver.Convergence.failed(CONVERGENCE_FAILURE));
    artifacts.publish(
        application,
        List.of(
            new ArtifactPurge.RemovedArtifact(
                "oci", "oci", "qits/" + application, List.of(VERSION))));
    release(application, VERSION);
    long deadline = System.currentTimeMillis() + 15_000;
    while (System.currentTimeMillis() < deadline) {
      List<String> statuses = statuses(environmentId);
      if (statuses.equals(List.of("FAILED"))) {
        awaitIdle();
        driver.scriptConvergence(DeploymentDriver.Convergence.converged(List.of()));
        return;
      }
      pause(environmentId);
    }
    throw new IllegalStateException(
        "the release into " + environmentId + " never failed: " + statuses(environmentId));
  }

  private static void putSetting(
      String application, String environment, String key, String value, boolean secret) {
    given()
        .header("Authorization", SuiteBearers.operator())
        .contentType(ContentType.JSON)
        .body(Map.of("value", value, "secret", secret))
        .when()
        .put("/deployments/api/settings/" + application + "/" + environment + "/" + key)
        .then()
        .statusCode(200);
  }

  /** The service name the environment's newest deployment row recorded. */
  private static String containerNameOf(String environmentId) {
    return given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .get("/deployments/api/deployments?environmentId=" + environmentId)
        .then()
        .statusCode(200)
        .extract()
        .path("deployments[0].containerName");
  }

  private void awaitIdle() {
    try {
      deployService.awaitIdle();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while the deploy worker drained", e);
    } catch (Exception e) {
      throw new IllegalStateException("the deploy worker did not drain", e);
    }
  }

  private static void release(String application, String version) {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("runId", "run-contract", "repoId", application, "version", version))
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
  }

  /** Announces one release with exactly this body. */
  private static void announce(Map<String, Object> body) {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(body)
        .when()
        .post("/deployments/api/events/software-released")
        .then()
        .statusCode(202);
  }

  private static String createEnvironment(String name, boolean designated) {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("name", name, "designated", designated))
        .when()
        .post("/deployments/api/environments")
        .then()
        .statusCode(201)
        .extract()
        .path("environment.id");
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

  /**
   * Waits until the environment holds {@code count} deployments, the newest ACTIVE and every older
   * one DECOMMISSIONED by its successor. The listing is newest-first.
   */
  private static void settle(String environmentId, int count) {
    long deadline = System.currentTimeMillis() + 15_000;
    while (System.currentTimeMillis() < deadline) {
      List<String> statuses = statuses(environmentId);
      if (statuses.size() == count
          && "ACTIVE".equals(statuses.get(0))
          && statuses.subList(1, count).stream().allMatch("DECOMMISSIONED"::equals)) {
        return;
      }
      pause(environmentId);
    }
    throw new IllegalStateException(
        "the deployments into " + environmentId + " never settled: " + statuses(environmentId));
  }

  /**
   * Waits until the environment holds {@code count} deployments, every one ACTIVE — the shape of one
   * release deployed as several applications, where nothing supersedes anything.
   */
  private static void settleAllActive(String environmentId, int count) {
    long deadline = System.currentTimeMillis() + 15_000;
    while (System.currentTimeMillis() < deadline) {
      List<String> statuses = statuses(environmentId);
      if (statuses.size() == count && statuses.stream().allMatch("ACTIVE"::equals)) {
        return;
      }
      pause(environmentId);
    }
    throw new IllegalStateException(
        "the deployments into " + environmentId + " never settled: " + statuses(environmentId));
  }

  /**
   * Waits until a release announced into the environment has finished: a deployment exists and none
   * is still QUEUED or STARTING. Gives up quietly after the deadline: an announcement a pact
   * refused deploys nothing, and that is not this state's failure.
   */
  private static void drain(String environmentId) {
    long deadline = System.currentTimeMillis() + 15_000;
    while (System.currentTimeMillis() < deadline) {
      List<String> statuses = statuses(environmentId);
      if (!statuses.isEmpty()
          && statuses.stream().noneMatch(s -> "QUEUED".equals(s) || "STARTING".equals(s))) {
        return;
      }
      pause(environmentId);
    }
  }

  private static void pause(String environmentId) {
    try {
      Thread.sleep(100);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while settling " + environmentId, e);
    }
  }

  /** Eight lower-case hex characters: a dns label part, unique per state run. */
  private static String token() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
  }
}
