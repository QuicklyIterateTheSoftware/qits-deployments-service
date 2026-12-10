package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.db.DbRetry;
import eu.wohlben.qits.deployments.deployments.control.SpecSource.DeploymentSpec;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdOwedRelease;
import eu.wohlben.qits.deployments.deployments.entity.PdQualityGate;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import eu.wohlben.qits.deployments.environments.control.ApplicationKeys;
import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.control.PdIdentifiers;
import eu.wohlben.qits.deployments.environments.control.PdNetworks;
import eu.wohlben.qits.deployments.environments.control.ServiceCatalog;
import eu.wohlben.qits.deployments.environments.control.ServiceCatalog.LinkedService;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import eu.wohlben.qits.deployments.environments.error.BadGatewayException;
import eu.wohlben.qits.deployments.environments.error.ConflictException;
import eu.wohlben.qits.deployments.environments.error.NotFoundException;
import eu.wohlben.qits.deployments.events.DeploymentActive;
import eu.wohlben.qits.deployments.events.DeploymentEndpoint;
import eu.wohlben.qits.deployments.events.DeploymentFailed;
import eu.wohlben.qits.deployments.events.DeploymentQueued;
import eu.wohlben.qits.deployments.events.DeploymentRequestDeclined;
import eu.wohlben.qits.deployments.events.DeploymentStarted;
import eu.wohlben.qits.deployments.events.NavigationEntry;
import eu.wohlben.qits.id.Ids;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The deployment orchestrator: a build-succeeded event → the repository's deployment spec at that
 * commit → the environments that spec addresses → one recorded deployment each, driven pull → run →
 * join → health gate → cutover on a single-threaded daemon worker (the intake returns immediately;
 * deployments across all environments are serialized — parallelism is an explicit follow-up, and
 * serial is what makes "the previous ACTIVE deployment" an uncontended read).
 *
 * <p><b>Registration is derived, and it is a local write.</b> Nothing declares an application over
 * the API. A release carries this component to {@code .config/qits/deployments.yml} in the
 * repository at that tag, and the service row is created or brought up to date from it: the service
 * is linked into the entry tier, and that link is the whole of what says where it runs. A repository
 * with no such file gets the defaults and behaves exactly as it did before the file existed.
 *
 * <p><b>There is ONE plane and one shape of deployment.</b> A release lands in {@code
 * pd_environment.designated}, the designated entry environment, and everything about the deployment
 * names it: the row, the labels, {@code QITS_ENVIRONMENT}, the wire alias {@code <env>-<app>}, the
 * container name and all four events. The platform plane — one instance for the whole platform,
 * carrying no link, reached under its bare name from every tier — is deleted, and with it the two
 * register arms, the conversion between them and everything that asked which plane a row was on.
 *
 * <p><b>This is what the merge bought.</b> Registration and resolution used to be HTTP calls onto
 * qits-serviceregistry: a port, a {@code java.net.http} implementation, a stub server in the suite,
 * a bearer to mint, and a whole recorded-FAILED posture for the case where the peer was down —
 * because a deployer that cannot ask where a build belongs must never guess a topology. All of it
 * is gone. Registration writes rows in the same transaction as everything else here, resolution is
 * a repository query with an index behind it, and there is no outage to have a posture about. The
 * one remote call left is the spec read, and its posture is the one thing about this that changed:
 * a read that never saw the file no longer ends the release, it holds it — see {@link
 * #retrySpecReads()}.
 *
 * <p><b>The worker carries two things that are not events</b>, both enqueued by one ticker here and
 * both running in queue order like everything else: the periodic observation pass ({@link
 * DeploymentObserver}), and the re-read of every release held on a spec the git host would not
 * serve ({@link #retrySpecReads()}). That is the whole reason either may touch deployment rows at
 * all — see {@link #enqueueObservation()}.
 *
 * <p>Each DB transition sits in its own {@link QuarkusTransaction#requiringNew()} bracket so the
 * slow docker work never holds a transaction, and everything the docker calls need is copied into a
 * plain {@link Plan} first — the worker thread has no request context and no open session.
 *
 * <p><b>Three of those brackets are wrapped in {@link DbRetry}</b> — the platform's, from
 * qits-db-core — because this component deploys the postgres its own registry lives in and a cutover
 * of qits-oci-postgresql kills the connections of the very deployment performing it: the catalogue
 * read an event opens with, the post-gate cutover bookkeeping, and {@link #finish}. Connection-class
 * failures only, and {@link #CUTOVER_BUDGET} only — the rest of the brackets are deliberately left
 * alone, and {@link #queue} says why.
 *
 * <p><b>Which of the two spellings each one takes is decided by who owns the transaction.</b> The
 * catalogue read is a {@link DbRetry#call} around a read that brackets itself; the two writes are
 * {@link DbRetry#inNewTx}, which <i>is</i> the {@code requiringNew} — the retry owning the boundary
 * is what lets it retry only attempts that certainly did not commit, and leaves the one undecidable
 * round trip (the commit acknowledgement) reported rather than repeated.
 *
 * <p><b>The cutover is the DRIVER's, and that is the shape this class settled into.</b> What is
 * left here is one path with no branches in it: resolve the target, provision what the repository
 * declared, pull so a missing image is its own outcome, {@link DeploymentDriver#apply} the spec,
 * {@link DeploymentDriver#awaitConverged wait for the verdict}, record it. A predecessor search, a
 * stop-before-start and a hand-rolled rollback used to sit in the middle of that, and each was a
 * statement about how one orchestrator replaces a container rather than about deploying. Nothing
 * about the sequence above is orchestrator-shaped, which is the test that it is in the right place.
 *
 * <p><b>What stayed is the bookkeeping</b>: the row per place, the four announcements, the cutover
 * bracket that decommissions the prior {@code ACTIVE} rows of an (application, tier) and marks this
 * one live, and the reap that follows it — rows first, services after, so a bracket that has to
 * retry for thirty seconds has not already removed the predecessor.
 *
 * <p><b>One outcome is neither success nor failure and is worth knowing about here</b>: a
 * deployment that replaces THIS process comes back {@link DeploymentDriver.ApplyOutcome#HANDED_OFF
 * HANDED_OFF}, and the row is deliberately left {@code STARTING}. Neither instance can arbitrate
 * its own succession, so the outcome is recorded by whichever survives: the next boot's {@link
 * #sweepInFlight() sweep} settles the row from the image the service is running.
 */
@ApplicationScoped
public class DeployService implements ReleaseAnnouncements {

  private static final Logger LOG = Logger.getLogger(DeployService.class);

  /** Every platform repository carries it, and no path segment does. */
  private static final String NAME_PREFIX = "qits-";

  /** The longer prefix a platform-tier repository carries; stripped before {@link #NAME_PREFIX}. */
  private static final String PLATFORM_NAME_PREFIX = "qits-platform-";

  /**
   * What an in-flight row says when nothing is running under its name — see {@link
   * #sweepInFlight()}. Prose for a person and nothing else: what a machine reads is {@link
   * PdDeployment#interrupted}, set beside it, so this sentence may be reworded (it was, when the
   * retired {@code qits-platform-deployments} left it) without moving any decision.
   */
  private static final String INTERRUPTED = "[interrupted by a qits-deployments restart]";

  /**
   * How long a self-inflicted blip may last before it is a failure worth recording — longer than
   * {@link DbRetry#DEFAULT_DEADLINE}, and stated at every call site here rather than taken from the
   * library, because this worker's outage is one it caused itself: it deploys the postgres its own
   * registry lives in, and the container has to come all the way back before the bracket can
   * succeed. Safe to sleep for, because the worker is single-threaded — nothing is queued behind a
   * lock and the next event simply waits. Do not lift it onto a request thread.
   *
   * <p>Package-private because {@link DeploymentObserver} runs on the same worker and wraps its
   * brackets for the same reason, and one budget spelled twice would drift.
   */
  static final Duration CUTOVER_BUDGET = Duration.ofSeconds(30);

  /**
   * How hard the startup sweep tries to read a spec it should not have needed — see {@link
   * #legacyEndpoints}. Deliberately a constant and not a config key: it applies to rows queued
   * before V3 and there will never be another one, so a knob would outlive everything it tunes.
   */
  private static final int ADOPTION_SPEC_ATTEMPTS = 3;

  private static final Duration ADOPTION_SPEC_RETRY = Duration.ofSeconds(2);

  /**
   * How long a release whose spec read failed retryably keeps being re-read before the attempt is
   * given up on and recorded {@code FAILED}.
   *
   * <p><b>The ordinary exit is supersession, not this.</b> A newer version of the same application
   * replaces the pending entry and the stale rows become history, which is what ends nearly every
   * one of these. The deadline is the belt for the application nothing releases again: a git host
   * that has been refusing for an hour is not having a moment, and a row that says {@code
   * SPEC_UNREADABLE} forever would be the stranding this whole arm exists to remove, wearing a
   * different word.
   *
   * <p>A constant rather than a config key, for {@link #ADOPTION_SPEC_ATTEMPTS}' reason: the number
   * that matters operationally is the retry CADENCE, and that is already {@code
   * observe-interval-seconds}.
   */
  private static final Duration SPEC_RETRY_DEADLINE = Duration.ofMinutes(60);

  /**
   * How many SETTLED requests a project's listing carries — see {@link
   * #projectDeploymentRequests(String)}, which caps nothing else.
   *
   * <p>A constant rather than a config key, and rather than a client-supplied {@code ?limit=}: it is
   * the shape of one screen and not an operational tuning, and a knob would invite a caller to ask
   * for the year the cap exists to refuse.
   */
  private static final int PROJECT_COMPLETED_LIMIT = 10;

  @Inject PdDeploymentRepository deployments;
  @Inject PdDeploymentRequestRepository requests;
  @Inject DeploymentDriver driver;
  @Inject SpecSource specs;

  /** The release's {@code egress.yml}, read beside the spec (epic qits-2523). Never fails a deploy. */
  @Inject EgressDeclarations egress;

  /** The release's {@code public.yml}, read beside the spec (qits-3262). Never fails a deploy. */
  @Inject PublicDeclarations publicClaims;

  /** The repository each application is bound to (qits-3259). */
  @Inject ApplicationBindings bindings;

  /** Ports one application took over from another (qits-3259 T1.3). */
  @Inject PublishOwners publishOwners;

  /** The claim table a {@code public_name} service is handed (qits-3523). */
  @Inject PublicClaimTables publicClaimTables;

  /** The public certificate a {@code tls: wildcard} service is handed (qits-3258). */
  @Inject PublicCertificates publicCertificates;

  @Inject ServiceCatalog catalog;
  @Inject EnvironmentService environments;
  @Inject ResourceProvisioning resourceProvisioning;
  @Inject DeploymentObserver observer;

  /**
   * The database moves a deployment runs before it provisions (qits-2175), the operator's queued
   * ones, and the retention sweep that drops what a move kept — all on this worker.
   */
  @Inject DatabaseMoves databaseMoves;

  /**
   * The route tables (epic qits-2174): rebuilt from the services' labels after every apply,
   * retirement and teardown, and on each observation pass. Nothing is pushed (qits-3261): the
   * private edge reads its table at its start.
   */
  @Inject EdgeRouteTables edgeRoutes;

  @Inject EgressGrantPusher egressGrants;

  /**
   * The split check (qits-2215): on the observation pass at most every {@code
   * qits.deployments.split-check.every}, and after each deploy of either edge. Never fails what
   * calls it.
   */
  @Inject SplitCheck splitCheck;

  /**
   * The resolvers private services ask first (qits-2304), {@code qits-dns} since qits-3261: a failed
   * recreate of one is rolled back by the deployer, since losing it cuts every service that asks it.
   */
  @ConfigProperty(name = "qits.deployments.swarm.private-edge.resolver-applications")
  Optional<List<String>> resolverApplications;

  /** The settings store a rename cutover copies onto its successor and retires for its predecessor. */
  @Inject Settings settings;

  /**
   * The acceptance ledger the durable door writes through — see {@link #announceDurably}. Nothing
   * on the manual path touches it.
   */
  @Inject ReleaseAcceptance acceptance;

  /** The tip check the approval of a held request asks (qits-2268) — see {@link #approve}. */
  @Inject ReleaseTips tips;

  /** Files and resolves the issue of a held deploy (qits-2803): nudged after each of its causes. */
  @Inject HoldIssues holdIssues;

  /**
   * Where this component's own events leave it ({@link DeployAnnouncer}). An {@code Instance}
   * because zero implementations is a supported configuration: a build without the bus deploys
   * exactly as before and says nothing to anybody.
   */
  @Inject Instance<DeployAnnouncer> announcers;

  /** The project slug every deployment event names (qits-2907). */
  @Inject ProjectSlugs projectSlugs;

  /** The OCI registry host images are pulled and pushed through — derived, never configured. */
  @Inject RegistryHost registryHost;

  @ConfigProperty(name = "qits.artifacts.image-repository")
  String imageRepository;

  /**
   * The last resort at deploy time, for a service row that carries no path. Registration writes
   * {@link #conventionHealthPath} now, so this only reaches rows nothing has registered since.
   */
  @ConfigProperty(name = "qits.deployments.default-health-path")
  String defaultHealthPath;

  @ConfigProperty(name = "qits.deployments.health-timeout-seconds")
  long healthTimeoutSeconds;

  /** The waits between pull attempts that failed with an ERROR; see {@link #pullWithRetries}. */
  @ConfigProperty(name = "qits.deployments.pull-retry-delays")
  List<java.time.Duration> pullRetryDelays;

  /** How often the observation pass is enqueued; {@code 0} switches the observer off entirely. */
  @ConfigProperty(name = "qits.deployments.observe-interval-seconds")
  long observeIntervalSeconds;

  /**
   * The network every fresh container additionally joins while the platform still holds direct
   * cross-application URLs. Emptying it is the enforcement flip: from then on an application can
   * only be reached through the gateway route or a hub join, and a URL nobody migrated fails loudly
   * instead of resolving on a flat network.
   *
   * <p>{@code Optional} because SmallRye reads an empty value as ABSENT, not as an empty string —
   * so the flip's own spelling ({@code QITS_PLATFORM_DEPLOYMENTS_LEGACY_NETWORK=}) would fail this
   * bean's injection if the field were a plain String.
   */
  @ConfigProperty(name = "qits.deployments.legacy-network")
  Optional<String> legacyNetwork;

  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "pd-deploy-worker");
            t.setDaemon(true);
            return t;
          });

  /**
   * At most one observation pass is pending behind the deploy queue at a time. A tick that fires
   * while one is already waiting collapses into it: an observation is a statement about NOW, so
   * stacking ten of them behind a long deploy queue would only re-answer a question the first one is
   * about to answer.
   */
  private final AtomicBoolean observationPending = new AtomicBoolean();

  /**
   * The releases whose spec could not be READ for a reason that may pass, by the name the
   * announcement carried — one entry per application, because that is what supersession means here.
   *
   * <p><b>In memory, on purpose, and it is the {@code DeploymentObserver#strikes} trade.</b> What
   * is remembered is an intention to try again, not a fact about the world: the facts are on the
   * rows, which say {@code SPEC_UNREADABLE} and survive anything. A restart loses the intention and
   * costs the release its automatic recovery — the same manual replay it needed before this
   * existed, so nothing is worse than it was — while persisting it would mean a second table and a
   * background job that outlives every process that queued it.
   *
   * <p>Concurrent because the intake thread writes it and the worker reads it, not because two
   * retries ever overlap: they cannot, the worker is single-threaded.
   */
  private final Map<String, SpecRetry> specRetries = new ConcurrentHashMap<>();

  /**
   * The rename retirements that stopped at a failed step, keyed by tier and predecessor — what
   * {@link #retryRetirements()} finishes on the observation's cadence. Empty in the steady state, so
   * a pass with nothing owed costs one {@code isEmpty}.
   *
   * <p><b>In memory, the {@link #specRetries} trade.</b> What is remembered is an intention; the
   * facts are on the rows. A restart loses the intention and the successor's next deployment picks
   * it back up — {@link #retireAfterCutover} reads what is still owed from the tables, not from
   * here.
   */
  private final Map<String, Retirement> owedRetirements = new ConcurrentHashMap<>();

  /**
   * The deployments in flight on this worker whose database moves have SWITCHED, by deployment id
   * (qits-2175), with what a rollback needs to undo them (qits-2249). From the switch on, the old
   * service cannot simply be scaled back up — its binding names a source that is renamed and fenced
   * — so {@link #finish}, the one funnel every failure goes through, ROLLS BACK first: the moves
   * undone, the claims back on their sources, the stopped services started again on their original
   * spec and database, and only then the row written {@code FAILED} saying so. "FAILED after the
   * switch, application DOWN" is not an end state any more. Written and cleared on the worker around
   * {@link #execute}; a cutover clears its entry, since a deployment that went live rolls nothing
   * back.
   *
   * <p><b>The rows are the durable half; this is only what they cannot carry</b> — the spec this
   * deployment applied and whether it is still on the service, the registry host, the restored
   * predecessor. The moves themselves are {@code SWITCHED} until the cutover confirms them and
   * {@code ROLLING_BACK} while they are undone (V24, qits-2249), so a restart — which loses this map
   * — or a rollback step that failed is resumed by {@link DatabaseMoves#settleInterrupted} from the
   * rows alone, and an entry here is what tells that pass the deployment is still this worker's.
   */
  private final Map<String, MoveRollback> pendingRollbacks = new ConcurrentHashMap<>();

  /**
   * Whether {@code deploymentId} is a deployment this worker is running with switched database
   * moves — its own {@link #finish} decides them, and a settle pass leaves them alone (qits-2249).
   */
  boolean runsHere(String deploymentId) {
    return deploymentId != null && pendingRollbacks.containsKey(deploymentId);
  }

  /**
   * One deployment's switched moves and what it has done to the service since (qits-2249).
   *
   * @param plan the deployment, for the service it applies and the previous version it restores
   * @param switched the moves that switched, as {@link DatabaseMoves#run} left them
   */
  private static final class MoveRollback {
    final Plan plan;
    final List<eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove> switched;
    final String description;
    /** The services something else already brought back — a rename's restored predecessor. */
    final Set<String> restored = new HashSet<>();
    /** The spec this deployment applied to its own service, once it did. */
    DeploymentDriver.ServiceSpec spec;
    /** Whether that spec is still on the service: applied, and not reverted by the orchestrator. */
    boolean applied;
    /** The registry host the image was pulled from, for the previous version's image. */
    String registryHost;
    /** The database half, once it ran — the rename restore runs it early. */
    DatabaseMoves.RolledBack database;

    MoveRollback(
        Plan plan,
        List<eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove> switched,
        String description) {
      this.plan = plan;
      this.switched = switched;
      this.description = description;
    }
  }

  /**
   * The observation tick — a bare daemon thread, the worker's own shape, rather than the
   * quarkus-scheduler extension. It has one job (submit a runnable every n seconds), it must not run
   * the pass itself, and a scheduler extension would add a managed thread pool and a second
   * concurrency model to a component whose whole ordering story is "one worker, in queue order".
   */
  private volatile Thread observerTicker;

  @PreDestroy
  void shutdown() {
    Thread ticker = observerTicker;
    if (ticker != null) {
      ticker.interrupt();
    }
    worker.shutdownNow();
  }

  /**
   * A deployment left {@code QUEUED} or {@code STARTING} by a crash can never make progress — the
   * worker queue does not survive the JVM — so it would show as forever-deploying. Settle those
   * once at startup, from what the runtime says: see {@link #sweepInFlight()}. The
   * containers are deliberately NOT reaped: a deployed application outlives its deployer, and
   * whatever was {@code ACTIVE} before the restart is still serving.
   *
   * <p><b>{@code SPEC_UNREADABLE} is the same stranding one word further on</b>, and it needed its
   * own pass: those rows are held by {@link #specRetries}, which is memory, so a process that dies
   * mid-hold leaves them in flight with nobody left to re-read them. {@link #sweepHeldSpecReads()}
   * is that pass, and it runs <b>after</b> the in-flight one for the ordering reason {@link
   * OwedReleaseSweep} states one step further out: each of these reads a set of rows and settles
   * what a previous process left, so they run to completion before anything queues a fresh row.
   */
  void onStart(@Observes StartupEvent event) {
    if (LaunchMode.current() == LaunchMode.TEST) {
      return;
    }
    try {
      sweepInFlight();
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not sweep interrupted deployments at startup");
    }
    try {
      sweepHeldSpecReads();
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not settle the spec retries a previous process was holding");
    }
    // A database move a previous process left half-way (qits-2175): aborted before its switch,
    // finished after it — on the worker, ahead of anything this process queues, because an abort
    // scales a stopped service back up and must not race a deployment of it.
    worker.submit(
        () -> {
          try {
            databaseMoves.settleInterrupted(true);
          } catch (RuntimeException e) {
            LOG.warnf(e, "Could not settle the database moves a previous process left unfinished");
          }
        });
    // Placement by label (qits-2174): every service this component deployed gets its placement
    // and routing labels once, label-only; and the leftover qits-platform overlay goes once nothing
    // is on it. On the worker, so neither races a deployment.
    worker.submit(
        () -> {
          try {
            backfillLabels();
          } catch (RuntimeException e) {
            LOG.warnf(e, "Could not label the services that carry no placement yet");
          }
          removeLeftoverPlatformNetwork();
          // The seed stack's retired config volumes (qits-2266), once nothing uses them.
          removeRetiredVolumes();
          // The route tables (qits-2174), once the labels are on: the private edge fetches its
          // table from this process at its own start, and answers nothing until one is built.
          edgeRoutes.rebuildQuietly();
          // The egress grant table (qits-2523): qits-egress cannot reach this private service,
          // so it holds nothing until it is pushed one.
          egressGrants.reconcile();
        });
    startObserving();
  }

  /**
   * The startup backfill (qits-2174): every service carrying {@code APP_NAME_LABEL} and no {@code
   * EXPOSURE_LABEL} gets the labels in one label-only update. The routing values come from the
   * newest {@code ACTIVE} row of that service, and the driver reads exposure and placement off the
   * network the service is on. A service with no such row — postgres, an adopted one — gets exposure
   * and placement only. Package-private so the suite drives it.
   */
  void backfillLabels() {
    List<DeploymentDriver.UnlabelledService> unlabelled = driver.unlabelledServices();
    if (unlabelled.isEmpty()) {
      return;
    }
    Map<String, DeploymentDriver.RouteLabels> routing =
        QuarkusTransaction.requiringNew().call(this::activeRouting);
    for (DeploymentDriver.UnlabelledService service : unlabelled) {
      try {
        // Null for a service no ACTIVE row describes: exposure and placement only.
        driver.labelService(service.service(), routing.get(service.service()));
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not label %s; the next start asks again", service.service());
      }
    }
  }

  /** The newest ACTIVE row's routing snapshot, per service name — see {@link #backfillLabels}. */
  private Map<String, DeploymentDriver.RouteLabels> activeRouting() {
    Map<String, PdDeployment> newest = new java.util.HashMap<>();
    for (PdDeployment row : deployments.listByStatus(PdDeploymentStatus.ACTIVE)) {
      if (row.containerName == null || row.containerName.isBlank()) {
        continue;
      }
      newest.merge(
          row.containerName,
          row,
          (a, b) ->
              a.createdAt != null && b.createdAt != null && b.createdAt.isAfter(a.createdAt)
                  ? b
                  : a);
    }
    Map<String, DeploymentDriver.RouteLabels> routing = new java.util.HashMap<>();
    newest.forEach((service, row) -> routing.put(service, routeLabels(row)));
    return routing;
  }

  /** The leftover {@code qits-platform} overlay, gone once empty (qits-2174) — never any other. */
  private void removeLeftoverPlatformNetwork() {
    try {
      driver.removeLeftoverPlatformNetwork();
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not check the leftover qits-platform overlay; the next pass asks again");
    }
  }

  /**
   * The seed stack's retired config volumes, gone once nothing uses them (qits-2266) — never any
   * other volume. Called only on the worker, and never fails what called it.
   */
  private void removeRetiredVolumes() {
    try {
      driver.removeRetiredVolumes();
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not sweep the retired config volumes; the next sweep asks again");
    }
  }

  /**
   * Start the periodic tick that keeps deployment rows honest ({@link DeploymentObserver}).
   *
   * <p>Nothing here in test mode, for the same reason the sweep is skipped: {@code onStart} returns
   * before this on a {@code LaunchMode.TEST} boot, so no {@code @QuarkusTest} has a ticker running
   * behind it and the suite's observation tests drive {@link #enqueueObservation()} themselves. That
   * is also why the interval keeps its shipped default in the suite — a test-resource override would
   * be re-declaring an app-level setting to disable something that never starts.
   */
  private void startObserving() {
    if (observeIntervalSeconds <= 0) {
      LOG.info(
          "Deployment observation is off (qits.deployments.observe-interval-seconds=0):"
              + " a row's status will be whatever the deployment that wrote it said, and a release"
              + " held on an unreadable spec is never re-read");
      return;
    }
    Thread ticker =
        new Thread(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  Thread.sleep(Duration.ofSeconds(observeIntervalSeconds).toMillis());
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                enqueueObservation();
              }
            },
            "pd-observation-ticker");
    ticker.setDaemon(true);
    observerTicker = ticker;
    ticker.start();
    LOG.infof("Observing deployment rows every %ds on the deploy worker", observeIntervalSeconds);
  }

  /**
   * Queue the periodic work <b>on the deploy worker</b> — {@link #retrySpecReads()} and then one
   * {@link DeploymentObserver#observeOnce() observation pass}. Package-private so the suite drives
   * a tick without waiting for one.
   *
   * <p><b>Two passes on one tick rather than a second ticker</b>, because they answer the same
   * question at the same cadence: what does the world say now that a row was written minutes ago.
   * One re-asks the runtime about containers, the other re-asks the git host about a file neither
   * of them could read.
   *
   * <p>The placement is the concurrency contract, not a convenience. Serial execution is what makes
   * "the previous ACTIVE deployment" an uncontended read during a cutover, and an observer thread
   * reading and writing those same rows while a cutover runs would take that invariant away — it
   * would see the half-written state between a cutover's own brackets and could demote a row a
   * deployment is in the middle of promoting. On the worker there is no middle: the pass runs between
   * events, never inside one.
   */
  void enqueueObservation() {
    if (!observationPending.compareAndSet(false, true)) {
      LOG.debugf("An observation pass is already queued; this tick collapses into it");
      return;
    }
    worker.submit(
        () -> {
          // Cleared as the pass BEGINS, not when it ends: a tick arriving during a long pass may
          // queue the next one, so the queue holds at most one pending pass plus the running one.
          observationPending.set(false);
          // The held releases first, and the order is deliberate: a recovered spec read queues a
          // real deployment, and observing the rows AFTER it has run means the pass sees the world
          // this tick actually left behind rather than the one it found.
          try {
            retrySpecReads();
          } catch (RuntimeException e) {
            LOG.warnf(e, "The held spec-read pass failed; the next tick tries again");
          }
          try {
            observer.observeOnce();
          } catch (RuntimeException e) {
            LOG.warnf(e, "The deployment observation pass failed; the next tick tries again");
          }
          // Last: a rename retirement a failed step left owed. Nothing to do on nearly every tick.
          try {
            retryRetirements();
          } catch (RuntimeException e) {
            LOG.warnf(e, "The owed rename retirements failed to run; the next tick tries again");
          }
          // And the database moves' two leftovers (qits-2175): a move boot could not settle, and a
          // kept copy whose retention is over. One query each on a tick with nothing to do.
          try {
            databaseMoves.settleInterrupted(false);
            databaseMoves.sweepExpired();
          } catch (RuntimeException e) {
            LOG.warnf(e, "The database move sweep failed; the next tick tries again");
          }
          // The leftover qits-platform overlay (qits-2174): one inspect on a tick, and gone once
          // the last service left it.
          removeLeftoverPlatformNetwork();
          // Last, the route tables (qits-2174), rebuilt off the labels; the split check reads them.
          edgeRoutes.rebuildQuietly();
          // ...and the egress grant table (qits-2523): built, compared with the version
          // qits-egress holds, and pushed when the two differ. Never throws.
          egressGrants.reconcile();
          // ...and the split check off the same label read, on its own slower cadence (qits-2215).
          splitCheck.observe();
        });
  }

  /**
   * Queue an <b>operator's</b> action on the deploy worker — a scale, a bounce — behind whatever the
   * queue already holds. Package-private: {@link ApplicationScaling} is the only caller, and it is
   * in this package for exactly that reason.
   *
   * <p><b>The placement is a correctness requirement, not tidiness.</b> A scale and a bounce are
   * both {@code docker service update} on a service a deployment may be cutting over this second,
   * and two concurrent updates of one service is the least of it: swarm's {@code UpdateStatus} holds
   * the most recent update, so an operator's restart issued from a request thread mid-cutover would
   * be the status {@link DeploymentDriver#awaitConverged} reads as that deployment's verdict. On the
   * worker there is no mid-cutover — the action runs between events, never inside one, which is the
   * same guarantee {@link #enqueueObservation()} takes.
   *
   * <p>Unlike an observation, two of these never collapse: they are two things a person asked for.
   *
   * @param description what a failure names in the log — the action, not the outcome
   */
  /**
   * Redeploy a released version through the ordinary path, ON this worker — the operator's database
   * move (qits-2175, {@link DatabaseMoves#request}), whose own step runs inside the provisioning of
   * this deployment. The manual door's semantics: it is somebody naming a version, so a release that
   * carries no spec file is still deployed with the defaults rather than refused.
   *
   * <p>Package-private and called only from inside an {@link #enqueueOperation} task, which is what
   * puts it on the worker: it calls {@link #deploy} directly rather than queueing behind itself.
   */
  void redeploy(RepositoryRef repository, String releasedName, String version, String packageName) {
    deploy(
        null, repository, releasedName, version, packageName, null, DeployHold.NONE, null,
        Door.MANUAL);
  }

  /**
   * Redeploy exactly ONE application of a release in exactly ONE tier — the rollback door's
   * redeploy (qits-2779, {@code ApplicationScaling#rollback}). Where {@link #redeploy} replays the
   * whole release, main and every variant, into the entry tiers, this puts back the one place a
   * person named and nothing else:
   *
   * <ul>
   *   <li>{@code variant} null: the MAIN application, <b>without</b> the variants its file names —
   *       {@link #deployVariants} is never reached;
   *   <li>{@code variant} set: exactly that variant, by its own file ({@link
   *       SpecSource#variantPath}), with the main file read only for the image the variant defaults
   *       to — the main application does not move.
   * </ul>
   *
   * <p>The {@link Target} is built for {@code environmentId} alone, from the files at the released
   * tag, the way {@link #approvalOf} rebuilds a held request's — so nothing is registered, no tier
   * link is written and the catalogue is untouched, and a tier that is not the entry tier is put
   * back where it is rather than wherever a release would land.
   *
   * <p><b>The manual door's semantics, with one difference.</b> No newest-only guard: a person named
   * the version, and naming an older one is the point. But <b>a file the tag does not carry is
   * REFUSED, never deployed with the defaults</b> — {@link #redeploy} deploys {@link
   * DeploymentSpec#DEFAULTS} for an undeclared release, which for a rollback would put back an
   * application shaped by nothing anybody wrote. An undeclared or unreadable file, a tier that is
   * gone, or a target that cannot be built is a {@code pd_deployment_request} row {@code UNMET}
   * naming why, and no deployment ({@link #refuseOne}).
   *
   * <p>Package-private and called only from inside an {@link #enqueueOperation} task, which puts it
   * on the worker, like {@link #redeploy}.
   *
   * @param releasedName the release's own application name — the main application's — which a
   *     variant's default image is derived from
   * @param applicationName the application the place records: the main one's, or the variant's
   * @param causationId the event that asked for it — the rows' cause, so the new deployment's
   *     lifecycle hangs off the rollback request in the event log
   */
  void redeployOne(
      RepositoryRef repository,
      String releasedName,
      String applicationName,
      String environmentId,
      String version,
      String packageName,
      String variant,
      UUID causationId) {
    redeployOne(
        repository, releasedName, applicationName, environmentId, version, packageName, variant,
        causationId, null);
  }

  /**
   * {@link #redeployOne}, with the new deployment row's id minted by the caller (qits-3185): the
   * redeploy door answers on the request thread, before this runs on the worker, and its 202 must
   * name the deployment it creates — not the {@code ACTIVE} one it replaces. A refusal ({@link
   * #refuseOne}) writes no deployment, so the minted id then names nothing and the request row
   * {@code UNMET} says why.
   *
   * @param deploymentId the id the new {@code QUEUED} row takes; null mints one here
   */
  void redeployOne(
      RepositoryRef repository,
      String releasedName,
      String applicationName,
      String environmentId,
      String version,
      String packageName,
      String variant,
      UUID causationId,
      String deploymentId) {
    Release refused =
        new Release(
            null, repository, applicationName, version, null, packageName, null, DeployHold.NONE,
            causationId);
    PdEnvironment environment;
    try {
      environment = environments.require(environmentId);
    } catch (NotFoundException gone) {
      refuseOne(refused, environmentId, variant, "its tier " + environmentId + " no longer exists");
      return;
    }
    String path = variant == null ? SpecSource.SPEC_PATH : SpecSource.variantPath(variant);
    SpecSource.SpecRead read;
    String defaultImage = null;
    String mainOfVariant = null;
    List<VariantRead> variantsOfMain = List.of();
    try {
      SpecSource.SpecRead main;
      if (variant == null) {
        // The main application alone still keeps what its variants inherit (qits-3437), so their
        // files are read too: readRelease returns a variant's failure rather than throwing it.
        ReleaseRead release = readRelease(repository, version);
        main = release.main();
        variantsOfMain = release.variants();
      } else {
        main = specs.read(repository, SpecSource.tagRev(version));
      }
      if (!main.declared()) {
        refuseOne(refused, environmentId, variant, undeclared(SpecSource.SPEC_PATH, version));
        return;
      }
      read = main;
      if (variant != null) {
        String mainApplication = applicationName(releasedName, main.spec());
        defaultImage = main.spec().image() != null ? main.spec().image() : mainApplication;
        read = specs.read(repository, SpecSource.tagRev(version), path);
        mainOfVariant = mainApplication;
      }
    } catch (RuntimeException unreadable) {
      refuseOne(
          refused,
          environmentId,
          variant,
          "its " + path + " at " + SpecSource.tagRev(version) + " could not be read: "
              + unreadable.getMessage());
      return;
    }
    if (!read.declared()) {
      refuseOne(refused, environmentId, variant, undeclared(path, version));
      return;
    }
    DeploymentSpec spec = read.spec();
    if (mainOfVariant != null) {
      // The variant rules and whose settings its inherit_settings: names, as the release deploy
      // and an approval do: alone, a variant otherwise inherits from nobody and is refused
      // (2026-12-07: qits-edge-private's redeploy).
      try {
        DeploymentSpecParser.checkVariant(
            spec, variant, mainOfVariant, path + " of " + mainOfVariant + "@" + version);
      } catch (RuntimeException e) {
        refuseOne(refused, environmentId, variant, e.getMessage());
        return;
      }
      spec = spec.variantOf(mainOfVariant);
    } else {
      spec = keepingInherited(spec, variantsOfMain);
    }
    Target target;
    try {
      if (variant == null) {
        // Per version and a tag never changes, so this re-states what the release recorded.
        egress.record(repository, applicationName, version);
      }
      target =
          targetIn(
              environment,
              applicationName,
              spec,
              resolveHealthPath(applicationName, spec, findService(applicationName)),
              ResourceProvisioning.resolve(applicationName, spec.resources()),
              variant,
              defaultImage);
    } catch (RuntimeException e) {
      refuseOne(refused, environmentId, variant, "its target could not be built: " + e.getMessage());
      return;
    }
    Release release =
        new Release(
            null, repository, applicationName, version, read.commitSha(), packageName, null,
            DeployHold.NONE, causationId);
    LOG.infof(
        "Redeploying %s@%s in %s alone%s",
        applicationName,
        version,
        environment.name,
        variant == null ? ", without its variants" : " (the variant " + variant + ")");
    for (Queued row : queue(release, List.of(target), deploymentId)) {
      executeQueued(row, version, read.commitSha());
    }
  }

  private static String undeclared(String path, String version) {
    return "the release carries no " + path + " at " + SpecSource.tagRev(version);
  }

  /**
   * {@link #redeployOne}'s refusal: a request row {@code UNMET}, settled, naming why, and no
   * deployment — {@link #refuseUndeclaredSpec}'s shape for one place. Not retried, for {@link
   * #queue}'s reason: it INSERTs, and nothing docker-side has happened.
   */
  private void refuseOne(Release release, String environmentId, String variant, String why) {
    String detail =
        "Not redeployed: "
            + release.applicationName()
            + "@"
            + release.version()
            + " was asked to be put back alone, and "
            + why
            + ". Nothing was deployed and whatever was serving is serving still.";
    LOG.warnf("%s", detail);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeploymentRequest request =
                  persistRequest(release, release.applicationName(), environmentId);
              request.variant = variant;
              request.qualityGate = PdQualityGate.UNMET;
              request.gateDetail = detail;
              request.gateSettledAt = Instant.now();
            });
  }

  void enqueueOperation(String description, Runnable action) {
    worker.submit(
        () -> {
          try {
            action.run();
          } catch (RuntimeException e) {
            LOG.warnf(e, "%s failed", description);
          }
        });
  }

  /**
   * Settle every row a previous process left in flight, from what the runtime is running now.
   * Package-private so the suite drives the sweep without a real StartupEvent.
   *
   * <p><b>This is the self-update bookkeeping, and it is the only part of it left.</b> An instance
   * deploying itself hands the succession to the orchestrator and dies with the row {@code
   * STARTING}; whichever instance boots next has to say what became of it. The question is asked of
   * the deployment rather than of the deployer — {@link DeploymentDriver#runningImage} on the name
   * the row itself carries — which is why it is one arm for both orchestrators and for every
   * application, not a special case for this one.
   *
   * <table>
   *   <caption>What settles a row, and on what evidence</caption>
   *   <tr><th>row</th><th>the runtime says</th><th>verdict</th></tr>
   *   <tr><td>{@code QUEUED}, or {@code STARTING} with no name</td><td>nothing was asked</td>
   *       <td>{@code FAILED}: nothing ever ran, and the queue did not survive</td></tr>
   *   <tr><td>{@code STARTING}</td><td>no such service</td>
   *       <td>{@code FAILED}: it was interrupted, or the orchestrator took it away</td></tr>
   *   <tr><td>{@code STARTING}</td><td>an image carrying this row's sha</td>
   *       <td>{@code ACTIVE}, prior actives of the place decommissioned</td></tr>
   *   <tr><td>{@code STARTING}</td><td>an image carrying a NEWER version than this row's</td>
   *       <td>{@code SUPERSEDED}: a later deployment took the place</td></tr>
   *   <tr><td>{@code STARTING}</td><td>an older or unorderable image — an older version, a sha,
   *       no tag, or a row with no version of its own</td>
   *       <td>{@code FAILED}: interrupted, and the release is re-driven</td></tr>
   * </table>
   *
   * <p><b>Interrupted and superseded used to be one word, and telling them apart is the
   * point.</b> An interrupted row with no evidence leaves nobody known to be serving, which is
   * {@code FAILED}; a row whose place a newer version is already serving is {@code SUPERSEDED},
   * and nothing is owed about it. The sweep is the only writer of that word.
   *
   * <p><b>"Another image" is not evidence of a successor, and reading it as one stranded a
   * release</b> (qits-2306). A swarm service keeps its name across updates, so the image still
   * running under the row's name is as likely the PREDECESSOR the dead process never finished
   * replacing: dev-qits-docs still ran {@code 2026.1116.71506} when the sweep settled {@code
   * 2026.1116.161443} {@code SUPERSEDED}, nothing re-drove it, and the newer release never
   * deployed. So the word is earned only by a version that orders after the row's own, compared
   * numerically by {@link Versions} — lexically {@code 7…} sorts after {@code 1…} and that
   * predecessor would have read as newer still. Anything that cannot be ordered against the row is
   * an interruption: re-driving a release that turns out to be superseded is a no-op the owed
   * sweep's tip check absorbs, while settling one that was not is a release nobody deploys.
   *
   * <p><b>The three {@code FAILED} rows are marked {@link PdDeployment#interrupted}, and the
   * release behind them is re-driven because of it</b> (qits-1803). Nothing DECIDED those
   * deployments — the queue that would have run or finished them died with the JVM — so the
   * release they were for is still owed, and {@link OwedReleaseSweep} reads the flag to tell that
   * apart from a release that was requested and then really failed. Without it the request row
   * written at the start of {@link #deploy} answered "already requested" on its own, and a release
   * interrupted by this component's own self-update was never deployed at all.
   *
   * <p><b>An adopted row is not a claim that the gate passed</b>, and it does not need to be: on
   * what carries the row's image is what is serving under the row's name, and a
   * container that is in fact dying is demoted by {@link DeploymentObserver} on the next two
   * passes. The prior actives are matched with an explicit null test for the platform plane
   * ({@code environment_id = ?} would silently match nothing, and a self-updated instance would
   * come back having failed its own deployment).
   *
   * <p><b>An adoption ANNOUNCES, and it is the only correction here that does.</b> {@code
   * DeploymentActive} carries the routing snapshot the platform edge projects its route table from,
   * so an adopted deployment that said nothing is an application the edge never learns a route for —
   * and the one application that reaches {@code ACTIVE} through this sweep every single time is
   * <b>this one</b>, whose self-update is handed to the orchestrator and never announces from {@link
   * #execute}. That cost it its own route and its own navigation entry: the deployer's UI was
   * unreachable and absent from the menu on every platform, while every other application announced
   * normally. {@link DeploymentObserver}'s later corrections announce nothing — a demotion and a
   * recovery of a row that was ACTIVE once restate an outcome hours later and a consumer would have
   * to know the second statement supersedes the first — but an adoption is not a correction: it is
   * the FIRST statement anybody makes about a deployment that went live, made by the instance that
   * lived to make it. The one observer correction that is also a first statement, a {@code FAILED}
   * row found serving its own image, announces the same way: see {@link #announceRecovered}.
   *
   * <p><b>It announces from the ROW and reaches no peer</b> — V3's routing columns, written at queue
   * time — because this runs at boot and the boot in question is the one right after a cutover. See
   * {@link #announceAdopted}; and a snapshot that cannot be established announces <b>nothing</b>
   * rather than an empty one, because consumers replace rather than merge and an empty snapshot
   * deletes the routes it could not describe.
   *
   * <p>The shape is the observation pass's: read the rows in one transaction, ask the runtime
   * outside every one of them — a driver call is a child process, and no bracket of this
   * component's own may span one — then write each row in a bracket of its own. The announcement
   * follows that write, the way every other announcement here follows the transaction that made it
   * true.
   */
  void sweepInFlight() {
    List<InFlight> rows = QuarkusTransaction.requiringNew().call(this::inFlight);
    int adopted = 0;
    int settled = 0;
    for (InFlight row : rows) {
      Verdict verdict = verdictOn(row);
      Instant recordedAt = QuarkusTransaction.requiringNew().call(() -> record(row, verdict));
      if (verdict.adopt()) {
        adopted++;
        LOG.infof(
            "Adopted deployment %s at startup: %s is running its image",
            row.deploymentId(), row.containerName());
        if (recordedAt != null) {
          announceAdopted(row, recordedAt);
        }
      } else {
        settled++;
      }
    }
    if (settled > 0) {
      LOG.infof(
          "Settled %d deployment(s) left in flight by a previous shutdown — SUPERSEDED where a"
              + " newer version is serving the place, FAILED where nothing newer is",
          settled);
    }
    if (adopted > 0) {
      LOG.infof("Adopted %d deployment(s) the previous instance could not record", adopted);
    }
  }

  /**
   * One in-flight row as plain values — nothing carries an entity across a driver call.
   *
   * <p>Everything from {@code runId} down is carried for the adoption's announcement alone: it is a
   * {@code DeploymentActive} like any other and owes the same pointer back to the build, the same
   * trace edge and the same routing snapshot. They are read here rather than re-read later for the
   * reason everything else here is — the announcement happens outside every transaction this sweep
   * opens, and {@link #announceAdopted} must not need one.
   *
   * <p>{@code upstreamPort} is the snapshot's sentinel: null is a row queued before V3 added the
   * columns, not a row without a port. See {@link #adoptedSnapshot}.
   *
   * <p><b>It carried the row's PLANE and does not any more.</b> The alias this sweep rebuilds for an
   * adopted deployment's routes used to be bare on the platform plane and qualified in a tier; it is
   * qualified always, so the tier the row already carries is the whole of what the rebuild needs.
   *
   * <p>The last two are V3's retired pair, carried for one reason: a row queued before V4 has a
   * label and no entries, and the sweep announces it as {@code system.<label>} rather than as
   * nothing. Nothing writes them.
   */
  private record InFlight(
      String deploymentId,
      String applicationName,
      String environmentId,
      PdDeploymentStatus status,
      String containerName,
      String imageTag,
      String version,
      String commitSha,
      String runId,
      UUID causationId,
      String routes,
      Integer upstreamPort,
      String browserHost,
      String navigationEntries,
      String apiDocs,
      String navigationLabel,
      Integer navigationPosition) {}

  /**
   * What settles this row: the status to write, and the detail that argues it. It carries the word
   * rather than a boolean because the sweep has three answers now — adopt, superseded, failed — and
   * a boolean could only spell two of them.
   */
  private record Verdict(PdDeploymentStatus status, String detail, boolean interrupted) {

    /** The two answers that are a decision about the deployment, which is every one but one. */
    Verdict(PdDeploymentStatus status, String detail) {
      this(status, detail, false);
    }

    /**
     * The one answer that is NOT a decision: nothing ever ran, or nothing NEWER is running now —
     * no service at all, or the predecessor the dead process never finished replacing
     * (qits-2306) — and the queue that would have finished the job did not survive the JVM.
     * {@code FAILED} on the read doors, and {@link PdDeployment#interrupted} for {@code
     * OwedReleaseSweep}, which re-drives a release whose every deployment says this rather than
     * settling it as already requested.
     */
    static Verdict interruptedByRestart() {
      return new Verdict(PdDeploymentStatus.FAILED, INTERRUPTED, true);
    }

    /** Adoption is the one verdict with bookkeeping of its own: the prior actives of the place. */
    boolean adopt() {
      return status == PdDeploymentStatus.ACTIVE;
    }
  }

  private List<InFlight> inFlight() {
    List<PdDeployment> rows = new ArrayList<>(deployments.listByStatus(PdDeploymentStatus.QUEUED));
    rows.addAll(deployments.listByStatus(PdDeploymentStatus.STARTING));
    return rows.stream().map(DeployService::inFlightOf).toList();
  }

  private static InFlight inFlightOf(PdDeployment row) {
    return new InFlight(
        row.id,
        row.applicationName,
        row.environmentId,
        row.status,
        row.containerName,
        row.imageTag(),
        row.version,
        row.commitSha,
        row.runId,
        row.causationId,
        row.routes,
        row.upstreamPort,
        row.browserHost,
        row.navigationEntries,
        row.apiDocs,
        row.navigationLabel,
        row.navigationPosition);
  }

  /**
   * The {@code DeploymentActive} of a {@code FAILED} row that {@link DeploymentObserver} found
   * serving and recovered (qits-2234) — announced exactly as {@link #announceAdopted} announces an
   * adoption, off the row's own routing snapshot, because it is the same kind of statement: the
   * FIRST anybody makes about a deployment that went live. A deployment that ended {@code FAILED}
   * never reached the cutover's {@link #announceActive}, so without this a release request's
   * deployment gate waits forever on a version that is in fact serving — measured on 2026-11-14,
   * dev-qits-maintenance after its database move.
   *
   * <p><b>Called once per deployment</b>: the observer calls it only from the bracket that flipped
   * the row from {@code FAILED} to {@code ACTIVE}, which a second pass finds {@code ACTIVE} and
   * leaves alone. A recovery from {@code GONE} or {@code SCALED_TO_ZERO} does not come here: those
   * rows were {@code ACTIVE} once, and announced then.
   *
   * <p><b>And only when the service runs the row's own image</b> — {@link #verdictOn}'s check. A
   * swarm service keeps its name across deployments, so a healthy task under the row's name may be
   * the predecessor that a failed update left serving; announcing the row's version over it would
   * tell a release request a version is live that is not.
   *
   * <p>Never throws, and runs outside every transaction but the read: it is bookkeeping on the
   * observation pass, which must not fail over an announcement.
   */
  void announceRecovered(String deploymentId, Instant finishedAt) {
    try {
      InFlight row =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    PdDeployment deployment = deployments.findById(deploymentId);
                    return deployment == null ? null : inFlightOf(deployment);
                  });
      if (row == null || row.containerName() == null) {
        return;
      }
      if (row.upstreamPort() == null) {
        // A row written before V3's routing columns: its snapshot is the spec's, which takes a peer
        // and patience this pass must not spend. Nothing is announced rather than an empty frame.
        LOG.warnf(
            "Recovered deployment %s records no routing snapshot, so its recovery is announced by"
                + " nobody",
            deploymentId);
        return;
      }
      DeploymentDriver.RunningImage running = driver.runningImage(row.containerName()).orElse(null);
      if (running == null || !ImageRefs.carries(running.imageRef(), row.imageTag())) {
        LOG.warnf(
            "Recovered deployment %s is not announced: %s runs %s, not %s",
            deploymentId,
            row.containerName(),
            running == null ? "nothing" : running.imageRef(),
            row.imageTag());
        return;
      }
      announceAdopted(row, finishedAt);
    } catch (RuntimeException e) {
      LOG.warnf(e, "Announcing the recovery of deployment %s failed", deploymentId);
    }
  }

  /** The decision table above, asked of the runtime. */
  private Verdict verdictOn(InFlight row) {
    if (databaseMoves.rollingBack(row.deploymentId())) {
      // The restart came in the middle of this deployment's rollback (qits-2249): it already
      // failed, and its service may be the new image scaled to zero for the way back. Never
      // adopted, and not "interrupted" either — the release was decided; the settle pass resumes
      // the rollback and starts the service on its source.
      return new Verdict(
          PdDeploymentStatus.FAILED,
          "[the deployer restarted while this deployment's database move was being rolled back; the"
              + " rollback resumes]");
    }
    if (row.status() != PdDeploymentStatus.STARTING || row.containerName() == null) {
      return Verdict.interruptedByRestart();
    }
    DeploymentDriver.RunningImage running = driver.runningImage(row.containerName()).orElse(null);
    if (running == null) {
      return Verdict.interruptedByRestart();
    }
    // The VERSION, through the row's own coalesce: a row written before V7 is tagged with a sha
    // and still has to adopt. Getting this wrong makes a self-updated instance come back SUPERSEDED
    // by its own successor.
    if (ImageRefs.carries(running.imageRef(), row.imageTag())) {
      return new Verdict(
          PdDeploymentStatus.ACTIVE,
          "[adopted at startup: " + row.containerName() + " is running this deployment]");
    }
    // Another image is a successor only when it is a NEWER version (qits-2306): a swarm service
    // keeps its name, so the image there may be the predecessor this row was replacing.
    String runningTag = ImageRefs.tagOf(running.imageRef());
    boolean successor =
        row.version() != null
            && !row.version().isBlank()
            && runningTag != null
            && Versions.isNewerThan(runningTag, row.version().strip());
    if (!successor) {
      return new Verdict(
          PdDeploymentStatus.FAILED,
          INTERRUPTED.substring(0, INTERRUPTED.length() - 1)
              + ": "
              + row.containerName()
              + " still runs "
              + running.imageRef()
              + ", which is not newer than this deployment; the release is re-driven]",
          true);
    }
    return new Verdict(
        PdDeploymentStatus.SUPERSEDED,
        "[superseded: "
            + row.containerName()
            + " runs "
            + running.imageRef()
            + ", which is another deployment"
            + (running.detail() == null || running.detail().isBlank()
                ? ""
                : "; " + firstLine(running.detail()))
            + "]");
  }

  /**
   * @return the {@code finished_at} this wrote, which an adoption announces as its {@code
   *     occurredAt}, or null when there was no row left to write — the same "no row, no event" rule
   *     {@link #finish} states.
   */
  private Instant record(InFlight row, Verdict verdict) {
    PdDeployment deployment = deployments.findById(row.deploymentId());
    if (deployment == null) {
      return null; // the environment was torn down between the read and this write
    }
    if (verdict.adopt()) {
      for (PdDeployment previous :
          deployments.listActiveByApplication(row.applicationName(), row.environmentId())) {
        previous.status = PdDeploymentStatus.DECOMMISSIONED;
        previous.finishedAt = Instant.now();
      }
      // An adopted deployment is live on whatever its moves switched (qits-2249): MOVED with it.
      databaseMoves.confirm(row.deploymentId());
    }
    deployment.status = verdict.status();
    deployment.detail = verdict.detail();
    deployment.interrupted = verdict.interrupted();
    deployment.finishedAt = Instant.now();
    return deployment.finishedAt;
  }

  /**
   * The adopted deployment's {@code DeploymentActive}, made by the instance that survived the
   * succession — see {@link #sweepInFlight()} for why this one correction speaks.
   *
   * <p><b>The routing snapshot comes off the ROW</b> (V3's columns, written at queue time from the
   * same {@code Target} the deployment was performed with), so this reaches no peer at all. That is
   * the whole point of storing it: this runs at BOOT, and the boot in question is the one right
   * after a cutover — asking the git host to re-read a file here would make the deployer's own route
   * depend on another service answering during the seconds it is coming up, with nothing to retry,
   * because the row settles {@code ACTIVE} and no later sweep asks again. The only local read left
   * is the tier's name, which is this component's own database.
   *
   * <p><b>What cannot be rebuilt announces NOTHING</b>, and that asymmetry is the whole care in this
   * method. A consumer replaces its snapshot rather than merging, so an event carrying an empty
   * endpoint list DELETES an application's routes — which is a strictly worse answer than silence
   * when the truth is "the tier is gone" or "this row never recorded its routing". A repository that
   * genuinely declares no routes is a different thing and does announce its empty snapshot.
   *
   * <p><b>An adoption is not a claim that the health gate passed</b> — {@link #sweepInFlight()} says
   * so about the row, and the event inherits it. It costs nothing here: an endpoint's host is the
   * wire ALIAS, which is the service's own address and is the same whichever task is answering it,
   * so a route announced for a deployment that turns out to be sick points where a route for it
   * would have pointed anyway. {@link DeploymentObserver} demotes the row two passes later, and the
   * routes are the next deployment's to replace.
   */
  private void announceAdopted(InFlight row, Instant finishedAt) {
    String environmentName;
    try {
      environmentName =
          row.environmentId() == null ? null : environments.require(row.environmentId()).name;
    } catch (RuntimeException gone) {
      LOG.warnf(
          "Adopted deployment %s names environment %s, which is no longer there; its routes are"
              + " announced by nobody",
          row.deploymentId(), row.environmentId());
      return;
    }
    Snapshot snapshot = adoptedSnapshot(row, environmentName);
    if (snapshot == null) {
      return; // said why at the point it decided
    }
    AccessShape access = liveAccess(row.containerName());
    announce(
        row.deploymentId(),
        announcer ->
            announcer.onActive(
                new DeploymentActive(
                    row.deploymentId(),
                    row.applicationName(),
                    row.environmentId(),
                    environmentName,
                    row.imageTag(),
                    row.commitSha(),
                    row.runId(),
                    row.containerName(),
                    finishedAt,
                    snapshot.browserHost(),
                    snapshot.apiDocsPath(),
                    snapshot.navigation(),
                    snapshot.endpoints(),
                    liveExposure(row.containerName()).wire(),
                    // A row records no variant; an adopted deployment is announced as the
                    // application it is, which is all the edges read.
                    null)
                    .withProjectId(projectSlugs.ofApplication(row.applicationName()))
                    // Nor ingress or public_name: the live service's labels say them (qits-3260).
                    .withAccess(access.ingressWire(), access.publicNameWire()),
                row.causationId()));
  }

  /**
   * The exposure a row's live service is attached as, for the two announcements that have no
   * {@link Plan} to read one off: the startup sweep's adoption, and a retirement's withdrawal. A row
   * records no exposure, so the runtime is asked — and a runtime that cannot say answers {@code
   * public}, which is what every frame recorded before the class existed means and what every
   * service on the estate is until a repository declares otherwise. Never throws: an announcement
   * must not be able to fail over a question about which edge it is for.
   */
  private DeploymentDriver.Exposure liveExposure(String serviceName) {
    if (serviceName == null || serviceName.isBlank()) {
      return DeploymentDriver.Exposure.PUBLIC;
    }
    try {
      return driver.liveExposure(serviceName).orElse(DeploymentDriver.Exposure.PUBLIC);
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read the exposure of %s; announcing it public", serviceName);
      return DeploymentDriver.Exposure.PUBLIC;
    }
  }

  /** The live service's access labels (qits-3260) for an adopted row; NONE when unknown. */
  private AccessShape liveAccess(String serviceName) {
    if (serviceName == null || serviceName.isBlank()) {
      return AccessShape.NONE;
    }
    try {
      return driver.liveAccess(serviceName).orElse(AccessShape.NONE);
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read the access labels of %s; announcing ingress edge", serviceName);
      return AccessShape.NONE;
    }
  }

  /**
   * Everything {@code DeploymentActive} says about where an application is reached: the routes, the
   * host they are also served at, and where it asks to appear. One value because the three are one
   * statement — a consumer replaces them together or not at all.
   */
  private record Snapshot(
      List<DeploymentEndpoint> endpoints,
      String browserHost,
      String apiDocsPath,
      List<NavigationEntry> navigation) {}

  /**
   * {@link Plan#endpoints()} for a row this process did not deploy: the same three rules — the host
   * is the wire alias, one endpoint per declared route, navigation on the primary one — over the
   * snapshot the row carries instead of over a live {@code Target}.
   *
   * <p><b>A null return is "announce nothing"</b>, and it has exactly one cause: a row queued before
   * V3 added the columns, which cannot say what it routed. See {@link #legacySnapshot} for what is
   * done about those and why it is bounded. An empty LIST is the other answer entirely — an
   * application that declares no public routes — and it is announced.
   *
   * <p><b>A row queued between V3 and V4 carries a navigation LABEL and no entries</b>, and it is
   * announced as {@code system.<label>} with no host — the placement a flat menu's option always
   * had, and the statement that row was written to make. Nothing is derived for it: a host it never
   * asked for would put an application on a vhost the release it was queued by never promised.
   */
  private Snapshot adoptedSnapshot(InFlight row, String environmentName) {
    if (row.upstreamPort() == null) {
      return legacySnapshot(row, environmentName);
    }
    List<NavigationEntry> navigation = DeploymentSpecParser.parseEntries(row.navigationEntries());
    if (navigation.isEmpty() && row.navigationLabel() != null) {
      navigation =
          List.of(new NavigationEntry("system", row.navigationLabel(), row.navigationPosition()));
    }
    return new Snapshot(
        resolveEndpoints(
            splitRoutes(row.routes()),
            PdNetworks.alias(environmentName, row.applicationName()),
            row.upstreamPort()),
        row.browserHost(),
        row.apiDocs(),
        navigation);
  }

  /**
   * The one deployment that has no snapshot to read is the one that SHIPS the snapshot: the old
   * build queued its row, this build's successor swept it, and V3's columns were null the whole
   * time. So this reads the spec at the row's sha after all — the transitional path, and it exists
   * for exactly one deployment per platform, ever.
   *
   * <p><b>It is patient, because it is the one moment the network can cost the deployer its own
   * route.</b> The read is this component's single outbound call and it runs at boot, seconds after
   * a cutover; the git host is up on any ordinary platform and briefly unreachable is exactly the
   * case worth surviving, so it is attempted {@link #ADOPTION_SPEC_ATTEMPTS} times a couple of
   * seconds apart. The sleeps are safe here and nowhere else in this class: the sweep runs before
   * the worker is doing anything and nothing is queued behind it.
   *
   * <p>Exhausted, it announces nothing rather than an empty snapshot — deleting routes it could not
   * describe would be worse than leaving them — and the recovery is the application's next
   * deployment, which will carry the columns and never come back here.
   *
   * <p><b>It reads the spec and nothing else.</b> The sweep runs at BOOT, seconds after a cutover,
   * and its whole design is to reach no peer it does not have to. This one read is already the
   * exception, and it is bounded for that reason.
   */
  private Snapshot legacySnapshot(InFlight row, String environmentName) {
    for (int attempt = 1; attempt <= ADOPTION_SPEC_ATTEMPTS; attempt++) {
      try {
        // Id-addressed on purpose: a row carries the application NAME and no storage id, and this
        // path only ever runs for deployments queued before V3's routing columns existed — which
        // is to say before the identity rollback, when the id and the name were the same string.
        // A SHA rev, not a tag: this path runs only for rows queued before V3's routing columns
        // existed, which is to say long before a version was the coordinate.
        DeploymentSpec spec =
            specs.read(RepositoryRef.ofId(row.applicationName()), row.commitSha()).spec();
        LOG.infof(
            "Adopted deployment %s predates the routing columns; its snapshot was read from the"
                + " spec of %s@%s",
            row.deploymentId(), row.applicationName(), row.commitSha());
        return new Snapshot(
            resolveEndpoints(
                spec.routes(),
                PdNetworks.alias(environmentName, row.applicationName()),
                spec.upstreamPort()),
            browserHost(row.applicationName(), spec),
            spec.apiDocs(),
            spec.navigationEntries());
      } catch (RuntimeException unreadable) {
        LOG.warnf(
            "Could not read the deployment spec of %s@%s while adopting %s (attempt %d of %d): %s",
            row.applicationName(),
            row.commitSha(),
            row.deploymentId(),
            attempt,
            ADOPTION_SPEC_ATTEMPTS,
            unreadable.getMessage());
        if (attempt < ADOPTION_SPEC_ATTEMPTS && !pause(ADOPTION_SPEC_RETRY)) {
          break;
        }
      }
    }
    LOG.warnf(
        "The routing of adopted deployment %s could not be established, so it is announced by"
            + " nobody rather than as an empty snapshot; %s keeps whatever routes it has until its"
            + " next deployment",
        row.deploymentId(), row.applicationName());
    return null;
  }

  /**
   * Settle every {@code SPEC_UNREADABLE} row no in-memory hold is carrying — which at boot is all of
   * them. The in-flight sweep's twin, one word further on, and it exists for the same reason: a row
   * whose only means of progress died with a process is a deployment that will never move again, and
   * {@code SPEC_UNREADABLE} is on {@link RequestLifecycle}'s in-flight list, so the client draws it
   * as a pending deployment forever.
   *
   * <p><b>Measured, not feared.</b> On 2026-09-07 two rows — {@code qits-ci@2026.907.184918} and
   * {@code qits-deployments@2026.907.192519} — sat {@code SPEC_UNREADABLE} for hours across several
   * deployer restarts while both versions were serving, deployed for real by re-fired events. The
   * hold that would have settled them ({@link #retrySpecReads()}) belongs to a JVM that was gone.
   *
   * <p><b>Two arms, and the second one is the decision worth arguing.</b>
   *
   * <ul>
   *   <li><b>Something already serves the place → {@code SUPERSEDED}.</b> An {@code ACTIVE} row of
   *       the same (application, tier) that arrived after this one, or that is serving the same or a
   *       newer version, answers the question this row was waiting on: whatever the file said, the
   *       place is live. That is the sweep's own word for "this in-flight row's place was taken",
   *       and this is its second writer.
   *   <li><b>Nothing serves it → {@code FAILED}</b>, terminal, naming the death. <b>Re-entering the
   *       hold was the alternative and it cannot be built honestly.</b> A {@link SpecRetry} needs a
   *       {@link RepositoryRef}, a package name and a {@link Door}; {@code pd_deployment} records an
   *       application NAME and no repository identity at all, by V1's own header, so there is
   *       nothing on the row to rebuild one from — and an application name is not a repository name.
   *       <b>And the recovery already exists one layer out</b>: a release held on an unreadable spec
   *       is deliberately left owed in {@code pd_owed_release}, and {@link OwedReleaseSweep}
   *       re-drives it at boot through the ordinary door, with the identifiers, the tip collapse and
   *       the acceptance ledger all intact. A hold reconstructed here would be a second announcement
   *       path for the same release racing that one on the same worker — the two-doors hazard this
   *       component refuses everywhere else. The {@link Door#MANUAL} door writes no obligation on
   *       purpose, so for a hand-announced version {@code FAILED} is the whole answer: an operator
   *       named a version, the attempt is over, and re-announcing it would re-answer a question a
   *       person already answered.
   * </ul>
   *
   * <p><b>Neither arm announces</b>, and that is {@link #finishHeld}'s rule rather than an omission:
   * the row already announced {@code DeploymentFailed} when {@link #recordUnreadableSpec} wrote it
   * through {@link #finish}, so a second event would tell every consumer the deployment failed
   * twice. It is also what the sweep's other {@code SUPERSEDED} writer does — {@link #record} states
   * that word and says nothing — and what {@link DeploymentObserver}'s corrections do.
   *
   * <p>The shape is {@link #sweepInFlight()}'s: read and decide in one transaction, write each row
   * in a bracket of its own. There is no driver call at all here — every question this asks is this
   * component's own database — which is why the decision may sit inside the read.
   *
   * <p>Package-private so the suite drives a pass without a real StartupEvent, exactly as {@link
   * #sweepInFlight()} and {@link #retrySpecReads()} are driven.
   */
  void sweepHeldSpecReads() {
    List<Settlement> settlements = QuarkusTransaction.requiringNew().call(this::heldSpecReads);
    for (Settlement settlement : settlements) {
      finishHeld(settlement.deploymentId(), settlement.status(), settlement.detail());
    }
    if (!settlements.isEmpty()) {
      LOG.infof(
          "Settled %d deployment(s) whose spec retry a previous process was holding when it died —"
              + " SUPERSEDED where the application is already serving, FAILED where it is not",
          settlements.size());
    }
  }

  /** One held row and the word that ends it, decided before anything is written. */
  private record Settlement(String deploymentId, PdDeploymentStatus status, String detail) {}

  /**
   * The decision above, asked of the rows alone.
   *
   * <p><b>A row this process is holding is skipped</b>, which at boot is none of them and is the
   * contract rather than a precaution: the pass settles rows <i>nobody</i> is carrying, so driving
   * it on a live instance must not settle a release {@link #retrySpecReads()} is about to re-read.
   * The map is the deploy worker's and so is this pass, so the read is uncontended.
   */
  private List<Settlement> heldSpecReads() {
    Set<String> carried = new HashSet<>();
    for (SpecRetry held : specRetries.values()) {
      carried.addAll(held.rows());
    }
    List<Settlement> settlements = new ArrayList<>();
    for (PdDeployment row : deployments.listByStatus(PdDeploymentStatus.SPEC_UNREADABLE)) {
      if (carried.contains(row.id)) {
        continue;
      }
      PdDeployment serving = servingSuccessor(row);
      settlements.add(
          serving == null
              ? new Settlement(
                  row.id,
                  PdDeploymentStatus.FAILED,
                  "[the process holding this spec retry died; nothing serves "
                      + row.applicationName
                      + " here, so the attempt is over — settled by the boot sweep]\n[an accepted"
                      + " release is re-driven from its own obligation; a version announced by hand"
                      + " is announced again by hand]")
              : new Settlement(
                  row.id,
                  PdDeploymentStatus.SUPERSEDED,
                  "[the process holding this spec retry died; "
                      + row.applicationName
                      + " already serves "
                      + serving.imageTag()
                      + " — settled by the boot sweep]"));
    }
    return settlements;
  }

  /**
   * The {@code ACTIVE} deployment that answers a held row's question, or null when the place is not
   * being served by anything this row can be superseded by.
   *
   * <p>The place is the sweep's own spelling — {@link
   * PdDeploymentRepository#listActiveByApplication} on the row's application and tier, the same call
   * {@link #record} decommissions a predecessor with — so the null tier of a pre-V8 row is tested as
   * a value rather than compared.
   *
   * <p><b>Two ways to answer, and each is deliberately narrow.</b> A later {@code seq} is the
   * decidable one: V1's identity column is what every listing here means by "newer", so a row
   * created after this one and still {@code ACTIVE} is a deployment that happened afterwards and
   * won. A same-or-newer {@code version} is the other, and it is asked <b>only when both rows carry
   * one</b> — that is what covers a redeploy of the very version this row was held on, which is
   * exactly the measured case, without letting a pre-V7 row tagged with a sha answer a question
   * about a CalVer stamp. {@link PdDeployment#imageTag()} stays the single reader of the tag.
   */
  private PdDeployment servingSuccessor(PdDeployment held) {
    for (PdDeployment active :
        deployments.listActiveByApplication(held.applicationName, held.environmentId)) {
      if (held.seq != null && active.seq != null && active.seq > held.seq) {
        return active;
      }
      if (held.version != null
          && active.version != null
          && Versions.compare(active.version, held.version) >= 0) {
        return active;
      }
    }
    return null;
  }

  /** One endpoint per route, the host resolved once. */
  private static List<DeploymentEndpoint> resolveEndpoints(
      List<String> routes, String upstreamHost, int upstreamPort) {
    List<DeploymentEndpoint> endpoints = new ArrayList<>();
    for (String route : routes) {
      endpoints.add(new DeploymentEndpoint(route, upstreamHost, upstreamPort));
    }
    return List.copyOf(endpoints);
  }

  /**
   * The DNS label an application is served at, resolved <b>here</b> because this is the first place
   * that holds both the spec and the application's name — the {@code ResourceProvisioning.resolve}
   * arrangement, applied to the other value the parser cannot derive.
   *
   * <p>Null is the answer for every application that asked for no host of its own, and that is the
   * common case: a file carrying the retired {@code navigation} key alone keeps being reached under
   * its path prefix, exactly as it was before hosts existed. A file that named {@code host} or
   * {@code navigation-entries} gets one — its own label where it stated one, and otherwise the
   * name without its platform prefix ({@code qits-ci} → {@code ci}, {@code qits-platform-events} →
   * {@code events}).
   */
  static String browserHost(String applicationName, DeploymentSpec spec) {
    if (!spec.browserHostDeclared()) {
      return null;
    }
    if (spec.host() != null) {
      return spec.host();
    }
    String name = applicationName == null ? "" : applicationName;
    if (name.startsWith(PLATFORM_NAME_PREFIX)) {
      return name.substring(PLATFORM_NAME_PREFIX.length());
    }
    return name.startsWith(NAME_PREFIX) ? name.substring(NAME_PREFIX.length()) : name;
  }

  /**
   * The stored spelling back into the list it was joined from. Blank is no routes — the answer most
   * applications give — and never a one-element list containing nothing, which would be a route.
   */
  private static List<String> splitRoutes(String stored) {
    if (stored == null || stored.isBlank()) {
      return List.of();
    }
    return Arrays.stream(stored.split(","))
        .map(String::strip)
        .filter(route -> !route.isEmpty())
        .toList();
  }

  /** @return false when the wait was interrupted, which ends the retry rather than ignoring it. */
  private static boolean pause(Duration duration) {
    try {
      Thread.sleep(duration);
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * The async entry every announcement door calls ({@link ReleaseAnnouncements}). It validates,
   * hands the release to the worker and returns — the sender is fire-and-forget and has nothing to
   * do with the answer.
   *
   * <p><b>The whole event runs on the worker, registration included</b>, and that placement is the
   * concurrency contract rather than a detail. Derived registration is a read-then-write — "what
   * does the catalogue hold for this service, and what should it hold now" — and two green builds
   * of one repository arriving together would each read the old state and each write a link set
   * computed from it. The worker is single-threaded, so putting the read and the write on it is
   * what makes the pair atomic against every other event — the same reason the cutover lives there,
   * applied to the rows instead of the containers. ({@code ServiceCatalog.upsert} is synchronized
   * as the belt for every other caller.)
   *
   * <p>{@code runId} is optional and is recorded on every row this queues, verbatim: it is the only
   * pointer from a deployment back to the run that produced it, and it is resolved against nothing
   * — a reader takes it to qits-ci. A {@code SoftwareRelease} carries none, so the bus door passes
   * null and the row honestly names no build. The pair that actually drives the deployment is
   * (application, version).
   *
   * <p><b>The application name arrives by VALUE and is not derived from the repository here.</b> A
   * release names a package ({@code qits/qits-ci}) and no repository name at all, so the caller has
   * already taken the image path out of it ({@link PackageNames}). Everything below takes that
   * string: the catalogue key, the {@link Target}, the health path, the provisioned database and
   * role, the wire alias, the container name and the image reference. The {@link RepositoryRef} is
   * carried alongside for one purpose only — the spec read, which addresses the repository rather
   * than the application. Passing a repository id where an application name is meant is the
   * regression to watch for: it would tag images {@code qits/<uuid>:<version>} while every pipeline
   * publishes {@code qits/<name>}.
   *
   * <p><b>The application name can still be OVERRIDDEN one step later</b>, in {@link #deploy}, by
   * {@code application:} in the file this has not read yet. Absent — every file today — the
   * released package's name is the whole answer and this paragraph describes both.
   *
   * <p><b>{@code causationId} is carried by value from here on, and that is the whole reason it is
   * a parameter.</b> {@code CausationScope} is a ThreadLocal: the door's scope — the frame's for the
   * bus, the request filter's restored one for the HTTP intake — stands on THIS thread and is gone
   * the instant the lambda below runs somewhere else. So the cause travels the way {@code runId}
   * always has, as data, and the rows this event writes set it explicitly rather than hoping a
   * listener finds a scope that is not there. It is validated by nothing: an announcement is never
   * refused over a trace column.
   */
  @Override
  public void announce(
      String runId,
      RepositoryRef repository,
      String applicationName,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door) {
    DeploymentIdentifiers.requireRunId(runId);
    RepositoryRef repo = repository.validated();
    String released = DeploymentIdentifiers.requireApplicationName(applicationName);
    DeploymentIdentifiers.requireVersion(version);
    // Made recordable rather than validated, and that asymmetry is deliberate: the priority is an
    // advisory badge that reaches no argv and no URL, so it is dropped with a WARN when it will not
    // fit rather than refusing a release somebody is waiting for. See ReleasePriorities.
    String recorded = ReleasePriorities.recorded(priority, released + "@" + version);
    submit(
        null, runId, repo, released, version, packageName, recorded, held(hold), causationId,
        door);
  }

  /**
   * The durable door — see {@link ReleaseAnnouncements#announceDurably} for the whole argument.
   *
   * <p><b>The order of the three steps here is the guarantee.</b> The identifiers are validated
   * first, so a release this component refuses never becomes owed work and the refusal reaches the
   * caller as it always did. The obligation is written second, in a transaction of its own that
   * commits before anything is queued. Only then is the release handed to the worker.
   *
   * <p><b>The obligation cannot commit with the bus's claim and does not try.</b> {@code
   * consumed_event} is in the {@code eventstream} database and this row is in {@code
   * platformdeployments}; both datasources are non-XA and Narayana refuses two of them in one
   * transaction — the note {@link ReleaseTips} already carries for its floor read. So the ORDER is
   * what is chosen: obligation first. What that leaves is a duplicate (obligation written, claim
   * rolled back, event offered again) and never a loss, and a duplicate is what {@code
   * OwedReleaseSweep}'s guards collapse to a no-op.
   */
  @Override
  public void announceDurably(
      String eventId,
      String runId,
      RepositoryRef repository,
      String applicationName,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId) {
    DeploymentIdentifiers.requireRunId(runId);
    RepositoryRef repo = repository.validated();
    String released = DeploymentIdentifiers.requireApplicationName(applicationName);
    DeploymentIdentifiers.requireVersion(version);
    // Made recordable BEFORE the obligation is written, so the ledger holds a value the column can
    // take and a re-drive hands back exactly what the live path recorded.
    String recorded = ReleasePriorities.recorded(priority, released + "@" + version);
    String owedId =
        acceptance.accept(
            new ReleaseAcceptance.Accepted(
                eventId, runId, repo, released, version, packageName, recorded, held(hold),
                causationId));
    submit(
        owedId, runId, repo, released, version, packageName, recorded, held(hold), causationId,
        Door.RELEASE_EVENT);
  }

  /** Null and {@link DeployHold#NONE} say the same thing: the release asked for no hold. */
  private static DeployHold held(DeployHold hold) {
    return hold == null ? DeployHold.NONE : hold;
  }

  /**
   * Hand one validated release to the worker, and — when it came through the durable door — settle
   * its obligation with whatever the worker made of it.
   *
   * <p><b>Three outcomes, and the two that are not a discharge are the point.</b> A {@code deploy}
   * that returns having HELD the release on an unreadable spec has not finished with it: the hold
   * lives in a map that dies with this JVM, so the obligation stays owed and the next process
   * re-drives it. A {@code deploy} that threw has not finished with it either, and hands the row
   * back to nobody — so <em>this</em> process's next sweep retries it, without waiting for a
   * restart. Everything else is a discharge: the spec was read, the request row was written, the
   * container was cut over, or the release was recorded and refused. All of those are decisions,
   * and a decision is not owed work.
   */
  private void submit(
      String owedId,
      String runId,
      RepositoryRef repo,
      String released,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door) {
    worker.submit(
        () -> {
          try {
            deploy(runId, repo, released, version, packageName, priority, hold, causationId, door);
            if (owedId != null && !isHeldOnSpec(released)) {
              acceptance.settle(owedId, ReleaseAcceptance.Outcome.DISCHARGED, null);
            }
          } catch (RuntimeException e) {
            LOG.errorf(
                e,
                "The software-release event for %s@%s could not be handled",
                released,
                version);
            if (owedId != null) {
              acceptance.release(owedId, "[" + e + "]");
            }
          }
        });
  }

  /**
   * Whether this application's release is being held for a spec read that may yet answer — the one
   * state {@link #deploy} can return in without having finished.
   *
   * <p>Read off the map rather than returned from {@code deploy}, because both readers run on the
   * same single worker thread: {@link #deploy} clears any prior entry for the name before it does
   * anything and {@link #retrySpecReads()} runs between events, so nothing can put an entry there
   * between the two lines that ask.
   *
   * <p>Package-private so the suite can see a hold that wrote no row it could poll for.
   */
  boolean isHeldOnSpec(String releasedName) {
    return specRetries.containsKey(releasedName);
  }

  /**
   * One place this build deploys to: one application in one tier. Resolved before anything is queued
   * and carried by value from there on — the docker work must not need a second query to know where
   * it is going.
   *
   * <p><b>It carried a {@code target} and does not any more.</b> The field said which plane, and the
   * plane decided three things — the bare wire alias, a membership in every tier's networks, and a
   * {@code platform:<name>} read-surface key. All three are gone, so a place is a tier.
   *
   * <p>{@code healthCmd}, {@code resources}, routing and the orchestrator options are the
   * spec's, and are <b>the only fields here no row holds</b>. They need none: the spec is read
   * fresh from the repository before every deployment, and the one path that resolves targets from
   * the catalogue instead ({@link #alreadyRegistered}) records a failure and deploys nothing. Null
   * is the HTTP probe over {@code healthPath}; an empty resource list is every application that
   * stores nothing; the default order is {@code start-first} and the default publish mode is
   * {@code host}.
   *
   * <p>{@code renamedFrom} is the newest of those and the narrowest: the application name this one
   * used to carry, read straight off the file, threaded here so {@code ResourceProvisioning} can
   * tell a rename from a collision and so a successful cutover can retire the predecessor's edge
   * routes ({@link #announceRetired}). Null is every file that exists today. It is carried
   * per-place rather than once per event for the reason every other spec value is — both uses are
   * made per target, and a {@link Plan} is plain values.
   *
   * <p>{@code volumes} is what the file DECLARED, names not yet resolved — and that is qits-1772's
   * second fix. Which volume a private entry mounts under a declared rename depends on what exists
   * on the docker host ({@link #resolveVolumes}), and registration has neither the per-place driver
   * call nor a row to fail when the host cannot answer. So the names are resolved at deploy time,
   * after the row is {@code STARTING}, and carried on the {@link Plan} from there.
   *
   * <p>{@code imageDefaults} is the file's {@code image_defaults:}, read straight off it like {@code
   * renamedFrom} and used once, after the cutover: the settings rows of this place that restate
   * one of those values exactly are retired ({@link #retireImageDefaults}). Empty is every file
   * today, and a target resolved from the catalogue ({@link #alreadyRegistered}) has none — nothing
   * converges off one of those.
   */
  record Target(
      String applicationName,
      String environmentId,
      String environmentName,
      String bundleNetwork,
      boolean availableOnEnv,
      String healthPath,
      String healthCmd,
      List<ResourceProvisioning.Resolved> resources,
      List<DeploymentSpec.VolumeSpec> volumes,
      DeploymentDriver.UpdateOrder updateOrder,
      DeploymentDriver.PublishMode publishMode,
      List<String> routes,
      int upstreamPort,
      String browserHost,
      List<NavigationEntry> navigation,
      String apiDocs,
      String renamedFrom,
      Duration stopGracePeriod,
      DeclaredShape shape,
      DeploymentDriver.Exposure exposure,
      String image,
      String variant,
      Map<String, String> imageDefaults,
      DeploymentDriver.InheritedSettings inherited,
      AccessShape access) {

    /** Null and empty say the same thing: the file declared no image defaults. */
    Target {
      access = access == null ? AccessShape.NONE : access;
      imageDefaults = imageDefaults == null ? Map.of() : imageDefaults;
      inherited = inherited == null ? DeploymentDriver.InheritedSettings.NONE : inherited;
    }
  }

  /**
   * One software-release event, start to finish, on the worker thread: read what the repository
   * declares at the released tag, bring the catalogue up to date with it, record what each place
   * was asked for, and deploy it.
   *
   * <p>The spec read comes first because it decides <b>which places exist</b> — there is nothing to
   * request or queue until it has answered. A read that fails does not guess: the places this
   * repository is already registered in each get a recorded deployment naming the cause, and a
   * repository with nothing registered gets nothing, exactly as an unknown repository always has.
   *
   * <p><b>What that recorded word is depends on WHY the read failed</b>, and the difference was
   * bought with three stranded releases. A file that does not parse is the repository's problem and
   * ends {@code FAILED}, terminally, as it always did. A read that never saw the file — the git
   * host refused it, 500'd, or did not answer — ends {@code SPEC_UNREADABLE} and the release is
   * <b>held</b>: {@link #retrySpecReads()} reads it again on the observation cadence and deploys it
   * for real the moment it answers. See {@link #recordUnreadableSpec} and {@link SpecException}.
   *
   * <p><b>"The spec" is every file the release carries</b>: the main one and each variant file it
   * names, all read by {@link #readRelease} before anything is queued. A variant read that did not
   * answer holds the release exactly as an unreadable main file does — {@code SPEC_UNREADABLE} on
   * the main application's places, naming the variant's file — because deploying the main first is
   * what once took the git host down under the variant's read (qits-2252).
   *
   * <p><b>The spec read is also where the application name can stop being the repository's</b>, and
   * this is the only place that substitution happens. {@code application:} in the file names what
   * this repository deploys AS, and from the line below every derivation takes that string: the
   * catalogue key, the {@link Target}, the wire alias, the container name, the image reference, the
   * provisioned database and role, the derived host, the extras family and every event this
   * deployment publishes. Absent — which is every file that exists today — the name is the
   * announcement's own and nothing about this method changed. The key exists so a repository can be
   * RENAMED without moving anything that runs: {@code qits-ci-service} declaring {@code
   * application: qits-ci} deploys exactly what {@code qits-ci} deployed, down to the image tag its
   * pipeline still pushes.
   *
   * <p><b>An unreadable spec keeps the repository's own name, and it has to.</b> The override lives
   * in the file that could not be read, so the failure rows go to the places registered under the
   * announcement's name — which for a repository that has been renamed AND overrides is no place at
   * all. That is the honest answer rather than a gap: nothing here knows which application a file it
   * could not read was speaking for, and guessing would record a failure against somebody else's.
   */
  private void deploy(
      String runId,
      RepositoryRef repository,
      String releasedName,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door) {
    // Whatever this application was waiting to re-read, this release replaces: a newer version is
    // the supersession that ends a pending retry, and a re-announcement of the same one is a
    // fresh attempt rather than a second entry beside the first.
    specRetries.remove(releasedName);
    ReleaseRead read;
    try {
      read = readRelease(repository, version);
    } catch (RuntimeException e) {
      recordUnreadableSpec(
          runId, repository, releasedName, releasedName, version, null, packageName, priority, hold,
          causationId, door, List.of(), e);
      return;
    }
    VariantRead pending = read.pending();
    if (pending != null) {
      String mainApplication = applicationName(releasedName, read.main().spec());
      recordUnreadableSpec(
          runId, repository, releasedName, mainApplication, version, read.main().commitSha(),
          packageName, priority, hold, causationId, door, read.main().spec().variants(),
          pending.hold(mainApplication, version));
      return;
    }
    deployReadSpec(
        runId,
        repository,
        releasedName,
        version,
        packageName,
        priority,
        hold,
        causationId,
        door,
        read.main().spec(),
        read.main().commitSha(),
        read.main().declared(),
        List.of(),
        read.variants());
  }

  /**
   * Every file one release carries, read at its released tag before anything of it is queued (the
   * qits-2252 order): the main file, then each file its {@code variants:} names. The main read's
   * failure is thrown, exactly as the bare read always was; a variant read's failure is RETURNED,
   * because whether it holds the release or only fails the variant is the caller's decision.
   *
   * <p><b>Why all of them first.</b> The variant files used to be read after the main application
   * had deployed, and on 2026-11-14 that order lost one: the main deployment of qits-database-oci
   * restarted the shared postgres, which also holds the git host's database, and the variant read
   * ten seconds later timed out — retryable, and recorded {@code FAILED} for good, because by then
   * the main release was done and there was nothing left to hold. A deployment of
   * this release can be what takes the git host away, so nothing of it is deployed until the git
   * host has answered for all of it.
   *
   * <p>The reference, not the application: the git host serves these blobs under the repository's
   * own address. The REV is the released TAG, fully qualified — a bare version would let a branch
   * of the same name win, and the file that decides where a container runs has to be the file the
   * version was cut from. The main answer carries the commit the tag resolved to, which is the only
   * place a release deployment can learn one; every file of the release shares it.
   */
  private ReleaseRead readRelease(RepositoryRef repository, String version) {
    SpecSource.SpecRead main = specs.read(repository, SpecSource.tagRev(version));
    if (!main.declared() || main.spec().variants().isEmpty()) {
      return new ReleaseRead(main, List.of());
    }
    List<VariantRead> variants = new ArrayList<>();
    for (String variant : main.spec().variants()) {
      String path = SpecSource.variantPath(variant);
      try {
        variants.add(
            new VariantRead(
                variant, path, specs.read(repository, SpecSource.tagRev(version), path), null));
      } catch (RuntimeException e) {
        variants.add(new VariantRead(variant, path, null, e));
      }
    }
    return new ReleaseRead(main, List.copyOf(variants));
  }

  /** What {@link #readRelease} found: the main file's read and one outcome per named variant. */
  private record ReleaseRead(SpecSource.SpecRead main, List<VariantRead> variants) {

    /** The first variant whose read may yet answer — what holds the release — or null. */
    VariantRead pending() {
      return variants.stream().filter(VariantRead::retryable).findFirst().orElse(null);
    }
  }

  /**
   * One variant file's outcome, as {@link #readRelease} left it: the read, or the failure that
   * stands in for one. Nothing here is judged yet — an undeclared answer, a parse error or a
   * {@link DeploymentSpecParser#checkVariant} breach is {@link #deployVariants}' to decide, and a
   * retryable failure is a hold for whoever read it, until the deadline makes it a failure too.
   */
  private record VariantRead(
      String variant, String path, SpecSource.SpecRead read, RuntimeException failure) {

    boolean retryable() {
      return failure != null && SpecException.isRetryable(failure);
    }

    /**
     * The cause a held release records, naming the variant's FILE: the rows it lands on are the
     * main application's, and "spec unreadable" on them must not read as the main file's fault.
     */
    SpecException hold(String mainApplication, String version) {
      return new SpecException(
          path + " of " + mainApplication + "@" + version + " (variant " + variant + "): "
              + failure.getMessage(),
          failure,
          true);
    }
  }

  /**
   * The main file as its own deployment uses it (qits-3437): without the {@code image_defaults:}
   * pairs whose key one of its variants' {@code inherit_settings:} names. The two rules met on
   * 2026-12-07: the main deployment retired {@code QITS_EDGE_ACME_ENABLED=true} as equal to its
   * image default, and seconds later qits-edge-private, which inherits that key, was refused for
   * the row that was gone. A key a variant inherits is therefore never retired from its main
   * application — the row is the variant's source, and the variant still needs it.
   *
   * <p>A variant whose file is not to hand — unreadable, undeclared, or not parsed — inherits
   * keys nobody can name, so then NOTHING is retired: a restated default is one deployment's
   * redundancy, a retired inherited row is a refused variant. Null, undeclared or default-free
   * main files and files declaring no variants pass through unchanged.
   */
  static DeploymentSpec keepingInherited(DeploymentSpec main, List<VariantRead> variants) {
    if (main == null || main.imageDefaults().isEmpty() || main.variants().isEmpty()) {
      return main;
    }
    Set<String> inherited = new HashSet<>();
    for (VariantRead outcome : variants) {
      if (outcome.failure() != null || outcome.read() == null || !outcome.read().declared()) {
        return main.withoutImageDefaults(main.imageDefaults().keySet());
      }
      inherited.addAll(outcome.read().spec().inheritSettings().keys());
    }
    if (variants.size() < main.variants().size()) {
      // A variant the caller did not read: as unknown as an unreadable one.
      return main.withoutImageDefaults(main.imageDefaults().keySet());
    }
    return main.withoutImageDefaults(inherited);
  }

  /**
   * The rest of a deployment, once the repository's files have been read — everything that was in
   * {@link #deploy} before a failed read stopped being final.
   *
   * <p>It is a method rather than the tail of one because there are two ways to arrive here now:
   * the release event itself, and {@link #retrySpecReads()} minutes later with the same release and
   * files that have started answering. Both deploy identically from that point on, which is the
   * property worth having — a recovered read is not a second code path.
   *
   * <p><b>Everything it deploys was read before it was called.</b> {@code variants} are the
   * outcomes {@link #readRelease} found, so no git host call sits between the main deployment and
   * its variants. None is pending here: a retryable one held the release instead, until {@link
   * #retrySpecReads()}'s deadline made it a failure like any other.
   *
   * <p><b>And this is where a release that never asked to be deployed stops.</b> {@code declared}
   * is the git host's own answer — the repository carries {@link SpecSource#SPEC_PATH} at the
   * released tag, or it does not — and on the {@link Door#RELEASE_EVENT} door a release that
   * carries no file is recorded and goes no further. See {@link #refuseUndeclaredSpec}.
   */
  private void deployReadSpec(
      String runId,
      RepositoryRef repository,
      String releasedName,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door,
      DeploymentSpec spec,
      String commitSha,
      boolean declared,
      List<String> heldRows,
      List<VariantRead> variants) {
    deployReadSpec(
        runId,
        repository,
        releasedName,
        version,
        packageName,
        priority,
        hold,
        causationId,
        door,
        // The main deployment never retires a row a variant inherits (qits-3437).
        declared ? keepingInherited(spec, variants) : spec,
        commitSha,
        declared,
        heldRows,
        null,
        null);
    if (declared && !variants.isEmpty()) {
      deployVariants(
          runId,
          repository,
          releasedName,
          version,
          packageName,
          priority,
          hold,
          causationId,
          door,
          spec,
          commitSha,
          variants);
    }
  }

  /**
   * The VARIANTS a main file names in {@code variants:} — each one more application deployed from
   * this same release (qits-1976). Each file {@link SpecSource#variantPath} was read at the same
   * released tag by {@link #readRelease}, before the main application was queued, and arrives here
   * as an outcome; this reads nothing itself. A usable one is deployed by {@link #deployReadSpec}
   * exactly as the main file was: the same version, commit and cause, its own application name, and
   * {@code image} defaulting to the MAIN file's — so one image is put live twice.
   *
   * <p><b>Same places, by the same path a first release takes.</b> A variant is registered through
   * {@link #register} under its own application name, which links it into the entry tier beside the
   * main application and upserts its catalogue row — a brand-new variant is registered exactly as a
   * brand-new application's first release registers it, and a known one keeps the links it has.
   *
   * <p><b>A read that may yet answer holds the WHOLE release, main included, and never reaches
   * here</b> (qits-2252). The order used to be the other way round — main deployed, then the
   * variants read — so a git host that went away under the main deployment failed a variant for
   * good on a timeout the next read would have survived. Now the release waits {@code
   * SPEC_UNREADABLE} in {@link #retrySpecReads}, which re-reads every file together and deploys
   * main and variants once all of them answer. The one exception is the deadline: a variant still
   * not answering after {@link #SPEC_RETRY_DEADLINE} arrives here as its failure, so the main
   * deploys and the variant is {@code FAILED} — a variant may delay its main, never strand it.
   *
   * <p><b>Every other failure is the variant's own and never the main deployment's</b>, which runs
   * right before this. A variant file that failed permanently, is absent, does not parse, or breaks
   * a variant rule ({@link DeploymentSpecParser#checkVariant}) is recorded {@code FAILED} on the
   * places its application is registered in — and, for one never registered, on the MAIN
   * application's places under the variant's name (qits-2296), so every variant the main row
   * declares ends in a terminal row of its own. The next release reads it again.
   */
  private void deployVariants(
      String runId,
      RepositoryRef repository,
      String releasedName,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door,
      DeploymentSpec main,
      String commitSha,
      List<VariantRead> variants) {
    String mainApplication = applicationName(releasedName, main);
    String mainImage = main.image() != null ? main.image() : mainApplication;
    for (VariantRead outcome : variants) {
      String variant = outcome.variant();
      String path = outcome.path();
      String source = path + " of " + mainApplication + "@" + version;
      // Where a failure is recorded when the file names no usable application of its own: the
      // name such a variant conventionally carries. Never the main application's.
      String fallbackName = mainApplication + "-" + variant;
      DeploymentSpec spec = null;
      try {
        if (outcome.failure() != null) {
          throw outcome.failure();
        }
        SpecSource.SpecRead read = outcome.read();
        if (!read.declared()) {
          throw new SpecException(
              source + ": `variants:` names `" + variant + "` and the release carries no " + path);
        }
        spec = read.spec();
        DeploymentSpecParser.checkVariant(spec, variant, mainApplication, source);
        checkRepositoryBinding(
            spec.application(), mainApplication, spec.volumes(), repository, source);
        // Whose settings its inherit_settings: names — the one fact the file cannot state.
        spec = spec.variantOf(mainApplication);
      } catch (RuntimeException e) {
        String name =
            spec != null && spec.application() != null && !spec.application().equals(mainApplication)
                ? spec.application()
                : fallbackName;
        recordVariantFailure(
            runId, repository, mainApplication, name, variant, version, commitSha, packageName,
            priority, hold, causationId, e);
        continue;
      }
      LOG.infof(
          "%s@%s declares the variant %s, deployed as %s from the image %s",
          mainApplication,
          version,
          variant,
          spec.application(),
          spec.image() != null ? spec.image() : mainImage);
      try {
        deployReadSpec(
            runId,
            repository,
            spec.application(),
            version,
            packageName,
            priority,
            hold,
            causationId,
            door,
            spec,
            commitSha,
            true,
            List.of(),
            variant,
            mainImage);
      } catch (RuntimeException e) {
        LOG.errorf(e, "The variant %s of %s@%s failed unexpectedly", variant, mainApplication, version);
      }
    }
  }

  /**
   * A variant whose file could not be used: {@code FAILED} rows, naming why, on the places its
   * application is registered in.
   *
   * <p><b>A variant never registered is recorded on its MAIN application's places</b>, under its
   * own name and with {@code variant} set (qits-2296). It used to get a WARN only — the
   * unreadable-main-file stance, one application over — but the main row now names every declared
   * variant, and a reader waiting on the release (qits-projects, deciding FINALIZED) waits for a
   * terminal row of each. A variant that failed before it was ever registered would leave that
   * reader waiting for a row nobody writes. Unlike an unreadable main file, the place is known
   * here: the main file was read and the main application was just registered, and a variant is
   * linked into exactly the tiers its main application is. Nothing is registered for it — no
   * catalogue row, no alias — only the request, the {@code FAILED} deployment and its {@code
   * DeploymentFailed}, as for a registered one. Only a main application registered nowhere still
   * leaves a WARN alone.
   */
  private void recordVariantFailure(
      String runId,
      RepositoryRef repository,
      String mainApplication,
      String applicationName,
      String variant,
      String version,
      String commitSha,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      RuntimeException cause) {
    String failure = "[variant " + variant + " unusable: " + cause.getMessage() + "]";
    LOG.warnf(
        "The variant %s (%s@%s) was not deployed: %s",
        variant, applicationName, version, cause.getMessage());
    List<Target> places = alreadyRegistered(applicationName, variant);
    if (places.isEmpty()) {
      places = alreadyRegistered(mainApplication, applicationName, variant);
    }
    if (places.isEmpty()) {
      return;
    }
    List<Queued> queued =
        queue(
            new Release(
                runId,
                repository,
                applicationName,
                version,
                commitSha,
                packageName,
                priority,
                hold,
                causationId),
            places);
    for (Queued row : queued) {
      finish(row.deploymentId(), row.target(), PdDeploymentStatus.FAILED, failure);
    }
  }

  /**
   * {@link #deployReadSpec(String, RepositoryRef, String, String, String, String, DeployHold, UUID,
   * Door, DeploymentSpec, String, boolean, List, List)} for one application — the main one
   * ({@code variant} null) or a variant, whose {@code image} defaults to {@code defaultImage}.
   */
  private void deployReadSpec(
      String runId,
      RepositoryRef repository,
      String releasedName,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door,
      DeploymentSpec spec,
      String commitSha,
      boolean declared,
      List<String> heldRows,
      String variant,
      String defaultImage) {
    if (!declared && door == Door.RELEASE_EVENT) {
      refuseUndeclaredSpec(
          new Release(
              runId,
              repository,
              releasedName,
              version,
              commitSha,
              packageName,
              priority,
              hold,
              causationId),
          heldRows);
      return;
    }
    String applicationName = applicationName(releasedName, spec);
    String failure = null;
    // The routes this version sends through qits-egress (epic qits-2523), read at the same tag
    // before anything of the release is queued: egress.yml for the main application, and a
    // variant's own egress.<variant>.yml for a variant (qits-2784) — its principal is its own. A file
    // that is absent, refused or unreadable is a version with no routes — never this deployment's
    // failure; record() swallows everything.
    egress.record(repository, applicationName, version, SpecSource.egressPath(variant));
    // The path prefixes it may claim on qits-public (qits-3262), the same way: never a failure.
    publicClaims.record(repository, applicationName, version, SpecSource.publicPath(variant));

    List<Target> targets;
    try {
      if (variant == null && spec != null) {
        // The release's repository is the identity the file cannot choose (qits-3259). A variant
        // is checked in deployVariants, where its main application is known.
        checkRepositoryBinding(
            applicationName,
            null,
            spec.volumes(),
            repository,
            SpecSource.SPEC_PATH + " of " + applicationName);
      }
      // A version whose public cookies would pass a limit of qits-public is refused here, before
      // it is registered (qits-3523): qits-public refuses to start on such a table.
      Optional<String> cookies = publicCookieRefusal(applicationName, version);
      if (cookies.isPresent()) {
        throw new SpecException(
            SpecSource.publicPath(variant) + " of " + applicationName + ": " + cookies.get());
      }
    } catch (SpecException refused) {
      LOG.warnf("Refusing %s@%s: %s", applicationName, version, refused.getMessage());
      failure = "[" + refused.getMessage() + "]";
    }
    try {
      targets =
          failure != null
              ? alreadyRegistered(applicationName, variant)
              : register(applicationName, spec, causationId, variant, defaultImage);
    } catch (RuntimeException e) {
      // Registration is a local transaction, so this is a bug rather than an outage — and a bug
      // here is exactly the shape that once cost an hour of silence: a fire-and-forget sender,
      // no row, no signal. It is recorded where an operator looks, in the tiers this application
      // is already registered in.
      LOG.errorf(e, "Registration of %s@%s failed", applicationName, version);
      failure = "[registration failed: " + e.getMessage() + "]";
      targets = alreadyRegistered(applicationName, variant);
    }

    List<Queued> queued =
        queue(
            new Release(
                runId,
                repository,
                applicationName,
                version,
                commitSha,
                packageName,
                priority,
                hold,
                causationId,
                // The main rows name the variants this file declares, before the main deploys;
                // a variant file declares none (checkVariant), and its rows never carry them.
                variant == null && spec != null ? spec.variants() : List.of()),
            targets);
    if (failure != null) {
      if (queued.isEmpty()) {
        // Refused before it was ever registered: no place for a FAILED row (qits-3256).
        recordRefusedRequest(
            new Release(
                runId, repository, applicationName, version, commitSha, packageName, priority,
                hold, causationId),
            failure);
        return;
      }
      for (Queued row : queued) {
        finish(row.deploymentId(), row.target(), PdDeploymentStatus.FAILED, failure);
      }
      return;
    }
    for (Queued row : queued) {
      executeQueued(row, version, commitSha);
    }
  }

  /**
   * One queued deployment, run to its end on THIS thread — which is always the worker: the release
   * path calls it from {@link #deployReadSpec}, and an approval ({@link #approve}) hands it over
   * with {@code worker.submit}. An unexpected throw is the row's {@code FAILED}, never the worker's.
   */
  private void executeQueued(Queued row, String version, String commitSha) {
    try {
      execute(row.deploymentId(), row.target(), version, commitSha);
    } catch (RuntimeException e) {
      LOG.errorf(e, "Deployment %s failed unexpectedly", row.deploymentId());
      finish(
          row.deploymentId(), row.target(), PdDeploymentStatus.FAILED, "[unexpected: " + e + "]");
    } finally {
      pendingRollbacks.remove(row.deploymentId());
    }
  }

  /**
   * A release that carries no {@link SpecSource#SPEC_PATH} at its tag: <b>recorded, and not
   * deployed</b>.
   *
   * <p><b>Why this exists at all.</b> A docker package is not a service. The release door hears one
   * event per published image, chosen by nobody, and three of this platform's repositories publish
   * workspace CONTAINER images — the image a workspace RUNS AS and the two it is built from, with
   * no port, no health surface and nothing this component can put live. On 2026-09-04 all three
   * were announced here, read no file, took {@link DeploymentSpec#DEFAULTS}, and were launched as
   * the swarm services {@code dev-workspace}, {@code dev-workspace-editor} and {@code
   * dev-workspace-base}, which sat created until the 120s health gate failed them. The defaults
   * were never wrong; the question they answer was. They mean "deploy it the ordinary way", and the
   * old build door only ever asked it of repositories the platform already deployed.
   *
   * <p><b>So the missing file is read as the answer it is</b>: a repository that declares nothing
   * has not asked to be deployed. This is deliberately not a parse failure and not a refusal of the
   * release — the version is real, the image is published, and a repository is free to publish one
   * and deploy nothing. What it is is a decision, so it is written down where decisions are: a
   * {@link PdDeploymentRequest} with {@link PdQualityGate#UNMET} and a {@code gate_detail} saying
   * why, pointing at no deployment. That is the shape the request row's own javadoc describes and
   * the first thing to ever write it.
   *
   * <p><b>Before registration, and that is half the fix.</b> Registering first would create the
   * catalogue row, the wire alias and the tier link for an application that is not one — which is
   * exactly what left {@code workspace}, {@code workspace-editor} and {@code workspace-base} in the
   * catalogue. Nothing is registered, so nothing has to be retired afterwards.
   *
   * <p><b>Only on the {@link Door#RELEASE_EVENT} door.</b> The manual door is somebody naming an
   * application and a version, and one of the things it is for is deploying a tag cut before this
   * file existed anywhere; refusing that would be refusing the choice. {@link Door} argues it.
   *
   * @param heldRows the {@code SPEC_UNREADABLE} deployments a retryable read already wrote for this
   *     release, if it went that way round — a git host that refused the blob and then answered 404
   *     has told us the file is absent, so those rows are settled rather than left waiting for an
   *     answer that has arrived. Empty on the ordinary path, where the first read said so.
   */
  private void refuseUndeclaredSpec(Release release, List<String> heldRows) {
    String detail =
        "The release declares no "
            + SpecSource.SPEC_PATH
            + " at "
            + SpecSource.tagRev(release.version())
            + ", so it publishes an image and asks for no deployment. Recorded and not deployed;"
            + " add the file to deploy it, or announce it through the manual door.";
    LOG.infof(
        "%s@%s carries no %s at its tag, so it is recorded and not deployed: a published image is"
            + " not necessarily a service",
        release.applicationName(), release.version(), SpecSource.SPEC_PATH);
    persistRefusedRequest(release, detail);
    for (String deploymentId : heldRows) {
      finishHeld(deploymentId, PdDeploymentStatus.FAILED, "[" + detail + "]");
    }
  }

  /**
   * A release this component decided not to deploy, written down as a request row with {@link
   * PdQualityGate#UNMET} and {@code detail} as its {@code gate_detail}, pointing at no deployment.
   * The no-{@code deployments.yml} case stops here, and announces nothing on purpose: a repository
   * that declares no file did not ask to be deployed (a base image, a library), and a release
   * request whose {@code main} has no file does not wait for a deployment.
   */
  private PdDeploymentRequest persistRefusedRequest(Release release, String detail) {
    List<PdEnvironment> entry = entryTiers();
    // Where it WOULD have gone, so the refusal sits on the same tier's page as the deployments it
    // is standing in for. Null when nothing is designated yet — pd_deployment_request's own null,
    // and the honest answer when there is no tier to name.
    String environmentId = entry.isEmpty() ? null : entry.get(0).id;
    // Not retried, for queue()'s reason: it INSERTs, and a commit whose outcome the connection died
    // before reporting would be duplicated by a second attempt. Nothing docker-side has happened,
    // so losing the row drops the event with nothing half-done.
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              PdDeploymentRequest request =
                  persistRequest(release, release.applicationName(), environmentId);
              request.qualityGate = PdQualityGate.UNMET;
              request.gateDetail = detail;
              request.gateSettledAt = Instant.now();
              return request;
            });
  }

  /**
   * A release REFUSED before it had a place for a {@code FAILED} deployment row: the first release
   * of an application registered nowhere whose file does not parse or whose repository may not
   * deploy it (qits-3256). qits-dns 2026.1207.2924 left only a log line, since evicted, and its
   * release request stayed RELEASED for good, because qits-projects ends one only on an event.
   *
   * <p>So it is a request row ({@link #persistRefusedRequest}) AND a {@code DeploymentFailed} with
   * the status {@code DECLARATION_REFUSED}, the reason as its detail and no {@code deploymentId}
   * (there is no deployment; a null field is absent from the payload). qits-projects correlates by
   * version and counts that status as failed.
   *
   * <p><b>Once per release.</b> A second intake of the same release (a rerun announces {@code
   * SoftwareRelease} again) finds the row it wrote, by application, version and reason, and writes
   * no second one. It announces again only when the first announcement never went out: {@code
   * refusal_announced_at} is set once the bus took the event (into its outbox, durably), so a
   * process that died between the row and the publish, or a publish that threw, is made good by
   * the next intake instead of leaving the request silent.
   */
  private void recordRefusedRequest(Release release, String detail) {
    PdDeploymentRequest found =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    PdDeploymentRequest.<PdDeploymentRequest>find(
                            "applicationName = ?1 and version = ?2 and deploymentId is null"
                                + " and qualityGate = ?3 and gateDetail = ?4"
                                + " order by createdAt desc",
                            release.applicationName(),
                            release.version(),
                            PdQualityGate.UNMET,
                            detail)
                        .firstResult());
    PdDeploymentRequest row = found == null ? persistRefusedRequest(release, detail) : found;
    if (found != null) {
      LOG.infof(
          "%s@%s was refused before, for the same reason; no second request row",
          release.applicationName(), release.version());
    }
    if (row.refusalAnnouncedAt != null) {
      return;
    }
    String environmentName =
        row.environmentId == null
            ? null
            : entryTiers().stream()
                .filter(environment -> row.environmentId.equals(environment.id))
                .map(environment -> environment.name)
                .findFirst()
                .orElse(null);
    DeploymentFailed event =
        new DeploymentFailed(
                null,
                release.applicationName(),
                row.environmentId,
                environmentName,
                release.version(),
                release.commitSha(),
                release.runId(),
                PdDeploymentStatus.DECLARATION_REFUSED.name(),
                detail,
                Instant.now(),
                null)
            .withProjectId(projectSlugs.ofApplication(release.applicationName()));
    boolean announced = true;
    for (DeployAnnouncer announcer : announcers) {
      try {
        announcer.onFailed(event, release.causationId());
      } catch (RuntimeException e) {
        announced = false;
        LOG.warnf(
            e,
            "Announcing the refusal of %s@%s failed; the next intake of it announces again",
            release.applicationName(),
            release.version());
      }
    }
    if (announced) {
      String id = row.id;
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                PdDeploymentRequest stored = PdDeploymentRequest.findById(id);
                if (stored != null) {
                  stored.refusalAnnouncedAt = Instant.now();
                }
              });
    }
  }

  /**
   * A spec read that did not answer, recorded on the places this repository is already registered
   * in — and, when the failure is one a second read may survive, remembered so that second read
   * happens.
   *
   * <p><b>The application name is the announcement's own here, and it has to be.</b> The {@code
   * application:} override lives in the file that could not be read, so the rows go to the places
   * registered under the released name — which for a repository that has been renamed AND overrides
   * is no place at all. That is the honest answer rather than a gap: nothing here knows which
   * application a file it could not read was speaking for, and guessing would record a failure
   * against somebody else's. It is also why a retry is worth having at all — an unregistered
   * repository gets no row, so without one its very first release would strand invisibly.
   *
   * <p><b>A VARIANT file that did not answer comes here too</b> (qits-2252), and then the main file
   * HAS been read: {@code application} is the main file's own answer and {@code commitSha} the
   * commit its tag resolved to, so the rows land on the main application's places and the cause
   * names the variant's file. The hold is still keyed by {@code releasedName}, because that is what
   * the next release of this repository supersedes it by and what {@link #isHeldOnSpec} asks.
   *
   * @param variants the variants the main file declares, when it was read — so the held main rows
   *     already name them (qits-2296); empty when the main file itself did not answer
   */
  private void recordUnreadableSpec(
      String runId,
      RepositoryRef repository,
      String releasedName,
      String application,
      String version,
      String commitSha,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door,
      List<String> variants,
      RuntimeException cause) {
    boolean retryable = SpecException.isRetryable(cause);
    String failure = "[deployment spec unreadable: " + cause.getMessage() + "]";
    LOG.warnf(
        "Could not read the deployment spec of %s@%s: %s",
        application, version, cause.getMessage());

    Release release =
        new Release(
            runId,
            repository,
            application,
            version,
            commitSha,
            packageName,
            priority,
            hold,
            causationId,
            variants);
    List<Target> places = alreadyRegistered(application);
    if (places.isEmpty() && !retryable) {
      // The first release of an application registered nowhere: no place for a FAILED row, so the
      // refusal is a request row instead of a log line alone.
      recordRefusedRequest(release, failure);
      return;
    }
    List<Queued> queued = queue(release, places);
    List<String> rows = new ArrayList<>();
    for (Queued row : queued) {
      finish(
          row.deploymentId(),
          row.target(),
          retryable ? PdDeploymentStatus.SPEC_UNREADABLE : PdDeploymentStatus.FAILED,
          failure);
      rows.add(row.deploymentId());
    }
    if (!retryable) {
      return;
    }
    specRetries.put(
        releasedName,
        new SpecRetry(
            runId,
            repository,
            releasedName,
            version,
            packageName,
            priority,
            hold,
            causationId,
            door,
            Instant.now(),
            1,
            List.copyOf(rows)));
    LOG.infof(
        "The deployment spec of %s@%s did not answer for a reason that may pass, so the release is"
            + " held rather than failed: it is read again every %ds until it answers, a newer"
            + " version supersedes it, or %d minutes pass.",
        releasedName, version, observeIntervalSeconds, SPEC_RETRY_DEADLINE.toMinutes());
  }

  /**
   * One release whose files have not all answered yet — the main one, or a variant it names —
   * everything {@link #deploy} was given, plus what the retry needs to know when to stop.
   *
   * <p>{@code rows} are the {@code SPEC_UNREADABLE} deployments this release already wrote. They
   * are held so that giving up can settle exactly those rows and nothing else; a recovery leaves
   * them alone, because a row that says the file could not be read at 13:17 is true and becomes
   * history the moment the retry queues a real deployment beside it.
   */
  private record SpecRetry(
      String runId,
      RepositoryRef repository,
      String releasedName,
      String version,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      Door door,
      Instant since,
      int attempts,
      List<String> rows) {

    SpecRetry next() {
      return new SpecRetry(
          runId, repository, releasedName, version, packageName, priority, hold, causationId, door,
          since,
          attempts + 1, rows);
    }
  }

  /**
   * Read the files of every held release again — <b>on the deploy worker</b>, beside the
   * observation pass and for the same reason it is there: this can queue a deployment, and a
   * deployment that ran off a ticker thread would race the cutover invariants the whole class is
   * written around.
   *
   * <p><b>Why this is not {@code DeploymentObserver}'s job.</b> That class observes CONTAINERS and
   * writes rows about what they are doing; it explicitly touches nothing that never reached a
   * {@code docker run}, which is every row here. What has to be re-asked for a held release is the
   * git host, and the answer to it is a whole deployment rather than a status. Two questions, two
   * passes, one worker.
   *
   * <p><b>The main file and every variant file it names are re-read together</b>, through the same
   * {@link #readRelease} {@link #deploy} uses, because a release is held on whichever of them did
   * not answer and deploys only once all of them have (qits-2252). Nothing of it is queued until
   * then, so a variant can never find its main application already live on a read the git host
   * lost in between.
   *
   * <p><b>Four outcomes and no fifth.</b> Every file answers and the release deploys for real, main
   * and variants, at which point the held rows are simply history behind the new ones. One fails
   * again the way that may pass and the entry ages one attempt. The MAIN file fails permanently, or
   * the deadline passes on it, and the rows this release wrote are settled {@code FAILED} — the
   * terminal word, said once, with what it was waiting for on it. Only a VARIANT is still not
   * answering at the deadline, and the main file is fine: the main deploys and that variant is
   * recorded {@code FAILED} by {@link #deployVariants}, so a variant delays its main by at most the
   * deadline and never strands it.
   *
   * <p>Package-private so the suite drives a pass without waiting on a tick, exactly as {@link
   * DeploymentObserver#observeOnce()} and {@link #sweepInFlight()} are driven.
   */
  void retrySpecReads() {
    for (SpecRetry held : List.copyOf(specRetries.values())) {
      // Re-read under the key rather than trusting the copy: a release that arrived while this
      // loop ran has already replaced the entry, and re-deploying the superseded version would
      // undo exactly the collapse ReleaseTips performs.
      if (specRetries.get(held.releasedName()) != held) {
        continue;
      }
      ReleaseRead read;
      try {
        read = readRelease(held.repository(), held.version());
      } catch (RuntimeException e) {
        if (SpecException.isRetryable(e) && !expired(held)) {
          specRetries.replace(held.releasedName(), held, held.next());
          LOG.debugf(
              "The deployment spec of %s@%s still does not answer (attempt %d): %s",
              held.releasedName(), held.version(), held.attempts() + 1, e.getMessage());
          continue;
        }
        giveUpOnSpec(held, e);
        continue;
      }
      VariantRead pending = read.pending();
      if (pending != null && !expired(held)) {
        specRetries.replace(held.releasedName(), held, held.next());
        LOG.debugf(
            "The variant file %s of %s@%s still does not answer (attempt %d): %s",
            pending.path(), held.releasedName(), held.version(), held.attempts() + 1,
            pending.failure().getMessage());
        continue;
      }
      if (!specRetries.remove(held.releasedName(), held)) {
        continue; // superseded between the read and here; the newer release owns the place now
      }
      if (pending != null) {
        LOG.warnf(
            "Giving up on the variant file %s of %s@%s after %d attempt(s) — deploying the main"
                + " application without it: %s",
            pending.path(), held.releasedName(), held.version(), held.attempts() + 1,
            pending.failure().getMessage());
      } else {
        LOG.infof(
            "The deployment spec of %s@%s answered after %d attempt(s) — deploying the release that"
                + " was held on it",
            held.releasedName(), held.version(), held.attempts() + 1);
      }
      deployReadSpec(
          held.runId(),
          held.repository(),
          held.releasedName(),
          held.version(),
          held.packageName(),
          held.priority(),
          held.hold(),
          held.causationId(),
          held.door(),
          read.main().spec(),
          read.main().commitSha(),
          read.main().declared(),
          held.rows(),
          read.variants());
    }
  }

  /** Whether this release has been held longer than a git host having a moment could explain. */
  private static boolean expired(SpecRetry held) {
    return Duration.between(held.since(), Instant.now()).compareTo(SPEC_RETRY_DEADLINE) > 0;
  }

  /**
   * Move every held release's start back by {@code by}, so the suite can cross {@link
   * #SPEC_RETRY_DEADLINE} without waiting an hour. Package-private and a test's only: a clock seam
   * for one comparison would be a wider change than the deadline it exists to reach.
   */
  void backdateSpecRetries(Duration by) {
    specRetries.replaceAll(
        (name, held) ->
            new SpecRetry(
                held.runId(), held.repository(), held.releasedName(), held.version(),
                held.packageName(), held.priority(), held.hold(), held.causationId(), held.door(),
                held.since().minus(by), held.attempts(), held.rows()));
  }

  /**
   * Stop holding a release, and say so on the rows it wrote: {@code SPEC_UNREADABLE} becomes {@code
   * FAILED}, which is the word for "this attempt is over and nothing is known to serve".
   *
   * <p>The rows are settled by ID and are the ones this release wrote, never "the latest of the
   * place" — anything newer got there by being a newer deployment, and this must not overwrite it.
   * A row that is already something else (a newer deployment decommissioned it, an operator scaled
   * it) is left alone by {@link #finishHeld}'s status check.
   */
  private void giveUpOnSpec(SpecRetry held, RuntimeException cause) {
    specRetries.remove(held.releasedName(), held);
    String detail =
        "[deployment spec unreadable: "
            + cause.getMessage()
            + "]\n[given up after "
            + (held.attempts() + 1)
            + " attempt(s) over "
            + Duration.between(held.since(), Instant.now()).toMinutes()
            + " minute(s)"
            + (SpecException.isRetryable(cause)
                ? "; the git host never answered"
                : "; the last read failed permanently")
            + "]";
    LOG.warnf(
        "Giving up on the deployment spec of %s@%s after %d attempt(s): %s",
        held.releasedName(), held.version(), held.attempts() + 1, cause.getMessage());
    for (String deploymentId : held.rows()) {
      finishHeld(deploymentId, PdDeploymentStatus.FAILED, detail);
    }
  }

  /**
   * Settle one held row. Its own bracket, and <b>no announcement</b>: the row was already announced
   * as a failure when it was written — {@link #recordUnreadableSpec} writes it through {@link
   * #finish}, which announces every non-{@code ACTIVE} word — and a second {@code DeploymentFailed}
   * for the same deployment would tell every consumer the deployment failed twice.
   *
   * <p><b>The status is the caller's</b> because there are two ways a held row ends now: {@code
   * FAILED} when a retry gave up or the file turned out never to have existed, and {@code
   * SUPERSEDED} when {@link #sweepHeldSpecReads()} finds the place already being served. Both take
   * the same bracket, the same silence and the same guard below — only the word differs.
   *
   * <p>The guard is what makes every caller safe: a row that is already something else (a newer
   * deployment decommissioned it, an operator retired the application) is left alone.
   */
  private void finishHeld(String deploymentId, PdDeploymentStatus status, String detail) {
    DbRetry.runInNewTx(
        "Settling held deployment " + deploymentId + " as " + status,
        () -> {
          PdDeployment row = deployments.findById(deploymentId);
          if (row == null || row.status != PdDeploymentStatus.SPEC_UNREADABLE) {
            return; // torn down, or settled by something with a better claim on the row
          }
          row.status = status;
          row.detail = detail;
          row.finishedAt = Instant.now();
          deployments.flush(); // statement phase, so a lost connection is retriable
        },
        CUTOVER_BUDGET);
  }

  /**
   * One accepted release, as the values every row it writes needs. It exists so the request and the
   * deployment are written from one description rather than from eight positional arguments — the
   * {@link Plan} stance, applied one step earlier.
   *
   * <p>{@code variants} are the names the release's MAIN file declares under {@code variants:}
   * (qits-2296), written onto every main-application request {@link #queue} creates so a reader of
   * the release's listing knows which variant rows are still to come. Empty wherever the main file
   * was not read or declares none; the variant rows themselves never carry it.
   */
  private record Release(
      String runId,
      RepositoryRef repository,
      String applicationName,
      String version,
      String commitSha,
      String packageName,
      String priority,
      DeployHold hold,
      UUID causationId,
      List<String> variants) {

    /** Null and {@link DeployHold#NONE} say the same thing: the release asked for no hold. */
    Release {
      hold = held(hold);
      variants = variants == null ? List.of() : List.copyOf(variants);
    }

    /** A release whose rows declare no variants — every path that did not read a main file. */
    Release(
        String runId,
        RepositoryRef repository,
        String applicationName,
        String version,
        String commitSha,
        String packageName,
        String priority,
        DeployHold hold,
        UUID causationId) {
      this(
          runId, repository, applicationName, version, commitSha, packageName, priority, hold,
          causationId, List.of());
    }
  }

  /**
   * The name this release deploys under: the released package's, unless the file the repository
   * carries says otherwise.
   *
   * <p>One line, and it is the whole of the {@code application:} key. It sits here rather than in
   * the parser because the parser never knows which repository it is reading for — the {@code
   * ResourceProvisioning.resolve} and {@link #browserHost} arrangement, applied to the value those
   * two are themselves derived from.
   *
   * <p><b>Two repositories declaring one application name is last-wins and nothing here can refuse
   * it</b>: this schema records an application NAME and no repository identity, by V1's own rule, so
   * there is nothing to compare a second claimant against. It is not a hazard the key introduces —
   * two repositories in two projects may already carry one name and already collapse the same way —
   * so what the key adds is the log line below, which puts the claim on the record of every
   * deployment that makes it.
   */
  static String applicationName(String releasedName, DeploymentSpec spec) {
    if (spec == null || spec.application() == null || spec.application().equals(releasedName)) {
      return releasedName;
    }
    LOG.infof(
        "The release of %s declares `application: %s`, so it deploys as %s",
        releasedName, spec.application(), spec.application());
    return spec.application();
  }

  /**
   * The catalogue read every event starts with — and the first database access a build-succeeded
   * event makes, which is why it is retried.
   *
   * <p>An event arriving while this component's own postgres is cutting over used to die here and
   * be swallowed: the intake is fire-and-forget, the worker logs the exception, and the build that
   * caused it is simply never deployed. There is no row to look at afterwards, because a row is
   * what the read was on the way to creating.
   */
  private Optional<LinkedService> findService(String applicationName) {
    return DbRetry.call(
        "The catalogue lookup of " + applicationName,
        () -> catalog.find(applicationName),
        CUTOVER_BUDGET);
  }

  /**
   * <b>Where a release enters the platform</b> — the topology half of the same read, and the whole
   * of what replaced branch matching.
   *
   * <p>A build used to name a branch, and the tiers listening to that branch were where it went. A
   * release names no branch — it names a tag — so the tier a version lands in is a property of the
   * PLATFORM rather than of the thing being deployed. The designated platform environment
   * ({@code pd_environment.designated}, of which there is exactly one) is that tier: it is already
   * the row that says which tier this install deploys from, and there is nothing else in this
   * schema that could answer the question.
   *
   * <p><b>Empty is a real answer</b>, not only a fresh-database one: an install can be mid-bootstrap
   * with no tier designated yet, and a release then registers nothing and deploys nothing rather
   * than picking a tier at random. That is the same answer both retired register arms gave.
   *
   * <p><b>It is the platform plane's tier too</b>, and that is what makes it one question rather
   * than two. A platform service is deployed INTO the environment a release enters at — same row,
   * same labels, same {@code QITS_ENVIRONMENT}, same event attribution — so both register arms take
   * their {@link Target} from exactly this answer and neither has an absence to interpret.
   *
   * <p><b>A promotion ladder is the follow-up this shape is waiting for</b>, and it is deliberately
   * not here: a version that entered dev is promoted to the next tier by a decision somebody makes,
   * which is a deployment REQUEST of its own against another environment — the row this component
   * now writes. What must not come back is a branch: {@code pd_environment.branch} is gone from the
   * schema (V8) and nothing anywhere reads one.
   */
  /**
   * {@link PublicClaimTables#cookieRefusal} for the entry tiers. A failure to answer refuses
   * nothing: the table itself still refuses a file that passes a limit.
   */
  private Optional<String> publicCookieRefusal(String applicationName, String version) {
    try {
      List<String> environmentIds = entryTiers().stream().map(e -> e.id).toList();
      return environmentIds.isEmpty()
          ? Optional.empty()
          : publicClaimTables.cookieRefusal(applicationName, version, environmentIds);
    } catch (RuntimeException e) {
      LOG.warnf(
          e,
          "Could not check the public cookies of %s@%s; the claim table still checks them",
          applicationName,
          version);
      return Optional.empty();
    }
  }

  private List<PdEnvironment> entryTiers() {
    return DbRetry.call(
        "The entry-tier lookup",
        () -> environments.platformEnvironment().map(List::of).orElseGet(List::of),
        CUTOVER_BUDGET);
  }

  /**
   * Bring the catalogue up to date with what the repository declares, and answer where to deploy.
   * The whole of derived registration, and it is <b>one arm</b>.
   *
   * <p><b>It was two, and they are collapsed because the plane is deleted.</b> {@code
   * registerInEnvironments} linked a service into the entry tier; {@code registerPlatform} dropped
   * its links, moved its deployment history onto the plane and owed the stranded {@code <env>-<app>}
   * services a retirement. There is one kind of service now, so there is one arm, no conversion, and
   * nothing to route between — including the catalogue read that decided the routing, which was the
   * 2026-09-23 incident's fix and superseded by this change. {@code alreadyRegistered} keeps its own
   * catalogue read: that one answers where to record a failure, which is a different question.
   *
   * <p>The link set written is the <b>union</b> of what the catalogue already holds and the entry
   * tier this release lands in. A release entering dev says nothing about whether the service also
   * belongs in preprod, and the upsert replaces the whole set — so sending only the entry tier
   * would silently unlink every other tier a promotion has already reached. <b>It is also what
   * carries the nine that were the plane</b>: V13 linked each of them into the designated tier, so
   * the union reads that link back and states it again rather than emptying it.
   */
  private List<Target> register(
      String applicationName,
      DeploymentSpec spec,
      UUID causationId,
      String variant,
      String defaultImage) {
    if (!isDeployableName(applicationName)) {
      // The application name is the image path segment and the network alias, so it has to be a
      // dns label. A repository whose name is not one cannot be deployed by convention at all, and
      // the intake is fire-and-forget — saying so in the log beats a 400 nobody reads.
      LOG.warnf("%s cannot be an application name, so nothing was registered", applicationName);
      return List.of();
    }
    List<PdEnvironment> matching = entryTiers();
    if (matching.isEmpty()) {
      // No tier is designated as the platform's entry tier — a mid-bootstrap install. Nothing to
      // link into, so nothing is written. That is the answer both register arms always gave.
      return List.of();
    }
    Optional<LinkedService> known = findService(applicationName);

    Set<String> links =
        new LinkedHashSet<>(known.map(LinkedService::environmentIds).orElse(List.of()));
    for (PdEnvironment environment : matching) {
      links.add(environment.id);
    }
    String healthPath = resolveHealthPath(applicationName, spec, known);
    // The spec's databases, with the convention filled in where the file left it out. Resolved
    // ONCE, here, because this is the first place that holds both the application name and the
    // spec — and before any Target is built, so a collision is one refusal rather than one per
    // tier. The name is the repository's, never its storage id: a database called after a UUID
    // would be a fresh, empty store on the first deployment after the identity rollback.
    List<ResourceProvisioning.Resolved> resources =
        ResourceProvisioning.resolve(applicationName, spec.resources());
    catalog.upsert(
        new ServiceCatalog.Upsert(
            applicationName,
            null, // PdService.branch is vestigial; a release names a tag
            spec.availableOnEnv(),
            healthPath,
            List.copyOf(links)),
        causationId);

    List<Target> targets = new ArrayList<>();
    for (PdEnvironment environment : matching) {
      if (known.isEmpty() || !known.get().environmentIds().contains(environment.id)) {
        LOG.infof("Registered %s in environment %s", applicationName, environment.name);
      }
      targets.add(
          targetIn(environment, applicationName, spec, healthPath, resources, variant, defaultImage));
    }
    return List.copyOf(targets);
  }

  /**
   * One place's {@link Target}, off a read spec — what {@link #register} builds per entry tier and
   * {@link #approve} rebuilds for the one tier a held request names. A pure function of its
   * arguments: no catalogue write, no driver call.
   */
  private Target targetIn(
      PdEnvironment environment,
      String applicationName,
      DeploymentSpec spec,
      String healthPath,
      List<ResourceProvisioning.Resolved> resources,
      String variant,
      String defaultImage) {
    return new Target(
        applicationName,
        environment.id,
        environment.name,
        environment.network,
        spec.availableOnEnv(),
        healthPath,
        spec.healthCmd(),
        resources,
        // Declared, not resolved: under a rename the name depends on the docker host, which is
        // asked at deploy time — see resolveVolumes.
        spec.volumes(),
        spec.updateOrder(),
        spec.publishMode(),
        spec.routes(),
        spec.upstreamPort(),
        browserHost(applicationName, spec),
        spec.navigationEntries(),
        spec.apiDocs(),
        spec.renamedFrom(),
        spec.stopGracePeriod(),
        // binds/publishes/aliases as WRITTEN: the driver resolves ${QITS_ENVIRONMENT} in an alias
        // against the place it deploys into, which is where a refusal can end a row.
        spec.shape(),
        spec.exposure(),
        // The image pulled: the file's `image:`, else — for a variant — the main file's, else the
        // application's own name, which is every file today.
        spec.image() != null ? spec.image() : defaultImage != null ? defaultImage : applicationName,
        variant,
        // The image's own defaults, the variant's file's for a variant — each application retires
        // its own rows, after its own deployment converged.
        spec.imageDefaults(),
        // A variant's inherit_settings:, naming the main application it reads them from (qits-2784).
        spec.inheritSettings(),
        // The direct-access keys (qits-3256 .. qits-3262): labels, the certificate, the event.
        spec.access());
  }

  /**
   * The volumes the repository declared, with every name resolved — the {@code resources}
   * arrangement: the parser reads what the file says and validates it, and the NAME is finished
   * here, because this is where the application name and the docker host are both to hand. A
   * private {@code volumes: private:data:/data} becomes {@code <application>-data}; a shared one was
   * named in full and passes through. It is also why a repository cannot reach another
   * application's storage: the name it writes is a segment, and the prefix is not its to choose.
   *
   * <p><b>The one place that decides which owner a renamed application's private volume has</b>
   * (qits-1772). A rename moves nothing on disk, so a successor deriving {@code <new>-data} on its
   * first deployment would mount a fresh, empty volume, start cleanly on it and leave every byte in
   * {@code <old>-data} behind a cutover that reported success. So under a declared rename — {@code
   * renamedFrom} non-blank and not the application's own name — each PRIVATE volume is resolved
   * against what exists on the host:
   *
   * <ul>
   *   <li>its own {@code <application>-<name>} exists: mount that. A rename completed before the
   *       pin existed (qits-edge from qits-platform-edge, qits-stt from qits-speech) has run on its
   *       own volume since, and still declares {@code renamed_from:}; mounting the predecessor's
   *       stale or empty one there would be the very data loss this guards against, in reverse.
   *       It is also what makes a rename BACK (B to A, where A's volume is still there) find A's
   *       own data;
   *   <li>its own is absent and the predecessor's {@code <renamed_from>-<name>} exists: PIN to the
   *       predecessor's. No copy (a half-copied volume is worse than either side) and no refusal (a
   *       rename is legitimate). Stable across deploys: nothing ever creates {@code <new>-<name>}
   *       while the pin holds, so every later deployment answers the same;
   *   <li>neither exists: its own, exactly as an application that was never renamed.
   * </ul>
   *
   * <p>A runtime that cannot answer is NOT absent: the result carries a {@code failure} naming the
   * volume and the runtime's words, and the caller fails the deployment row rather than guess one
   * way onto the wrong data. An application without a rename, and every shared volume, resolves
   * without a single driver call.
   */
  static VolumeResolution resolveVolumes(
      String applicationName,
      String renamedFrom,
      List<DeploymentSpec.VolumeSpec> declared,
      DeploymentDriver driver) {
    List<ResolvedVolume> resolved = new ArrayList<>();
    for (DeploymentSpec.VolumeSpec volume :
        declared == null ? List.<DeploymentSpec.VolumeSpec>of() : declared) {
      String own = volume.source(applicationName);
      if (!volume.pinnableToPredecessor(applicationName, renamedFrom)) {
        resolved.add(resolvedVolume(volume, own, false));
        continue;
      }
      String predecessors = volume.source(applicationName, renamedFrom);
      DeploymentDriver.VolumePresence ownPresence = driver.volumeExists(own);
      if (ownPresence.state() == DeploymentDriver.VolumeState.UNKNOWN) {
        return VolumeResolution.failed(unknownVolume(applicationName, renamedFrom, own, ownPresence));
      }
      if (ownPresence.state() == DeploymentDriver.VolumeState.PRESENT) {
        LOG.infof(
            "%s (renamed from %s) mounts its own volume %s: it exists, so %s is not pinned",
            applicationName, renamedFrom, own, predecessors);
        resolved.add(resolvedVolume(volume, own, false));
        continue;
      }
      DeploymentDriver.VolumePresence predecessorPresence = driver.volumeExists(predecessors);
      if (predecessorPresence.state() == DeploymentDriver.VolumeState.UNKNOWN) {
        return VolumeResolution.failed(
            unknownVolume(applicationName, renamedFrom, predecessors, predecessorPresence));
      }
      if (predecessorPresence.state() == DeploymentDriver.VolumeState.PRESENT) {
        LOG.infof(
            "%s (renamed from %s) mounts %s pinned to its predecessor: its own %s does not exist and"
                + " the predecessor's does",
            applicationName, renamedFrom, predecessors, own);
        resolved.add(resolvedVolume(volume, predecessors, true));
        continue;
      }
      LOG.infof(
          "%s (renamed from %s) mounts its own volume %s: neither it nor the predecessor's %s"
              + " exists",
          applicationName, renamedFrom, own, predecessors);
      resolved.add(resolvedVolume(volume, own, false));
    }
    return new VolumeResolution(List.copyOf(resolved), null);
  }

  private static ResolvedVolume resolvedVolume(
      DeploymentSpec.VolumeSpec declared, String source, boolean pinned) {
    return new ResolvedVolume(
        declared,
        new DeploymentDriver.VolumeMount(
            source,
            declared.target(),
            declared.readOnly(),
            declared.scope() == DeploymentSpec.VolumeSpec.Scope.SHARED),
        pinned);
  }

  private static String unknownVolume(
      String applicationName,
      String renamedFrom,
      String volume,
      DeploymentDriver.VolumePresence presence) {
    return "could not tell whether the volume "
        + volume
        + " exists, which decides whether "
        + applicationName
        + " (renamed_from: "
        + renamedFrom
        + ") mounts its own private volume or its predecessor's; nothing was deployed\n"
        + (presence.detail() == null ? "" : presence.detail());
  }

  /**
   * One declared volume and the mount {@link #resolveVolumes} decided for it. {@code pinned} is
   * whether the mount is the PREDECESSOR's private volume. The declared entry stays beside the
   * mount because the rename cutover's restore asks it the scope — a resolved name's prefix cannot
   * tell a private volume from a shared one that happens to share it.
   */
  record ResolvedVolume(
      DeploymentSpec.VolumeSpec declared, DeploymentDriver.VolumeMount mount, boolean pinned) {}

  /**
   * What {@link #resolveVolumes} decided: every declared volume resolved, or — when the runtime
   * could not say whether a renamed application's volume exists — a {@code failure} to fail the
   * deployment row with, and nothing resolved.
   */
  record VolumeResolution(List<ResolvedVolume> volumes, String failure) {

    static final VolumeResolution NONE = new VolumeResolution(List.of(), null);

    static VolumeResolution failed(String failure) {
      return new VolumeResolution(List.of(), failure);
    }

    /** What the service mounts, in declaration order. */
    List<DeploymentDriver.VolumeMount> mounts() {
      return volumes.stream().map(ResolvedVolume::mount).toList();
    }

    /**
     * The names of the private volumes pinned to the predecessor. The cutover reads it for one
     * decision: two applications on one private volume is two writers, so a rename that pins one
     * is always swapped stop-old.
     */
    List<String> pinned() {
      return volumes.stream().filter(ResolvedVolume::pinned).map(v -> v.mount().source()).toList();
    }
  }

  /**
   * Where a service's health path comes from, in this order: the repository's own {@code
   * health_path}, then the value the catalogue already holds, then the default derived from its
   * first declared {@code routes:} entry, then — for a spec declaring no route — the convention
   * derived from the application name. The resolved value is <b>written to the row</b> like every
   * other derived fact, so a fresh database gets working health gates with nothing to fill in by
   * hand.
   *
   * <p>The stored value sits above the two derived defaults on purpose. An operator who set a path
   * is fixing something a default got wrong, and a later green build must not undo the fix; a
   * repository that states its own path is the more specific statement and does.
   *
   * <p><b>The route is what the image actually serves; the application name is a deployed identity
   * that a rename can change underneath it.</b> qits-766's qits-stt → qits-speech rename is the
   * measured case: the renamed application derived {@code /speech/q/health/ready} from its new
   * name while the container itself went on answering {@code /stt} — the route a repository with
   * {@code routes: /stt} had declared all along and the application-name convention has no way to
   * read. {@link #routeHealthPath} is what reads it instead, and {@link #conventionHealthPath}
   * stays what a spec with no route falls back to — most of them, and every one of them before this
   * change.
   *
   * <p>What this replaces: registration once had no source for the path at all, so every row was
   * written null, every deployment fell back to {@code
   * qits.deployments.default-health-path} ({@code /q/health/ready}), and every service
   * mounted under its own prefix — all of them but the gateway — failed a health gate against a URL
   * that 404s while the container was fine.
   */
  static String resolveHealthPath(
      String applicationName, DeploymentSpec spec, Optional<LinkedService> known) {
    if (spec.healthPath() != null) {
      return spec.healthPath();
    }
    Optional<String> stored =
        known
            .map(linked -> linked.service().healthPath)
            .filter(path -> path != null && !path.isBlank());
    if (stored.isPresent()) {
      return stored.get();
    }
    return routeHealthPath(spec.routes()).orElseGet(() -> conventionHealthPath(applicationName));
  }

  /**
   * The default health path for a spec that declares at least one {@code routes:} entry: the
   * first one, with {@code /q/health/ready} appended. Navigation already treats the first route as
   * the one that matters ({@code DeploymentSpecParser}'s "navigation belongs to the first route"),
   * and the health gate follows the same rule — a repository naming several routes still serves one
   * container, and the first is the one it chose to lead with.
   *
   * <p>A first route of exactly {@code /} appends without a double slash, and a trailing slash on
   * any other route is stripped first for the same reason: the join is {@code <route>/q/health/ready},
   * never {@code <route>//q/health/ready}.
   *
   * <p>Empty is a real answer — a spec declaring no route falls all the way back to {@link
   * #conventionHealthPath}, which is every spec before qits-1773 and most of them since.
   */
  static Optional<String> routeHealthPath(List<String> routes) {
    if (routes == null || routes.isEmpty()) {
      return Optional.empty();
    }
    String route = routes.get(0);
    String trimmed = route.endsWith("/") ? route.substring(0, route.length() - 1) : route;
    return Optional.of(trimmed + "/q/health/ready");
  }

  /**
   * The platform's path convention, and the fallback for a spec with no {@code routes:} entry: a
   * service serves everything under its own name without the {@code qits-} prefix, so
   * qits-observability answers on {@code /observability/q/health/ready} and this component — the
   * application {@code qits-deployments} — on {@code /deployments/q/health/ready}. A name that does
   * not carry the prefix keeps the whole name.
   *
   * <p>This component was the last exception to its own convention and is no longer one: it served
   * {@code /platform-deployments} while the plane that word named was already deleted. Both are the
   * same string now, and every source {@link #resolveHealthPath} asks agree on it — so its own
   * {@code .config/qits/deployments.yml} carries <b>no</b> {@code health_path:} key, and its declared
   * {@code routes: /deployments} derives the identical path through {@link #routeHealthPath} as
   * well. That override was load-bearing for exactly one release, while the stored {@code
   * pd_service.health_path} row still held the retired path and beat the convention; the row has
   * since been re-registered with the served path and the key was removed. Do not re-add one to
   * restate this method's answer: a spec that spells the path again is a second place for it to
   * drift from the route.
   *
   * <p><b>This is no longer the only derived default</b> — see {@link #routeHealthPath} for the one
   * {@link #resolveHealthPath} asks first, because the route is what a container actually serves and
   * the application name is a deployed identity a rename can change out from under it.
   */
  static String conventionHealthPath(String applicationName) {
    String segment =
        applicationName.startsWith(NAME_PREFIX)
            ? applicationName.substring(NAME_PREFIX.length())
            : applicationName;
    // A repository called exactly `qits-` would leave nothing to mount under; keep its whole name
    // rather than compose a path with an empty segment in it.
    return "/" + (segment.isBlank() ? applicationName : segment) + "/q/health/ready";
  }

  /**
   * A refused registration, written down where the operator will look for it: one {@code FAILED}
   * deployment on the platform plane. A log line alone would say the same thing to nobody — the
   * intake is fire-and-forget, so the row is the only surface a refusal can surface on.
   *
   * <p><b>It has NO CALLER LEFT</b>, and knowing why saves the next reader a search — the {@link
   * HealthGate#await} situation, and the same answer. Its one caller was the environment arm refusing
   * a repository the catalogue held as a platform service; that refusal went on 2026-09-23, and the
   * plane it was about went with this change. What is kept is the SHAPE of recording a refusal where
   * an operator looks — the intake is fire-and-forget, so a row is the only surface a registration
   * that refused to queue anything can surface on, and the next such refusal wants exactly this and
   * not a second spelling of it. The row names the entry tier — the same place the deployment being
   * refused would have gone; a mid-bootstrap install with no designated tier records it with none,
   * because a row with no tier and no successor is a worse answer than a refusal nobody can see, and
   * it is the one place a null environment survives.
   */
  @SuppressWarnings("unused")
  private void recordRejection(
      String applicationName, String runId, String version, String detail, UUID causationId) {
    String environmentId =
        entryTiers().stream().findFirst().map(environment -> environment.id).orElse(null);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeployment rejected = new PdDeployment();
              rejected.id = Ids.newId().toString();
              // See queue(): the stamp finds no scope on this thread, so the cause is set here.
              rejected.causationId = causationId;
              rejected.applicationName = applicationName;
              rejected.environmentId = environmentId;
              rejected.version = version;
              rejected.runId = runId;
              rejected.status = PdDeploymentStatus.FAILED;
              rejected.detail = detail;
              rejected.createdAt = Instant.now();
              rejected.finishedAt = Instant.now();
              deployments.persist(rejected);
            });
  }

  /**
   * What a failed spec read falls back to: where this application is already registered, read off
   * the catalogue. It answers where to record the failure — never where to deploy.
   *
   * <p>Which is why every target here carries a null {@code healthCmd} and needs nothing better:
   * no container starts off one of them.
   */
  private List<Target> alreadyRegistered(String applicationName) {
    return alreadyRegistered(applicationName, null);
  }

  /** {@link #alreadyRegistered(String)} for a variant's application, whose failures say so. */
  private List<Target> alreadyRegistered(String applicationName, String variant) {
    return alreadyRegistered(applicationName, applicationName, variant);
  }

  /**
   * The places {@code registeredName} is registered in, as targets for {@code applicationName} —
   * the same name, except for a variant never registered whose failure is recorded on its MAIN
   * application's places under its own name ({@link #recordVariantFailure}, qits-2296).
   */
  private List<Target> alreadyRegistered(
      String registeredName, String applicationName, String variant) {
    Optional<LinkedService> known = findService(registeredName);
    if (known.isEmpty()) {
      return List.of();
    }
    LinkedService linked = known.get();
    List<Target> targets = new ArrayList<>();
    for (PdEnvironment environment : entryTiers()) {
      if (linked.environmentIds().contains(environment.id)) {
        targets.add(
            new Target(
                applicationName,
                environment.id,
                environment.name,
                environment.network,
                linked.service().availableOnEnv,
                linked.service().healthPath,
                null,
                List.of(),
                List.of(),
                null,
                null,
                List.of(),
                DeploymentSpecParser.DEFAULT_UPSTREAM_PORT,
                null,
                null,
                null,
                // No predecessor either: nothing is provisioned off one of these targets, so there
                // is no claim for a declared rename to move.
                null,
                // ...and no grace period: nothing is stopped off one of them either.
                null,
                // ...and no declared shape: nothing is created off one of them at all.
                null,
                // ...and no exposure of its own: what a failure row announces is a failure.
                null,
                // ...and no image: nothing is pulled off one of them.
                null,
                variant,
                // ...and no image defaults: nothing converges off one of them, so nothing retires.
                Map.of(),
                // ...and no inherited settings: nothing is started off one of them.
                null,
                // ...and no access keys: nothing is announced live off one of them.
                null));
      }
    }
    return List.copyOf(targets);
  }

  /**
   * Write one deployment REQUEST per place this release addresses, answer the quality gate, and —
   * where it is met — write the {@code QUEUED} deployment row the request hands off to.
   *
   * <p><b>The request and the deployment are written in ONE transaction, and the gate is answered
   * between them.</b> That ordering is the model in miniature: the platform records what was asked
   * for, something decides, and only a {@link PdQualityGate#MET} answer produces an execution row —
   * which the request then points at ({@link #handOff}). One transaction rather than two because a
   * request with a settled gate and no {@code deployment_id} must mean "refused", never "the process
   * died in between".
   *
   * <p><b>A HELD request is the third answer (qits-2268)</b>: {@code UNMET} with {@code
   * gate_settled_at} left null — the gate has not answered yet, a person will — and, like a refusal,
   * no deployment row and no announcement. {@link #approve} is what answers it later, through the
   * same {@link #handOff}.
   *
   * <p><b>Deliberately not retried</b>, and it is the same answer for {@link #recordRejection}, the
   * {@code STARTING} transition and the platform conversion. They INSERT or move rows, so a commit
   * whose outcome the connection died before reporting would be duplicated by a second attempt; and
   * they all run before anything docker-side has happened, so losing one drops the event with
   * nothing half-done and a resent event replays it. The retried brackets are the ones that come
   * AFTER a container is already running, where dropping the work leaves a live container with no
   * row that admits it.
   *
   * <p>Each created row is announced as {@code DeploymentQueued} <b>after the transaction
   * commits</b>, so a consumer that reads the deployment back finds it. One event per row: a
   * release addressing three tiers queues three deployments and says so three times.
   */
  private List<Queued> queue(Release release, List<Target> targets) {
    return queue(release, targets, null);
  }

  /**
   * {@link #queue}, with the id of the one deployment row it writes chosen by the caller — {@link
   * #redeployOne}'s, whose door has already answered with it. Non-null only for a single target.
   */
  private List<Queued> queue(Release release, List<Target> targets, String deploymentId) {
    if (deploymentId != null && targets.size() != 1) {
      throw new IllegalArgumentException("a preset deployment id names exactly one target");
    }
    if (targets.isEmpty()) {
      return List.of();
    }
    List<Queued> rows =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<Queued> queued = new ArrayList<>();
                  for (Target target : targets) {
                    PdDeploymentRequest request =
                        persistRequest(release, target.applicationName(), target.environmentId());
                    // Null for the main application; a variant's name otherwise — what keeps a
                    // variant's rows out of the release's own listing (qits-1976).
                    request.variant = target.variant();
                    // ...and on the main rows, the variants the release declares: rows a reader
                    // of the release must wait for, which are queued only after this main
                    // deployment has run (qits-2296).
                    if (target.variant() == null && !release.variants().isEmpty()) {
                      request.declaredVariants = String.join(",", release.variants());
                    }
                    Gate verdict = gate(release, target);
                    request.qualityGate = verdict.state();
                    request.gateDetail = verdict.detail();
                    if (verdict.pending()) {
                      // Unanswered rather than refused: gate_settled_at stays null, which is what
                      // the read surface and the SPA call a pending gate.
                      LOG.infof(
                          "%s@%s for %s is %s; nothing is queued until it is approved",
                          release.applicationName(),
                          release.version(),
                          target.environmentName(),
                          verdict.detail());
                      continue;
                    }
                    request.gateSettledAt = Instant.now();
                    if (verdict.state() != PdQualityGate.MET) {
                      LOG.warnf(
                          "The quality gate refused %s@%s for %s: %s",
                          release.applicationName(),
                          release.version(),
                          target.environmentName(),
                          verdict.detail());
                      continue;
                    }
                    queued.add(handOff(request, release, target, deploymentId));
                  }
                  return queued;
                });
    for (Queued row : rows) {
      announceQueued(row, release);
    }
    if (release.hold().requested() || !rows.isEmpty()) {
      // A held request needs its issue, and a newer version queued overtakes an older held one.
      holdIssues.nudge();
    }
    return rows;
  }

  /**
   * The {@code MET} half of a request: the {@code QUEUED} deployment row written and the request
   * pointed at it. Inside the caller's transaction, never on its own — {@link #queue} on the
   * release path, {@link #approve} for a held request a person approved — so the two doors that
   * produce a deployment from a request cannot write one differently.
   */
  private Queued handOff(PdDeploymentRequest request, Release release, Target target) {
    return handOff(request, release, target, null);
  }

  private Queued handOff(
      PdDeploymentRequest request, Release release, Target target, String deploymentId) {
    Queued row = persistQueued(release, target, deploymentId);
    request.deploymentId = row.deploymentId();
    return row;
  }

  /**
   * What the quality gate said. A record rather than a boolean because the detail is the whole
   * value of a refusal — a request that says {@code UNMET} and nothing else tells an operator
   * nothing — and because there are three answers, not two: {@code pending} is a request held for
   * a person (qits-2268), whose gate has not settled.
   */
  private record Gate(PdQualityGate state, String detail, boolean pending) {

    static final Gate MET = new Gate(PdQualityGate.MET, null, false);

    static Gate held(String detail) {
      return new Gate(PdQualityGate.UNMET, detail, true);
    }
  }

  /**
   * <b>The quality gate: a release that asked to be held waits for a person; everything else
   * passes, immediately.</b>
   *
   * <p>A released version has already been through qits-ci's pipeline, so this component's one
   * question is the release request's own (qits-2268): was it flagged "hold deploy"? Then the
   * request is held — {@code UNMET}, {@code held for manual approval on <qualified id>}, gate
   * unsettled — until {@code POST /deployment-requests/{id}/approve} answers it ({@link #approve}).
   *
   * <p><b>An approved hold is not held twice.</b> When a request for the same application, tier and
   * version already carries an approval, the release passes: a re-announcement of an approved
   * version — a rerun, a re-drive after a restart cut its deployment off — is the version a person
   * already said yes to.
   *
   * <p>It takes the release and the target because a gate is about a (version, place) pair — the
   * same version may be waved into dev and held out of prod. It runs inside {@link #queue}'s
   * transaction, so the approval it reads is the committed one.
   */
  private Gate gate(Release release, Target target) {
    if (!release.hold().requested()) {
      return Gate.MET;
    }
    Optional<PdDeploymentRequest> approved =
        requests.findApproved(target.applicationName(), target.environmentId(), release.version());
    if (approved.isPresent()) {
      return new Gate(
          PdQualityGate.MET,
          "approved by "
              + approved.get().approvedBy
              + " on the earlier request "
              + approved.get().id,
          false);
    }
    return Gate.held(release.hold().detail());
  }

  /** A queued row, and the facts its announcement needs, carried out of the transaction. */
  private record Queued(String deploymentId, Target target, Instant queuedAt) {}

  /**
   * One deployment request. Inside {@link #queue}'s transaction, never on its own — the gate's
   * answer and the deployment it hands off to are written in the same bracket. The one other caller
   * is {@link #refuseUndeclaredSpec}, which writes a request that will never have a deployment and
   * therefore has no {@link Target} to take the place from.
   *
   * <p>It takes the two fields off the target rather than the target itself for exactly that
   * reason: a refusal knows the application and the tier and nothing else, because there was never
   * a place computed for it.
   */
  private PdDeploymentRequest persistRequest(
      Release release, String applicationName, String environmentId) {
    PdDeploymentRequest request = new PdDeploymentRequest();
    request.id = Ids.newId().toString();
    // Set EXPLICITLY, for the reason every row this component writes on the worker is: the
    // CausationStamp listener reads a ThreadLocal the queue hop already left behind.
    request.causationId = release.causationId();
    request.applicationName = applicationName;
    request.version = release.version();
    request.environmentId = environmentId;
    request.packageName = release.packageName();
    // Recorded and never read by anything that decides: the worker is FIFO, and this row is where a
    // person (and the queue-ordering feature after it) reads what the release request declared.
    request.priority = release.priority();
    // Recorded whether or not the release is held: the qualified id says which release request
    // this came from, and the flag is what the gate asks (qits-2268).
    request.deployHold = release.hold().requested();
    request.releaseRequestQualifiedId = release.hold().releaseRequestQualifiedId();
    request.repoId = release.repository() == null ? null : release.repository().repoId();
    request.projectId =
        canonicalProjectId(
            release.repository() == null ? null : release.repository().projectId());
    request.repoName = release.repository() == null ? null : release.repository().repoName();
    request.qualityGate = PdQualityGate.UNMET;
    request.createdAt = Instant.now();
    requests.persist(request);
    return request;
  }

  /**
   * The project UUID a release's {@code projectId} names, whether it named the project by UUID or by
   * slug (qits-3081, epic qits-2909): the project's Requests page asks {@code ?projectId=} by the
   * UUID, so a row stored under the slug would vanish from it. A project the listing does not know,
   * or a listing that cannot be read, keeps the value as the release carried it — never a reason to
   * lose the request — and {@link #projectDeploymentRequests} still finds such a row by either form.
   */
  private String canonicalProjectId(String named) {
    if (named == null || named.isBlank()) {
      return named;
    }
    String id = projectSlugs.idOf(named);
    return id != null ? id : named;
  }

  /** One {@code QUEUED} row. Inside {@link #queue}'s transaction, never on its own. */
  private Queued persistQueued(Release release, Target target, String deploymentId) {
    PdDeployment deployment = new PdDeployment();
    deployment.id = deploymentId != null ? deploymentId : Ids.newId().toString();
    // The generic causation column, set EXPLICITLY. This runs on pd-deploy-worker, behind the
    // queue hop the intake made: CausationScope does not follow work, so CausationStamp would read
    // null here and record a decision nobody made. An author-set value is what the stamp yields to.
    // Every row of one event shares it — one build going green is one cause, however many tiers it
    // fans out over.
    deployment.causationId = release.causationId();
    deployment.applicationName = target.applicationName();
    deployment.environmentId = target.environmentId();
    // The released coordinate — the tag the image carries and what everything below derives from
    // — and, beside it, the commit that tag resolved to. The second is null when the spec read
    // could not resolve one, which is a real answer and never a reason to refuse a deployment.
    deployment.version = release.version();
    deployment.commitSha = release.commitSha();
    deployment.runId = release.runId();
    deployment.status = PdDeploymentStatus.QUEUED;
    deployment.createdAt = Instant.now();
    // The routing snapshot, written where the deployment is written. It is the spec's, and V3's
    // header argues why a row holds a spec value: a SELF-UPDATE announces from the successor's
    // startup sweep, which has this row and no live process that read the file. Storing it is what
    // keeps that announcement off the network — see announceAdopted.
    deployment.routes = String.join(",", target.routes());
    deployment.upstreamPort = target.upstreamPort();
    deployment.browserHost = target.browserHost();
    deployment.navigationEntries = DeploymentSpecParser.joinEntries(target.navigation());
    deployment.apiDocs = target.apiDocs();
    deployments.persist(deployment);
    return new Queued(deployment.id, target, deployment.createdAt);
  }

  /**
   * Everything a deployment needs off the worker thread — plain values, never entities.
   *
   * <p><b>The last three are for the announcements and nothing else.</b> They are read off the row
   * inside the {@code STARTING} transaction because that is the one place a deployment has the row
   * open; re-reading it at each of the three later announcement points would be three queries for
   * values that cannot change. {@code startedAt} is a clock reading rather than a column — there is
   * no {@code started_at} — taken at the transition rather than at publish, which is the property an
   * event log actually needs.
   */
  private record Plan(
      String deploymentId,
      Target target,
      String version,
      String commitSha,
      String healthPath,
      String healthCmd,
      String runId,
      UUID cause,
      Instant startedAt,
      VolumeResolution resolvedVolumes) {

    /** This plan with its volumes resolved — see {@link #resolveVolumes}. */
    Plan withVolumes(VolumeResolution resolved) {
      return new Plan(
          deploymentId,
          target,
          version,
          commitSha,
          healthPath,
          healthCmd,
          runId,
          cause,
          startedAt,
          resolved);
    }

    String applicationName() {
      return target.applicationName();
    }

    String environmentId() {
      return target.environmentId();
    }

    String environmentName() {
      return target.environmentName();
    }

    String bundleNetwork() {
      return target.bundleNetwork();
    }

    boolean availableOnEnv() {
      return target.availableOnEnv();
    }

    List<ResourceProvisioning.Resolved> resources() {
      return target.resources();
    }

    /** The application this one used to be called, or null — see {@link Target}. */
    String renamedFrom() {
      return target.renamedFrom();
    }

    /**
     * What the repository declared in {@code volumes:}, each resolved to the volume it mounts —
     * resolved at deploy time, see {@link #resolveVolumes}. Empty before that.
     */
    List<DeploymentDriver.VolumeMount> volumes() {
      return volumeResolution().mounts();
    }

    /** The private volumes resolved to the predecessor's under a rename — see {@link #resolveVolumes}. */
    List<String> pinnedVolumes() {
      return volumeResolution().pinned();
    }

    VolumeResolution volumeResolution() {
      return resolvedVolumes == null ? VolumeResolution.NONE : resolvedVolumes;
    }

    /** The one network {@code docker run} can take; every other membership is a join. */
    String primaryNetwork() {
      return PdNetworks.application(environmentName(), applicationName());
    }

    DeploymentDriver.UpdateOrder updateOrder() {
      return target.updateOrder();
    }

    DeploymentDriver.PublishMode publishMode() {
      return target.publishMode();
    }

    /** The repository's {@code stop_grace_period}, or null for a target no spec was read for. */
    Duration stopGracePeriod() {
      return target.stopGracePeriod();
    }

    /** The repository's {@code binds}/{@code publishes}/{@code aliases}, or null with no spec. */
    DeclaredShape shape() {
      return target.shape();
    }

    DeploymentDriver.Exposure exposure() {
      return target.exposure() == null ? DeploymentDriver.Exposure.PUBLIC : target.exposure();
    }

    /** The image this deploys — {@code image:}, a variant's main image, or the application. */
    String image() {
      return target.image() == null ? target.applicationName() : target.image();
    }

    /** Null for the main deployment, the variant's name otherwise. */
    String variant() {
      return target.variant();
    }

    /** The file's {@code image_defaults:}, empty for nearly every one — see {@link Target}. */
    Map<String, String> imageDefaults() {
      return target.imageDefaults();
    }

    /** A variant's {@code inherit_settings:}, NONE for every other place (qits-2784). */
    DeploymentDriver.InheritedSettings inherited() {
      return target.inherited();
    }

    /** The direct-access keys (qits-3260), {@link AccessShape#NONE} for nearly every file. */
    AccessShape access() {
      return target.access();
    }

    /**
     * The address peers dial this by, on every network it is on: {@code <environment>-<application>},
     * for every service there is. It is derived in one place because everything that has to agree on
     * it takes it from here — swarm's service NAME first of all, which is why a changed spelling is a
     * second service beside the one that was serving rather than a rename.
     *
     * <p><b>That is exactly what the plane's deletion cost once.</b> The nine services that were the
     * platform plane answered on their bare names, and this now derives a qualified one for them — so
     * the first deployment of each creates {@code <env>-<app>} and the bare-named service it replaces
     * is found by nothing here. See {@code PdNetworks.alias} and AGENTS.md, <i>Retiring the plane's
     * bare-named services</i>.
     */
    String wireAlias() {
      return PdNetworks.alias(environmentName(), applicationName());
    }

    /**
     * The event's complete route projection. The host is resolved only after the target is known,
     * from the same wire alias the runtime registered; a consumer must never recreate that naming
     * convention.
     */
    List<DeploymentEndpoint> endpoints() {
      // The same builder the startup sweep's adoption uses over the row's stored snapshot, so the
      // two ways this component can announce a deployment cannot describe one differently.
      return resolveEndpoints(target.routes(), wireAlias(), target.upstreamPort());
    }

    /** The DNS label this deployment is also served at, or null — resolved at registration. */
    String browserHost() {
      return target.browserHost();
    }

    /** Where this application asks to appear. Application-level, so it is the target's own. */
    List<NavigationEntry> navigation() {
      return target.navigation();
    }

    /** Where the application's browsable API document lives, or null — the spec's own value. */
    String apiDocsPath() {
      return target.apiDocs();
    }

    /**
     * The routing labels this deployment's service carries (qits-2174) — the same values the row's
     * snapshot and the {@code DeploymentActive} frame are built from, so the three cannot disagree.
     */
    DeploymentDriver.RouteLabels routeLabels() {
      return new DeploymentDriver.RouteLabels(
          browserHost() == null ? List.of() : List.of(browserHost()),
          target.routes(),
          target.upstreamPort(),
          target.apiDocs(),
          DeploymentSpecParser.joinEntries(target.navigation()));
    }
  }

  /**
   * {@link DeploymentDriver#pull}, again after each of {@link #pullRetryDelays} while it answers
   * {@code ERROR} (qits-3261). A daemon's transient error — a containerd snapshot race, a registry
   * being redeployed — failed a deployment for good twice, and nothing could run it again. Only the
   * pull is retried, on the deploy worker, before anything has stopped. {@code IMAGE_MISSING} and
   * {@code AUTH_REFUSED} are answers and return at once. Each retry is one WARN with the error.
   */
  private DeploymentDriver.PullResult pullWithRetries(Plan plan, String imageRef) {
    DeploymentDriver.PullResult pulled = driver.pull(imageRef);
    List<java.time.Duration> delays = pullRetryDelays == null ? List.of() : pullRetryDelays;
    for (int retry = 0;
        retry < delays.size() && pulled.outcome() == DeploymentDriver.PullOutcome.ERROR;
        retry++) {
      java.time.Duration delay = delays.get(retry);
      LOG.warnf(
          "The pull of %s for %s failed (attempt %d of %d), trying again in %ss: %s",
          imageRef,
          plan.wireAlias(),
          retry + 1,
          delays.size() + 1,
          delay.toMillis() / 1000.0,
          firstLine(pulled.detail()));
      try {
        Thread.sleep(delay.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return pulled;
      }
      pulled = driver.pull(imageRef);
    }
    return pulled;
  }

  /**
   * Whether a deployment depends on the private edge alone (qits-3261): a private service with
   * routes and {@code ingress: edge}, which is not an edge itself. The private table is only read
   * by the private edge at its start, and qits-dns answers such a name with that edge's address.
   * A public name is not about the private edge: qits-dns points it at the node, and the push to
   * the public edge already ended with qits-3262.
   */
  static boolean servedOnlyByThePrivateEdge(
      String application,
      DeploymentDriver.Exposure exposure,
      AccessShape.Ingress ingress,
      DeploymentDriver.RouteLabels routing) {
    return exposure == DeploymentDriver.Exposure.PRIVATE
        && (ingress == null || ingress == AccessShape.Ingress.EDGE)
        && routing != null
        && !routing.routes().isEmpty()
        && !EdgeRouteTables.isEdgeApplication(application);
  }

  /**
   * The synchronous deployment — package-private so tests drive it without the worker.
   */
  void execute(String deploymentId, Target target, String version, String commitSha) {
    Plan started =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  PdDeployment deployment = deployments.findById(deploymentId);
                  if (deployment == null || deployment.status != PdDeploymentStatus.QUEUED) {
                    return null; // torn down or swept while queued — nothing to do
                  }
                  deployment.status = PdDeploymentStatus.STARTING;
                  return new Plan(
                      deploymentId,
                      target,
                      version,
                      commitSha,
                      target.healthPath() != null ? target.healthPath() : defaultHealthPath,
                      // No default to fall back on, and none to want: an image that named no
                      // command is one the HTTP probe describes.
                      target.healthCmd(),
                      deployment.runId,
                      deployment.causationId,
                      Instant.now(),
                      // Resolved below, outside the transaction: it may ask the runtime.
                      null);
                });
    if (started == null) {
      return;
    }
    announceStarted(started);

    // RENAMING THE DEPLOYER IS REFUSED, before anything moves. A rename cutover retires the
    // predecessor's service, and this process cannot retire the one it answers on — nor be the
    // successor whose gate decides it. Asked only of a spec that declares `renamed_from`, so every
    // other deployment spends nothing here.
    if (started.renamedFrom() != null && driver.isOwnService(started.wireAlias())) {
      finish(
          deploymentId,
          target,
          PdDeploymentStatus.FAILED,
          DeploymentDriver.selfRenameRefusal(started.applicationName(), started.renamedFrom()));
      return;
    }
    // VOLUMES ARE RESOLVED HERE, before anything moves (qits-1772). Under a declared rename a
    // private volume mounts the predecessor's only while the application's own does not exist and
    // the predecessor's does — a question for the runtime, so it is asked once per deployment and
    // a runtime that cannot answer fails this row rather than guess onto the wrong data. Without a
    // rename this asks the driver nothing.
    VolumeResolution volumeResolution =
        resolveVolumes(started.applicationName(), started.renamedFrom(), target.volumes(), driver);
    if (volumeResolution.failure() != null) {
      LOG.warnf(
          "Could not resolve the volumes of %s: %s",
          started.applicationName(), volumeResolution.failure());
      finish(deploymentId, target, PdDeploymentStatus.FAILED, volumeResolution.failure());
      return;
    }
    Plan plan = started.withVolumes(volumeResolution);
    // The declared predecessor, read once before anything moves: null for every spec without
    // `renamed_from`, and for one whose predecessor is not deployed in this tier — see `Rename`.
    Rename rename = renameOf(plan);

    // PROVISIONING GOES HERE, between the row's STARTING transition and the apply, and the placement
    // is three decisions at once:
    //   * AFTER the transition, because the row is what a failure is recorded on — a resource that
    //     cannot be made to exist has to be readable as a failed deployment, not as a log line
    //     under a fire-and-forget intake;
    //   * BEFORE anything docker-side, so a failure there is a single `finish` and the previous
    //     deployment is untouched;
    //   * on plain values, because Plan is plain values — no transaction and no open session spans
    //     the DDL call to another server.
    // THE DATABASE MOVES ARE DECIDED FIRST (qits-2175): a claim whose (server, database) is not
    // where this spec puts it — a pin edited or dropped, an application renamed, an exposure that
    // became private — is copied there, verified and switched before provisioning reads it. Without
    // this, provisioning would answer the new name with an EMPTY database and the service would
    // start green on it. Every refusal is decided here, before anything stops.
    //
    // AND THEY RUN AS LATE AS POSSIBLE (qits-2249). A move stops the claim holder's service, and the
    // rest of the deploy may need that very service: qits-idp's own `idp:client` is provisioned BY
    // qits-idp, so on 2026-11-14 its deploy scaled idp to 0, renamed its database, then asked the
    // stopped idp for its client and failed with sign-in down platform-wide. So everything that does
    // not depend on a moved database — every idp client, every postgres resource no move touches,
    // the registry host and the image pull — runs BEFORE the stop; only the moved postgres
    // resources are provisioned after the switch. And a failure after the switch ROLLS BACK
    // (`pendingRollbacks`, in `finish`): the move undone, the service started again on its original
    // spec and database, and only then the row FAILED.
    DatabaseMoves.Pending pending;
    try {
      pending =
          databaseMoves.plan(
              plan.applicationName(),
              plan.environmentName(),
              plan.renamedFrom(),
              plan.exposure(),
              plan.resources());
    } catch (RuntimeException e) {
      LOG.warnf("The database move of %s failed: %s", plan.applicationName(), e.getMessage());
      finish(
          deploymentId,
          target,
          PdDeploymentStatus.FAILED,
          "[database move failed: " + e.getMessage() + "]");
      return;
    }
    Set<String> moved = pending.movedResources();
    // The deployer's own moves (qits-2209) are its successor's to run: never stopped, copied or
    // provisioned here. The successor gets a binding to the target plus the move itself.
    Set<String> handedOver = pending.handedOverResources();
    // A rename's FIRST deployment carries the predecessor's settings over, in the claim transfer's
    // own transaction. Not on a later one: a successor already deployed has been configured since,
    // and a key-wise copy would resurrect what was removed. The copy rides the half that provisions
    // the first declared database, which is where the transfer it commits with happens.
    Runnable settingsCopy =
        rename != null && rename.firstDeploy()
            ? () ->
                settings.copyForRename(
                    plan.renamedFrom(), plan.applicationName(), plan.environmentName())
            : null;
    boolean settingsAfterTheMove =
        pending.resolved().stream()
            .filter(r -> r.type() == DeploymentSpec.ResourceSpec.Type.POSTGRESQL)
            .findFirst()
            .map(r -> moved.contains(r.name()))
            .orElse(false);

    Map<String, DeploymentDriver.ResourceBinding> provisioned = new HashMap<>();
    try {
      for (DeploymentDriver.ResourceBinding binding :
          resourceProvisioning.ensureAll(
              plan.applicationName(),
              plan.environmentName(),
              // The declared predecessor, if the file named one. An application rename is a new
              // application to every keyed thing here, and the one thing that MOVES is the resource
              // claim; the only other use is the retirement announced after cutover.
              plan.renamedFrom(),
              // The class this application is exposed as decides the server a NEW claim lands on.
              plan.exposure(),
              // What the moves will leave: the declared resources, a moved one naming its target
              // and a deferred move's still naming the database its claim holds.
              pending.resolved(),
              // Everything no move touches, BEFORE the stop.
              resource -> !moved.contains(resource.name()),
              settingsAfterTheMove ? null : settingsCopy)) {
        provisioned.put(binding.name(), binding);
      }
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not provision the resources of %s: %s", plan.applicationName(), e.getMessage());
      finish(
          deploymentId,
          target,
          PdDeploymentStatus.FAILED,
          "[resource provisioning failed: " + e.getMessage() + "]");
      return;
    }

    // The registry host is DERIVED from the platform's one domain, never configured — a blank or
    // absent QITS_DOMAIN must fail this deployment loudly rather than build `registry.qits./...`.
    String resolvedRegistryHost;
    try {
      resolvedRegistryHost = registryHost.require();
    } catch (RuntimeException e) {
      finish(deploymentId, target, PdDeploymentStatus.FAILED, "[" + e.getMessage() + "]");
      return;
    }

    // The released version is the tag: `qits/<application>:<version>`, which is the coordinate the
    // release pipeline published under. Never the commit — an image tagged with a sha is what the
    // retired build trigger pulled.
    String imageRef =
        ImageRefs.imageRef(resolvedRegistryHost, imageRepository, plan.image(), plan.version());

    // The registry having no image for a green build is an expected outcome (nothing may publish
    // this application yet) and gets its own state rather than a generic failure. Pulled BEFORE any
    // move stops anything (qits-2249): the registry is reached through the edge, and an image that is
    // not there is no reason to have stopped a service.
    DeploymentDriver.PullResult pulled = pullWithRetries(plan, imageRef);
    // A registry that refused or could not be reached is no reason to fail a deployment whose image
    // this node already holds (qits-3363): the registry's credential is judged by qits-idp, so with
    // idp down every pull fails, the rollback that would fix idp included. A released tag never
    // moves, so the copy the store pulled earlier IS the release; deployed by its digest, swarm
    // finds it local and pulls nothing either. A registry that answered "no such image" is not
    // overridden: that is an answer, not an outage.
    String heldLocally = heldLocallyDespite(plan, imageRef, pulled);
    if (heldLocally != null) {
      pulled = new DeploymentDriver.PullResult(DeploymentDriver.PullOutcome.OK, null);
    }
    switch (pulled.outcome()) {
      case IMAGE_MISSING -> {
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.IMAGE_MISSING,
            "no image " + imageRef + "\n" + safe(pulled.detail()));
        return;
      }
      case AUTH_REFUSED -> {
        // A refusal is a FAILED deployment rather than IMAGE_MISSING, and the detail is why the
        // two are told apart at all: what has to be fixed is the credential the daemon reads, not
        // the pipeline that publishes the image.
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.FAILED,
            "the registry refused the pull of "
                + imageRef
                + " — check the deployer's registry credential\n"
                + safe(pulled.detail()));
        return;
      }
      case ERROR -> {
        finish(deploymentId, target, PdDeploymentStatus.FAILED, safe(pulled.detail()));
        return;
      }
      case OK -> {
        /* fall through */
      }
    }
    // A stop-first update deploys the image it just warmed up BY DIGEST (qits-3259 T1.2). Swarm
    // pulls a tag again, after the old task is already gone — the 31 s registry timeout of
    // qits-2826 — but finds a digest it already holds locally and starts at once. The tag stays in
    // the reference, so everything that reads the version off the running image still can.
    imageRef = heldLocally != null ? heldLocally : pinnedForStopFirst(plan, imageRef);

    // The hosts (qits-3261): a deployment that claims another application's host, an environment
    // name or a platform name fails here, while nothing has been stopped or applied. Asked after
    // the pull, so a missing image is still IMAGE_MISSING, and before any move stops anything.
    String hostClash =
        edgeRoutes.clash(
            new EdgeRouteTables.Deploying(
                plan.wireAlias(),
                plan.environmentId(),
                plan.applicationName(),
                plan.exposure(),
                plan.routeLabels(),
                plan.access(),
                plan.renamedFrom()));
    if (hostClash != null) {
      finish(deploymentId, target, PdDeploymentStatus.FAILED, hostClash);
      return;
    }
    // A private service still routed through the edge (qits-3261): it deploys as before, but no
    // edge is told its routes any more, and qits-dns still answers its name with the private
    // edge's address. Said here, so it is not silent.
    if (servedOnlyByThePrivateEdge(
        plan.applicationName(), plan.exposure(), plan.access().ingress(), plan.routeLabels())) {
      LOG.warnf(
          "%s is private with routes and ingress: edge; no edge is told its routes any more, and"
              + " qits-dns points its name at the private edge. Declare ingress: direct"
              + " (with tls: wildcard) to keep it reachable (qits-3261)",
          plan.wireAlias());
    }

    // The certificate of a `tls: wildcard` service (qits-3261), fetched before anything stops: a
    // deployment that cannot have one fails here and the running service is untouched. There is
    // no volume to fall back on. See PublicCertificates.forDeploy for the cases that go on.
    DeploymentDriver.ResourceBinding certificate = null;
    if (plan.access().tlsWildcard()) {
      PublicCertificates.Choice choice =
          publicCertificates.forDeploy(plan.applicationName(), plan.wireAlias());
      if (choice.failure() != null) {
        finish(deploymentId, target, PdDeploymentStatus.FAILED, choice.failure());
        return;
      }
      certificate = choice.binding();
    }

    // THE STOP, the move and the switch — the only part of a deploy that may take a service down
    // before its successor exists. A refused or aborted move fails this row; an abort has already
    // put the old service back on its untouched data.
    MoveRollback rollback = null;
    try {
      DatabaseMoves.Prepared prepared = databaseMoves.run(pending, deploymentId);
      if (!prepared.switched().isEmpty()) {
        rollback = new MoveRollback(plan, prepared.switched(), prepared.describeSwitched());
        rollback.registryHost = resolvedRegistryHost;
        pendingRollbacks.put(deploymentId, rollback);
      }
    } catch (RuntimeException e) {
      LOG.warnf("The database move of %s failed: %s", plan.applicationName(), e.getMessage());
      finish(
          deploymentId,
          target,
          PdDeploymentStatus.FAILED,
          "[database move failed: " + e.getMessage() + "]");
      return;
    }
    // ...and the moved resources, provisioned where the moves put them. From here on every failure
    // reaches `finish` with a rollback pending, and is undone there.
    if (!handedOver.isEmpty()) {
      try {
        for (DeploymentDriver.ResourceBinding binding : databaseMoves.handOverBindings(pending)) {
          provisioned.put(binding.name(), binding);
        }
      } catch (RuntimeException e) {
        LOG.warnf("Could not hand the database moves of %s over: %s", plan.applicationName(), e.getMessage());
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.FAILED,
            "[database move failed: " + e.getMessage() + "]");
        return;
      }
    }
    if (moved.size() > handedOver.size()) {
      try {
        for (DeploymentDriver.ResourceBinding binding :
            resourceProvisioning.ensureAll(
                plan.applicationName(),
                plan.environmentName(),
                plan.renamedFrom(),
                plan.exposure(),
                pending.resolved(),
                resource -> moved.contains(resource.name()) && !handedOver.contains(resource.name()),
                settingsAfterTheMove ? settingsCopy : null)) {
          provisioned.put(binding.name(), binding);
        }
      } catch (RuntimeException e) {
        LOG.warnf(
            "Could not provision the moved resources of %s: %s",
            plan.applicationName(), e.getMessage());
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.FAILED,
            "[resource provisioning failed: " + e.getMessage() + "]");
        return;
      }
    }
    // In the order the file declared them, which is the order the container is told them in.
    List<DeploymentDriver.ResourceBinding> ordered = new ArrayList<>();
    for (ResourceProvisioning.Resolved resource : pending.resolved()) {
      DeploymentDriver.ResourceBinding binding = provisioned.get(resource.name());
      if (binding != null) {
        ordered.add(binding);
      }
    }
    // The certificate last, as every restore hands it too.
    if (certificate != null) {
      ordered.add(certificate);
    }
    List<DeploymentDriver.ResourceBinding> bindings = List.copyOf(ordered);

    // Named after the deployment, not the sha: re-deploying the same commit must never collide
    // with what it is about to replace. Whether that name is what the runtime uses is the driver's
    // answer, below: docker names one container per deployment, a swarm service's name IS its
    // address and a replace updates it in place.
    String deploymentName =
        ContainerNames.of(plan.environmentName(), plan.applicationName(), deploymentId);

    // Networks are re-ensured on every deployment rather than trusted from creation time — an
    // environment created while docker was down must heal, not stay broken.
    String primaryNetwork = plan.primaryNetwork();
    driver.ensureNetwork(primaryNetworkSpec(plan));
    if (plan.availableOnEnv()) {
      driver.ensureNetwork(
          new DeploymentDriver.Network(
              plan.bundleNetwork(),
              plan.environmentId(),
              DeploymentDriver.NetworkKind.BUNDLE,
              null));
    }
    // The FULL membership, primary first, handed over in one piece. It is a list rather than a
    // primary plus a join set because an orchestrator that cannot join after the fact has to
    // declare all of it at create time — every swarm `--network-add` recreates the task — and the
    // docker driver still starts on the first and joins the rest.
    List<String> networks = new ArrayList<>();
    networks.add(primaryNetwork);
    networks.addAll(desiredJoins(plan, primaryNetwork));

    DeploymentDriver.ServiceSpec spec =
        serviceSpec(
            plan,
            List.copyOf(networks),
            imageRef,
            deploymentName,
            bindings,
            rename != null && rename.live());
    // A SERVING predecessor the successor cannot start beside — its order is stop-first, it binds
    // a host port the predecessor holds, or it mounts the predecessor's private volume — is stopped
    // first. Decided here, once the spec is whole, because the published ports are the driver's
    // union of the declaration and config.
    //
    // The volume clause is qits-1772's. A pinned private volume is the SAME volume the predecessor
    // has open, and start-first would run the two side by side on it: two postgres processes on
    // one data directory, or two writers on any store that assumes it is alone. Brief downtime is
    // the price, and it is paid only by a rename whose volumes resolveVolumes actually pinned — an
    // application already on its own volume (qits-edge, qits-stt) shares nothing and is not forced.
    boolean pinsPredecessorVolume = !plan.pinnedVolumes().isEmpty();
    boolean stopOld =
        rename != null
            && rename.live()
            && (plan.updateOrder() == DeploymentDriver.UpdateOrder.STOP_FIRST
                || pinsPredecessorVolume
                || driver.publishesPorts(spec));
    if (stopOld
        && pinsPredecessorVolume
        && plan.updateOrder() != DeploymentDriver.UpdateOrder.STOP_FIRST) {
      LOG.infof(
          "%s mounts %s pinned to its predecessor %s in %s: stop-old order forced so the two never"
              + " run on the same volume",
          plan.applicationName(),
          String.join(", ", plan.pinnedVolumes()),
          rename.predecessor(),
          plan.environmentName());
    }
    // What the runtime will call it, and therefore what the row records: asked BEFORE anything is
    // applied, so a crash in the middle leaves a STARTING row the startup sweep can still identify.
    String name = driver.nameOf(spec);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeployment deployment = deployments.findById(deploymentId);
              if (deployment != null) {
                deployment.containerName = name;
              }
            });

    // The replace, whole, in one call. What it costs — a predecessor stopped and restartable, a
    // hand-rolled rollback — is the docker driver's business; under swarm it is one `service
    // update` and the orchestrator's own update policy.
    if (stopOld) {
      // AFTER the pull and the argv's inputs, so everything that can fail without touching the
      // predecessor already has; BEFORE the apply, so the successor's create finds the ports free.
      stopPredecessor(plan, rename);
    }
    if (rollback != null) {
      // From this call on the service may carry this deployment's spec, which names the moved
      // database: a rollback has to put the previous one back, not merely scale.
      rollback.spec = spec;
      rollback.applied = true;
    }
    DeploymentDriver.ApplyResult applied = driver.apply(spec);
    switch (applied.outcome()) {
      case REFUSED -> {
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.FAILED,
            stopOld
                ? restorePredecessor(plan, rename, bindings, name, safe(applied.detail()), rollback)
                : safe(applied.detail()));
        return;
      }
      case HANDED_OFF -> {
        // Deploying this component itself. The row stays STARTING on purpose: whichever instance
        // survives the succession records the outcome — the successor's sweep adopts it, a
        // rolled-back predecessor's sweep fails it.
        LOG.infof(
            "Self-update handed over: %s succeeds this instance, and the row stays STARTING until"
                + " whoever survives records it (%s)",
            name, safe(applied.detail()));
        return;
      }
      case APPLIED -> {
        /* fall through to the verdict */
      }
    }

    DeploymentDriver.Convergence converged =
        driver.awaitConverged(name, convergenceTimeout(plan));
    if (!converged.converged()) {
      // A take-over that did not go live is undone first, whatever else follows: the taker lets
      // go of the ports and the yielding application is rolled back to its own spec, so it serves
      // them again (2026-12-07: the gateway cutover left both services on their new specs).
      Optional<DeploymentDriver.TakeOverUndo> undone = undoTakeOver(spec);
      if (undone.isPresent()
          && rollback == null
          && !stopOld
          && converged.outcome() == DeploymentDriver.ConvergenceOutcome.FAILED) {
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.FAILED,
            restoreTaker(
                plan, spec, undone.get(), resolvedRegistryHost, name, safe(converged.detail())));
        return;
      }
      if (undone.isPresent()) {
        converged =
            new DeploymentDriver.Convergence(
                converged.outcome(),
                "[" + undone.get().sentence() + "]\n" + safe(converged.detail()),
                converged.retired());
      }
      // Nothing runs that did not run before: the orchestrator reverted the spec itself, and the
      // predecessor is serving again by the time this returns.
      //
      // ROLLED_BACK is that verdict kept rather than flattened. The orchestrator already answered
      // the question a reader has ("is anything serving this place?") and FAILED threw the answer
      // away — a rolled-back deployment and a refused apply asked for very different reactions and
      // read identically on the row. A convergence that failed WITHOUT a rollback keeps FAILED,
      // because there nothing is known to serve.
      if (rollback != null
          && converged.outcome() == DeploymentDriver.ConvergenceOutcome.ROLLED_BACK) {
        // The orchestrator reverted the service to the spec it had before this update — the one the
        // move scaled to zero, naming the source — so a rollback only has to scale it back up.
        rollback.applied = false;
      }
      if (stopOld) {
        // The predecessor was stopped for this successor, so nothing serves the place: put it back.
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.FAILED,
            restorePredecessor(plan, rename, bindings, name, safe(converged.detail()), rollback));
        return;
      }
      if (rollback == null
          && converged.outcome() == DeploymentDriver.ConvergenceOutcome.FAILED
          && isResolver(plan)) {
        // Nothing serves the resolver's place and swarm has nothing to revert to — a recreate
        // (qits-2215): the deployer puts the last ACTIVE version back itself.
        finish(
            deploymentId,
            target,
            PdDeploymentStatus.FAILED,
            rollBackResolver(plan, spec, resolvedRegistryHost, name, safe(converged.detail())));
        return;
      }
      finish(
          deploymentId,
          target,
          converged.outcome() == DeploymentDriver.ConvergenceOutcome.ROLLED_BACK
              ? PdDeploymentStatus.ROLLED_BACK
              : PdDeploymentStatus.FAILED,
          safe(converged.detail()));
      return;
    }

    // Live on the moved database: nothing is rolled back from here on (qits-2249).
    pendingRollbacks.remove(deploymentId);
    driver.tookOverSettled(spec);

    // Cutover: the new deployment is the application's ACTIVE one, whatever was ACTIVE before is
    // decommissioned — rows first, then whatever is left to reap (the rows' own names and the
    // predecessors the driver retired alike; a set, since the healthy path usually sees the same
    // ones from both angles).
    //
    // THE RETRY IS NOT DECORATION HERE. This component deploys the platform's postgres, and a
    // cutover of qits-oci-postgresql kills every connection this process holds — in the middle of
    // the deployment that just performed it. The container was healthy; only the bookkeeping died,
    // and it recorded the whole deployment FAILED for it. Re-running the bracket is safe because it
    // re-reads its entities and writes them the same values.
    //
    // `inNewTx` rather than `call` around a `requiringNew`: the retry owns the transaction, so an
    // attempt that fails is one it knows never committed. The two spelled separately would retry a
    // lost commit acknowledgement as well, which is the one round trip nothing can place.
    Cutover cutover =
        DbRetry.inNewTx(
            "The cutover bookkeeping of " + deploymentId,
            () -> {
              List<String> old = new ArrayList<>();
              for (PdDeployment previous :
                  deployments.listActiveByApplication(
                      plan.applicationName(), plan.environmentId())) {
                previous.status = PdDeploymentStatus.DECOMMISSIONED;
                previous.finishedAt = Instant.now();
                if (previous.containerName != null) {
                  old.add(previous.containerName);
                }
              }
              PdDeployment deployment = deployments.findById(deploymentId);
              deployment.status = PdDeploymentStatus.ACTIVE;
              deployment.finishedAt = Instant.now();
              // Live on the moved databases (qits-2249): the moves this deployment SWITCHED are
              // MOVED in the same commit as the row's ACTIVE, so the two never disagree.
              databaseMoves.confirm(deploymentId);
              // Flushed here rather than left to the commit, and that is what makes the retry
              // above worth having: an ORM flushes at commit by default, which would put these
              // statements on the far side of the one round trip nothing can place. Flushed, a
              // lost connection is a body failure — certainly not committed, so certainly safe to
              // run again.
              deployments.flush();
              // The timestamp comes back out rather than being taken again afterwards: the event
              // says when the cutover happened, and a retry that ran the body twice must announce
              // the value that is on the row.
              return new Cutover(old, deployment.finishedAt);
            },
            CUTOVER_BUDGET);
    Set<String> toRemove = new LinkedHashSet<>(cutover.oldContainers());
    toRemove.addAll(converged.retired());
    // Never the thing that just went live. Under swarm that removes the whole set by itself: a
    // replace is in place, so the predecessor row names the same service this deployment applied.
    toRemove.remove(name);
    driver.reap(List.copyOf(toRemove));
    LOG.infof(
        "Deployed %s@%s into %s (%s)",
        plan.applicationName(), plan.version(), plan.environmentName(), name);
    // Last, so an unreachable qits-events delays nothing this deployment still has to do. The
    // timestamp is the row's, so announcing late does not make the event late. A declared
    // predecessor is retired first — see announceRetired for why the order is the point.
    if (plan.renamedFrom() != null && !plan.renamedFrom().isBlank()) {
      announceRetired(plan, cutover.finishedAt());
    }
    announceActive(plan, name, cutover.finishedAt());
    // The ports it takes over are its own from now on (qits-3259 T1.3); the ones it no longer
    // takes over go back, and their original owner is redeployed so it publishes them again.
    givePortsBack(
        plan,
        publishOwners.settle(
            plan.environmentId(),
            plan.applicationName(),
            plan.access().takesOverPublishesFrom(),
            plan.shape() == null ? List.of() : plan.shape().publishes()));
    // ...and then the predecessor itself, every step after the frames: see retireAfterCutover.
    retireAfterCutover(plan, rename, name);
    // ...and last the settings this image now ships as its own defaults — only here, past the
    // cutover, so a FAILED, ROLLED_BACK or unconverged deployment returned above and retires none.
    retireImageDefaults(plan);
    // ...and the route tables (qits-2174): this service's labels just changed. Never fails the
    // deployment, which is live.
    edgeRoutes.rebuildQuietly();
    // ...and the egress grant table (qits-2523): this version's egress.yml grants are in force now.
    egressGrants.afterDeploy();
    // ...and, for either edge, the split check at once rather than on its cadence (qits-2215).
    splitCheck.afterDeploy(plan.applicationName());
    // ...and the retired config volumes (qits-2266): a deployment that just shed /work/config may
    // have released the last user of one. We are on the worker, so no other docker write races it.
    removeRetiredVolumes();
  }

  /**
   * The image-defaults retirement (qits-2009), the cutover's last step: the {@code pd_setting} rows
   * of this place whose key the spec's {@code image_defaults:} names and whose stored value equals
   * the declared one exactly are deleted ({@link Settings#retireImageDefaults}); a row holding any
   * other value is an override and stays. A spec that declares none costs nothing — no query at
   * all, which is every deployment today.
   *
   * <p><b>Why only after {@code ACTIVE}</b>: from this row on, every rollback target in the place
   * is this version or a newer one, and a repository declares a pair only in a release whose image
   * already ships it, so whatever runs next carries the default the row restated. Retired before
   * convergence, a rollback would put back an older image that does not.
   *
   * <p><b>The container is already rid of them</b> (qits-2048). This deployment's own spec carried
   * the pairs ({@code ServiceSpec#imageDefaults}), and the driver stopped stating every settings
   * variable equal to one, so the update that just converged {@code --env-rm}ed it from the live
   * service — whose image supplies the same value. Only the ROWS wait for {@code ACTIVE}: a
   * deployment that failed or rolled back returned above, swarm restored the previous spec with the
   * variables in it, and the rows are still there for the next deployment to try again with. Not a
   * redeploy, and not a reason for one.
   *
   * <p><b>What retired is recorded on this deployment's row</b> — {@code retired_settings}, the
   * keys comma-separated in the file's order, never a value — and served as {@code retiredSettings}
   * by the deployment listing. That is the only trace: a delete through the settings door records
   * no event and no audit row, and neither does this. It is written in a short transaction of its
   * own after the delete has committed, so the rows go whether or not the record lands.
   *
   * <p><b>A failure never fails the deployment</b>, which is live and announced by now: a WARN, and
   * the next deployment of the place, whose spec still declares the pairs, retires them then. No
   * owed-memory like {@link #owedRetirements}, because nothing is half-done — the rows are deleted
   * in one transaction or not at all, and a row left is merely a value restated once more. A record
   * that failed to land after the delete committed is lost; the WARN says so, and the INFO line
   * before it named the keys.
   */
  private void retireImageDefaults(Plan plan) {
    if (plan.imageDefaults().isEmpty()) {
      return;
    }
    try {
      List<String> retired =
          settings.retireImageDefaults(
              plan.applicationName(), plan.environmentName(), plan.imageDefaults());
      if (!retired.isEmpty()) {
        // Keys only, never a value: a secret row may be among them.
        LOG.infof(
            "Retired %d setting(s) of %s (%s) equal to the image defaults of %s: %s",
            retired.size(),
            plan.applicationName(),
            plan.environmentName(),
            plan.version(),
            retired);
        String recorded = String.join(",", retired);
        DbRetry.runInNewTx(
            "Recording the settings " + plan.deploymentId() + " retired",
            () -> {
              PdDeployment row = deployments.findById(plan.deploymentId());
              if (row != null) {
                row.retiredSettings = recorded;
                deployments.flush(); // statement phase, so a lost connection is retriable
              }
            },
            CUTOVER_BUDGET);
      }
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not retire the settings of %s (%s) equal to the image defaults of %s, and the next"
              + " deployment of the place tries again: %s",
          plan.applicationName(), plan.environmentName(), plan.version(), e.getMessage());
    }
  }

  /** What the cutover bracket carries out: the containers to reap, and when it happened. */
  private record Cutover(List<String> oldContainers, Instant finishedAt) {}

  /**
   * A rename cutover (qits-1399): this deployment's spec declares {@code renamed_from: P} and P's
   * newest row in this tier says it is deployed — {@code ACTIVE} or {@code SCALED_TO_ZERO}. Null
   * for every other deployment, which then runs exactly the path it always ran.
   *
   * @param live P's newest row is {@code ACTIVE}: its service has a task serving, so the order the
   *     successor takes over in matters (start beside it, or stop it first). {@code SCALED_TO_ZERO}
   *     is a shell — the six {@code qits-platform-*} predecessors on the estate are — and the
   *     successor deploys as an ordinary deployment with the retirement after it
   * @param predecessorDeploymentId P's newest row: the one a retirement settles and, when live, the
   *     last {@code ACTIVE} deployment a failed stop-first swap restores
   * @param predecessorService the name the runtime holds P under — its row's own, the reaper's rule
   * @param firstDeploy this successor has no earlier row in this tier, so the predecessor's
   *     settings are copied onto it; a successor deployed before has been configured since
   */
  private record Rename(
      String predecessor,
      boolean live,
      String predecessorDeploymentId,
      String predecessorVersion,
      String predecessorService,
      boolean firstDeploy) {}

  /**
   * What {@link #retire} works through for one retired application, as plain values.
   *
   * @param predecessor the application being retired
   * @param successor the rename's successor — or null for an operator's retirement with none
   *     ({@link #retireApplication}), which is the only thing that changes the stamp, the log lines
   *     and whether the empty snapshot is part of the steps
   * @param successorService the service the successor runs under, never removed; null without one
   * @param retiredDeploymentId the row an operator's retirement was resolved to, for its "a later
   *     deployment took the place" guard in {@link #retirementOwed}; null for a rename
   * @param actor who asked for an operator's retirement; null for a rename, and "an operator" when
   *     an operator's caller carried no name
   */
  private record Retirement(
      String predecessor,
      String successor,
      String successorService,
      String environmentId,
      String environmentName,
      String retiredDeploymentId,
      String actor) {

    String key() {
      return environmentId + " " + predecessor;
    }

    boolean renamed() {
      return successor != null;
    }
  }

  /** See {@link Rename}: the predecessor's newest row in this tier, read in one bracket. */
  private Rename renameOf(Plan plan) {
    String predecessor = plan.renamedFrom();
    if (predecessor == null
        || predecessor.isBlank()
        || predecessor.equals(plan.applicationName())) {
      return null;
    }
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              PdDeployment newest =
                  deployments.newestForPlace(predecessor, plan.environmentId()).orElse(null);
              if (newest == null
                  || (newest.status != PdDeploymentStatus.ACTIVE
                      && newest.status != PdDeploymentStatus.SCALED_TO_ZERO)) {
                return null;
              }
              boolean firstDeploy =
                  deployments
                      .listForPlaceNewestFirst(plan.applicationName(), plan.environmentId())
                      .stream()
                      .allMatch(row -> row.id.equals(plan.deploymentId()));
              String service =
                  newest.containerName == null || newest.containerName.isBlank()
                      ? PdNetworks.alias(plan.environmentName(), predecessor)
                      : newest.containerName;
              return new Rename(
                  predecessor,
                  newest.status == PdDeploymentStatus.ACTIVE,
                  newest.id,
                  newest.imageTag(),
                  service,
                  firstDeploy);
            });
  }

  /**
   * The stop-old half of a live swap: the predecessor's service goes before the successor's is
   * created, because the successor binds what the predecessor holds (a published port) or asked to
   * never run beside its old self ({@code update_order: stop-first}). The image was pulled already,
   * so the gap is the successor's start and nothing else.
   */
  private void stopPredecessor(Plan plan, Rename rename) {
    if (rename.predecessorService().equals(plan.wireAlias())) {
      return; // never the successor's own service, whatever a row says
    }
    LOG.infof(
        "Rename cutover %s -> %s in %s: stopping %s first (%s), then creating the successor",
        rename.predecessor(),
        plan.applicationName(),
        plan.environmentName(),
        rename.predecessorService(),
        plan.updateOrder() == DeploymentDriver.UpdateOrder.STOP_FIRST
            ? "update_order: stop-first"
            : "it publishes a host port");
    try {
      driver.removeService(rename.predecessorService());
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not remove %s for its successor", rename.predecessorService());
    }
  }

  /**
   * A stop-old swap whose successor did not go live: nothing serves the place, so the predecessor is
   * created again from its last {@code ACTIVE} row — the image that row ran, which is still on the
   * host (no pull), under its own name, address and network. Returns the sentence the successor's
   * row is failed with.
   *
   * <p><b>What the row cannot say is taken from the successor's spec</b>, which is the same
   * repository one release later: the health command, the order, the publish mode, the grace and the
   * declared shape. The health path and the public-node flag are the predecessor's catalogue row's.
   * The resource bindings are the predecessor's own rows, plus the successor's for a database whose
   * claim moved to it — the same role and the same password, so the predecessor reconnects exactly
   * as it ran. A private volume is renamed back to the predecessor's ({@code <application>-<name>}).
   *
   * <p>A successor this deployment CREATED (its first) is removed first: it holds the ports and the
   * old address the predecessor needs back. One that existed before is swarm's own rollback's.
   */
  private String restorePredecessor(
      Plan plan,
      Rename rename,
      List<DeploymentDriver.ResourceBinding> successorBindings,
      String successorService,
      String failure,
      MoveRollback rollback) {
    if (rollback != null) {
      // A move switched for this successor (qits-2249): its databases go back FIRST, so the
      // predecessor is restored onto its sources — with the claims as they now are, not the
      // successor's bindings, which name the targets. Only after a COMPLETE undo: a predecessor
      // re-applied on claims that still name a target would start on the moved data under a spec
      // that is not the one the data moved for. An incomplete undo leaves the rows ROLLING_BACK, and
      // every observation pass tries it again and then starts the predecessor.
      DatabaseMoves.RolledBack database = undoDatabaseMoves(rollback, failure);
      if (!database.complete()) {
        LOG.errorf(
            "Rename cutover %s -> %s failed and its database move could not be rolled back yet, so %s"
                + " is NOT restored; the next pass tries again: %s",
            rename.predecessor(), plan.applicationName(), rename.predecessor(), database.summary());
        return "the successor did not go live after its predecessor "
            + rename.predecessor()
            + " was stopped for it, and its database move could not be rolled back yet ("
            + database.summary()
            + "), so "
            + rename.predecessor()
            + " is not restored until it is — every observation pass tries again\n"
            + failure;
      }
      successorBindings =
          resourceProvisioning.recordedBindings(plan.applicationName(), plan.environmentName());
    }
    String predecessor = rename.predecessor();
    String row = rename.predecessorDeploymentId() + " (" + rename.predecessorVersion() + ")";
    if (rename.firstDeploy()) {
      try {
        driver.removeService(successorService);
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not remove the failed successor %s", successorService);
      }
    }
    DeploymentDriver.ApplyResult restored;
    try {
      DeploymentDriver.ServiceSpec spec = predecessorSpec(plan, rename, successorBindings);
      driver.ensureNetwork(
          new DeploymentDriver.Network(
              PdNetworks.application(plan.environmentName(), predecessor),
              plan.environmentId(),
              DeploymentDriver.NetworkKind.APPLICATION,
              predecessor));
      restored = driver.apply(spec);
    } catch (RuntimeException e) {
      restored =
          new DeploymentDriver.ApplyResult(DeploymentDriver.ApplyOutcome.REFUSED, e.toString());
    }
    if (restored.outcome() == DeploymentDriver.ApplyOutcome.REFUSED) {
      LOG.errorf(
          "Rename cutover %s -> %s failed and %s could NOT be restored: %s",
          predecessor, plan.applicationName(), predecessor, restored.detail());
      return "the successor did not go live after its predecessor "
          + predecessor
          + " was stopped for it, and restoring "
          + predecessor
          + " from its last ACTIVE deployment "
          + row
          + " was refused — "
          + predecessor
          + " is NOT serving: "
          + safe(restored.detail())
          + "\n"
          + failure;
    }
    if (rollback != null) {
      rollback.restored.add(rename.predecessorService());
    }
    LOG.warnf(
        "Rename cutover %s -> %s failed; %s is restored from %s",
        predecessor, plan.applicationName(), predecessor, row);
    return "the successor did not go live after its predecessor "
        + predecessor
        + " was stopped for it, so "
        + predecessor
        + " was restored from its last ACTIVE deployment "
        + row
        + " and serves under its own name again; the rename is not cut over\n"
        + failure;
  }

  /**
   * The bindings a RESTORED service is handed: {@code resources} in their order, then the public
   * certificate (qits-3258) last when {@code access} says {@code tls: wildcard}. Every restore
   * builds its bindings here (qits-3486): a restore that left the certificate out had its update
   * remove the certificate secrets. When qits-certificates cannot answer, the restore keeps the
   * certificate {@code service} holds (qits-3261): it never fails on the certificate.
   */
  private List<DeploymentDriver.ResourceBinding> withCertificate(
      String application,
      String service,
      AccessShape access,
      List<DeploymentDriver.ResourceBinding> resources) {
    List<DeploymentDriver.ResourceBinding> bindings = new ArrayList<>(resources);
    if (access.tlsWildcard()) {
      DeploymentDriver.ResourceBinding certificate =
          publicCertificates.forRestore(application, service).binding();
      if (certificate != null) {
        bindings.add(certificate);
      }
    }
    return List.copyOf(bindings);
  }

  /** The predecessor's service as its last ACTIVE row ran it — see {@link #restorePredecessor}. */
  private DeploymentDriver.ServiceSpec predecessorSpec(
      Plan plan, Rename rename, List<DeploymentDriver.ResourceBinding> successorBindings) {
    String predecessor = rename.predecessor();
    Optional<LinkedService> known = catalog.find(predecessor);
    boolean availableOnEnv =
        known.map(linked -> linked.service().availableOnEnv).orElse(plan.availableOnEnv());
    String healthPath =
        known
            .map(linked -> linked.service().healthPath)
            .filter(path -> path != null && !path.isBlank())
            .orElse(plan.healthPath());

    Map<String, DeploymentDriver.ResourceBinding> bindings = new java.util.LinkedHashMap<>();
    for (DeploymentDriver.ResourceBinding own :
        resourceProvisioning.recordedBindings(predecessor, plan.environmentName())) {
      bindings.put(own.name(), own);
    }
    for (DeploymentDriver.ResourceBinding moved : successorBindings) {
      bindings.putIfAbsent(moved.name(), moved);
    }

    // The predecessor's own private volumes are <predecessor>-<name> whichever way the
    // successor's resolved (qits-1772): pinned, the successor already mounts exactly that name;
    // on its own volume, the predecessor still ran on its own. Decided off the DECLARED scope, never
    // a resolved name's prefix — a shared volume, or a successor whose name prefixes the
    // predecessor's (qits renamed from qits-x), would read wrong by prefix.
    List<DeploymentDriver.VolumeMount> volumes = new ArrayList<>();
    for (ResolvedVolume volume : plan.volumeResolution().volumes()) {
      DeploymentDriver.VolumeMount mount = volume.mount();
      String source =
          volume.declared().scope() == DeploymentSpec.VolumeSpec.Scope.PRIVATE
              ? predecessor + "-" + volume.declared().name()
              : mount.source();
      volumes.add(
          new DeploymentDriver.VolumeMount(source, mount.target(), mount.readOnly(), mount.shared()));
    }

    String primary = PdNetworks.application(plan.environmentName(), predecessor);
    List<String> networks = new ArrayList<>();
    networks.add(primary);
    for (String join : desiredJoins(plan, plan.primaryNetwork())) {
      if (!join.equals(primary)) {
        networks.add(join);
      }
    }
    return new DeploymentDriver.ServiceSpec(
        plan.environmentId(),
        plan.environmentName(),
        ApplicationKeys.of(plan.environmentId(), predecessor),
        predecessor,
        rename.predecessorDeploymentId(),
        rename.predecessorVersion(),
        rename.predecessorVersion(),
        ContainerNames.of(plan.environmentName(), predecessor, rename.predecessorDeploymentId()),
        PdNetworks.alias(plan.environmentName(), predecessor),
        networks,
        ImageRefs.imageRef(
            registryHost.require(), imageRepository, predecessor, rename.predecessorVersion()),
        healthPath,
        plan.healthCmd(),
        availableOnEnv,
        plan.updateOrder(),
        plan.publishMode(),
        // The certificate as a deploy hands it (qits-3486).
        withCertificate(
            predecessor,
            PdNetworks.alias(plan.environmentName(), predecessor),
            plan.access(),
            List.copyOf(bindings.values())),
        volumes,
        plan.stopGracePeriod(),
        // Without the ports another application took over from the predecessor (qits-3259).
        publishOwners.withoutTakenPorts(plan.environmentId(), predecessor, plan.shape()),
        null,
        false,
        plan.exposure(),
        null,
        // No image defaults: the restored predecessor runs ITS last image, which this deployment's
        // image_defaults: says nothing about, so every one of its rows is stated as it was.
        Map.of(),
        // Its routes as its last ACTIVE row recorded them (qits-2174): the labels are what the
        // route tables read, so the restored service says what it serves.
        predecessorRouting(rename.predecessorDeploymentId()))
        // The direct-access keys, the rename restore's trade again: the same repository's file,
        // one release later. Without them the update removed a `tls: wildcard` service's
        // certificate mount and labels (qits-3260). The predecessor takes over nothing itself.
        .withAccess(
            plan.access()
                .withTakesOverPublishesFrom(null)
                .withYieldedPorts(publishOwners.takenFrom(plan.environmentId(), predecessor))
                .withHeldPorts(publishOwners.heldBy(plan.environmentId(), predecessor))
                .withServedHosts(servedHosts(plan.access(), predecessor, plan)));
  }

  /** The routing labels a restored predecessor's row recorded — none when it cannot be read. */
  private DeploymentDriver.RouteLabels predecessorRouting(String deploymentId) {
    if (deploymentId == null) {
      return DeploymentDriver.RouteLabels.NONE;
    }
    try {
      return QuarkusTransaction.requiringNew()
          .call(
              () ->
                  deployments
                      .findByIdOptional(deploymentId)
                      .map(DeployService::routeLabels)
                      .orElse(DeploymentDriver.RouteLabels.NONE));
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read %s's routing snapshot; it is labelled routeless", deploymentId);
      return DeploymentDriver.RouteLabels.NONE;
    }
  }

  /** A row's stored routing snapshot as labels (qits-2174) — V3's columns, read the sweep's way. */
  static DeploymentDriver.RouteLabels routeLabels(PdDeployment row) {
    return DeploymentDriver.RouteLabels.ofRow(
        row.routes, row.upstreamPort, row.browserHost, row.navigationEntries, row.apiDocs);
  }

  /**
   * The predecessor's retirement, after the successor's gate passed and both frames went out — the
   * empty snapshot that withdraws its routes, then the successor's own ({@link #announceRetired}).
   * In order, each step idempotent:
   *
   * <ol>
   *   <li>its newest row and every {@code SPEC_UNREADABLE} one become {@code DECOMMISSIONED} — the
   *       {@link ApplicationRetirement} rule, stamped {@code rename to <successor>};
   *   <li>its service is removed if it still exists (a scaled-down shell still has one), and never
   *       when the name is the successor's own;
   *   <li>its {@code pd_service} row goes, by {@link ServiceCatalog#delete} — the operator door's
   *       own path;
   *   <li>its settings in this tier ({@link Settings#retire});
   *   <li>its idp client ({@link ResourceProvisioning#retireIdpClient}) — {@code <env>-<P>}, which
   *       is never the successor's {@code <env>-<T>}.
   * </ol>
   *
   * <p><b>A failed step never fails the successor</b>, which is live and announced by now: it is a
   * WARN, the rest waits, and {@link #retryRetirements()} runs the whole list again on the next
   * observation. A restart loses that intention, and the successor's next deployment reads it back
   * off the tables — so it runs not only on a cutover but whenever the predecessor's newest row is
   * already {@code DECOMMISSIONED} and something of it is still left. Once nothing is, nothing runs.
   */
  private void retireAfterCutover(Plan plan, Rename rename, String successorService) {
    String predecessor = plan.renamedFrom();
    if (predecessor == null || predecessor.isBlank() || predecessor.equals(plan.applicationName())) {
      return;
    }
    Retirement retirement =
        new Retirement(
            predecessor,
            plan.applicationName(),
            successorService,
            plan.environmentId(),
            plan.environmentName(),
            null,
            null);
    if (rename == null && !retirementOwed(retirement)) {
      return;
    }
    if (retire(retirement)) {
      owedRetirements.remove(retirement.key());
    } else {
      owedRetirements.put(retirement.key(), retirement);
    }
  }

  /** The observation's half of {@link #retireAfterCutover}: finish what a failed step left owed. */
  void retryRetirements() {
    if (owedRetirements.isEmpty()) {
      return;
    }
    for (Retirement retirement : List.copyOf(owedRetirements.values())) {
      if (!retirementOwed(retirement) || retire(retirement)) {
        owedRetirements.remove(retirement.key());
      }
    }
  }

  /**
   * An operator's retirement of an application that has <b>no successor</b> (qits-765, the {@code
   * POST /applications/{applicationId}/retire} door) — the rename cutover's retirement with the
   * successor left out, run on this worker so it can never interleave with a cutover of the same
   * service. Package-private: {@link ApplicationRetirement} is the only caller, and it refuses the
   * deployer's own service and a place the worker still owns before it queues this.
   *
   * <p>The steps are {@link #retire}'s, in its order, plus one the rename sends from its own
   * cutover: the empty {@code DeploymentActive} that makes the edge withdraw the application's routes
   * and navigation entries ({@link #announceRetired}). So: rows {@code DECOMMISSIONED} (stamped
   * {@code [decommissioned by <actor> …]}), routes withdrawn, swarm service removed, catalogue row
   * deleted, settings retired, idp client retired unless a setting still names it.
   *
   * <p><b>The databases are kept, on purpose.</b> A rename hands its predecessor's postgres claims to
   * the successor; here there is nobody to hand them to, and the claim rows ({@code pd_resource},
   * type postgres) are deliberately left where they are. That keeps each database claimed by the
   * retired name — no other application can declare it and be handed somebody else's data — and
   * nothing in this component ever drops a database, so the data outlives the application until a
   * person decides otherwise. Only the idp client row goes, because a client is a credential and
   * not data.
   *
   * <p><b>A failed step</b> is the rename's answer: a WARN, the retirement remembered in {@link
   * #owedRetirements} and finished by {@link #retryRetirements} on the next observation — unless
   * what stopped it was a deployment of that place in flight, which {@link #retirementOwed} does
   * not count, so the operator's request is dropped rather than retried into a deployment somebody
   * queued after it. Calling the door again is the other retry, and every step is idempotent.
   */
  void retireApplication(
      String applicationName,
      String environmentId,
      String environmentName,
      String deploymentId,
      String actor) {
    Retirement retirement =
        new Retirement(
            applicationName,
            null,
            null,
            environmentId,
            environmentName,
            deploymentId,
            actor == null || actor.isBlank() ? "an operator" : actor);
    if (retire(retirement)) {
      owedRetirements.remove(retirement.key());
    } else if (retirementOwed(retirement)) {
      owedRetirements.put(retirement.key(), retirement);
    } else {
      owedRetirements.remove(retirement.key());
    }
    // The retired service is gone from the labels, so from the route tables too (qits-2174).
    edgeRoutes.rebuildQuietly();
  }

  /**
   * Whether anything of a renamed predecessor is still left in this tier — the cheap check, all of
   * it reads. A predecessor still deployed ({@code ACTIVE} or {@code SCALED_TO_ZERO}) is owed by
   * definition; one whose newest row is {@code DECOMMISSIONED} is owed while a {@code
   * SPEC_UNREADABLE} row, its catalogue row, a setting or an idp client of it remains. Anything else
   * — nothing deployed here, or a newest row in any other word — is not a rename's to retire.
   */
  private boolean retirementOwed(Retirement retirement) {
    String predecessor = retirement.predecessor();
    Boolean rows =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<PdDeployment> place =
                      deployments.listForPlaceNewestFirst(
                          predecessor, retirement.environmentId());
                  if (place.isEmpty()) {
                    return false;
                  }
                  PdDeploymentStatus newest = place.get(0).status;
                  // An operator's retirement is of the row it was resolved to. A newer deployment
                  // that is not settled DECOMMISSIONED took the place after the request, and is
                  // somebody's later intention rather than this retirement's leftover.
                  if (retirement.retiredDeploymentId() != null
                      && newest != PdDeploymentStatus.DECOMMISSIONED
                      && !place.get(0).id.equals(retirement.retiredDeploymentId())) {
                    return null;
                  }
                  if (newest == PdDeploymentStatus.ACTIVE
                      || newest == PdDeploymentStatus.SCALED_TO_ZERO) {
                    return true;
                  }
                  // ...and that row unsettled in any word the worker does not own (a FAILED or GONE
                  // row the door was asked about) is owed too: the settle step itself failed.
                  if (retirement.retiredDeploymentId() != null
                      && newest != PdDeploymentStatus.DECOMMISSIONED
                      && newest != PdDeploymentStatus.QUEUED
                      && newest != PdDeploymentStatus.STARTING) {
                    return true;
                  }
                  if (newest != PdDeploymentStatus.DECOMMISSIONED) {
                    return null;
                  }
                  return place.stream()
                      .anyMatch(row -> row.status == PdDeploymentStatus.SPEC_UNREADABLE);
                });
    if (rows == null) {
      return false;
    }
    if (rows) {
      return true;
    }
    if (catalog.find(predecessor).isPresent()) {
      return true;
    }
    if (!settings.rowsOf(predecessor, retirement.environmentName()).isEmpty()) {
      return true;
    }
    return idpClientOwed(retirement);
  }

  /**
   * Whether the predecessor holds an idp client the retirement may still delete: one that no
   * setting in the tier names. A client something still names is deliberately left — see {@link
   * #retireIdpClientUnlessReferenced} — and counting it as owed would rerun the retirement on every
   * observation and every deployment for a step that is decided, not failed. Asked fresh each time,
   * so the day the referencing setting is fixed, the successor's next deployment retires it.
   */
  private boolean idpClientOwed(Retirement retirement) {
    for (String clientId :
        resourceProvisioning.idpClientIds(retirement.predecessor(), retirement.environmentName())) {
      if (clientId.isEmpty()
          || settings.referencesTo(retirement.environmentName(), clientId).isEmpty()) {
        return true;
      }
    }
    return false;
  }

  /**
   * The retirement's last step, guarded: a predecessor's idp client that any non-secret setting in
   * the tier still names is NOT deleted, and its {@code pd_resource} row stays. Deleting it would turn
   * that application's next token request into a 401 — measured shape: qits-orchestrator's settings
   * carried its predecessor's client id, copied by hand. The step counts as done (the guard is a
   * decision), so nothing retries it; the WARN names the client, the applications and the keys, never
   * a value.
   */
  private void retireIdpClientUnlessReferenced(Retirement retirement) {
    String predecessor = retirement.predecessor();
    String environment = retirement.environmentName();
    for (String clientId : resourceProvisioning.idpClientIds(predecessor, environment)) {
      List<String> references =
          clientId.isEmpty() ? List.of() : settings.referencesTo(environment, clientId);
      if (!references.isEmpty()) {
        LOG.warnf(
            "Not retiring the idp client %s of %s in %s: the settings %s still name it, and"
                + " deleting it would refuse their next token. Point them at their own client and"
                + " %s",
            clientId,
            predecessor,
            environment,
            references,
            retirement.renamed()
                ? "the successor's next deployment retires it"
                : "retire the application again to delete it");
        return;
      }
    }
    resourceProvisioning.retireIdpClient(predecessor, environment);
  }

  /**
   * One run of the retirement's steps; true when every one of them is done. Shared by the rename
   * cutover and the operator's successor-less retirement ({@link #retireApplication}); the only step
   * that differs is the empty snapshot, which a rename sends from its cutover (before the
   * successor's own frame) and a successor-less retirement sends here, once its rows are settled and
   * before its service goes — so the edge stops routing to it before there is nothing to route to.
   * Re-sending it on a retried run is harmless: removing routes that are gone is a no-op.
   *
   * <p>No step touches the application's postgres claims or its databases, in either case: a
   * rename has already moved them to the successor, and a successor-less retirement keeps them on
   * purpose (see {@link #retireApplication}).
   */
  private boolean retire(Retirement retirement) {
    String predecessor = retirement.predecessor();
    String step = "settling its deployment rows";
    try {
      Settled settled =
          DbRetry.inNewTx(
              "The retirement of " + predecessor,
              () -> settlePredecessorRows(retirement),
              CUTOVER_BUDGET);
      if (!retirement.renamed() && settled != null) {
        step = "withdrawing its routes";
        announceRetired(
            settled.deploymentId(),
            predecessor,
            retirement.environmentId(),
            retirement.environmentName(),
            Instant.now(),
            null,
            settled.service() != null
                ? settled.service()
                : PdNetworks.alias(retirement.environmentName(), predecessor));
      }
      String service = settled == null ? null : settled.service();
      if (service != null && !service.equals(retirement.successorService())) {
        step = "removing its service " + service;
        driver.removeService(service);
      }
      step = "deleting its catalogue row";
      if (catalog.find(predecessor).isPresent()) {
        catalog.delete(predecessor);
      }
      step = "retiring its settings";
      settings.retire(predecessor, retirement.environmentName());
      step = "retiring its idp client";
      retireIdpClientUnlessReferenced(retirement);
    } catch (RuntimeException e) {
      if (retirement.renamed()) {
        LOG.warnf(
            "The retirement of %s (renamed to %s) in %s stopped at %s, and the next observation"
                + " tries again — %s stays live: %s",
            predecessor,
            retirement.successor(),
            retirement.environmentName(),
            step,
            retirement.successor(),
            e.getMessage());
      } else {
        LOG.warnf(
            "The retirement of %s in %s, asked for by %s, stopped at %s; the next observation"
                + " tries again unless a deployment of it is in flight: %s",
            predecessor,
            retirement.environmentName(),
            retirement.actor(),
            step,
            e.getMessage());
      }
      return false;
    }
    if (retirement.renamed()) {
      LOG.infof(
          "Retired %s in %s: it is %s now", predecessor, retirement.environmentName(),
          retirement.successor());
    } else {
      LOG.infof(
          "Retired %s in %s, asked for by %s: nothing deploys under this name any more, and its"
              + " databases are kept",
          predecessor, retirement.environmentName(), retirement.actor());
      // The host ports it took over go back, or are forgotten (qits-3261). Never throws.
      publishOwners.release(retirement.environmentId(), predecessor);
    }
    return true;
  }

  /**
   * What step one leaves the rest of a retirement: the service the runtime holds the application
   * under, and the newest row's id — the deployment a successor-less retirement's empty snapshot
   * names for traceability.
   */
  private record Settled(String service, String deploymentId) {}

  /**
   * Step one, in one transaction: the predecessor's newest row and every {@code SPEC_UNREADABLE}
   * row become {@code DECOMMISSIONED}. Answers the service name the runtime holds it under, or null
   * when it never ran here. A row the worker still owns ({@code QUEUED}/{@code STARTING}) is refused
   * — on a rename it cannot happen on this single worker; on an operator's retirement it is a
   * deployment queued after the request, and settling one would be overwritten a second later.
   */
  private Settled settlePredecessorRows(Retirement retirement) {
    List<PdDeployment> place =
        deployments.listForPlaceNewestFirst(
            retirement.predecessor(), retirement.environmentId());
    if (place.isEmpty()) {
      return null;
    }
    PdDeployment newest = place.get(0);
    if (newest.status == PdDeploymentStatus.QUEUED
        || newest.status == PdDeploymentStatus.STARTING) {
      throw new IllegalStateException(
          "the newest deployment of " + retirement.predecessor() + " is " + newest.status);
    }
    String stamp =
        retirement.renamed()
            ? "[decommissioned by rename to "
                + retirement.successor()
                + " at "
                + Instant.now()
                + ": "
                + retirement.predecessor()
                + " is "
                + retirement.successor()
                + " now — nothing deploys under this name any more, and the rows below are what"
                + " it did while it existed]"
            : "[decommissioned by "
                + retirement.actor()
                + " at "
                + Instant.now()
                + ": "
                + retirement.predecessor()
                + " is retired with no successor — its service, routes, catalogue row, settings"
                + " and idp client are removed, its databases are kept, and the rows below are"
                + " what it did while it existed]";
    for (PdDeployment row : place) {
      boolean settle =
          (row == newest && row.status != PdDeploymentStatus.DECOMMISSIONED)
              || row.status == PdDeploymentStatus.SPEC_UNREADABLE;
      if (settle) {
        row.status = PdDeploymentStatus.DECOMMISSIONED;
        row.detail = ApplicationScaling.stamped(stamp, row.detail);
        if (row.finishedAt == null) {
          row.finishedAt = Instant.now();
        }
      }
    }
    deployments.flush();
    String service =
        newest.containerName == null || newest.containerName.isBlank()
            ? PdNetworks.alias(retirement.environmentName(), retirement.predecessor())
            : newest.containerName;
    return new Settled(service, newest.id);
  }

  // `retireConvertedTierServices` lived here, and it went with the plane conversion that owed it.
  // A repository flipping to `deployment_target: platform` had its `<env>-<app>` services left
  // running, holding their aliases, ports and volumes with no row managing them — the 2026-09-07
  // `dev-qits-configuration` incident — and this removed them once the first platform deployment
  // reported healthy. There is no conversion to owe a retirement any more.
  //
  // WHAT THE SAME SHAPE WOULD HAVE ANSWERED, AND DELIBERATELY DOES NOT. Deleting the plane renames
  // nine services the other way (`qits-ci` -> `dev-qits-ci`), so each of the nine leaves a
  // bare-named predecessor behind exactly as a conversion did. It is NOT retired from here, and the
  // reason is that nothing here can name it: the owed set was read off `container_name` on rows this
  // component had itself written under the old address, and the address that changes here is the one
  // every one of those rows already records — so a retirement driven from them would remove the
  // service this deployment just created. The nine are an operator's hand step instead; AGENTS.md,
  // "Retiring the plane's bare-named services", has the commands and the order.

  private DeploymentDriver.Network primaryNetworkSpec(Plan plan) {
    return new DeploymentDriver.Network(
        plan.primaryNetwork(),
        plan.environmentId(),
        DeploymentDriver.NetworkKind.APPLICATION,
        plan.applicationName());
  }

  /**
   * Everything the driver needs, as plain values — the {@link Plan} stance carried one step
   * further, since a driver may run the spec on a thread and in a process this one does not own.
   */
  private DeploymentDriver.ServiceSpec serviceSpec(
      Plan plan,
      List<String> networks,
      String imageRef,
      String deploymentName,
      List<DeploymentDriver.ResourceBinding> bindings,
      boolean takesOverPredecessor) {
    return new DeploymentDriver.ServiceSpec(
        plan.environmentId(),
        plan.environmentName(),
        ApplicationKeys.of(plan.environmentId(), plan.applicationName()),
        plan.applicationName(),
        plan.deploymentId(),
        // TWO SLOTS, ONE VALUE TODAY: the identity the container is stamped with (`service.version`,
        // which has been the released version since the coordinate changed and whose field kept its
        // older name), and the released coordinate itself.
        plan.version(),
        plan.version(),
        deploymentName,
        plan.wireAlias(),
        networks,
        imageRef,
        plan.healthPath(),
        plan.healthCmd(),
        plan.availableOnEnv(),
        plan.updateOrder(),
        plan.publishMode(),
        bindings,
        // The storage the repository declared, names resolved at the start of this deployment. It rides
        // beside the resource bindings because it is the same kind of fact — what this application
        // needs to exist before it can serve — and, unlike the extras, it is the application's own
        // statement rather than the platform's.
        plan.volumes(),
        plan.stopGracePeriod(),
        // ...and the host-facing half the repository declared beside them. The driver unions it
        // with deployment config's mounts, publishes and aliases while both sources are live. A
        // port another application took over is left out (qits-3259 T1.3).
        publishOwners.withoutTakenPorts(plan.environmentId(), plan.applicationName(), plan.shape()),
        // The declared predecessor, from which the driver derives the old wire address as an
        // alias; null for every spec without `renamed_from`, which renders exactly what it did.
        plan.renamedFrom(),
        takesOverPredecessor,
        // Which networks it joins — the flat one, the private one, or the two.
        plan.exposure(),
        // Null for the main deployment; the variant's name otherwise, which the container is told.
        plan.variant(),
        // The pairs the image ships as its own defaults: a settings row equal to one is no longer
        // stated, so this deployment's own update --env-rm's what retireImageDefaults deletes.
        plan.imageDefaults(),
        // What it serves, as service labels (qits-2174): hosts, routes primary first, the upstream
        // port, the API document and the navigation entries — the route tables' one source.
        plan.routeLabels(),
        // The main application's settings a variant reads (qits-2784); NONE for everything else.
        plan.inherited(),
        // ingress, tls, public_name and the rest of the direct-access keys (qits-3260).
        // A port another application took over is left out of deployment config's publishes too
        // (qits-3259 T1.3): the driver drops these from the extras.
        plan.access()
            .withYieldedPorts(publishOwners.takenFrom(plan.environmentId(), plan.applicationName()))
            .withHeldPorts(publishOwners.heldBy(plan.environmentId(), plan.applicationName()))
            .withServedHosts(servedHosts(plan.access(), plan.applicationName(), plan))
            .withPublicClaimTable(publicClaimTable(plan)));
  }

  /**
   * The claim table of the plan's environment as JSON, for a {@code public_name} service
   * (qits-3523); null for any other. Null too when the table cannot be built: the deployment goes
   * on, and the service keeps the table it was last handed.
   */
  private String publicClaimTable(Plan plan) {
    if (!plan.access().publicName() || publicClaimTables == null) {
      return null;
    }
    try {
      return PublicClaimTables.body(
          PublicClaimTables.forEnvironment(publicClaimTables.current(), plan.environmentName()));
    } catch (RuntimeException e) {
      LOG.warnf(
          "%s keeps the public claim table it holds: the table could not be built: %s",
          plan.applicationName(), e.getMessage());
      return null;
    }
  }

  /**
   * Queues a redeploy of each application a port went back to (qits-3259): an update of its live
   * service adds the port (the driver's held-port delta). An application with nothing serving in
   * this environment gets the port with its next deployment. Never throws.
   */
  private void givePortsBack(Plan plan, Map<String, List<String>> givenBack) {
    for (Map.Entry<String, List<String>> entry : givenBack.entrySet()) {
      String owner = entry.getKey();
      try {
        PdEnvironment tier =
            QuarkusTransaction.requiringNew().call(() -> environments.require(plan.environmentId()));
        String version =
            databaseMoves.queueRedeployOfLive(
                owner, tier, plan.applicationName() + " gave " + entry.getValue() + " back");
        LOG.infof(
            "%s gave %s back to %s: %s@%s is redeployed to publish them",
            plan.applicationName(), entry.getValue(), owner, owner, version);
      } catch (RuntimeException e) {
        LOG.warnf(
            "%s gave %s back to %s, which is not redeployed now (%s); it publishes them at its next"
                + " deployment",
            plan.applicationName(), entry.getValue(), owner, e.getMessage());
      }
    }
  }

  /** {@code QITS_SERVED_HOSTS} for a {@code tls: wildcard} service (qits-3258); empty otherwise. */
  private List<String> servedHosts(AccessShape access, String application, Plan plan) {
    return access.tlsWildcard()
        ? publicCertificates.servedHosts(application, plan.environmentName(), plan.browserHost())
        : List.of();
  }

  /**
   * Refuses a file whose application, or whose main application for a variant, is bound to another
   * repository ({@link ApplicationBindings}), and a guarded shared volume mounted from a repository
   * that may not ({@link DeploymentSpecParser#checkVolumeReaders}, {@link
   * DeploymentSpecParser#checkVolumeRepository}). qits-3259.
   */
  private void checkRepositoryBinding(
      String application,
      String mainApplication,
      List<DeploymentSpec.VolumeSpec> volumes,
      RepositoryRef repository,
      String source) {
    for (String name : mainApplication == null
        ? List.of(application)
        : List.of(mainApplication, application)) {
      Optional<String> conflict = bindings.conflict(name, repository);
      if (conflict.isPresent()) {
        throw new SpecException(source + ": " + conflict.get());
      }
    }
    DeploymentSpecParser.checkVolumeReaders(volumes, application, mainApplication, source);
    String slug = null;
    if (repository != null && repository.projectId() != null) {
      // The release names its project by id or by slug; the event comes from the platform, never
      // from the file, so a slug the listing cannot resolve is still the release's own word.
      String id = projectSlugs.idOf(repository.projectId());
      slug = projectSlugs.slugOf(id != null ? id : repository.projectId());
      slug = slug != null ? slug : repository.projectId();
    }
    String named =
        slug == null || repository.repoName() == null ? null : slug + "/" + repository.repoName();
    DeploymentSpecParser.checkVolumeRepository(volumes, application, mainApplication, named, source);
  }

  /**
   * {@code imageRef} pinned to the digest the local store holds for it ({@code <repo>:<tag>@sha256:…})
   * when the warm-up pull was refused or failed and the store has one, else null (qits-3363). A
   * missing image, a successful pull and a store with no registry digest for the tag all answer
   * null, so the pull's own outcome decides as before.
   */
  private String heldLocallyDespite(Plan plan, String imageRef, DeploymentDriver.PullResult pulled) {
    if (pulled.outcome() != DeploymentDriver.PullOutcome.AUTH_REFUSED
        && pulled.outcome() != DeploymentDriver.PullOutcome.ERROR) {
      return null;
    }
    Optional<String> pinned;
    try {
      pinned = driver.localDigest(imageRef);
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read the local digest of %s after its pull failed", imageRef);
      return null;
    }
    if (pinned.isEmpty()) {
      return null;
    }
    LOG.warnf(
        "The pull of %s for %s failed (%s), but this node holds it: deploying %s by its local digest."
            + " The pull said: %s",
        imageRef,
        plan.applicationName(),
        pulled.outcome(),
        pinned.get(),
        safe(pulled.detail()).strip());
    return pinned.get();
  }

  /**
   * {@code imageRef} pinned to the local digest for a stop-first deployment ({@code
   * <repo>:<tag>@sha256:…}), else unchanged. A store with no registry digest for it — a seed image
   * built on the host — or a runtime that cannot say keeps the tag.
   */
  private String pinnedForStopFirst(Plan plan, String imageRef) {
    if (plan.updateOrder() != DeploymentDriver.UpdateOrder.STOP_FIRST) {
      return imageRef;
    }
    try {
      Optional<String> pinned = driver.localDigest(imageRef);
      if (pinned.isPresent()) {
        LOG.infof("%s is stop-first: deploying %s by its local digest", plan.applicationName(), pinned.get());
        return pinned.get();
      }
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not read the local digest of %s; deploying it by tag", imageRef);
    }
    return imageRef;
  }

  /**
   * How long {@code awaitConverged} may wait for this deployment's verdict: {@code
   * qits.deployments.health-timeout-seconds}, plus whatever the update order makes the orchestrator
   * spend waiting out a stopping task before the health gate even begins.
   *
   * <p><b>Under {@code start-first} that is nothing</b>, however long the grace. Swarm's updater
   * starts the successor, waits for it to be RUNNING (which, with a healthcheck, means healthy),
   * and then only marks the predecessor's desired state SHUTDOWN and moves on — it never waits for
   * the old task to exit. The {@code --update-monitor} window that follows watches the NEW task,
   * and {@code completed} is written when it ends. So the predecessor drains its transfers for as
   * long as the grace allows while the update is already {@code completed} and the row already
   * {@code ACTIVE}. A rollback under {@code start-first} is the same shape in reverse.
   *
   * <p><b>Under {@code stop-first} it is the grace, twice.</b> The updater stops the predecessor and
   * does not start the successor until that task has actually exited — up to the whole grace for a
   * task still draining a download — and a successor that then fails its gate is itself stopped,
   * under the same order and with the same grace, before the predecessor's spec is started again.
   * Neither wait is a symptom; both are swarm doing exactly what it was told. A deadline that did not
   * count them would turn swarm's verdict into this process's timeout and throw the diagnosis away,
   * which is the failure {@code health-timeout-seconds}'s own comment describes.
   *
   * <p><b>…or the recreate's stop deadline, whichever is longer</b> (qits-2118). A recreate waits
   * for the removed service's task for its grace plus {@link
   * DeploymentDriver#RECREATE_DRAIN_MARGIN} before it creates — or refuses to, for a service holding
   * a private volume. That wait belongs to the same stop-first shape (a stop before a start), and
   * for a grace under thirty seconds {@code 2 × grace} is shorter than it, so the allowance is raised
   * to {@code max(2 × grace, grace + margin)}: one budget that covers the longer of the two waits a
   * stop-first application can sit through. At the shipped 30 s grace both are 60 s and nothing
   * moved.
   */
  private Duration convergenceTimeout(Plan plan) {
    Duration timeout = Duration.ofSeconds(healthTimeoutSeconds);
    if (plan.updateOrder() == DeploymentDriver.UpdateOrder.STOP_FIRST
        && plan.stopGracePeriod() != null) {
      Duration twice = plan.stopGracePeriod().multipliedBy(2);
      Duration drain = plan.stopGracePeriod().plus(DeploymentDriver.RECREATE_DRAIN_MARGIN);
      timeout = timeout.plus(twice.compareTo(drain) >= 0 ? twice : drain);
    }
    return timeout;
  }

  /**
   * Every network this deployment belongs on beyond its primary one — a membership the driver
   * declares at create time or joins after the start, whichever its orchestrator can do.
   *
   * <ul>
   *   <li>the legacy network, while {@code qits.deployments.legacy-network} names one —
   *       the transition membership that keeps today's direct cross-application URLs resolving;
   *   <li>a public node ({@code availableOnEnv}) additionally joins its environment's bundle and
   *       <b>every</b> per-application network of that environment: that is the hub, and it is how
   *       an application reaches the gateway and how the gateway proxies every application.
   * </ul>
   *
   * <p><b>A third bullet went with the platform plane</b>: a platform service joined every
   * per-application network of every environment, which was the membership spelling of "locally
   * reachable everywhere". Nothing is reachable everywhere by construction now; a service another
   * tier needs is reached through the gateway like any other.
   */
  private List<String> desiredJoins(Plan plan, String primaryNetwork) {
    Set<String> joins = new LinkedHashSet<>();
    legacyNetwork.map(String::strip).filter(n -> !n.isEmpty()).ifPresent(joins::add);
    if (plan.availableOnEnv()) {
      joins.add(plan.bundleNetwork());
      for (DeploymentDriver.Network network : driver.networks()) {
        if (network.kind() == DeploymentDriver.NetworkKind.APPLICATION
            && plan.environmentId().equals(network.environmentId())) {
          joins.add(network.name());
        }
      }
    }
    joins.remove(primaryNetwork);
    return List.copyOf(joins);
  }

  /**
   * Record the outcome. Retried on a connection-class failure for the same reason the cutover
   * bookkeeping is: this is the last write of a deployment that may have just replaced the database
   * it writes to, and an outcome nobody could record is a row that says {@code STARTING} forever.
   *
   * <p><b>The one funnel every recorded failure goes through, which is why the announcement lives
   * here</b> rather than at the nine call sites that reach it. It announces only when the written
   * status is not {@code ACTIVE} — the same test the WARN already made, and nothing calls this with
   * {@code ACTIVE} today; the happy path announces from the cutover, which knows things this does
   * not.
   *
   * <p><b>The word travels.</b> {@code DeploymentFailed} already carries the status as a string, so
   * a {@code ROLLED_BACK} outcome announces that word and consumers that only care "this did not go
   * live" are unaffected — which is why refining the vocabulary needed no fifth event.
   *
   * <p><b>No row, no event.</b> A deployment whose environment was torn down mid-deploy has nothing
   * to record and nothing to announce: the bracket returns null and this returns without publishing.
   *
   * <p>{@code target} is the caller's, and it is the only thing here the row cannot supply — {@code
   * pd_deployment} holds the environment's ID and never its NAME. Every call site already has one.
   */
  private void finish(
      String deploymentId, Target target, PdDeploymentStatus outcome, String cause) {
    MoveRollback rollback = pendingRollbacks.remove(deploymentId);
    // A deployment whose database move SWITCHED and that then did not go live is rolled back
    // BEFORE anything is recorded (qits-2249): the move undone, the service started again on its
    // original spec and database. Only then is the row FAILED, saying so.
    boolean rolledBack = rollback != null && outcome != PdDeploymentStatus.ACTIVE;
    PdDeploymentStatus status = rolledBack ? PdDeploymentStatus.FAILED : outcome;
    String detail = rolledBack ? rollBack(rollback, cause) : cause;
    Finished finished =
        DbRetry.inNewTx(
            "Recording deployment " + deploymentId + " as " + status,
            () -> {
              PdDeployment deployment = deployments.findById(deploymentId);
              if (deployment == null) {
                return null; // environment torn down mid-deploy
              }
              deployment.status = status;
              deployment.detail = detail;
              deployment.finishedAt = Instant.now();
              // statement phase, so a lost connection is retriable — see the cutover bracket
              deployments.flush();
              return new Finished(
                  deployment.imageTag(),
                  deployment.commitSha,
                  deployment.runId,
                  deployment.causationId,
                  deployment.finishedAt);
            },
            CUTOVER_BUDGET);
    if (status != PdDeploymentStatus.ACTIVE) {
      LOG.warnf("Deployment %s ended %s: %s", deploymentId, status, firstLine(detail));
      if (finished != null) {
        announceFailed(deploymentId, target, status, detail, finished);
      }
    }
  }

  /**
   * The rollback of a deployment that failed after its database move SWITCHED (qits-2249, the
   * owner's ruling of 2026-11-14), in the order the ruling gives:
   *
   * <ol>
   *   <li>the moves undone — renamed back, or the kept source restored and the target dropped — and
   *       the claims switched back onto their sources ({@link DatabaseMoves#rollBack});
   *   <li>every service the moves stopped started again on its ORIGINAL spec and database: scaled
   *       back to the replicas it ran when its spec is untouched (nothing was applied, or the
   *       orchestrator reverted the update itself), or — when this deployment's spec is still on it
   *       — re-applied from its last {@code ACTIVE} deployment with the bindings the claims now
   *       render, the rename-cutover restore's machinery applied to the application itself;
   *   <li>the sentence the row is then recorded {@code FAILED} with.
   * </ol>
   *
   * A database that cannot be put back keeps its service stopped — its original spec names a source
   * that is not there — and that is said at ERROR, naming what failed. Neither that nor a service
   * that would not start again is the end of it (qits-2249): the moves stay {@code ROLLING_BACK},
   * saying what is owed, and every observation pass ({@link DatabaseMoves#settleInterrupted}) tries
   * again until the service runs on its source; the moves are {@code ABORTED} only then.
   */
  private String rollBack(MoveRollback rollback, String cause) {
    Plan plan = rollback.plan;
    DatabaseMoves.RolledBack database = undoDatabaseMoves(rollback, cause);
    if (!database.complete()) {
      LOG.errorf(
          "Deployment %s of %s failed after its database move switched (%s), and the rollback could"
              + " NOT put every database back yet, so the services it stopped stay stopped until a"
              + " later pass does: %s. Cause: %s",
          plan.deploymentId(),
          plan.applicationName(),
          rollback.description,
          database.summary(),
          firstLine(cause));
      return "[the deployment failed after its database move switched, and rolling it back is"
          + " INCOMPLETE — the services it stopped stay stopped, and every observation pass tries"
          + " the rollback again: "
          + database.summary()
          + "]\n"
          + cause;
    }
    List<String> services = new ArrayList<>();
    List<String> owed = new ArrayList<>();
    for (Map.Entry<String, Integer> stopped : database.stopped().entrySet()) {
      String service = stopped.getKey();
      int replicas = stopped.getValue();
      Start start;
      if (rollback.restored.contains(service)) {
        start = new Start(true, service + " restored from its last ACTIVE deployment");
      } else if (rollback.applied && service.equals(plan.wireAlias()) && rollback.spec != null) {
        start = restoreOwnService(rollback, service, replicas);
      } else {
        start = scaleBack(service, replicas);
      }
      services.add(start.sentence());
      if (!start.ok()) {
        owed.add(start.sentence());
      }
    }
    // The rows say what is still owed, so a pass — or a restart's — starts what did not start.
    databaseMoves.settleRollback(database.ids(), owed.isEmpty() ? null : String.join("; ", owed));
    String started =
        (services.isEmpty() ? "nothing was running to start again" : String.join("; ", services))
            + (owed.isEmpty() ? "" : " — what did not start is retried on every observation pass");
    LOG.warnf(
        "Deployment %s of %s failed after its database move switched and is rolled back: %s; %s."
            + " Cause: %s",
        plan.deploymentId(),
        plan.applicationName(),
        database.summary(),
        started,
        firstLine(cause));
    return "[rolled back: the deployment failed after its database move switched, so the move was"
        + " undone ("
        + database.summary()
        + ") and "
        + started
        + "]\n"
        + cause;
  }

  /** The database half of {@link #rollBack}, once: the rename restore runs it before its restore. */
  private DatabaseMoves.RolledBack undoDatabaseMoves(MoveRollback rollback, String cause) {
    if (rollback.database == null) {
      try {
        rollback.database = databaseMoves.rollBack(rollback.switched, firstLine(cause));
      } catch (RuntimeException e) {
        LOG.errorf(e, "The rollback of %s's database moves threw", rollback.plan.applicationName());
        rollback.database =
            new DatabaseMoves.RolledBack(false, "the rollback threw: " + e, Map.of(), List.of());
      }
    }
    return rollback.database;
  }

  /** Whether one stopped service runs again after a rollback, and the sentence that says so. */
  private record Start(boolean ok, String sentence) {}

  /** A service whose spec this deployment never left on it: back to the replicas it ran. */
  private Start scaleBack(String service, int replicas) {
    DeploymentDriver.ScaleResult scaled;
    try {
      scaled = driver.scale(service, replicas);
    } catch (RuntimeException e) {
      scaled = new DeploymentDriver.ScaleResult(DeploymentDriver.ScaleOutcome.REFUSED, e.toString());
    }
    if (!scaled.applied()) {
      LOG.errorf("Could not scale %s back to %d after a rollback: %s", service, replicas, scaled.detail());
      return new Start(false, service + " could NOT be scaled back to " + replicas + ": " + safe(scaled.detail()));
    }
    return new Start(true, service + " scaled back to " + replicas + " on its original spec");
  }

  /**
   * This deployment's own service, whose spec is the failed one: re-applied from the place's last
   * {@code ACTIVE} deployment — that row's image (on the host, no pull) with the bindings the claims
   * render now that they are back on their sources — then held to the replicas it ran. The shape,
   * order and policy are this deployment's spec, which is the same repository one release later, the
   * rename restore's trade ({@link #predecessorSpec}).
   */
  private Start restoreOwnService(MoveRollback rollback, String service, int replicas) {
    Restored restored =
        restoreLastActive(
            rollback.plan,
            rollback.spec,
            rollback.registryHost,
            service,
            java.util.OptionalInt.of(replicas));
    if (restored.previous() == null) {
      LOG.warnf(
          "%s has no ACTIVE deployment to restore after its rollback; it is only scaled back", service);
      Start scaled = scaleBack(service, replicas);
      return new Start(scaled.ok(), scaled.sentence() + " (no ACTIVE deployment to restore its spec from)");
    }
    if (!restored.applied()) {
      LOG.errorf(
          "%s could NOT be restored from its last ACTIVE deployment %s after a rollback: %s",
          service, restored.row(), restored.detail());
      return new Start(
          false,
          service
              + " could NOT be restored from its last ACTIVE deployment "
              + restored.row()
              + ": "
              + safe(restored.detail()));
    }
    return new Start(
        true,
        service
            + " restored from its last ACTIVE deployment "
            + restored.row()
            + " at "
            + replicas
            + (restored.converged() ? "" : ", though it has not converged yet: " + safe(restored.detail())));
  }

  /**
   * What {@link #restoreLastActive} did.
   *
   * @param previous the place's last {@code ACTIVE} deployment it restored from, or null when there
   *     is none (and nothing was applied)
   * @param applied whether the runtime took the restored spec
   * @param converged whether it then converged
   * @param detail the runtime's words when it refused or did not converge, else null
   */
  private record Restored(
      PdDeployment previous, boolean applied, boolean converged, String detail) {

    String version() {
      return previous == null ? null : previous.imageTag();
    }

    String row() {
      return previous == null ? null : previous.id + " (" + previous.imageTag() + ")";
    }
  }

  /**
   * Re-apply the place's last {@code ACTIVE} deployment over a failed one's service (qits-2249,
   * reused for the private edge by qits-2215): that row's image with the bindings the claims render
   * now, under the failed spec's shape, order and policy — the same repository one release later,
   * the rename restore's trade ({@link #predecessorSpec}). Then waits for convergence, and when
   * {@code replicas} is given holds the service at it. Never throws.
   */
  private Restored restoreLastActive(
      Plan plan,
      DeploymentDriver.ServiceSpec failed,
      String registryHost,
      String service,
      java.util.OptionalInt replicas) {
    PdDeployment previous =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    deployments
                        .listForPlaceNewestFirst(plan.applicationName(), plan.environmentId())
                        .stream()
                        .filter(row -> row.status == PdDeploymentStatus.ACTIVE)
                        .filter(row -> !row.id.equals(plan.deploymentId()))
                        .findFirst()
                        .orElse(null));
    if (previous == null || previous.imageTag() == null) {
      return new Restored(null, false, false, null);
    }
    String version = previous.imageTag();
    DeploymentDriver.ApplyResult restored;
    try {
      DeploymentDriver.ServiceSpec spec =
          new DeploymentDriver.ServiceSpec(
              failed.environmentId(),
              failed.environmentName(),
              failed.applicationId(),
              failed.applicationName(),
              previous.id,
              version,
              version,
              ContainerNames.of(plan.environmentName(), plan.applicationName(), previous.id),
              failed.wireAlias(),
              failed.networks(),
              ImageRefs.imageRef(registryHost, imageRepository, plan.image(), version),
              failed.healthPath(),
              failed.healthCmd(),
              failed.availableOnEnv(),
              failed.updateOrder(),
              failed.publishMode(),
              // The certificate as a deploy hands it (qits-3486): without it the update removed
              // the certificate secrets of a `tls: wildcard` service.
              withCertificate(
                  plan.applicationName(),
                  failed.wireAlias(),
                  failed.access(),
                  resourceProvisioning.recordedBindings(
                      plan.applicationName(), plan.environmentName())),
              failed.volumes(),
              failed.stopGracePeriod(),
              failed.shape(),
              failed.renamedFrom(),
              false,
              failed.exposure(),
              failed.variant(),
              // No image defaults: the restored version runs ITS image, which this deployment's
              // image_defaults: says nothing about.
              Map.of(),
              predecessorRouting(previous.id),
              // ...but the settings it inherits, which are today's, as every setting is.
              failed.inherited())
              // ...and the direct-access keys, with the ports taken from or held by it. Without
              // them the update removed a `tls: wildcard` service's certificate mount and labels,
              // handed qits-dns resolvers, and gave a yielded port back to the edge (qits-3260).
              .withAccess(failed.access());
      restored = driver.apply(spec);
    } catch (RuntimeException e) {
      restored = new DeploymentDriver.ApplyResult(DeploymentDriver.ApplyOutcome.REFUSED, e.toString());
    }
    if (restored.outcome() == DeploymentDriver.ApplyOutcome.REFUSED) {
      return new Restored(previous, false, false, restored.detail());
    }
    DeploymentDriver.Convergence converged = driver.awaitConverged(service, convergenceTimeout(plan));
    if (replicas.isPresent()) {
      // An update restates one replica; anything else the service ran is put back by a scale.
      java.util.OptionalInt desired = driver.desiredReplicas(service);
      if (desired.isEmpty() || desired.getAsInt() != replicas.getAsInt()) {
        DeploymentDriver.ScaleResult scaled = driver.scale(service, replicas.getAsInt());
        if (!scaled.applied()) {
          LOG.warnf(
              "Could not hold %s at %d after its restore: %s",
              service, replicas.getAsInt(), scaled.detail());
        }
      }
    }
    return new Restored(
        previous, true, converged.converged(), converged.converged() ? null : converged.detail());
  }

  /** {@link DeploymentDriver#undoTakeOver}, which never throws — and if it does, nothing. */
  private Optional<DeploymentDriver.TakeOverUndo> undoTakeOver(DeploymentDriver.ServiceSpec spec) {
    try {
      return driver.undoTakeOver(spec);
    } catch (RuntimeException e) {
      LOG.errorf(e, "Undoing the take-over of %s threw", spec.applicationName());
      return Optional.of(
          new DeploymentDriver.TakeOverUndo("the take-over could NOT be undone: " + e, Set.of()));
    }
  }

  /**
   * A taker whose deployment failed after it took ports over (qits-3259), once the take-over is
   * undone: its last {@code ACTIVE} deployment is put back, without the ports it gave back and
   * without taking them again, so the record's {@code ACTIVE} row is what serves. With no {@code
   * ACTIVE} deployment it stays as the undo left it — removed when this deployment created it.
   * Returns the sentence the row is failed with.
   */
  private String restoreTaker(
      Plan plan,
      DeploymentDriver.ServiceSpec failed,
      DeploymentDriver.TakeOverUndo undone,
      String registryHost,
      String service,
      String cause) {
    Set<String> given = undone.ports();
    DeclaredShape shape = failed.shape();
    if (shape != null && !shape.publishes().isEmpty()) {
      List<String> kept = new ArrayList<>();
      for (String publish : shape.publishes()) {
        if (!given.contains(PublishOwners.portKey(publish))) {
          kept.add(publish);
        }
      }
      shape =
          new DeclaredShape(
              shape.binds(),
              List.copyOf(kept),
              shape.aliases(),
              shape.capAdd(),
              shape.sysctls(),
              shape.replicas(),
              shape.memory());
    }
    Set<String> yielded = new HashSet<>(failed.access().yieldedPorts());
    yielded.addAll(given);
    DeploymentDriver.ServiceSpec without =
        failed
            .withShape(shape)
            .withAccess(failed.access().withTakesOverPublishesFrom(null).withYieldedPorts(yielded));
    Restored restored =
        restoreLastActive(plan, without, registryHost, service, java.util.OptionalInt.empty());
    String head = "[take-over undone: " + undone.sentence();
    if (restored.previous() == null) {
      LOG.errorf(
          "%s %s failed after its take-over and has no ACTIVE version to restore",
          plan.applicationName(), plan.version());
      return head + "; no ACTIVE version of " + plan.applicationName() + " to restore]\n" + cause;
    }
    if (!restored.applied()) {
      LOG.errorf(
          "%s %s failed after its take-over, and restoring %s was refused: %s",
          plan.applicationName(), plan.version(), restored.row(), safe(restored.detail()));
      return head
          + "; restoring its last ACTIVE deployment "
          + restored.row()
          + " was refused: "
          + safe(restored.detail())
          + "]\n"
          + cause;
    }
    LOG.errorf(
        "%s %s failed after its take-over; %s restored",
        plan.applicationName(), plan.version(), restored.row());
    edgeRoutes.rebuildQuietly();
    return head
        + "; its last ACTIVE deployment "
        + restored.row()
        + " was restored"
        + (restored.converged() ? "" : ", though it has not converged yet: " + safe(restored.detail()))
        + "]\n"
        + cause;
  }

  /**
   * Whether {@code plan} deploys a resolver ({@code resolver-applications}, qits-dns): the
   * applications the recreate rollback covers.
   */
  private boolean isResolver(Plan plan) {
    String application = plan.applicationName();
    return application != null
        && resolverApplications != null
        && resolverApplications.orElse(List.of()).stream()
            .anyMatch(listed -> listed != null && listed.strip().equals(application));
  }

  /**
   * <b>The resolver's recreate rollback</b> (epic qits-2174, task qits-2215; qits-dns since
   * qits-3261). A recreate — the driver's {@code service rm} and create, for drift in networks,
   * resolvers or exposure — leaves swarm nothing to roll back to, so a resolver that does not
   * converge healthy within {@link #convergenceTimeout} would leave every private service with a
   * dead first resolver. The deployer puts the place's last {@code ACTIVE} version back instead
   * ({@link #restoreLastActive}, the qits-2249 machinery) and the new deployment is recorded {@code
   * FAILED}, saying so. Returns the sentence the row is failed with.
   *
   * <p>Only the applications in {@code qits.deployments.swarm.private-edge.resolver-applications}.
   * An update that swarm itself rolled back never gets here: it converges {@code ROLLED_BACK}, and
   * the update path's {@code --update-failure-action rollback} is what reverted it.
   */
  private String rollBackResolver(
      Plan plan, DeploymentDriver.ServiceSpec failed, String registryHost, String service, String cause) {
    Restored restored =
        restoreLastActive(plan, failed, registryHost, service, java.util.OptionalInt.empty());
    if (restored.previous() == null) {
      LOG.errorf(
          "%s %s failed its health check and there is no ACTIVE version to roll back to: %s",
          plan.applicationName(), plan.version(), firstLine(cause));
      return "[the resolver failed its health check and there is no ACTIVE version to roll back"
          + " to]\n"
          + cause;
    }
    if (!restored.applied()) {
      LOG.errorf(
          "%s %s failed its health check, and rolling back to %s was refused: %s",
          plan.applicationName(), plan.version(), restored.version(), safe(restored.detail()));
      return "[the resolver failed its health check, and rolling back to "
          + restored.row()
          + " was refused: "
          + safe(restored.detail())
          + "]\n"
          + cause;
    }
    LOG.errorf(
        "%s %s failed its health check; rolled back to %s",
        plan.applicationName(), plan.version(), restored.version());
    // The restored version's labels are on the service again: the route tables follow them.
    edgeRoutes.rebuildQuietly();
    // ...and its egress grants are the ones in force again (qits-2523).
    egressGrants.afterDeploy();
    return "[rolled back: "
        + plan.applicationName()
        + " "
        + plan.version()
        + " failed its health check, so its last ACTIVE deployment "
        + restored.row()
        + " was recreated"
        + (restored.converged() ? "" : ", though it has not converged yet: " + safe(restored.detail()))
        + "]\n"
        + cause;
  }

  /** What the outcome bracket carries out — the row's own values, for the announcement. */
  private record Finished(
      String version, String commitSha, String runId, UUID cause, Instant finishedAt) {}

  /**
   * The four announcements, each called after the transaction that made its statement true.
   *
   * <p><b>They are wrapped, every one of them, and that is the rule rather than caution.</b> An
   * announcement is a statement about a deployment, never part of it: a bus that is unreachable, a
   * serializer that refuses a value, an implementation with a bug must all cost the log line below
   * and nothing else. The port already says an implementation must not throw; this is what makes a
   * broken one survivable.
   *
   * <p>Every announcer is offered the event — {@code Instance} is a set, usually of one and validly
   * of none — and one that throws does not stop the next.
   */
  private void announceQueued(Queued row, Release release) {
    announce(
        row.deploymentId(),
        announcer ->
            announcer.onQueued(
                new DeploymentQueued(
                    row.deploymentId(),
                    row.target().applicationName(),
                    row.target().environmentId(),
                    row.target().environmentName(),
                    release.version(),
                    release.commitSha(),
                    release.runId(),
                    row.queuedAt())
                    .withProjectId(projectSlugs.ofApplication(row.target().applicationName())),
                release.causationId()));
  }

  private void announceStarted(Plan plan) {
    announce(
        plan.deploymentId(),
        announcer ->
            announcer.onStarted(
                new DeploymentStarted(
                    plan.deploymentId(),
                    plan.applicationName(),
                    plan.environmentId(),
                    plan.environmentName(),
                    plan.version(),
                    plan.commitSha(),
                    plan.runId(),
                    plan.startedAt())
                    .withProjectId(projectSlugs.ofApplication(plan.applicationName())),
                plan.cause()));
  }

  private void announceActive(Plan plan, String containerName, Instant finishedAt) {
    announce(
        plan.deploymentId(),
        announcer ->
            announcer.onActive(
                new DeploymentActive(
                    plan.deploymentId(),
                    plan.applicationName(),
                    plan.environmentId(),
                    plan.environmentName(),
                    plan.version(),
                    plan.commitSha(),
                    plan.runId(),
                    containerName,
                    finishedAt,
                    plan.browserHost(),
                    plan.apiDocsPath(),
                    plan.navigation(),
                    plan.endpoints(),
                    plan.exposure().wire(),
                    plan.variant())
                    .withProjectId(projectSlugs.ofApplication(plan.applicationName()))
                    .withAccess(plan.access().ingressWire(), plan.access().publicNameWire()),
                plan.cause()));
  }

  /**
   * The {@code renamed_from} predecessor's routes, withdrawn: a {@code DeploymentActive} in the
   * predecessor's name carrying an explicitly EMPTY endpoint snapshot, which the edge reads as
   * removal.
   *
   * <p><b>Nothing else would ever say it.</b> A rename is a new application to every keyed thing
   * here, so the predecessor never deploys again and its last snapshot is never replaced — and the
   * edge rebuilds its table by replaying the stream from epoch, so a route cleaned up by hand comes
   * straight back on the next restart. Left alone, the edge keeps serving the predecessor's paths
   * and refuses the successor's own frame as a conflict with them, for good.
   *
   * <p><b>It precedes the successor's frame, and the order is the fix.</b> The successor declares
   * the paths and host the predecessor held, so until the predecessor is retired those are a
   * conflict; and log order is exactly what a from-epoch replay walks, so the retirement has to sit
   * before the frame it unblocks every time the log is read, not just this once.
   *
   * <p><b>Every field that could claim something is empty or null, each for a reason.</b> No
   * {@code version}: qits-projects skips a versionless {@code DeploymentActive}, so no release is
   * finalized for an application that was not deployed. No {@code browserHost} and no {@code
   * apiDocsPath}: a host with no endpoints is refused by the edge, and a refused frame would poison
   * the very removal it carries. No commit, run or container, because none of them is the
   * predecessor's. The {@code deploymentId} is the successor's, for traceability only, and so is
   * the cause — the retirement is a consequence of this deployment and says so.
   *
   * <p><b>It is sent on every cutover, not once.</b> It is idempotent — removing routes that are
   * already gone is a no-op — so repeating it costs a frame, and it heals the rare case where an
   * outbox fallback published it after the successor's frame: the next cutover puts it back in
   * front. {@link #announceAdopted} deliberately does not send it: an adoption re-announces the
   * snapshot a row recorded and claims nothing that row's own deployment did not, and the next
   * cutover sends the retirement anyway.
   */
  private void announceRetired(Plan plan, Instant finishedAt) {
    announceRetired(
        plan.deploymentId(),
        plan.renamedFrom(),
        plan.environmentId(),
        plan.environmentName(),
        finishedAt,
        plan.cause(),
        PdNetworks.alias(plan.environmentName(), plan.renamedFrom()));
  }

  /**
   * The empty snapshot itself, for any retired application — the rename's predecessor above, and
   * an operator's successor-less retirement ({@link #retire}), which names the retired
   * application's own newest row and no cause: nothing on the bus asked for it, a person did.
   *
   * <p>{@code serviceName} is the retired service, still live when this is sent, and its exposure
   * is what the frame carries — the last class it was served as — or {@code public} when the
   * runtime cannot say. The snapshot is empty either way, so whichever edge reads it withdraws.
   */
  private void announceRetired(
      String deploymentId,
      String applicationName,
      String environmentId,
      String environmentName,
      Instant finishedAt,
      UUID cause,
      String serviceName) {
    String exposure = liveExposure(serviceName).wire();
    announce(
        deploymentId,
        announcer ->
            announcer.onActive(
                new DeploymentActive(
                    deploymentId,
                    applicationName,
                    environmentId,
                    environmentName,
                    null,
                    null,
                    null,
                    null,
                    finishedAt,
                    null,
                    null,
                    List.of(),
                    List.of(),
                    exposure,
                    null)
                    .withProjectId(projectSlugs.ofApplication(applicationName)),
                cause));
  }

  private void announceFailed(
      String deploymentId,
      Target target,
      PdDeploymentStatus status,
      String detail,
      Finished finished) {
    announce(
        deploymentId,
        announcer ->
            announcer.onFailed(
                new DeploymentFailed(
                    deploymentId,
                    target.applicationName(),
                    target.environmentId(),
                    target.environmentName(),
                    finished.version(),
                    finished.commitSha(),
                    finished.runId(),
                    status.name(),
                    detail,
                    finished.finishedAt(),
                    target.variant())
                    .withProjectId(projectSlugs.ofApplication(target.applicationName())),
                finished.cause()));
  }

  /** See {@link #announceQueued} for why every one of these is wrapped. */
  private void announce(String deploymentId, Consumer<DeployAnnouncer> announcement) {
    for (DeployAnnouncer announcer : announcers) {
      try {
        announcement.accept(announcer);
      } catch (RuntimeException e) {
        LOG.warnf(e, "Announcing deployment %s failed", deploymentId);
      }
    }
  }

  /** An environment's deployments across all its applications, newest-first. */
  public List<PdDeployment> deploymentsFor(String environmentId) {
    return deployments.listByEnvironmentNewestFirst(environmentId);
  }

  /**
   * A deployment request together with the deployment it handed off to, or {@code null} where there
   * is none.
   *
   * <p><b>Null is a real answer and is the whole reason this pair exists as a type.</b> A request
   * the gate refused queued nothing, so it points at no row; so does one whose deployment an
   * environment teardown has since forgotten. Both are "asked for, and nothing ran", which is
   * exactly what the request table exists to be able to say — and neither is an error the reader has
   * to be protected from.
   */
  public record RequestWithDeployment(PdDeploymentRequest request, PdDeployment deployment) {}

  /**
   * An environment's deployment REQUESTS, newest-first — what was asked for here, whatever the gate
   * said and whatever became of it.
   *
   * <p>It is the listing beside {@link #deploymentsFor}, and it is a separate question rather than a
   * richer answer to that one: a request the gate refused produced no deployment at all, so it is
   * invisible in the deployment listing by construction. {@code applicationName} narrows it to one
   * service and is optional — a null asks about the whole tier.
   */
  public List<RequestWithDeployment> deploymentRequestsFor(
      String environmentId, String applicationName) {
    return withDeployments(
        applicationName == null || applicationName.isBlank()
            ? requests.listByEnvironmentNewestFirst(environmentId)
            : requests.listByEnvironmentAndApplicationNewestFirst(environmentId, applicationName));
  }

  /**
   * One PROJECT's deployment requests: <b>every one still moving, and the ten most recent that are
   * not</b>, merged back into one newest-first list.
   *
   * <p>The cap is here and not on the client, and that is the decision worth carrying. A project
   * that has been releasing for a year has thousands of settled requests and a reader has never once
   * wanted them; what a project screen is for is "what is happening right now, and what happened
   * last". So the pending half is complete — a release the platform has not finished with must never
   * be the one the cap dropped — and the completed half is the ten newest. A client asked to do this
   * would be one that downloads the year and throws it away.
   *
   * <p>{@link RequestLifecycle} is what decides which half a row is in, and the deployments it needs
   * are batch-loaded rather than fetched per row.
   *
   * <p>An unknown project answers with an empty list. This component holds no project rows — see
   * {@code PdDeploymentRequestRepository.listByProjectNewestFirst} — but the project may be asked
   * for by its UUID or its slug, and rows stored under either are found (qits-3081, through {@link
   * ProjectSlugs#formsOf}).
   */
  public List<RequestWithDeployment> projectDeploymentRequests(String projectId) {
    List<RequestWithDeployment> joined =
        withDeployments(requests.listByProjectNewestFirst(projectSlugs.formsOf(projectId)));
    List<RequestWithDeployment> answer = new ArrayList<>();
    int completed = 0;
    for (RequestWithDeployment entry : joined) {
      if (RequestLifecycle.isPending(entry.request(), entry.deployment())) {
        answer.add(entry);
      } else if (completed < PROJECT_COMPLETED_LIMIT) {
        completed++;
        answer.add(entry);
      }
    }
    // The source list is already `seq desc` and both halves are taken from it in order, so appending
    // preserves that ordering — no re-sort, and no second definition of "newest".
    return List.copyOf(answer);
  }

  /**
   * Every request written for one released version of one repository, newest-first.
   *
   * <p>It is the edge a release page follows the other way: qits-projects holds a released version
   * and a repository and wants to know what this platform did with it. The pair is {@code (repoId,
   * version)} because that is what the far side has — the application name may be the repository's
   * or the spec's {@code application:} override, and only this table knows which.
   *
   * <p>Empty is a real and common answer: a library or an SPA releases a version that deploys
   * nothing at all, and there is no request row for it anywhere.
   *
   * <p><b>A release's variants are left out</b> (qits-1976). The far side reads this listing as the
   * release's OWN deployment and takes its newest row, so a variant that deployed after the main
   * application, or failed, would decide the release's verdict. A variant's requests stay on every
   * other listing — its application's, its tier's and its project's.
   *
   * <p><b>…unless the caller asks for them</b> ({@code includeVariants}, qits-2296). A reader
   * deciding whether a WHOLE release is done — qits-projects' FINALIZED — has to see a variant that
   * failed, and has to know variants are coming at all: the main application deploys to {@code
   * ACTIVE} before its variants are queued. The main rows name the declared variants ({@code
   * variants} on the wire) and this listing, opted into, carries the variant rows beside them, so
   * that reader waits until each declared name has a terminal row. Opt-in, so the default answer is
   * exactly the qits-1976 one and a reader taking "the newest row" is not handed a variant's.
   *
   * @param includeVariants true to list the variants' rows too, interleaved newest-first by {@code
   *     seq} with the main application's; false for the main application's rows alone
   */
  public List<RequestWithDeployment> deploymentRequestsByRelease(
      String repoId, String version, boolean includeVariants) {
    return withDeployments(
        includeVariants
            ? requests.listByRepoAndVersionNewestFirst(repoId, version)
            : requests.listMainByRepoAndVersionNewestFirst(repoId, version));
  }

  /**
   * <b>Approve a HELD deployment request</b> (qits-2268) — {@code POST
   * /deployment-requests/{id}/approve}. The release asked to be held ({@link #gate}), so its request
   * sits {@code UNMET} with no deployment; this is the person's answer.
   *
   * <p><b>Refused, before anything is written</b>: an unknown id ({@link NotFoundException}); a
   * request that is not held — no hold asked, a gate that is {@code MET}, or one that has already
   * settled — and a version that is no longer the application's newest ({@link ReleaseTips#isTip}),
   * since approving it would be a rollback ({@link ConflictException}). A spec that cannot be read
   * is a {@link BadGatewayException}.
   *
   * <p><b>Then ONE transaction</b>, re-checking the hold under a row lock so two approvals cannot
   * both pass: the gate {@code MET} with {@code approved by <actor>}, {@code approved_by} and {@code
   * approved_at}, and the {@code QUEUED} deployment written and pointed at through {@link #handOff}
   * — exactly the rows {@link #queue} writes on {@code MET}. After the commit the deployment is
   * announced {@code DeploymentQueued} and handed to the deploy worker, which runs it like any
   * other ({@link #executeQueued}).
   *
   * <p><b>The {@link Target} is rebuilt here from the spec at the released tag</b>, because the
   * hold may have outlived the process that wrote it — a held request waits for a person, and this
   * component replaces itself on every release of its own. The spec read is name-addressed through
   * the acceptance ledger ({@link DatabaseMoves#named}), the database-move door's arrangement, and
   * nothing is registered: the release already registered when it was held.
   *
   * @param actor the caller's principal name; null reads as {@code an operator}
   * @return the approved request, with the deployment it now points at
   */
  public RequestWithDeployment approve(String id, String actor) {
    String who = actor == null || actor.isBlank() ? "an operator" : actor;
    PdDeploymentRequest held =
        QuarkusTransaction.requiringNew()
            .call(() -> requests.findByIdOptional(id))
            .orElseThrow(() -> new NotFoundException("No deployment request " + id));
    requireHeld(held, "approve");
    if (!tips.isTip(held.applicationName, held.version)) {
      throw new ConflictException(
          held.applicationName
              + "@"
              + held.version
              + " is no longer the newest release of "
              + held.applicationName
              + ", so approving it would be a rollback");
    }
    Approval approval = approvalOf(held);
    Instant now = Instant.now();
    Queued row =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  PdDeploymentRequest request =
                      requests.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  requireHeld(request, "approve");
                  request.qualityGate = PdQualityGate.MET;
                  request.gateDetail = "approved by " + who;
                  request.gateSettledAt = now;
                  request.approvedBy = who;
                  request.approvedAt = now;
                  return handOff(request, approval.release(), approval.target());
                });
    LOG.infof(
        "%s approved the held deployment request %s of %s@%s for %s; deployment %s is queued",
        who,
        id,
        held.applicationName,
        held.version,
        approval.target().environmentName(),
        row.deploymentId());
    announceQueued(row, approval.release());
    // Read back BEFORE the worker has it, so the answer is the state this door wrote — QUEUED —
    // rather than whatever the worker has reached by the time the response is mapped.
    RequestWithDeployment approved =
        QuarkusTransaction.requiringNew()
            .call(() -> withDeployments(List.of(requests.findById(id))).get(0));
    worker.submit(
        () -> executeQueued(row, approval.release().version(), approval.release().commitSha()));
    holdIssues.nudge();
    return approved;
  }

  /** The release and the place an approval deploys — see {@link #approve}. */
  private record Approval(Release release, Target target) {}

  /**
   * <b>Decline a HELD deployment request</b> (qits-2271) — {@code POST
   * /deployment-requests/{id}/decline}. The other answer to a hold: the release must not ship.
   *
   * <p><b>Refused, before anything is written</b>: an unknown id ({@link NotFoundException}); a
   * request that is not held or has already settled ({@link ConflictException}, the same {@link
   * #requireHeld} as {@link #approve}); and a release request any of whose deployment requests a
   * person already APPROVED — part of the release has shipped, so it can no longer end as not
   * shipped ({@link ConflictException}). <b>There is no tip check</b>: declining a held request a
   * newer release overtook is exactly how such a request gets cleared.
   *
   * <p><b>Then ONE transaction under row locks</b>: this request and every other still-held one of
   * the same {@code release_request_qualified_id} — the release's other applications and tiers —
   * settle {@code UNMET} with {@code gate_settled_at}, {@code declined_by}, {@code declined_at} and
   * {@code declined by <actor>[: <note>]}. Nothing is queued and nothing deploys. {@code
   * approved_*} is never written: {@code findApproved} reads it as a yes, and a re-announced
   * declined version must stay held. After the commit, one {@code DeploymentRequestDeclined} is
   * announced per settled row.
   *
   * @param actor the caller's principal name; null reads as {@code an operator}
   * @param note the decliner's free text; blank reads as none
   * @return the declined request, which has no deployment
   */
  public RequestWithDeployment decline(String id, String actor, String note) {
    String who = actor == null || actor.isBlank() ? "an operator" : actor;
    String said = note == null || note.isBlank() ? null : note.strip();
    PdDeploymentRequest held =
        QuarkusTransaction.requiringNew()
            .call(() -> requests.findByIdOptional(id))
            .orElseThrow(() -> new NotFoundException("No deployment request " + id));
    requireHeld(held, "decline");
    Instant now = Instant.now();
    String detail = "declined by " + who + (said == null ? "" : ": " + said);
    List<Declined> declined =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  PdDeploymentRequest request =
                      requests.findById(id, LockModeType.PESSIMISTIC_WRITE);
                  requireHeld(request, "decline");
                  List<PdDeploymentRequest> settle = new ArrayList<>();
                  settle.add(request);
                  if (request.releaseRequestQualifiedId != null) {
                    for (PdDeploymentRequest sibling :
                        requests.listByReleaseRequestLocked(request.releaseRequestQualifiedId)) {
                      if (sibling.approvedAt != null) {
                        throw new ConflictException(
                            "The release request "
                                + request.releaseRequestQualifiedId
                                + " cannot be declined: its deployment request "
                                + sibling.id
                                + " ("
                                + sibling.applicationName
                                + "@"
                                + sibling.version
                                + ") was already approved by "
                                + sibling.approvedBy);
                      }
                      if (!sibling.id.equals(request.id)
                          && sibling.deployHold
                          && sibling.gateSettledAt == null
                          && sibling.qualityGate != PdQualityGate.MET) {
                        settle.add(sibling);
                      }
                    }
                  }
                  List<Declined> events = new ArrayList<>();
                  for (PdDeploymentRequest row : settle) {
                    row.qualityGate = PdQualityGate.UNMET;
                    row.gateDetail = detail;
                    row.gateSettledAt = now;
                    row.declinedBy = who;
                    row.declinedAt = now;
                    events.add(
                        new Declined(
                            new DeploymentRequestDeclined(
                                row.id,
                                row.releaseRequestQualifiedId,
                                row.applicationName,
                                environmentNameOf(row.environmentId),
                                row.version,
                                who,
                                said,
                                now),
                            row.causationId));
                  }
                  return events;
                });
    LOG.infof(
        "%s declined the held deployment request %s of %s@%s%s; %d request(s) settled, nothing"
            + " queued",
        who,
        id,
        held.applicationName,
        held.version,
        held.releaseRequestQualifiedId == null ? "" : " (" + held.releaseRequestQualifiedId + ")",
        declined.size());
    for (Declined row : declined) {
      announce(
          row.event().deploymentRequestId(),
          announcer ->
              announcer.onDeclined(
                  row.event().withProjectId(projectSlugs.ofApplication(row.event().appName())),
                  row.cause()));
    }
    holdIssues.nudge();
    return QuarkusTransaction.requiringNew()
        .call(() -> withDeployments(List.of(requests.findById(id))).get(0));
  }

  /**
   * One settled row's announcement, carried out of the transaction. The cause is the row's own
   * {@code causation_id} — the {@code SoftwareRelease} that wrote the held request — so the decline
   * hangs off the release it answers in the event log.
   */
  private record Declined(DeploymentRequestDeclined event, UUID cause) {}

  /**
   * The tier's name as the event carries it, or its id when the tier is gone — a held request can
   * outlive the tier it was written for, and a decline must still be able to clear it. Read off
   * the listing rather than {@code require}, whose 404 would mark the decline's transaction
   * rollback-only on its way past.
   */
  private String environmentNameOf(String environmentId) {
    if (environmentId == null) {
      return null;
    }
    return environments.list().stream()
        .filter(environment -> environmentId.equals(environment.id))
        .map(environment -> environment.name)
        .findFirst()
        .orElse(environmentId);
  }

  /** The 409 of a request that is not waiting for a person's answer — see {@link #approve}. */
  private static void requireHeld(PdDeploymentRequest request, String verb) {
    if (!request.deployHold) {
      throw new ConflictException(
          "The deployment request "
              + request.id
              + " was not held, so there is nothing to "
              + verb);
    }
    if (request.qualityGate == PdQualityGate.MET || request.gateSettledAt != null) {
      throw new ConflictException(
          "The deployment request "
              + request.id
              + " is not waiting for a person's answer: its gate already settled ("
              + request.qualityGate
              + (request.gateDetail == null ? "" : ", " + request.gateDetail)
              + ")");
    }
  }

  /**
   * The release a held request asked for and the one place it deploys, rebuilt from the spec at the
   * released tag — the request row records the version, the tier, the repository id and the
   * variant, and the spec says everything else, exactly as it did when the release was held.
   */
  private Approval approvalOf(PdDeploymentRequest held) {
    if (held.repoId == null) {
      throw new ConflictException(
          "The deployment request " + held.id + " names no repository to read the spec of");
    }
    PdEnvironment environment;
    try {
      environment = environments.require(held.environmentId);
    } catch (NotFoundException gone) {
      throw new ConflictException(
          "The deployment request " + held.id + " names a tier that no longer exists");
    }
    PdOwedRelease named =
        QuarkusTransaction.requiringNew().call(() -> databaseMoves.named(held, held.version));
    RepositoryRef repository =
        new RepositoryRef(
            held.repoId,
            held.projectId != null ? held.projectId : named == null ? null : named.projectId,
            held.repoName != null ? held.repoName : named == null ? null : named.repoName);
    String application = held.applicationName;
    SpecSource.SpecRead read;
    DeploymentSpec spec;
    String defaultImage = null;
    String heldMainApplication = null;
    try {
      read = specs.read(repository, SpecSource.tagRev(held.version));
      spec = read.spec();
      if (held.variant != null) {
        DeploymentSpec main = spec;
        String released = PackageNames.applicationOf(held.packageName);
        String mainApplication = applicationName(released != null ? released : application, main);
        defaultImage = main.image() != null ? main.image() : mainApplication;
        String path = SpecSource.variantPath(held.variant);
        spec = specs.read(repository, SpecSource.tagRev(held.version), path).spec();
        // The variant rules again, the owned-volume one above all (qits-2784): an approval deploys
        // what the release would have, and nothing it would have refused.
        DeploymentSpecParser.checkVariant(
            spec, held.variant, mainApplication, path + " of " + mainApplication + "@" + held.version);
        spec = spec.variantOf(mainApplication);
        heldMainApplication = mainApplication;
      } else if (read.declared() && !spec.variants().isEmpty() && !spec.imageDefaults().isEmpty()) {
        // What its variants inherit is kept, as the release would have (qits-3437).
        spec = keepingInherited(spec, readRelease(repository, held.version).variants());
      }
    } catch (RuntimeException unreadable) {
      throw new BadGatewayException(
          "could not read the spec of "
              + application
              + "@"
              + held.version
              + " to deploy it: "
              + unreadable.getMessage(),
          unreadable);
    }
    // The repository binding and the guarded volumes again (qits-3259): an approval deploys only
    // what the release itself would have, and the binding may have moved while it was held.
    try {
      checkRepositoryBinding(
          application,
          heldMainApplication,
          spec.volumes(),
          repository,
          SpecSource.SPEC_PATH + " of " + application + "@" + held.version);
    } catch (SpecException refused) {
      throw new ConflictException(
          "The deployment request " + held.id + " cannot be approved: " + refused.getMessage());
    }
    String healthPath = resolveHealthPath(application, spec, findService(application));
    Target target =
        targetIn(
            environment,
            application,
            spec,
            healthPath,
            ResourceProvisioning.resolve(application, spec.resources()),
            held.variant,
            defaultImage);
    Release release =
        new Release(
            named != null && held.version.equals(named.version) ? named.runId : null,
            repository,
            application,
            held.version,
            read.commitSha(),
            held.packageName,
            held.priority,
            new DeployHold(true, held.releaseRequestQualifiedId),
            held.causationId);
    return new Approval(release, target);
  }

  /** One request by its own id, with the deployment it produced. Empty for an id nothing wrote. */
  public Optional<RequestWithDeployment> deploymentRequestById(String id) {
    return requests
        .findByIdOptional(id)
        .map(request -> withDeployments(List.of(request)).get(0));
  }

  /**
   * The request → deployment join, in one extra query for the whole listing.
   *
   * <p>Plain request-thread Panache, like every other read on this surface: no worker hop and no
   * transaction bracket. Those exist for the reads the deploy worker makes, where there is no
   * request context to open a session in; a REST read already has one, and the patience it needs is
   * {@code PdReadPatience}'s, one layer up in the controller.
   */
  private List<RequestWithDeployment> withDeployments(List<PdDeploymentRequest> rows) {
    Set<String> ids = new HashSet<>();
    for (PdDeploymentRequest request : rows) {
      if (request.deploymentId != null) {
        ids.add(request.deploymentId);
      }
    }
    Map<String, PdDeployment> byId = new HashMap<>();
    for (PdDeployment deployment : deployments.listByIds(ids)) {
      byId.put(deployment.id, deployment);
    }
    return rows.stream()
        .map(
            request ->
                new RequestWithDeployment(
                    request, request.deploymentId == null ? null : byId.get(request.deploymentId)))
        .toList();
  }

  /** Drop this environment's recorded deployments — the first step of a teardown. */
  public void forgetEnvironment(String environmentId) {
    QuarkusTransaction.requiringNew()
        .run(() -> deployments.delete("environmentId = ?1", environmentId));
  }

  private static boolean isDeployableName(String applicationName) {
    try {
      PdIdentifiers.requireName(applicationName, "application name");
      return true;
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static String safe(String detail) {
    return detail == null ? "" : detail;
  }

  private static String firstLine(String output) {
    if (output == null || output.isBlank()) {
      return "(no detail)";
    }
    String trimmed = output.strip();
    int newline = trimmed.indexOf('\n');
    return newline < 0 ? trimmed : trimmed.substring(0, newline);
  }

  /** Run {@code task} on the deploy worker, behind whatever is queued (qits-2209). */
  void enqueue(Runnable task) {
    worker.submit(task);
  }

  /**
   * Test hook: waits for the work queued at this moment to drain. Public because the whole of an
   * event runs on the worker — registration included — so a suite that asserts "nothing was
   * registered" has to be able to wait for the worker rather than for a row that never appears.
   */
  public void awaitIdle() throws Exception {
    worker.submit(() -> {}).get();
  }
}
