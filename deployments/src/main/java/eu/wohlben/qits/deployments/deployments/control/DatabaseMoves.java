package eu.wohlben.qits.deployments.deployments.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.control.SpecSource.DeploymentSpec.ResourceSpec;
import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMove;
import eu.wohlben.qits.deployments.deployments.entity.PdDatabaseMoveState;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdOwedRelease;
import eu.wohlben.qits.deployments.deployments.entity.PdResource;
import eu.wohlben.qits.deployments.deployments.persistence.PdDatabaseMoveRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdOwedReleaseRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdResourceRepository;
import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.control.PdIdentifiers;
import eu.wohlben.qits.deployments.environments.control.PdNetworks;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import eu.wohlben.qits.deployments.environments.error.BadGatewayException;
import eu.wohlben.qits.deployments.environments.error.BadRequestException;
import eu.wohlben.qits.deployments.environments.error.ConflictException;
import eu.wohlben.qits.deployments.environments.error.NotFoundException;
import eu.wohlben.qits.id.Ids;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Moving a postgres claim from one (server, database) to another (qits-2175) — between the two
 * servers, between two names on one server, or both — with the data, verified, and with nobody on the
 * host.
 *
 * <p><b>Why it exists: a changed target used to be an EMPTY database, silently.</b> {@link
 * ResourceProvisioning} finds a claim by (application, tier, resource NAME), so when the database a
 * deployment resolves changed — a {@code resources:} pin edited or removed, an application renamed
 * through {@code renamed_from} so the convention name followed — it reused the stored password,
 * created a new role and an empty database under the new name, rewrote the row, and started the
 * service green on nothing. The old database stayed behind, orphaned. A changed SERVER (an {@code
 * exposure:} that became {@code private}) has the same shape one column over. Neither is a provisioning
 * question: both are this class's, and both run before provisioning in the same deployment.
 *
 * <p><b>When — {@link #beforeProvisioning}.</b> For each declared {@code postgresql} resource the
 * CLAIM is the application's own claim for that resource name, or — on a {@code renamed_from} deploy
 * with no claim of its own — the predecessor's claim for the same name. The TARGET is the rule's
 * server ({@link DatabaseServer#forExposure}) and the database {@code resolve()} answers. No claim:
 * provisioning as before — unless the database exists, unclaimed, on the OTHER server (an older boot
 * left it there), which is adopted where it lives and moved like any claim (qits-3244, {@link
 * #adoptable}). The same (server, database): as before, no move. Anything else: a move.
 *
 * <p><b>How — the five steps, each recorded durably in {@code pd_database_move}.</b>
 *
 * <ol>
 *   <li><b>Stop.</b> The service holding the claim is scaled to zero ({@link DeploymentDriver#scale})
 *       and waited for until no task of it is left running; the source is closed to new connections
 *       and the rest are terminated.
 *   <li><b>Extract and ingest, streamed</b> ({@link #streamCopy}, qits-2808, the default): ONE
 *       transient container on BOTH servers' networks counts every table of the source, makes the
 *       target role with the claim's stored password (the service's credential does not change) and
 *       the target database owned by it, pipes {@code pg_dump -Fc} into {@code pg_restore --no-owner
 *       --role=<role>}, and counts the target. No volume. With {@value #STREAM_KEY} {@code false},
 *       the volume copy of qits-2175 ({@link #copy}): an <b>extract</b> container on the SOURCE
 *       network only dumps into a fresh volume {@code qits-dbmove-<id>} with the manifest beside it,
 *       and an <b>ingest</b> container on the TARGET network only restores from it.
 *   <li><b>Compare.</b> The same tables and the same count in each, or the move ABORTS: the target is
 *       dropped, the source re-opened, the service scaled back up on data nothing touched, and the
 *       deployment fails naming the first table that differed.
 *   <li><b>Switch.</b> The claim takes the target (password unchanged); the source is renamed {@code
 *       <database>_moved_<yyyyMMddHHmm>}, still closed; the volume goes; {@code drop_after} is now plus
 *       {@code qits.deployments.database-move.retention}. The deployment then carries on against the
 *       target, which is where provisioning finds the claim.
 * </ol>
 *
 * <p><b>Two names on ONE server are a rename, not a copy</b> (qits-2193, the owner's ruling of
 * 2026-11-14): steps 2 to 4 are {@link #renameInPlace} instead — {@code ALTER DATABASE … RENAME TO
 * …} and the role with it, in one transaction, the password set again and {@code CONNECT} granted
 * back under the new name. Instant, needing no space and nothing to compare; the switch then keeps
 * no copy ({@code kept_database} and {@code drop_after} null), and an abort renames it back. A dump
 * and a restore stay for a move between the servers.
 *
 * <p><b>Every container joins exactly one network, except a database move's transient container,
 * which joins both postgres networks for the duration of the move</b> (the owner's ruling of
 * 2026-11-28; {@link DatabaseContainers#runMoveStream} is that one exception and refuses anything
 * else). Every other one-shot here — size, space, admin, rename, the volume copy's two — is on its
 * server's network alone. See {@link DatabaseContainers} for the seam's other two rules: no secret in
 * an argv, redacted output.
 *
 * <p><b>The moves of one deployment are one batch</b>: the service is stopped once, every database is
 * copied and verified, and only then does any claim switch. An application with two databases that
 * came back up with one moved and one not would be pointed at a store it left behind.
 *
 * <p><b>The deployer's own databases are handed over, not moved here</b> (qits-2209): it cannot stop
 * itself, so {@link #plan} decides the move and its successor runs it before it starts — see {@link
 * SelfMove}.
 *
 * <p><b>Refused before anything stops</b>: a target database another claim on the target server
 * already holds, a target database that already exists on the target server and is not an
 * earlier aborted attempt of this same move, a rename in place onto a ROLE that already exists and is
 * not a leftover of an earlier copy's kept source (qits-2251, {@link #targetRole} — such a leftover
 * is taken over instead) — and a batch whose copies do not FIT (qits-2243, {@link
 * MoveSpace}). Only a move between the servers copies, so only it is measured: the source's {@code
 * pg_database_size}, the free space of the target's data directory (its own {@code df}) and — for the
 * volume copy only — of the move's volume, each copy counting as {@code space-factor × size}, every
 * filesystem keeping {@code space-reserve} free. A streamed move writes one copy, so it counts one;
 * a measure that fails refuses too. The row records the three readings either
 * way — null for a rename in place, which needs no space.
 *
 * <p><b>An operator may abort a move that is running</b> ({@link #abort}, qits-2243) — up to its
 * switch, never after it: the request thread records who asked and kills the move's running one-shot,
 * and the worker, which checks after every step and between drain polls, aborts the batch as any
 * failure does.
 *
 * <p><b>It runs on {@code pd-deploy-worker} and nowhere else</b> — inside the deployment, or as the
 * operator's queued redeploy ({@link #request}) — so a move never interleaves with a cutover, an
 * observation, or another move. A restart mid-move is {@link #settleInterrupted}: before the switch it
 * aborts; from the switch on it waits for its deployment, and is {@code MOVED} only once that is live
 * ({@link #confirm}) — anything else rolls it back and starts the service on its source (qits-2249).
 * Never forgotten.
 */
@ApplicationScoped
public class DatabaseMoves {

  private static final Logger LOG = Logger.getLogger(DatabaseMoves.class);

  /** The volume a move's two containers share: {@code qits-dbmove-<move id>}. */
  static final String VOLUME_PREFIX = "qits-dbmove-";

  /** How often the stop polls the service's tasks while it waits for them to be gone. */
  private static final Duration DRAIN_POLL = Duration.ofSeconds(2);

  /**
   * Docker's own default {@code stop_grace_period} — ten seconds — read as the grace when {@link
   * DeploymentDriver#stopGracePeriod} cannot say. Never the application default this component
   * itself ships ({@link DeploymentDriver#DEFAULT_STOP_GRACE_PERIOD}, thirty seconds): a live
   * service inspected here may be one swarm itself defaulted, not one this deployer created.
   */
  private static final Duration DOCKER_DEFAULT_STOP_GRACE_PERIOD = Duration.ofSeconds(10);

  /** How many moves a listing answers — one screen, the deployment listing's own stance. */
  static final int LIST_LIMIT = 200;

  private static final TypeReference<TreeMap<String, Long>> COUNTS = new TypeReference<>() {};

  @Inject PdDatabaseMoveRepository moves;
  @Inject PdResourceRepository resources;
  @Inject PdDeploymentRepository deployments;
  @Inject PdDeploymentRequestRepository requests;
  @Inject PdOwedReleaseRepository owed;
  @Inject ResourceProvisioning provisioning;
  @Inject DatabaseContainers containers;
  @Inject PostgresAdmin admin;
  @Inject ContainerResourceProvisioner containerProvisioner;
  @Inject DeploymentDriver driver;
  @Inject SpecSource specs;
  @Inject EnvironmentService environments;
  @Inject DeployService worker;
  @Inject ObjectMapper json;

  /** How long a moved source is kept, closed, before the sweep drops it. {@code P7D} shipped. */
  @ConfigProperty(name = "qits.deployments.database-move.retention")
  Duration retention;

  /** The deadline of each extract or ingest container. */
  @ConfigProperty(name = "qits.deployments.database-move.timeout")
  Duration timeout;

  /**
   * The deadline of the deployer's own extract and ingest, which its successor runs before it starts
   * (qits-2209). The self-update's health start period grows by the same amount.
   */
  @ConfigProperty(name = SELF_TIMEOUT_KEY)
  Duration selfTimeout;

  public static final String SELF_TIMEOUT_KEY = "qits.deployments.database-move.self-timeout";

  /**
   * How long the stop waits for the service's tasks to be gone — a FLOOR, not the whole answer
   * (qits-2228): {@link #drainWait} raises it to the live service's own {@code stop_grace_period}
   * plus {@link DeploymentDriver#RECREATE_DRAIN_MARGIN} when that is longer, so a service that
   * declares a long grace to drain its own connections (the private edge's {@code 10m}) is waited
   * out rather than aborted mid-drain.
   */
  @ConfigProperty(name = "qits.deployments.database-move.stop-timeout")
  Duration stopTimeout;

  /** What one copy of the source counts as, times its size (qits-2243). {@code 1.1} shipped. */
  @ConfigProperty(name = MoveSpace.FACTOR_KEY)
  double spaceFactor;

  /** What every filesystem a move writes to keeps free on top ({@link MoveSpace#parseSize}). */
  @ConfigProperty(name = MoveSpace.RESERVE_KEY)
  String spaceReserve;

  public static final String STREAM_KEY = "qits.deployments.database-move.stream";

  /**
   * Whether a move between the servers STREAMS (qits-2808, {@code true} shipped): one container on
   * both postgres networks pipes {@code pg_dump} into {@code pg_restore}, with no volume and one
   * copy's worth of space. {@code false} is the volume copy of qits-2175 — two containers, one per
   * network, a dump on disk in between — kept as the way back should a stream misbehave.
   */
  @ConfigProperty(name = STREAM_KEY)
  boolean stream;

  /** The suite's switch between the two copies; null is {@link #stream} as configured. */
  private volatile Boolean streamOverride;

  /** Package-private, a method rather than a field write — the CDI client proxy reason. */
  void streamForTest(Boolean streamed) {
    this.streamOverride = streamed;
  }

  private boolean streams() {
    Boolean override = streamOverride;
    return override != null ? override : stream;
  }

  /**
   * The aborts asked for and not yet acted on: move id → who asked (qits-2243). Memory on purpose — a
   * restart aborts every move before its switch anyway. Written by the request thread, read by the
   * worker between steps.
   */
  private final Map<String, String> aborts = new ConcurrentHashMap<>();

  /** The moves the worker is switching: an abort asked now is a 409, never a flag nobody reads. */
  private final Set<String> switching = ConcurrentHashMap.newKeySet();

  /** Makes "may it still abort?" and "the worker starts switching" one decision. */
  private final Object abortLock = new Object();

  /**
   * The operator's moves whose redeploy is running right now, by {@link #key} — what {@link
   * #beforeProvisioning} reads the target from instead of the rule. Written and read on the worker
   * alone; concurrent only for the request thread's sake, which never touches it.
   */
  private final Map<String, String> held = new ConcurrentHashMap<>();

  // --- the deployment's half --------------------------------------------------------------------

  /**
   * Run every move this deployment's declared resources need, before anything is provisioned — or
   * nothing, which is every deployment whose claims already are where its spec says.
   *
   * <p><b>A target server that is not deployed DEFERS the move rather than failing the
   * deployment</b> — the rollout gap between this deployer and {@code qits-oci-postgresql-private}.
   * The claim stays where it is, the deployment provisions against it exactly as before (the
   * answer's entry for that resource names the CLAIM's database), and one WARN says so; the first
   * deployment after the server exists moves it.
   *
   * @return the declared resources as provisioning should see them: unchanged, except that a
   *     deferred move's resource names the database its claim still holds
   * @throws ResourceException with the operator-facing sentence when a move was refused or aborted;
   *     the deployment fails on it, and an abort has already put the old service back
   */
  public List<ResourceProvisioning.Resolved> beforeProvisioning(
      String applicationName,
      String environmentName,
      String renamedFrom,
      DeploymentDriver.Exposure exposure,
      List<ResourceProvisioning.Resolved> declared) {
    return prepare(applicationName, environmentName, renamedFrom, exposure, declared).resolved();
  }

  /**
   * What {@link #prepare} hands the deployment: the resources as provisioning must see them, and
   * the moves this deployment SWITCHED — after which the old service cannot simply be scaled back
   * up, because its binding names a source that is now renamed and fenced.
   */
  public record Prepared(List<ResourceProvisioning.Resolved> resolved, List<PdDatabaseMove> switched) {

    /** One line naming every switched move and the service it stopped, for the failure path. */
    public String describeSwitched() {
      return switched.stream()
          .map(
              move ->
                  "`"
                      + move.resourceName
                      + "` of "
                      + move.applicationName
                      + " moved from "
                      + where(DatabaseServer.parse(move.sourceServer), move.sourceDatabase)
                      + " to "
                      + where(DatabaseServer.parse(move.targetServer), move.targetDatabase)
                      + (move.keptDatabase == null
                          ? " (renamed in place)"
                          : " (the source kept as " + move.keptDatabase + ", fenced)")
                      + ", its service "
                      + (move.serviceName == null ? "(none was running)" : move.serviceName)
                      + " stopped")
          .collect(Collectors.joining("; "));
    }
  }

  /**
   * {@link #beforeProvisioning}, also answering which moves switched.
   *
   * <p><b>An operator's held target is what provisioning sees for that resource</b> (qits-2175,
   * observed live on qits-orchestrator): a move whose target the door overrode switches the claim to
   * that target, so the resolved entry handed on must name it too — otherwise provisioning's backstop
   * compares the switched claim against the spec's database, refuses it as a move that "has not
   * run", and the deployment fails with its service stopped on a database that already moved. Every
   * other resource keeps exactly the database {@code resolve()} answered, so the backstop still
   * guards every other case.
   */
  public Prepared prepare(
      String applicationName,
      String environmentName,
      String renamedFrom,
      DeploymentDriver.Exposure exposure,
      List<ResourceProvisioning.Resolved> declared) {
    return run(plan(applicationName, environmentName, renamedFrom, exposure, declared), null);
  }

  /**
   * The moves a deployment's resources need, DECIDED and refused-or-not — nothing stopped yet
   * (qits-2249). {@code DeployService} provisions everything a move does not touch, and pulls the
   * image, between this and {@link #run}: the service a move stops may be the very one the rest of
   * the deploy needs (qits-idp's own {@code idp:client} is provisioned BY qits-idp), so nothing that
   * does not depend on the moved database may wait until after the stop.
   *
   * @param resolved the declared resources as provisioning must see them, a moved one naming its
   *     target and a deferred one its claim's database
   * @param planned the moves {@link #run} performs; empty is every deployment with nothing to move
   */
  record Pending(
      List<ResourceProvisioning.Resolved> resolved, List<Planned> planned, List<Planned> handedOver) {

    Pending(List<ResourceProvisioning.Resolved> resolved, List<Planned> planned) {
      this(resolved, planned, List.of());
    }

    /**
     * The names of the resources a move touches — none of them is provisioned before the stop. A
     * move this deployment runs is provisioned after its switch; one handed over is not provisioned
     * at all (see {@link #handedOverResources}).
     */
    Set<String> movedResources() {
      return java.util.stream.Stream.concat(planned.stream(), handedOver.stream())
          .map(Planned::resourceName)
          .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * The deployer's own moves (qits-2209): its successor runs them before it starts, so nothing
     * here stops, copies or provisions them. Their bindings come from {@link #handOverBindings}.
     */
    Set<String> handedOverResources() {
      return handedOver.stream()
          .map(Planned::resourceName)
          .collect(Collectors.toCollection(LinkedHashSet::new));
    }
  }

  /** {@link #prepare}'s decision half: every refusal, before anything stops. See {@link Pending}. */
  Pending plan(
      String applicationName,
      String environmentName,
      String renamedFrom,
      DeploymentDriver.Exposure exposure,
      List<ResourceProvisioning.Resolved> declared) {
    if (declared == null || declared.isEmpty() || environmentName == null) {
      return new Pending(declared == null ? List.of() : declared, List.of());
    }
    // Abandonment first: a predecessor's resource the successor stopped declaring is refused before
    // any service is stopped, exactly as it was refused before anything was provisioned.
    provisioning.refuseAbandonedPredecessorClaims(
        applicationName, environmentName, renamedFrom, declared);
    // Started on its claims (qits-2249, the start door and a rollback's start): no move at all.
    boolean staying = stayingPut.contains(applicationName + "|" + environmentName);
    if (!staying) {
      refuseUnderWay(applicationName, environmentName);
    }
    DatabaseServer rule = DatabaseServer.forExposure(exposure);

    List<Planned> planned = new ArrayList<>();
    List<Adoption> adoptions = new ArrayList<>();
    List<ResourceProvisioning.Resolved> effective = new ArrayList<>();
    for (ResourceProvisioning.Resolved resource : declared) {
      effective.add(resource);
      if (resource.type() != ResourceSpec.Type.POSTGRESQL) {
        continue;
      }
      String name = PdIdentifiers.requireResourceName(resource.name());
      String database = PdIdentifiers.requireDatabaseName(resource.database());
      Optional<Claimed> claim = claimFor(applicationName, environmentName, renamedFrom, name);
      String heldId = held.get(key(applicationName, environmentName, name));
      PdDatabaseMove heldRow = heldId == null ? null : read(heldId);
      if (claim.isEmpty()) {
        if (heldRow != null) {
          refuse(heldRow, "there is no claim of `" + name + "` left to move");
        }
        // An unclaimed database an older boot left on the other server (qits-3244): adopted where
        // it lives, so the move below takes the data to the rule's server instead of provisioning
        // an empty one there. Not for a start on its claims, nor for the deployer's own databases,
        // which BootResourceRegistration records.
        Optional<Adoption> found =
            staying || BootResourceRegistration.APPLICATION.equals(applicationName)
                ? Optional.empty()
                : adoptable(applicationName, environmentName, name, database, rule);
        if (found.isEmpty()) {
          continue;
        }
        adoptions.add(found.get());
        claim = Optional.of(found.get().claim());
      }
      DatabaseServer targetServer =
          heldRow != null ? DatabaseServer.parse(heldRow.targetServer) : rule;
      String targetDatabase = heldRow != null ? heldRow.targetDatabase : database;
      Claimed claimed = claim.get();
      if (staying) {
        // Provisioning finds the claim where it is, under the name it has — a deferral's shape,
        // without the WARN: nothing is owed, this start asked for exactly that.
        effective.set(
            effective.size() - 1,
            new ResourceProvisioning.Resolved(name, claimed.database(), resource.type()));
        continue;
      }
      if (claimed.server() == targetServer && claimed.database().equals(targetDatabase)) {
        if (heldRow != null) {
          refuse(heldRow, "nothing to move: `" + name + "` already is " + where(targetServer, targetDatabase));
        }
        continue;
      }
      if (claimed.server() != targetServer && !admin.deployed(targetServer, environmentName)) {
        String deferred = deferral(targetServer, environmentName);
        LOG.warnf(
            "%s keeps the database %s on %s — moving it to %s is %s",
            applicationName,
            claimed.database(),
            where(claimed.server(), claimed.database()),
            where(targetServer, targetDatabase),
            deferred);
        if (heldRow != null) {
          refuse(heldRow, deferred);
        }
        // Provisioning finds the claim where it is, under the name it has.
        effective.set(
            effective.size() - 1,
            new ResourceProvisioning.Resolved(name, claimed.database(), resource.type()));
        continue;
      }
      planned.add(
          new Planned(
              heldRow != null ? heldRow.id : Ids.newId().toString(),
              applicationName,
              environmentName,
              name,
              claimed,
              targetServer,
              targetDatabase,
              heldRow));
      // Provisioning finds the claim where the move puts it: the spec's database for a deployment's
      // own move, the held target for an operator's override of it.
      effective.set(
          effective.size() - 1,
          new ResourceProvisioning.Resolved(name, targetDatabase, resource.type()));
    }
    if (planned.isEmpty()) {
      return new Pending(List.copyOf(effective), List.of());
    }
    if (BootResourceRegistration.APPLICATION.equals(applicationName)) {
      // The deployer's own databases (qits-2209): it cannot stop itself, so its successor moves
      // them. Decided and refused here like any move; nothing stops.
      for (Planned move : planned) {
        String refusal = selfRefusal(move);
        if (refusal != null) {
          recordRefusal(move, refusal, move.id(), null);
          throw new ResourceException(refusal);
        }
      }
      return new Pending(List.copyOf(effective), List.of(), List.copyOf(planned));
    }

    // Every refusal before anything stops.
    for (int i = 0; i < planned.size(); i++) {
      Planned move = planned.get(i);
      String refusal = refusal(move);
      if (refusal == null && move.inPlace()) {
        // The role a rename in place renames onto (qits-2251): absent, a leftover to take over, or
        // a refusal — asked now, while the service still runs.
        TargetRole role = targetRole(move);
        refusal = role.refusal();
        move = move.takingOver(role.takeOver());
        planned.set(i, move);
      }
      if (refusal != null) {
        recordRefusal(move, refusal, move.id(), null);
        throw new ResourceException(refusal);
      }
    }
    // Only now, with every refusal passed, are the adopted claims recorded (qits-3244): a refused
    // move leaves the registry as it found it, and the next deployment asks again.
    for (Adoption adoption : adoptions) {
      recordAdoption(adoption);
    }
    return new Pending(List.copyOf(effective), List.copyOf(planned));
  }

  // --- adoption (qits-3244) ---------------------------------------------------------------------

  /**
   * An unclaimed database found on the server the rule does not pick, taken as this resource's
   * claim. {@code rotate} is true when no live service told the role's password, so {@link
   * #recordAdoption} sets the role to the claim's fresh one before recording it.
   */
  record Adoption(String resourceName, String environmentName, Claimed claim, boolean rotate) {}

  /** The seed stack's prefix on a service name — {@code SwarmDeploymentDriver.SEED_STACK_PREFIX}. */
  static final String SEED_STACK_PREFIX = "qits_";

  /**
   * Whether a deployment with no claim for {@code name} should adopt a database already on the
   * OTHER server than {@code rule} (qits-3244) — a node provisioned before qits-3210 keeps private
   * seed applications' databases on the public server with no claim, and without one the deployment
   * would provision an empty database on the private server and start green on it.
   *
   * <p>Adopts only a database nobody claims: any postgres claim of the same name in this tier (or a
   * tier-less row), on either server and for any application, means nothing is adopted and
   * provisioning answers as it always did. Asks only when a move could run — both servers deployed
   * — and asks one thing, whether the database exists there. A server that is deployed and does not
   * answer refuses the deployment before anything stops: carrying on would be the silent empty
   * database this exists to prevent.
   */
  private Optional<Adoption> adoptable(
      String applicationName, String environmentName, String name, String database, DatabaseServer rule) {
    DatabaseServer other = rule == DatabaseServer.PUBLIC ? DatabaseServer.PRIVATE : DatabaseServer.PUBLIC;
    boolean claimed =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    resources.listByDatabase(database).stream()
                        .filter(row -> ResourceProvisioning.RESOURCE_TYPE.equals(row.resourceType))
                        .anyMatch(
                            row -> row.environmentName == null || row.environmentName.equals(environmentName)));
    if (claimed
        || !admin.deployed(rule, environmentName)
        || !admin.deployed(other, environmentName)) {
      return Optional.empty();
    }
    String refusal =
        "could not ask the "
            + other.wire()
            + " postgres in "
            + environmentName
            + " whether an unclaimed `"
            + database
            + "` from an earlier boot is there, so nothing was provisioned — a new database on the "
            + rule.wire()
            + " server would leave that data behind; deploy again once it answers";
    DatabaseContainers.Outcome asked;
    try {
      asked =
          containers.run(
              admin.shot(
                  "check",
                  other,
                  environmentName,
                  admin.image(other, environmentName),
                  null,
                  Map.of(),
                  DatabaseScripts.exists(database)),
              ContainerResourceProvisioner.TIMEOUT);
    } catch (RuntimeException unreachable) {
      throw new ResourceException(refusal + ": " + unreachable.getMessage());
    }
    Boolean exists = asked.ok() ? DatabaseScripts.existsAnswer(asked.output()) : null;
    if (exists == null) {
      throw new ResourceException(refusal + ": " + tail(asked.output()));
    }
    if (!exists) {
      return Optional.empty();
    }
    Optional<String> live = livePassword(applicationName, environmentName, name, database, other);
    Claimed adopted =
        new Claimed(
            Ids.newId().toString(),
            applicationName,
            database,
            other,
            live.orElseGet(ResourceProvisioning::freshPassword));
    LOG.infof(
        "%s (%s) has no claim of `%s`, and %s exists unclaimed — adopting it there and moving it to"
            + " the %s server rather than provisioning an empty one (%s)",
        applicationName,
        environmentName,
        name,
        where(other, database),
        rule.wire(),
        live.isPresent() ? "with the password its running service holds" : "with a fresh password");
    return Optional.of(new Adoption(name, environmentName, adopted, live.isEmpty()));
  }

  /**
   * The password the running service — the wire alias, or the seed stack's twin of it — holds for
   * this resource, when its {@code _URL} names exactly {@code database} on {@code server} and its
   * {@code _USERNAME} is the database (the role convention). That is the role's real password, the
   * one {@code BootResourceRegistration} records for the deployer for the same reason: with it, an
   * abort or a rollback that starts the old service again still finds a role it can log in to.
   */
  private Optional<String> livePassword(
      String applicationName, String environmentName, String name, String database, DatabaseServer server) {
    String alias = PdNetworks.alias(environmentName, applicationName);
    String url = BootResourceRegistration.variable(name, "URL");
    String username = BootResourceRegistration.variable(name, "USERNAME");
    String password = BootResourceRegistration.variable(name, "PASSWORD");
    for (String service : List.of(alias, SEED_STACK_PREFIX + alias)) {
      Optional<List<String>> environment;
      try {
        environment = driver.liveEnvironment(service);
      } catch (RuntimeException e) {
        LOG.debugf(e, "Could not read the environment of %s", service);
        continue;
      }
      if (environment == null || environment.isEmpty()) {
        continue;
      }
      Map<String, String> values = new LinkedHashMap<>();
      for (String entry : environment.get()) {
        int equals = entry.indexOf('=');
        if (equals > 0) {
          values.put(entry.substring(0, equals), entry.substring(equals + 1));
        }
      }
      String held = values.get(password);
      if (held != null
          && !held.isBlank()
          && values.get(url) != null
          && SelfMove.hostAndDatabase(values.get(url)).equals(server.host(environmentName) + "/" + database)
          && database.equals(values.get(username))) {
        return Optional.of(held);
      }
    }
    return Optional.empty();
  }

  /**
   * Record an adopted claim where its database lives — after the role was set to the claim's
   * password, when no live service told it (the provisioning seam's reconcile arm, on that server).
   */
  private void recordAdoption(Adoption adoption) {
    Claimed claim = adoption.claim();
    if (adoption.rotate()) {
      ResourceProvisioner.Result rotated =
          containerProvisioner.ensureOn(
              claim.server(),
              new ResourceProvisioner.Request(
                  claim.server().host(adoption.environmentName()),
                  ResourceProvisioning.POSTGRES_PORT,
                  admin.adminUsername(),
                  admin.requireAdminPassword(),
                  claim.database(),
                  claim.database(),
                  null,
                  claim.password()));
      if (!rotated.ok()) {
        throw new ResourceException(
            "could not adopt "
                + where(claim.server(), claim.database())
                + " — setting its role's password failed, so nothing was recorded or moved: "
                + rotated.detail());
      }
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdResource row = new PdResource();
              row.id = claim.id();
              row.applicationName = claim.applicationName();
              row.environmentName = adoption.environmentName();
              row.resourceName = adoption.resourceName();
              row.resourceType = ResourceProvisioning.RESOURCE_TYPE;
              row.databaseName = claim.database();
              row.roleName = claim.database();
              row.server = claim.server().wire();
              row.password = claim.password();
              row.createdAt = Instant.now();
              resources.persist(row);
            });
    LOG.infof(
        "Adopted %s as `%s` of %s (%s)",
        where(claim.server(), claim.database()),
        adoption.resourceName(),
        claim.applicationName(),
        adoption.environmentName());
  }

  /**
   * {@link #prepare}'s doing half: measure, then stop, move, verify and switch what {@link #plan}
   * decided. The measurement (qits-2243) still runs before anything stops.
   */
  Prepared run(Pending pending, String deploymentId) {
    if (pending.planned().isEmpty()) {
      return new Prepared(pending.resolved(), List.of());
    }
    String batch = Ids.newId().toString();
    List<MoveSpace.Measured> measured = measure(batch, pending.planned());
    return new Prepared(pending.resolved(), run(batch, pending.planned(), measured, deploymentId));
  }

  /**
   * A move of this application still under way — a switch awaiting its deployment, a rollback or a
   * rename back owed (qits-2249) — refuses the next deployment before anything stops: that one
   * would plan from a claim a settle pass is about to move, and could have its own move undone by
   * it. Every observation pass drives such a move on, so the refusal lasts as long as the trouble.
   */
  private void refuseUnderWay(String applicationName, String environmentName) {
    List<PdDatabaseMove> underWay =
        QuarkusTransaction.requiringNew().call(() -> moves.listUnderWay(applicationName, environmentName));
    if (underWay.isEmpty()) {
      return;
    }
    PdDatabaseMove row = underWay.get(0);
    throw new ResourceException(
        "the database move "
            + row.id
            + " of `"
            + row.resourceName
            + "` of "
            + applicationName
            + " is still "
            + row.state
            + (row.detail == null || row.detail.isBlank() ? "" : " (" + firstLine(row.detail) + ")")
            + ", so this deployment moves nothing and stops nothing until it is settled — every"
            + " observation pass drives it on");
  }

  /** The one sentence a deferred move is told by — the deployment's WARN and the door's 409. */
  static String deferral(DatabaseServer server, String environmentName) {
    return "deferred: the " + server.wire() + " postgres is not deployed in " + environmentName;
  }

  /** A claim, read out of its transaction: the row's id and what the move needs of it. */
  record Claimed(
      String id, String applicationName, String database, DatabaseServer server, String password) {}

  /**
   * One move this deployment will run, decided and not yet started. {@code id} is its row's: the
   * operator's row, or one chosen now — the move's volume is named by it before the row exists.
   * {@code takeOver} is a rename in place's leftover role under the target name, decided before
   * anything stops (qits-2251, {@link #targetRole}): the kept copies it owns, empty when it owns
   * none, null when there is no such role.
   */
  record Planned(
      String id,
      String applicationName,
      String environmentName,
      String resourceName,
      Claimed claim,
      DatabaseServer targetServer,
      String targetDatabase,
      PdDatabaseMove operatorRow,
      List<String> takeOver) {

    Planned(
        String id,
        String applicationName,
        String environmentName,
        String resourceName,
        Claimed claim,
        DatabaseServer targetServer,
        String targetDatabase,
        PdDatabaseMove operatorRow) {
      this(id, applicationName, environmentName, resourceName, claim, targetServer, targetDatabase, operatorRow, null);
    }

    Planned takingOver(List<String> kept) {
      return new Planned(
          id, applicationName, environmentName, resourceName, claim, targetServer, targetDatabase, operatorRow, kept);
    }

    DatabaseServer sourceServer() {
      return claim.server();
    }

    String sourceDatabase() {
      return claim.database();
    }

    /** Two names on one server: a rename in place, not a copy (qits-2193). */
    boolean inPlace() {
      return claim.server() == targetServer;
    }
  }

  /**
   * The claim a deployment of {@code applicationName} compares against for resource {@code name}:
   * its own, or on a rename with no claim of its own the predecessor's for the same name.
   */
  private Optional<Claimed> claimFor(
      String applicationName, String environmentName, String renamedFrom, String name) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Optional<PdResource> own = postgresClaim(applicationName, environmentName, name);
              if (own.isEmpty() && renamedFrom != null && !renamedFrom.equals(applicationName)) {
                own = postgresClaim(renamedFrom, environmentName, name);
              }
              return own.map(
                  row ->
                      new Claimed(
                          row.id,
                          row.applicationName,
                          row.databaseName,
                          DatabaseServer.parse(row.server),
                          row.password));
            });
  }

  private Optional<PdResource> postgresClaim(String application, String environment, String name) {
    return resources
        .findOne(application, environment, name)
        .filter(row -> ResourceProvisioning.RESOURCE_TYPE.equals(row.resourceType))
        .filter(row -> row.databaseName != null);
  }

  /**
   * Why the deployer's own move must not be handed over, or null (qits-2209): a target another claim
   * holds, or a target that exists and is not a leftover of an earlier self-move — its comment says
   * which ({@link SelfMove#leftover}). Asked before the self-update, so a refusal stops nothing.
   */
  private String selfRefusal(Planned move) {
    if (renamedOnto(move)) {
      return "refusing to move "
          + where(move.sourceServer(), move.sourceDatabase())
          + ": the deployer moves only its own claims, not a predecessor's";
    }
    String elsewhere =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    resources.listByDatabase(move.targetDatabase()).stream()
                        .filter(row -> !row.id.equals(move.claim().id()))
                        // Only a claim on the target server itself: each tier has its own servers.
                        .filter(row -> move.environmentName().equals(row.environmentName))
                        .filter(row -> DatabaseServer.parse(row.server) == move.targetServer())
                        .map(row -> row.applicationName)
                        .findFirst()
                        .orElse(null));
    if (elsewhere != null) {
      return "refusing to move "
          + where(move.sourceServer(), move.sourceDatabase())
          + " to `"
          + move.targetDatabase()
          + "`: that database is already provisioned for "
          + elsewhere;
    }
    try {
      DatabaseContainers.Outcome asked =
          containers.run(
              admin.shot(
                  "check",
                  move.targetServer(),
                  move.environmentName(),
                  admin.image(move.targetServer(), move.environmentName()),
                  null,
                  Map.of(),
                  DatabaseScripts.describe(move.targetDatabase())),
              ContainerResourceProvisioner.TIMEOUT);
      Map<String, DatabaseScripts.Described> seen =
          asked.ok() ? DatabaseScripts.describeAnswer(asked.output(), move.targetDatabase()) : null;
      if (seen == null) {
        return "could not ask the "
            + move.targetServer().wire()
            + " postgres whether `"
            + move.targetDatabase()
            + "` exists, so nothing was moved: "
            + tail(asked.output());
      }
      DatabaseScripts.Described target = seen.get(move.targetDatabase());
      if (target.exists() && !SelfMove.leftover(target.mark())) {
        return "refusing to move "
            + where(move.sourceServer(), move.sourceDatabase())
            + " onto "
            + where(move.targetServer(), move.targetDatabase())
            + ": that database already exists there, and no earlier move of the deployer left it";
      }
      // Both images are read now, while the deployer can still say why it cannot move.
      admin.image(move.sourceServer(), move.environmentName());
    } catch (ResourceException unreachable) {
      return unreachable.getMessage() + ", so nothing was moved";
    }
    return null;
  }

  /** Whether the claim is a predecessor's — a rename, which the deployer refuses for itself. */
  private static boolean renamedOnto(Planned move) {
    return !move.applicationName().equals(move.claim().applicationName());
  }

  /**
   * The bindings the deployer's successor gets for its handed-over moves (qits-2209): each one names
   * the TARGET — the database the successor will run on — with the claim's role password, and
   * carries the {@link SelfMove.Step} as {@code QITS_RESOURCE_<NAME>_MOVE}. Nothing is provisioned:
   * the successor's copy or rename makes the target.
   */
  List<DeploymentDriver.ResourceBinding> handOverBindings(Pending pending) {
    List<DeploymentDriver.ResourceBinding> bindings = new ArrayList<>();
    for (Planned move : pending.handedOver()) {
      String environment = move.environmentName();
      SelfMove.Step step =
          new SelfMove.Step(
              move.id(),
              environment,
              move.resourceName(),
              move.sourceServer(),
              move.sourceServer().host(environment),
              admin.network(move.sourceServer()),
              move.sourceDatabase(),
              move.targetServer(),
              move.targetServer().host(environment),
              admin.network(move.targetServer()),
              move.targetDatabase(),
              // One image for both one-shots, the source server's — what a copy always uses.
              admin.image(move.sourceServer(), environment),
              admin.adminUsername(),
              selfTimeout.toSeconds());
      bindings.add(
          new DeploymentDriver.ResourceBinding(
              move.resourceName(),
              List.of(
                  new DeploymentDriver.ResourceBinding.Value(
                      "URL",
                      ResourceProvisioning.jdbcUrl(move.targetServer(), environment, move.targetDatabase())),
                  new DeploymentDriver.ResourceBinding.Value("USERNAME", move.targetDatabase()),
                  new DeploymentDriver.ResourceBinding.Value("PASSWORD", move.claim().password()),
                  new DeploymentDriver.ResourceBinding.Value(SelfMove.SUFFIX, step.encode()))));
      LOG.infof(
          "%s (%s) hands the move of `%s` from %s to %s to its successor, which runs it before it"
              + " starts (move %s)",
          move.applicationName(),
          environment,
          move.resourceName(),
          where(move.sourceServer(), move.sourceDatabase()),
          where(move.targetServer(), move.targetDatabase()),
          move.id());
    }
    return List.copyOf(bindings);
  }

  /** Why this move must not start, or null. Asked of every move of the batch before any starts. */
  private String refusal(Planned move) {
    if (BootResourceRegistration.APPLICATION.equals(move.applicationName())
        || BootResourceRegistration.APPLICATION.equals(move.claim().applicationName())) {
      return "refusing to move "
          + where(move.sourceServer(), move.sourceDatabase())
          + ": it is "
          + BootResourceRegistration.APPLICATION
          + "'s own database, and only the deployer's own deployment moves it, through its"
          + " successor (qits-2209)";
    }
    String elsewhere =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    resources.listByDatabase(move.targetDatabase()).stream()
                        .filter(row -> !row.id.equals(move.claim().id()))
                        // Only a claim on the target server itself: each tier has its own servers.
                        .filter(row -> move.environmentName().equals(row.environmentName))
                        .filter(row -> DatabaseServer.parse(row.server) == move.targetServer())
                        .map(row -> row.applicationName)
                        .findFirst()
                        .orElse(null));
    if (elsewhere != null) {
      return "refusing to move "
          + where(move.sourceServer(), move.sourceDatabase())
          + " to `"
          + move.targetDatabase()
          + "`: that database is already provisioned for "
          + elsewhere;
    }
    Boolean exists;
    try {
      String image = admin.image(move.targetServer(), move.environmentName());
      DatabaseContainers.Outcome asked =
          containers.run(
              admin.shot(
                  "check",
                  move.targetServer(),
                  move.environmentName(),
                  image,
                  null,
                  Map.of(),
                  DatabaseScripts.exists(move.targetDatabase())),
              ContainerResourceProvisioner.TIMEOUT);
      exists = asked.ok() ? DatabaseScripts.existsAnswer(asked.output()) : null;
      if (exists == null) {
        return "could not ask the "
            + move.targetServer().wire()
            + " postgres whether `"
            + move.targetDatabase()
            + "` exists, so nothing was moved: "
            + tail(asked.output());
      }
    } catch (ResourceException unreachable) {
      return unreachable.getMessage() + ", so nothing was moved";
    }
    if (exists && !leftover(move)) {
      return "refusing to move "
          + where(move.sourceServer(), move.sourceDatabase())
          + " onto "
          + where(move.targetServer(), move.targetDatabase())
          + ": that database already exists there, and no earlier move of this claim left it — drop"
          + " or rename it by hand first";
    }
    return null;
  }

  /**
   * What {@link #targetRole} found: a refusal, or the kept copies a leftover role owns (null when
   * there is no role to take over).
   */
  private record TargetRole(String refusal, List<String> takeOver) {}

  /**
   * The ROLE a rename in place renames onto (qits-2251) — the role IS the database name, and {@code
   * ALTER ROLE … RENAME TO} refuses one that exists. A copy between the servers keeps its source as
   * {@code <db>_moved_<stamp>} for the retention, still owned by the source's role, so a later rename
   * in place onto that name failed with {@code role "x" already exists} after its service had
   * stopped, while {@link #refusal} had asked only about the DATABASE.
   *
   * <p>Asked of the target server in an admin one-shot ({@link DatabaseScripts#role}), before
   * anything stops. No role: nothing to do. A role that no claim on that server names and whose every
   * database is a kept copy of a {@code MOVED} move off that server nothing has dropped yet — the
   * target database itself aside when it is this move's own aborted leftover, which the rename drops
   * as before — is a LEFTOVER: the rename takes it over ({@link DatabaseScripts#renameInPlace} with
   * the copies), the copies keep their names and their retention. Anything else refuses, naming the
   * role and what it owns.
   */
  private TargetRole targetRole(Planned move) {
    String role = move.targetDatabase();
    String onto = where(move.targetServer(), move.targetDatabase());
    DatabaseScripts.RoleSeen seen;
    try {
      DatabaseContainers.Outcome asked =
          containers.run(
              admin.shot(
                  "check",
                  move.targetServer(),
                  move.environmentName(),
                  admin.image(move.targetServer(), move.environmentName()),
                  null,
                  Map.of(),
                  DatabaseScripts.role(role)),
              ContainerResourceProvisioner.TIMEOUT);
      seen = asked.ok() ? DatabaseScripts.roleAnswer(asked.output()) : null;
      if (seen == null) {
        return new TargetRole(
            "could not ask the "
                + move.targetServer().wire()
                + " postgres whether the role `"
                + role
                + "` exists, so nothing was moved: "
                + tail(asked.output()),
            null);
      }
    } catch (ResourceException unreachable) {
      return new TargetRole(unreachable.getMessage() + ", so nothing was moved", null);
    }
    if (!seen.exists()) {
      return new TargetRole(null, null);
    }
    String owns = seen.owns().isEmpty() ? "no database" : String.join(", ", seen.owns());
    String server = move.targetServer().wire();
    String claimant =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    resources.list("roleName = ?1 and server = ?2", role, server).stream()
                        .filter(row -> move.environmentName().equals(row.environmentName))
                        .map(row -> row.applicationName + "'s `" + row.resourceName + "`")
                        .findFirst()
                        .orElse(null));
    if (claimant != null) {
      return new TargetRole(
          "refusing to move "
              + where(move.sourceServer(), move.sourceDatabase())
              + " onto "
              + onto
              + ": the role `"
              + role
              + "` already exists there and is the role of the claim "
              + claimant
              + " (it owns "
              + owns
              + ")",
          null);
    }
    Set<String> kept =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    moves
                        .list(
                            "state = ?1 and environmentName = ?2 and sourceServer = ?3"
                                + " and keptDatabase is not null and droppedAt is null",
                            PdDatabaseMoveState.MOVED,
                            move.environmentName(),
                            server)
                        .stream()
                        .map(row -> row.keptDatabase)
                        .collect(Collectors.toSet()));
    boolean leftoverTarget = seen.owns().contains(role) && leftover(move);
    List<String> foreign =
        seen.owns().stream()
            .filter(database -> !kept.contains(database))
            .filter(database -> !(leftoverTarget && database.equals(role)))
            .toList();
    if (!foreign.isEmpty()) {
      return new TargetRole(
          "refusing to move "
              + where(move.sourceServer(), move.sourceDatabase())
              + " onto "
              + onto
              + ": the role `"
              + role
              + "` already exists there and owns "
              + owns
              + " — "
              + String.join(", ", foreign)
              + (foreign.size() == 1 ? " is" : " are")
              + " not a copy a finished move kept; drop or rename "
              + (foreign.size() == 1 ? "it" : "them")
              + " by hand first",
          null);
    }
    List<String> copies = seen.owns().stream().filter(kept::contains).toList();
    LOG.infof(
        "The move of %s onto %s takes over the leftover role %s, which owns %s",
        where(move.sourceServer(), move.sourceDatabase()), onto, role, owns);
    return new TargetRole(null, copies);
  }

  /**
   * Measure every move of the batch that COPIES — between the two servers; a rename in place on one
   * server writes nothing and is skipped, recording no reading — and refuse the batch when those do
   * not fit or cannot be measured (qits-2243) — after {@link #refusal} and before anything stops, so the refusal path is the one
   * every other refusal takes: recorded, the service still running, the deployment failed.
   *
   * <p>Per move: the volume {@code qits-dbmove-<id>} is created first (the dump will be written into
   * it, so it is measured where it is), then {@link DatabaseScripts#size} on the SOURCE server and
   * {@link DatabaseScripts#space} on the TARGET server with the volume mounted. {@link MoveSpace}
   * decides. A refusal removes every volume it created, because nothing else will.
   */
  private List<MoveSpace.Measured> measure(String batch, List<Planned> planned) {
    List<MoveSpace.Measured> measured = new ArrayList<>();
    String failure = null;
    for (Planned move : planned) {
      if (move.inPlace()) {
        // A rename in place (qits-2193) writes no dump and no copy: nothing to measure, no volume.
        measured.add(new MoveSpace.Measured(null, null, null));
        continue;
      }
      boolean streamed = streams();
      String volume = streamed ? null : VOLUME_PREFIX + move.id();
      Long size = null;
      DatabaseScripts.Filesystem data = null;
      DatabaseScripts.Filesystem onVolume = null;
      if (!streamed && !containers.createVolume(volume)) {
        failure = "could not create the volume " + volume + " for the move of "
            + where(move.sourceServer(), move.sourceDatabase()) + ", so nothing was moved";
      } else {
        try {
          DatabaseContainers.Outcome sized =
              containers.run(
                  admin.shot(
                      "size",
                      move.sourceServer(),
                      move.environmentName(),
                      admin.image(move.sourceServer(), move.environmentName()),
                      null,
                      Map.of(),
                      DatabaseScripts.size(move.sourceDatabase())),
                  ContainerResourceProvisioner.TIMEOUT);
          size = sized.ok() ? DatabaseScripts.sizeAnswer(sized.output()) : null;
          if (size == null) {
            failure =
                "could not measure the size of "
                    + where(move.sourceServer(), move.sourceDatabase())
                    + ", so nothing was moved: "
                    + tail(sized.output());
          } else {
            DatabaseContainers.Outcome spaced =
                containers.run(
                    admin.shot(
                        "space",
                        move.targetServer(),
                        move.environmentName(),
                        admin.image(move.targetServer(), move.environmentName()),
                        volume,
                        Map.of(),
                        streamed ? DatabaseScripts.spaceData() : DatabaseScripts.space()),
                    ContainerResourceProvisioner.TIMEOUT);
            if (spaced.ok()) {
              data = DatabaseScripts.filesystem(spaced.output(), DatabaseScripts.DATA_DF_MARKER);
              onVolume =
                  streamed
                      ? null
                      : DatabaseScripts.filesystem(spaced.output(), DatabaseScripts.VOLUME_DF_MARKER);
            }
            if (data == null || (!streamed && onVolume == null)) {
              failure =
                  "could not measure the free space of "
                      + (data == null ? "the " + move.targetServer().wire() + " postgres' data directory" : "")
                      + (data == null && !streamed && onVolume == null ? " and of " : "")
                      + (!streamed && onVolume == null ? "the volume " + volume : "")
                      + ", so nothing was moved: "
                      + tail(spaced.output());
            }
          }
        } catch (ResourceException unreachable) {
          failure = unreachable.getMessage() + ", so nothing was moved";
        }
      }
      measured.add(
          streamed ? MoveSpace.Measured.streamed(size, data) : new MoveSpace.Measured(size, data, onVolume));
      if (failure != null) {
        break;
      }
    }
    if (failure == null) {
      List<MoveSpace.Move> batchMoves = new ArrayList<>();
      for (int i = 0; i < planned.size(); i++) {
        Planned move = planned.get(i);
        if (move.inPlace()) {
          continue;
        }
        batchMoves.add(
            new MoveSpace.Move(
                where(move.sourceServer(), move.sourceDatabase()),
                where(move.targetServer(), move.targetDatabase()),
                measured.get(i)));
      }
      failure = MoveSpace.refusal(batchMoves, spaceFactor, reserveBytes());
    }
    if (failure != null) {
      for (int i = 0; i < planned.size(); i++) {
        if (i < measured.size() && !planned.get(i).inPlace() && !measured.get(i).streamed()) {
          containers.removeVolume(VOLUME_PREFIX + planned.get(i).id());
        }
        recordRefusal(planned.get(i), failure, batch, i < measured.size() ? measured.get(i) : null);
      }
      throw new ResourceException(failure);
    }
    return measured;
  }

  private long reserveBytes() {
    try {
      return MoveSpace.parseSize(spaceReserve);
    } catch (IllegalArgumentException wrong) {
      throw new ResourceException(wrong.getMessage() + ", so nothing was moved");
    }
  }

  private boolean leftover(Planned move) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                moves.abortedBefore(
                    move.claim().applicationName(),
                    move.environmentName(),
                    move.resourceName(),
                    move.targetServer().wire(),
                    move.targetDatabase())
                    || moves.abortedBefore(
                        move.applicationName(),
                        move.environmentName(),
                        move.resourceName(),
                        move.targetServer().wire(),
                        move.targetDatabase()));
  }

  // --- the move itself --------------------------------------------------------------------------

  /**
   * Stop once, copy and verify every move, then switch them all — or abort them all.
   *
   * @return the switched rows, as they ended
   */
  private List<PdDatabaseMove> run(
      String batch, List<Planned> planned, List<MoveSpace.Measured> measured, String deploymentId) {
    List<String> ids = new ArrayList<>();
    long reserve = reserveBytes();
    for (int i = 0; i < planned.size(); i++) {
      Planned move = planned.get(i);
      ids.add(start(batch, move, measured.get(i), deploymentId));
      LOG.infof(
          "Database move %s of %s (%s, `%s`) from %s to %s: %s",
          move.id(),
          move.applicationName(),
          move.environmentName(),
          move.resourceName(),
          where(move.sourceServer(), move.sourceDatabase()),
          where(move.targetServer(), move.targetDatabase()),
          move.inPlace()
              ? "a rename in place, which needs no space"
              : MoveSpace.describe(measured.get(i), spaceFactor, reserve));
    }
    try {
      try {
        checkAborted(ids);
        stopServices(planned, ids);
        for (int i = 0; i < planned.size(); i++) {
          Planned move = planned.get(i);
          if (move.inPlace()) {
            renameInPlace(move, ids.get(i), ids);
          } else {
            if (measured.get(i).streamed()) {
              streamCopy(move, ids.get(i), ids);
            } else {
              copy(move, ids.get(i), ids);
            }
          }
        }
        // The last moment an abort is honoured: from here on the claims switch.
        synchronized (abortLock) {
          checkAborted(ids);
          switching.addAll(ids);
        }
      } catch (MoveFailure failure) {
        abortBatch(batch, failure.getMessage());
        throw new ResourceException(failure.getMessage());
      } catch (RuntimeException unexpected) {
        // Anything else after the first row was written — an admin one-shot whose server image
        // could not be read, a driver call that threw (qits-2249) — is a failed step like any
        // other: before the switch the batch aborts and the stopped service is scaled back. Left
        // to propagate, the deployment failed with the service at zero and nothing undone.
        String reason = "the move failed unexpectedly: " + unexpected;
        LOG.warnf(unexpected, "Database move batch %s: %s", batch, reason);
        abortBatch(batch, reason);
        throw new ResourceException(reason);
      }
      List<PdDatabaseMove> switched = new ArrayList<>();
      for (int i = 0; i < planned.size(); i++) {
        switched.add(finishSwitch(ids.get(i)));
      }
      return List.copyOf(switched);
    } finally {
      synchronized (abortLock) {
        ids.forEach(aborts::remove);
        switching.removeAll(ids);
      }
    }
  }

  /** An abort asked for any move of the batch ends the batch, naming who asked. */
  private void checkAborted(List<String> ids) {
    for (String id : ids) {
      String actor = aborts.get(id);
      if (actor != null) {
        throw new MoveFailure("aborted by " + actor);
      }
    }
  }

  /** The row in {@code STOPPING}: a new one, or the operator's {@code QUEUED} one taken over. */
  private String start(String batch, Planned move, MoveSpace.Measured measured, String deploymentId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              PdDatabaseMove row =
                  move.operatorRow() != null ? moves.findById(move.operatorRow().id) : null;
              if (row == null) {
                row = new PdDatabaseMove();
                row.id = move.id();
                row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
                row.createdAt = Instant.now();
              }
              row.batchId = batch;
              row.deploymentId = deploymentId;
              row.sourceBytes = measured.sourceBytes();
              row.targetFreeBytes = measured.targetFreeBytes();
              row.volumeFreeBytes = measured.volumeFreeBytes();
              row.applicationName = move.applicationName();
              row.environmentName = move.environmentName();
              row.resourceName = move.resourceName();
              row.sourceServer = move.sourceServer().wire();
              row.sourceDatabase = move.sourceDatabase();
              row.targetServer = move.targetServer().wire();
              row.targetDatabase = move.targetDatabase();
              row.state = PdDatabaseMoveState.STOPPING;
              row.startedAt = Instant.now();
              if (move.operatorRow() == null) {
                moves.persist(row);
              }
              return row.id;
            });
  }

  /**
   * Scale every service holding a claim of the batch to zero and wait for its tasks to be gone. The
   * service is the claim holder's wire alias — its swarm name — and what it ran is recorded on each
   * of its moves so an abort, or a restart's abort, scales it back to exactly that.
   */
  private void stopServices(List<Planned> planned, List<String> ids) {
    Map<String, List<String>> byService = new LinkedHashMap<>();
    for (int i = 0; i < planned.size(); i++) {
      Planned move = planned.get(i);
      String service = PdNetworks.alias(move.environmentName(), move.claim().applicationName());
      byService.computeIfAbsent(service, s -> new ArrayList<>()).add(ids.get(i));
    }
    for (Map.Entry<String, List<String>> entry : byService.entrySet()) {
      String service = entry.getKey();
      OptionalInt desired = driver.desiredReplicas(service);
      if (desired.isEmpty() || desired.getAsInt() == 0) {
        LOG.infof("Nothing runs as %s, so the move stops nothing", service);
        continue;
      }
      int replicas = desired.getAsInt();
      Optional<Duration> grace = driver.stopGracePeriod(service);
      DeploymentDriver.ScaleResult scaled = driver.scale(service, 0);
      if (!scaled.applied()) {
        throw new MoveFailure("could not stop " + service + " for the move: " + scaled.detail());
      }
      for (String id : entry.getValue()) {
        update(
            id,
            row -> {
              row.serviceName = service;
              row.serviceReplicas = replicas;
            });
      }
      awaitDrained(service, drainWait(stopTimeout, grace), ids);
    }
    for (int i = 0; i < planned.size(); i++) {
      checkAborted(ids);
      Planned move = planned.get(i);
      DatabaseContainers.Outcome closed =
          admin(move.sourceServer(), move.environmentName(), DatabaseScripts.close(move.sourceDatabase(), move.sourceDatabase()));
      if (!closed.ok()) {
        throw new MoveFailure(
            "could not close " + where(move.sourceServer(), move.sourceDatabase()) + ": " + tail(closed.output()));
      }
    }
  }

  /**
   * The deadline {@link #awaitDrained} waits out: {@code max(stopTimeout, grace +
   * DeploymentDriver.RECREATE_DRAIN_MARGIN)}, an empty grace reading as docker's own default of ten
   * seconds (qits-2228). {@code qits-edge-private} declares a {@code stop_grace_period} of {@code
   * 10m} and drains its long-lived connections for up to 9m30s on SIGTERM; the fixed {@code
   * stop-timeout} alone (shipped {@code PT2M}) gave up on it every single time, aborting a move
   * that was never going to finish stopping in two minutes. Package-private for the test.
   */
  static Duration drainWait(Duration stopTimeout, Optional<Duration> grace) {
    Duration effectiveGrace = grace.orElse(DOCKER_DEFAULT_STOP_GRACE_PERIOD);
    Duration graceDeadline = effectiveGrace.plus(DeploymentDriver.RECREATE_DRAIN_MARGIN);
    return stopTimeout.compareTo(graceDeadline) >= 0 ? stopTimeout : graceDeadline;
  }

  private void awaitDrained(String service, Duration wait, List<String> ids) {
    long deadline = System.nanoTime() + wait.toNanos();
    DatabaseContainers.Drain last = DatabaseContainers.Drain.UNKNOWN;
    while (true) {
      checkAborted(ids);
      last = containers.drained(service);
      if (last == DatabaseContainers.Drain.DRAINED) {
        return;
      }
      if (System.nanoTime() >= deadline) {
        throw new MoveFailure(
            service
                + " still had a task "
                + (last == DatabaseContainers.Drain.RUNNING ? "running" : "the runtime could not account for")
                + " after "
                + wait.toSeconds()
                + "s");
      }
      try {
        Thread.sleep(DRAIN_POLL.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new MoveFailure("interrupted while " + service + " stopped");
      }
    }
  }

  /**
   * One move between two names on the same server, renamed in place (qits-2193, the owner's ruling
   * of 2026-11-14): {@code ALTER DATABASE … RENAME TO …} and the role with it, in one transaction,
   * the password set again and {@code CONNECT} granted back — instant, needing no space, where a
   * dump and a restore of a large store loaded the shared postgres for half an hour and died with
   * it (qits-2243). There is nothing to compare: it is the same data under another name. The claim
   * switches with the rest of the batch, in {@link #finishSwitch}.
   *
   * <p><b>Pre-switch, so an abort renames it back</b> — {@link #abortBatch}, with the same script
   * and the names swapped. The rename is one transaction, so after any failure the database is
   * under exactly one of the two names; the way back is idempotent over both, and a restart finding
   * the row {@code RENAMING} or {@code VERIFIED} takes the same way back. Until the claim switches it
   * names the source, so the source name is where the data has to be.
   */
  private void renameInPlace(Planned move, String id, List<String> batch) {
    checkAborted(batch);
    String image;
    try {
      image = admin.image(move.sourceServer(), move.environmentName());
    } catch (ResourceException unreachable) {
      throw new MoveFailure(unreachable.getMessage());
    }
    update(id, row -> row.state = PdDatabaseMoveState.RENAMING);
    DatabaseContainers.Outcome renamed =
        renameShot(
            move.sourceServer(),
            move.environmentName(),
            image,
            move.sourceDatabase(),
            move.targetDatabase(),
            leftover(move),
            move.claim().password(),
            move.takeOver());
    checkAborted(batch);
    if (!renamed.ok()) {
      throw new MoveFailure(
          "the rename of "
              + where(move.sourceServer(), move.sourceDatabase())
              + " to `"
              + move.targetDatabase()
              + "` failed ("
              + verdict(renamed)
              + "): "
              + tail(renamed.output()));
    }
    update(id, row -> row.state = PdDatabaseMoveState.VERIFIED);
  }

  /** The rename-in-place one-shot, either way round; the password, when known, as a secret. */
  private DatabaseContainers.Outcome renameShot(
      DatabaseServer server,
      String environmentName,
      String image,
      String from,
      String to,
      boolean dropLeftover,
      String password) {
    return renameShot(server, environmentName, image, from, to, dropLeftover, password, null);
  }

  /** {@link #renameShot}, first taking over a leftover role's kept copies (qits-2251). */
  private DatabaseContainers.Outcome renameShot(
      DatabaseServer server,
      String environmentName,
      String image,
      String from,
      String to,
      boolean dropLeftover,
      String password,
      List<String> takeOver) {
    return containers.run(
        admin.shot(
            "rename",
            server,
            environmentName,
            image,
            null,
            password == null ? Map.of() : Map.of(DatabaseScripts.ROLE_PASSWORD, password),
            DatabaseScripts.renameInPlace(from, to, dropLeftover, password != null, takeOver)),
        ContainerResourceProvisioner.TIMEOUT);
  }

  /**
   * Whether a row is a move renamed in place that has not switched yet — the abort's word for
   * "rename it back" rather than "drop the target". A same-server row a copy wrote before qits-2193
   * (an interrupted one, met by the restart after this release) is never one: it was {@code
   * EXTRACTING} or {@code INGESTING}, or {@code VERIFIED} with its manifests read.
   */
  static boolean renamePending(PdDatabaseMove row) {
    if (row.sourceServer == null || !row.sourceServer.equals(row.targetServer)) {
      return false;
    }
    return row.state == PdDatabaseMoveState.RENAMING
        || (row.state == PdDatabaseMoveState.VERIFIED && row.sourceCounts == null);
  }

  /**
   * Extract, ingest and compare one move, recording each step. Its volume exists already — {@link
   * #measure} created it. An abort is asked after each step, and before a failed step is reported, so
   * a one-shot the abort killed reads as the abort it was.
   */
  private void copy(Planned move, String id, List<String> batch) {
    checkAborted(batch);
    String volume = VOLUME_PREFIX + id;
    String image;
    try {
      // One image for both containers: the SOURCE server's, so the pg_dump is never older than the
      // server it reads and the pg_restore reads what that pg_dump wrote.
      image = admin.image(move.sourceServer(), move.environmentName());
    } catch (ResourceException unreachable) {
      throw new MoveFailure(unreachable.getMessage());
    }
    update(id, row -> row.state = PdDatabaseMoveState.EXTRACTING);
    DatabaseContainers.Outcome extracted =
        containers.run(
            admin.shot(
                "extract",
                move.sourceServer(),
                move.environmentName(),
                image,
                volume,
                Map.of(),
                DatabaseScripts.extract(move.sourceDatabase()))
                .forMove(id),
            timeout);
    checkAborted(batch);
    Map<String, Long> source = extracted.ok() ? DatabaseScripts.manifest(extracted.output()) : null;
    if (source == null) {
      throw new MoveFailure(
          "the extract of "
              + where(move.sourceServer(), move.sourceDatabase())
              + " failed ("
              + verdict(extracted)
              + "): "
              + tail(extracted.output()));
    }
    String sourceJson = write(source);
    update(
        id,
        row -> {
          row.sourceCounts = sourceJson;
          row.state = PdDatabaseMoveState.INGESTING;
        });

    DatabaseContainers.Outcome ingested =
        containers.run(
            admin.shot(
                "ingest",
                move.targetServer(),
                move.environmentName(),
                image,
                volume,
                Map.of(DatabaseScripts.ROLE_PASSWORD, move.claim().password()),
                DatabaseScripts.ingest(move.targetDatabase(), move.targetDatabase(), leftover(move)))
                .forMove(id),
            timeout);
    checkAborted(batch);
    Map<String, Long> target = ingested.ok() ? DatabaseScripts.manifest(ingested.output()) : null;
    if (target == null) {
      throw new MoveFailure(
          "the ingest into "
              + where(move.targetServer(), move.targetDatabase())
              + " failed ("
              + verdict(ingested)
              + "): "
              + tail(ingested.output()));
    }
    String targetJson = write(target);
    update(id, row -> row.targetCounts = targetJson);

    String difference = DatabaseScripts.firstDifference(source, target);
    if (difference != null) {
      throw new MoveFailure(
          "the copy of "
              + where(move.sourceServer(), move.sourceDatabase())
              + " does not match: "
              + difference);
    }
    update(id, row -> row.state = PdDatabaseMoveState.VERIFIED);
  }

  /**
   * {@link #copy}, streamed (qits-2808): ONE container on both servers' networks — the only
   * container that ever joins two, {@link DatabaseContainers#runMoveStream} — counts the source,
   * makes the target, pipes {@code pg_dump -Fc} into {@code pg_restore} and counts the target
   * ({@link DatabaseScripts#stream}). No volume, no dump on disk.
   *
   * <p>The row is {@code INGESTING} for the whole run, because the target is created inside it: a
   * failure at ANY point — the dump, the restore, a broken pipe between them, the deadline, an
   * operator's abort — is then a failed ingest, and {@link #abortBatch} drops the target, re-opens
   * the source and scales the service back, exactly as for the volume copy. The compare is the
   * volume copy's, over the two manifests the container printed.
   *
   * <p>Its deadline is twice {@code timeout}: the budget the extract and the ingest had between
   * them, now spent by one container.
   */
  private void streamCopy(Planned move, String id, List<String> batch) {
    checkAborted(batch);
    String image;
    try {
      // The source server's image, as in the volume copy: pg_dump never older than what it reads.
      image = admin.image(move.sourceServer(), move.environmentName());
    } catch (ResourceException unreachable) {
      throw new MoveFailure(unreachable.getMessage());
    }
    update(id, row -> row.state = PdDatabaseMoveState.INGESTING);
    DatabaseContainers.OneShot onSource =
        admin.shot(
            DatabaseContainers.STREAM,
            move.sourceServer(),
            move.environmentName(),
            image,
            null,
            Map.of(DatabaseScripts.ROLE_PASSWORD, move.claim().password()),
            DatabaseScripts.stream(
                move.sourceDatabase(), move.targetDatabase(), move.targetDatabase(), leftover(move)));
    Map<String, String> environment = new LinkedHashMap<>(onSource.environment());
    environment.put(DatabaseScripts.SOURCE_HOST, move.sourceServer().host(move.environmentName()));
    environment.put(DatabaseScripts.TARGET_HOST, move.targetServer().host(move.environmentName()));
    DatabaseContainers.OneShot shot =
        new DatabaseContainers.OneShot(
            onSource.purpose(),
            onSource.image(),
            onSource.network(),
            null,
            environment,
            onSource.secrets(),
            onSource.script(),
            id);
    DatabaseContainers.Outcome streamed =
        containers.runMoveStream(shot, admin.network(move.targetServer()), timeout.multipliedBy(2));
    checkAborted(batch);
    Map<String, Long> source = streamed.ok() ? DatabaseScripts.sourceManifest(streamed.output()) : null;
    Map<String, Long> target = streamed.ok() ? DatabaseScripts.manifest(streamed.output()) : null;
    if (source == null || target == null) {
      throw new MoveFailure(
          "the streamed copy of "
              + where(move.sourceServer(), move.sourceDatabase())
              + " into "
              + where(move.targetServer(), move.targetDatabase())
              + " failed ("
              + verdict(streamed)
              + "): "
              + tail(streamed.output()));
    }
    String sourceJson = write(source);
    String targetJson = write(target);
    update(
        id,
        row -> {
          row.sourceCounts = sourceJson;
          row.targetCounts = targetJson;
        });
    String difference = DatabaseScripts.firstDifference(source, target);
    if (difference != null) {
      throw new MoveFailure(
          "the copy of "
              + where(move.sourceServer(), move.sourceDatabase())
              + " does not match: "
              + difference);
    }
    update(id, row -> row.state = PdDatabaseMoveState.VERIFIED);
  }

  /**
   * The switch, for one verified move: the claim takes the target in the same transaction the row
   * enters {@code SWITCHING}, then the source is renamed aside and the volume removed. Idempotent
   * from any point on, which is what lets a restart call it for a row it finds half-way.
   *
   * <p>It ends {@code SWITCHED}, not {@code MOVED} (qits-2249): the move is done only once the
   * deployment it ran for is live — {@link #confirm}, from the cutover — and rolled back otherwise.
   */
  private PdDatabaseMove finishSwitch(String id) {
    PdDatabaseMove switched =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  PdDatabaseMove row = moves.findById(id);
                  if (row.state == PdDatabaseMoveState.VERIFIED) {
                    boolean inPlace = renamePending(row);
                    switchClaim(row);
                    if (!inPlace) {
                      row.keptDatabase = DatabaseScripts.keptName(row.sourceDatabase, Instant.now());
                    }
                    row.state = PdDatabaseMoveState.SWITCHING;
                  }
                  return row;
                });
    if (switched.keptDatabase == null) {
      return finishRenamed(id);
    }
    DatabaseServer source = DatabaseServer.parse(switched.sourceServer);
    DatabaseContainers.Outcome renamed =
        admin(
            source,
            switched.environmentName,
            DatabaseScripts.rename(switched.sourceDatabase, switched.keptDatabase));
    String note = null;
    if (!renamed.ok()) {
      // The claim already points at the target, so this is not a failed move: the source is still
      // closed under its old name, and the retention sweep will try to drop it under the kept one
      // and find nothing. Said so, on the row and in the log.
      note =
          "the source could not be renamed to "
              + switched.keptDatabase
              + " and is still "
              + switched.sourceDatabase
              + ", closed: "
              + tail(renamed.output());
      LOG.warnf("Database move %s: %s", id, note);
    }
    containers.removeVolume(VOLUME_PREFIX + id);
    String detail = note;
    PdDatabaseMove done =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  PdDatabaseMove row = moves.findById(id);
                  row.state = PdDatabaseMoveState.SWITCHED;
                  if (detail != null) {
                    row.detail = detail;
                  }
                  return row;
                });
    LOG.infof(
        "Moved the database %s of %s (%s): %s with %d rows → %s with %d rows; the source is kept"
            + " as %s, and the move is MOVED once deployment %s is live",
        done.resourceName,
        done.applicationName,
        done.environmentName,
        where(DatabaseServer.parse(done.sourceServer), done.sourceDatabase),
        totalOf(done.sourceCounts),
        where(DatabaseServer.parse(done.targetServer), done.targetDatabase),
        totalOf(done.targetCounts),
        done.keptDatabase,
        done.deploymentId);
    return done;
  }

  /**
   * The rest of a switch renamed in place: nothing to rename aside, no volume, no copy to keep — so
   * no {@code kept_database} and no {@code drop_after}, and the retention sweep never meets it. The
   * way back is a rename back, which is a move like this one. {@code SWITCHED} until its deployment is
   * live, like a copy.
   */
  private PdDatabaseMove finishRenamed(String id) {
    PdDatabaseMove done =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  PdDatabaseMove row = moves.findById(id);
                  row.state = PdDatabaseMoveState.SWITCHED;
                  row.dropAfter = null;
                  row.detail = RENAMED_IN_PLACE;
                  return row;
                });
    LOG.infof(
        "Renamed the database %s of %s (%s) in place on %s: %s → %s",
        done.resourceName,
        done.applicationName,
        done.environmentName,
        done.sourceServer,
        done.sourceDatabase,
        done.targetDatabase);
    return done;
  }

  /**
   * The deployment went live on the moved databases (qits-2249): every move it SWITCHED becomes
   * {@code MOVED} — {@code finished_at} now and, for a kept copy, {@code drop_after} its retention
   * on from there, so the sweep's clock starts when the data is in use on the target. Called by the
   * cutover and by the startup sweep's adoption, in the caller's own transaction so the deployment
   * row and its moves say the same thing or neither changes. A row already rolling back is left to
   * its rollback: that decision was made first and stands.
   *
   * @return how many moves it confirmed
   */
  public int confirm(String deploymentId) {
    if (deploymentId == null) {
      return 0;
    }
    int confirmed = 0;
    for (PdDatabaseMove row : moves.listByDeployment(deploymentId)) {
      if (confirm(row)) {
        confirmed++;
      }
    }
    return confirmed;
  }

  /**
   * Whether a move {@code deploymentId} ran is being rolled back (qits-2249) — the startup sweep's
   * question before it adopts a deployment: one whose rollback a restart cut short failed already,
   * whatever image its service still names.
   */
  public boolean rollingBack(String deploymentId) {
    if (deploymentId == null) {
      return false;
    }
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                moves.listByDeployment(deploymentId).stream()
                    .anyMatch(row -> row.state == PdDatabaseMoveState.ROLLING_BACK));
  }

  /** The detail of a move renamed in place. */
  static final String RENAMED_IN_PLACE = "renamed in place";

  /** The claim row takes the target server and database; its password is the one it had. */
  private void switchClaim(PdDatabaseMove move) {
    PdResource claim =
        resources
            .findOne(move.applicationName, move.environmentName, move.resourceName)
            .filter(row -> ResourceProvisioning.RESOURCE_TYPE.equals(row.resourceType))
            .filter(row -> move.sourceDatabase.equals(row.databaseName))
            .orElse(null);
    if (claim == null) {
      // A rename's first deploy: the claim is still the predecessor's, under the same resource name
      // and the source database. The transfer onto the successor is provisioning's, a step later.
      claim =
          resources.listByDatabase(move.sourceDatabase).stream()
              .filter(row -> ResourceProvisioning.RESOURCE_TYPE.equals(row.resourceType))
              .filter(row -> move.environmentName.equals(row.environmentName))
              .filter(row -> move.resourceName.equals(row.resourceName))
              .findFirst()
              .orElse(null);
    }
    if (claim == null) {
      LOG.warnf(
          "Database move %s switched with no claim of %s left on %s — nothing to repoint",
          move.id, move.resourceName, move.sourceDatabase);
      return;
    }
    claim.server = move.targetServer;
    claim.databaseName = move.targetDatabase;
    claim.roleName = move.targetDatabase;
    claim.lastProvisionedAt = Instant.now();
  }

  // --- the abort --------------------------------------------------------------------------------

  /**
   * Undo every move of the batch that has not switched: drop what the ingest created, re-open the
   * source, remove the volume, record {@code ABORTED} with the reason — then scale each stopped
   * service back to what it ran. Each step is idempotent and a failed one is a WARN and the next
   * one still runs: an abort that stopped half-way would leave the application down.
   *
   * <p>A move renamed in place (qits-2193) is renamed BACK instead — {@link #renameBack}, never a
   * drop, since the target name may be where the data is. One whose way back cannot run at all is
   * the exception to "the next step still runs": it is left unfinished and its service stopped, and
   * the next settle pass tries again.
   */
  void abortBatch(String batch, String reason) {
    List<PdDatabaseMove> rows =
        QuarkusTransaction.requiringNew().call(() -> moves.list("batchId = ?1 order by createdAt", batch));
    Map<String, Integer> services = new LinkedHashMap<>();
    Set<String> keptDown = new LinkedHashSet<>();
    for (PdDatabaseMove row : rows) {
      if (row.state.switched() || PdDatabaseMoveState.TERMINAL.contains(row.state)) {
        continue;
      }
      List<String> problems = new ArrayList<>();
      DatabaseServer source = DatabaseServer.parse(row.sourceServer);
      DatabaseServer target = DatabaseServer.parse(row.targetServer);
      String why = reason;
      if (row.detail != null && row.detail.contains(RENAME_BACK_OWED)) {
        // An earlier pass could not rename it back; its reason is the one that stands.
        why = row.detail.substring(0, Math.max(0, row.detail.indexOf("\n[" + RENAME_BACK_OWED)));
      }
      if (renamePending(row)) {
        String unresolved = renameBack(row, problems);
        if (unresolved != null) {
          // The data may be under the target name while the claim still names the source: neither
          // ABORTED nor the service started. The row stays unfinished, so the next settle pass
          // (every observation tick) tries the way back again.
          String owed = why + "\n[" + RENAME_BACK_OWED + ": " + unresolved + "]";
          update(row.id, moved -> moved.detail = owed);
          if (row.serviceName != null) {
            keptDown.add(row.serviceName);
          }
          LOG.errorf(
              "Could not undo the in-place rename of %s (%s) on %s, %s → %s, so its service stays"
                  + " stopped and the next pass tries again: %s",
              row.applicationName,
              row.resourceName,
              row.sourceServer,
              row.sourceDatabase,
              row.targetDatabase,
              unresolved);
          continue;
        }
      } else if (row.state == PdDatabaseMoveState.INGESTING || row.state == PdDatabaseMoveState.VERIFIED) {
        String role = targetRoleUnclaimed(row) ? row.targetDatabase : null;
        DatabaseContainers.Outcome dropped =
            safely(() -> admin(target, row.environmentName, DatabaseScripts.drop(row.targetDatabase, role)));
        if (!dropped.ok()) {
          problems.add("the target " + row.targetDatabase + " was not dropped: " + tail(dropped.output()));
        }
      }
      if (row.state != PdDatabaseMoveState.QUEUED && !renamePending(row)) {
        DatabaseContainers.Outcome reopened =
            safely(() -> admin(source, row.environmentName, DatabaseScripts.reopen(row.sourceDatabase, row.sourceDatabase)));
        if (!reopened.ok()) {
          problems.add("the source " + row.sourceDatabase + " was not re-opened: " + tail(reopened.output()));
        }
        containers.removeVolume(VOLUME_PREFIX + row.id);
      }
      if (row.serviceName != null && row.serviceReplicas != null && row.serviceReplicas > 0) {
        services.putIfAbsent(row.serviceName, row.serviceReplicas);
      }
      String detail =
          problems.isEmpty() ? why : why + "\n[the abort is incomplete: " + String.join("; ", problems) + "]";
      update(
          row.id,
          moved -> {
            moved.state = PdDatabaseMoveState.ABORTED;
            moved.finishedAt = Instant.now();
            moved.detail = detail;
          });
      LOG.warnf(
          "Aborted the move of %s (%s) from %s to %s: %s",
          row.applicationName,
          row.resourceName,
          where(source, row.sourceDatabase),
          where(target, row.targetDatabase),
          detail);
    }
    keptDown.forEach(services::remove);
    services.forEach(
        (service, replicas) -> {
          DeploymentDriver.ScaleResult scaled = driver.scale(service, replicas);
          if (!scaled.applied()) {
            LOG.warnf("Could not scale %s back to %d after an aborted move: %s", service, replicas, scaled.detail());
          }
        });
  }

  // --- the rollback after the switch (qits-2249) ------------------------------------------------

  /**
   * What {@link #rollBack} did: whether every move of the batch is back on its source, a sentence
   * for the deployment's row, the services the moves stopped with the replicas each ran — the ones
   * the caller now starts again on their original spec — and the rows it acted on, which the caller
   * settles with {@link #settleRollback} once it knows whether they started. {@code stopped} is
   * empty when anything is not back: a service whose spec names the source must not start while the
   * data is under the target name.
   */
  public record RolledBack(
      boolean complete, String summary, Map<String, Integer> stopped, List<String> ids) {}

  /** The opening words of a {@code ROLLING_BACK} row's detail; the reason it rolls back follows. */
  static final String ROLLING_BACK_PREFIX = "rolling back after the switch: ";

  /** The opening words of a move rolled back after its switch, {@code ABORTED}. */
  static final String ROLLED_BACK_PREFIX = "rolled back after the switch: ";

  /** The mark on a {@code ROLLING_BACK} row whose database could not be put back yet. */
  static final String ROLLBACK_INCOMPLETE = "the rollback is incomplete";

  /** The mark on a {@code ROLLING_BACK} row whose database is back but whose service did not start. */
  static final String START_OWED = "the service start is owed";

  /**
   * Undo moves that already SWITCHED, because the deployment they ran for did not go live (qits-2249,
   * the owner's ruling of 2026-11-14: a failed move rolls back and restores the original service;
   * "FAILED after the switch, application DOWN" is not an end state). First, durably, every row
   * becomes {@code ROLLING_BACK} — the intent a restart or a failed step resumes from. Then, for each
   * move whose claim still names its target:
   *
   * <ol>
   *   <li>the claim holder's service is stopped again when anything is running — a successor that
   *       started on the target and crash-loops must not hold it while it is renamed;
   *   <li><b>renamed in place</b>: renamed BACK ({@link #renameShot}, names swapped, the claim's
   *       password set again) — never a drop, the data is under the target name; <b>a copy</b>: the
   *       kept source renamed back and re-opened ({@link DatabaseScripts#restoreKept});
   *   <li>the claim switched back onto the source (server, database, role; password unchanged);
   *   <li>a copy's target dropped — its role too, when no claim on that server uses it — which is
   *       not the data: the source is.
   * </ol>
   *
   * A move whose claim already names its source was put back by an earlier pass and is not touched
   * again — nor is its service stopped again: what is owed there is only its start. Every row stays
   * {@code ROLLING_BACK}: {@link #settleRollback} ends it {@code ABORTED} once its service runs. A
   * move whose source cannot be put back keeps its claim on the target, where the data is, says why
   * in its detail ({@value #ROLLBACK_INCOMPLETE}), and NO service is handed back to start; the next
   * settle pass tries again.
   */
  public RolledBack rollBack(List<PdDatabaseMove> switched, String reason) {
    List<String> problems = new ArrayList<>();
    List<String> done = new ArrayList<>();
    Map<String, Integer> stopped = new LinkedHashMap<>();
    List<PdDatabaseMove> rows = new ArrayList<>();
    for (PdDatabaseMove listed : switched) {
      PdDatabaseMove row = read(listed.id);
      if (row == null || !PdDatabaseMoveState.AWAITING_DEPLOYMENT.contains(row.state)) {
        continue;
      }
      if (row.state == PdDatabaseMoveState.SWITCHED) {
        // The intent, written before anything is stopped or renamed: from here on every pass —
        // and a restart's — resumes the rollback rather than confirming or forgetting the move.
        String why = ROLLING_BACK_PREFIX + reason;
        update(
            row.id,
            moved -> {
              moved.state = PdDatabaseMoveState.ROLLING_BACK;
              moved.detail = why;
            });
        row.state = PdDatabaseMoveState.ROLLING_BACK;
        row.detail = why;
      }
      rows.add(row);
      if (row.serviceName != null && row.serviceReplicas != null && row.serviceReplicas > 0) {
        stopped.putIfAbsent(row.serviceName, row.serviceReplicas);
      }
    }
    List<PdDatabaseMove> onTarget = rows.stream().filter(this::claimOnTarget).toList();
    if (!onTarget.isEmpty()) {
      for (String service : stopped.keySet()) {
        try {
          OptionalInt desired = driver.desiredReplicas(service);
          if (desired.isPresent() && desired.getAsInt() > 0) {
            Optional<Duration> grace = driver.stopGracePeriod(service);
            DeploymentDriver.ScaleResult scaled = driver.scale(service, 0);
            if (!scaled.applied()) {
              throw new MoveFailure("could not stop " + service + " again for the rollback: " + scaled.detail());
            }
            // A rollback is never cut short by an operator abort: no row ids to check.
            awaitDrained(service, drainWait(stopTimeout, grace), List.of());
          }
        } catch (RuntimeException failure) {
          problems.add(String.valueOf(failure.getMessage()));
        }
      }
    }
    boolean complete = true;
    for (PdDatabaseMove row : rows) {
      String base = firstLine(row.detail);
      if (onTarget.contains(row)) {
        String unresolved;
        try {
          unresolved = undoSwitch(row, problems);
        } catch (RuntimeException e) {
          unresolved = "the way back threw: " + e;
        }
        if (unresolved != null) {
          complete = false;
          String owed = base + "\n[" + ROLLBACK_INCOMPLETE + ": " + unresolved + "]";
          update(row.id, moved -> moved.detail = owed);
          LOG.errorf(
              "Could not roll back the database move %s of %s (%s), %s → %s; the next pass tries"
                  + " again: %s",
              row.id,
              row.applicationName,
              row.resourceName,
              where(DatabaseServer.parse(row.targetServer), row.targetDatabase),
              where(DatabaseServer.parse(row.sourceServer), row.sourceDatabase),
              unresolved);
          problems.add(unresolved);
          continue;
        }
        LOG.warnf(
            "Rolled back the database move %s of %s (%s): %s is back on %s",
            row.id,
            row.applicationName,
            row.resourceName,
            row.resourceName,
            where(DatabaseServer.parse(row.sourceServer), row.sourceDatabase));
      }
      update(row.id, moved -> moved.detail = base);
      done.add(
          "`"
              + row.resourceName
              + "` back on "
              + where(DatabaseServer.parse(row.sourceServer), row.sourceDatabase)
              + (row.keptDatabase == null ? " (renamed back)" : " (the kept source restored, the target dropped)"));
    }
    String summary =
        String.join("; ", done)
            + (problems.isEmpty() ? "" : (done.isEmpty() ? "" : "; ") + "[" + String.join("; ", problems) + "]");
    return new RolledBack(
        complete,
        summary,
        complete ? Map.copyOf(stopped) : Map.of(),
        rows.stream().map(row -> row.id).toList());
  }

  /**
   * The end of a rollback whose database half is done (qits-2249): with {@code owed} null every
   * service it stopped runs again, so each row is {@code ABORTED} — {@code drop_after} cleared, the
   * detail {@code rolled back after the switch: <reason>}, which also makes the target a leftover
   * the next attempt may clear. Otherwise the rows stay {@code ROLLING_BACK} marked {@value
   * #START_OWED}, and the next settle pass starts what did not start.
   */
  public void settleRollback(List<String> ids, String owed) {
    for (String id : ids) {
      update(
          id,
          row -> {
            if (row.state != PdDatabaseMoveState.ROLLING_BACK) {
              return;
            }
            String reason = reasonOf(row.detail);
            if (owed == null) {
              row.state = PdDatabaseMoveState.ABORTED;
              row.finishedAt = Instant.now();
              row.dropAfter = null;
              row.detail = ROLLED_BACK_PREFIX + reason;
            } else {
              row.detail = ROLLING_BACK_PREFIX + reason + "\n[" + START_OWED + ": " + owed + "]";
            }
          });
    }
  }

  /** The reason a {@code ROLLING_BACK} row rolls back, off its detail's first line. */
  private static String reasonOf(String detail) {
    String line = firstLine(detail);
    return line.startsWith(ROLLING_BACK_PREFIX) ? line.substring(ROLLING_BACK_PREFIX.length()) : line;
  }

  private static String firstLine(String text) {
    if (text == null) {
      return "";
    }
    int newline = text.indexOf('\n');
    return newline < 0 ? text : text.substring(0, newline);
  }

  /** Whether the claim a switched move pointed at its target still names that target. */
  private boolean claimOnTarget(PdDatabaseMove row) {
    return QuarkusTransaction.requiringNew().call(() -> switchedClaim(row).isPresent());
  }

  /**
   * One switched move's way back to its source; null when the source is the claim's again and open,
   * otherwise why not (the claim then still names the target). Cosmetic trouble — a target that
   * would not drop — is added to {@code problems} and does not stop the rollback.
   */
  private String undoSwitch(PdDatabaseMove row, List<String> problems) {
    DatabaseServer source = DatabaseServer.parse(row.sourceServer);
    DatabaseServer target = DatabaseServer.parse(row.targetServer);
    if (row.keptDatabase == null && row.sourceServer.equals(row.targetServer)) {
      String password =
          QuarkusTransaction.requiringNew()
              .call(() -> switchedClaim(row).map(claim -> claim.password).orElse(null));
      DatabaseContainers.Outcome back =
          safely(
              () ->
                  renameShot(
                      source,
                      row.environmentName,
                      admin.image(source, row.environmentName),
                      row.targetDatabase,
                      row.sourceDatabase,
                      false,
                      password));
      if (!back.ok()) {
        return "the rename back of "
            + where(target, row.targetDatabase)
            + " to `"
            + row.sourceDatabase
            + "` failed ("
            + verdict(back)
            + "): "
            + tail(back.output());
      }
      switchClaimBack(row);
      return null;
    }
    if (row.keptDatabase != null) {
      DatabaseContainers.Outcome restored =
          safely(() -> admin(source, row.environmentName, DatabaseScripts.restoreKept(row.keptDatabase, row.sourceDatabase)));
      if (!restored.ok()) {
        return "the kept source "
            + where(source, row.keptDatabase)
            + " could not be put back as `"
            + row.sourceDatabase
            + "`: "
            + tail(restored.output());
      }
    } else {
      // A copy whose switch never got as far as renaming the source aside: it is under its own name.
      DatabaseContainers.Outcome reopened =
          safely(() -> admin(source, row.environmentName, DatabaseScripts.reopen(row.sourceDatabase, row.sourceDatabase)));
      if (!reopened.ok()) {
        return "the source " + where(source, row.sourceDatabase) + " could not be re-opened: " + tail(reopened.output());
      }
    }
    switchClaimBack(row);
    String role = targetRoleUnclaimed(row) ? row.targetDatabase : null;
    DatabaseContainers.Outcome dropped =
        safely(() -> admin(target, row.environmentName, DatabaseScripts.drop(row.targetDatabase, role)));
    if (!dropped.ok()) {
      problems.add("the target " + where(target, row.targetDatabase) + " was not dropped: " + tail(dropped.output()));
    }
    return null;
  }

  /** The claim a switched move pointed at its target — whichever application holds it now. */
  private Optional<PdResource> switchedClaim(PdDatabaseMove row) {
    return resources.listByDatabase(row.targetDatabase).stream()
        .filter(claim -> ResourceProvisioning.RESOURCE_TYPE.equals(claim.resourceType))
        .filter(claim -> row.environmentName.equals(claim.environmentName))
        .filter(claim -> row.resourceName.equals(claim.resourceName))
        .filter(claim -> row.targetServer.equals(DatabaseServer.parse(claim.server).wire()))
        .findFirst();
  }

  /** {@link #switchClaim} the other way round: the claim takes its source again. */
  private void switchClaimBack(PdDatabaseMove row) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                switchedClaim(row)
                    .ifPresentOrElse(
                        claim -> {
                          claim.server = row.sourceServer;
                          claim.databaseName = row.sourceDatabase;
                          claim.roleName = row.sourceDatabase;
                          claim.lastProvisionedAt = Instant.now();
                        },
                        () ->
                            LOG.warnf(
                                "Database move %s rolled back with no claim of %s left on %s — nothing to repoint",
                                row.id, row.resourceName, row.targetDatabase)));
  }

  /** The mark on a row whose in-place rename an abort still owes undoing. */
  static final String RENAME_BACK_OWED = "the rename back is owed";

  /**
   * The way back of a move renamed in place: the same script with the names swapped, run only while
   * the claim still names the source. Idempotent over both states the one-transaction rename can
   * have left — renamed (it renames back) or not (it renames nothing, and re-opens the source).
   * Should the way back itself fail, the source re-opened under its own name is enough: it IS
   * there, so the rename never ran or was undone, and only a leftover under the target name remains.
   *
   * @return null when the source is back under its own name and open (anything less than clean is
   *     added to {@code problems}); otherwise why not — the row must not be closed on that
   */
  private String renameBack(PdDatabaseMove row, List<String> problems) {
    DatabaseServer server = DatabaseServer.parse(row.sourceServer);
    Optional<Claimed> claim = inPlaceClaim(row);
    if (claim.isPresent() && row.targetDatabase.equals(claim.get().database())) {
      // Something already switched the claim onto the target: the data is where the claim is.
      problems.add("the claim already holds " + row.targetDatabase + ", so nothing was renamed back");
      return null;
    }
    String password = claim.map(Claimed::password).orElse(null);
    DatabaseContainers.Outcome back =
        safely(
            () ->
                renameShot(
                    server,
                    row.environmentName,
                    admin.image(server, row.environmentName),
                    row.targetDatabase,
                    row.sourceDatabase,
                    false,
                    password));
    if (back.ok()) {
      return null;
    }
    DatabaseContainers.Outcome reopened =
        safely(() -> admin(server, row.environmentName, DatabaseScripts.reopen(row.sourceDatabase, row.sourceDatabase)));
    if (reopened.ok()) {
      problems.add(
          "the rename back failed ("
              + tail(back.output())
              + "), but the source is there under its own name and re-opened");
      return null;
    }
    return "the rename back failed: " + tail(back.output()) + "; re-opening the source failed: " + tail(reopened.output());
  }

  /** The claim an in-place move of {@code row} concerns, under either of its two names. */
  private Optional<Claimed> inPlaceClaim(PdDatabaseMove row) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                java.util.stream.Stream.of(row.sourceDatabase, row.targetDatabase)
                    .flatMap(database -> resources.listByDatabase(database).stream())
                    .filter(claim -> ResourceProvisioning.RESOURCE_TYPE.equals(claim.resourceType))
                    .filter(claim -> row.environmentName.equals(claim.environmentName))
                    .filter(claim -> row.resourceName.equals(claim.resourceName))
                    .filter(claim -> row.sourceServer.equals(DatabaseServer.parse(claim.server).wire()))
                    .findFirst()
                    .map(
                        claim ->
                            new Claimed(
                                claim.id,
                                claim.applicationName,
                                claim.databaseName,
                                DatabaseServer.parse(claim.server),
                                claim.password)));
  }

  /** Whether no claim on the target server is the target role — so an abort may drop it. */
  private boolean targetRoleUnclaimed(PdDatabaseMove row) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                resources.list("roleName = ?1 and server = ?2", row.targetDatabase, row.targetServer).isEmpty());
  }

  // --- a restart, and the retention -------------------------------------------------------------

  /**
   * Settle every move a previous process — or a step of this one that failed — left in a word it
   * never leaves (boot, and every observation tick after it): a batch with no move past the switch
   * ABORTS, the service scaled back up on its untouched source; a batch past it is decided by its
   * DEPLOYMENT ({@link #settleSwitched}, qits-2249): confirmed {@code MOVED} when that deployment went
   * live, otherwise rolled back and its stopped services started again on their source. An
   * operator's move still {@code QUEUED} lost the redeploy it was waiting for with the queue, and is
   * refused. Runs on the deploy worker, where no move of this process can be in flight.
   */
  public void settleInterrupted(boolean atBoot) {
    List<PdDatabaseMove> unfinished =
        QuarkusTransaction.requiringNew().call(() -> moves.listUnfinished());
    Set<String> batches = new LinkedHashSet<>();
    for (PdDatabaseMove row : unfinished) {
      if (row.state == PdDatabaseMoveState.QUEUED) {
        // Only at boot: between ticks, a QUEUED row is an operator's move waiting in the worker's
        // queue behind this very pass.
        if (atBoot) {
          refuse(row, "the deployer restarted before the redeploy this move was waiting for ran");
          // A restart between the space check and the start leaves the measured volume behind.
          containers.removeVolume(VOLUME_PREFIX + row.id);
        }
        continue;
      }
      batches.add(row.batchId);
    }
    for (String batch : batches) {
      List<PdDatabaseMove> rows =
          QuarkusTransaction.requiringNew().call(() -> moves.list("batchId = ?1 order by createdAt", batch));
      boolean switched = rows.stream().anyMatch(row -> row.state.switched());
      try {
        if (switched) {
          // A switch the restart cut short is finished first — the claims already point at the
          // targets — and then the whole batch waits on, is confirmed by, or is rolled back with
          // its deployment.
          for (PdDatabaseMove row : rows) {
            if (row.state == PdDatabaseMoveState.VERIFIED || row.state == PdDatabaseMoveState.SWITCHING) {
              finishSwitch(row.id);
            }
          }
          settleSwitched(
              QuarkusTransaction.requiringNew()
                  .call(() -> moves.list("batchId = ?1 order by createdAt", batch)),
              atBoot);
        } else {
          abortBatch(batch, "the deployer restarted mid-move, so the move was undone");
        }
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not settle the interrupted database move %s; the next pass tries again", batch);
      }
    }
  }

  /** The deployment a switched batch ran for, as plain values — what {@link #settleSwitched} decides by. */
  private record Judged(
      String id,
      String applicationName,
      String environmentId,
      PdDeploymentStatus status,
      String imageTag,
      String version) {}

  /**
   * One batch past its switch, decided by its deployment (qits-2249, the owner's ruling of
   * 2026-11-14: a deployment with a database move ends with the service running — live on the target,
   * or rolled back onto the source):
   *
   * <ul>
   *   <li><b>still running on this worker</b> — its own {@code finish} decides; nothing here;
   *   <li><b>{@code ACTIVE}</b> and nothing rolling back — it went live on the targets, and the cutover
   *       that should have said so did not: the moves are confirmed {@code MOVED};
   *   <li><b>anything else</b> — {@code FAILED} by the startup sweep (the restart came before the
   *       service was applied), {@code SUPERSEDED} (named, not yet applied, or reverted by the
   *       orchestrator), a rollback a restart or a failed step left {@code ROLLING_BACK}: the moves are
   *       ROLLED BACK ({@link #rollBack}, which resumes from wherever the claims are) and every
   *       service they stopped is started again on its source ({@link #startStopped}); only then
   *       are the rows {@code ABORTED}. What did not get that far is said on the rows and the next
   *       pass drives it on.
   * </ul>
   *
   * The deployment is the rows' own ({@code deployment_id}, V24), or for a row written before it —
   * a switch a restart cut short in the release before — the place's newest.
   */
  private void settleSwitched(List<PdDatabaseMove> rows, boolean atBoot) {
    List<PdDatabaseMove> awaiting =
        rows.stream().filter(row -> PdDatabaseMoveState.AWAITING_DEPLOYMENT.contains(row.state)).toList();
    if (awaiting.isEmpty()) {
      return;
    }
    PdDatabaseMove first = awaiting.get(0);
    Judged deployment = QuarkusTransaction.requiringNew().call(() -> deploymentOf(awaiting));
    if (deployment == null) {
      LOG.warnf(
          "The database move %s of %s is past its switch and names no deployment on record to settle it"
              + " by; it is left as it is",
          first.batchId, first.applicationName);
      return;
    }
    if (worker.runsHere(deployment.id())) {
      return;
    }
    boolean rollingBack = awaiting.stream().anyMatch(row -> row.state == PdDatabaseMoveState.ROLLING_BACK);
    if (!rollingBack && deployment.status() == PdDeploymentStatus.ACTIVE) {
      List<String> ids = awaiting.stream().map(row -> row.id).toList();
      QuarkusTransaction.requiringNew().run(() -> ids.forEach(id -> confirm(moves.findById(id))));
      LOG.infof(
          "The database move %s of %s went live with deployment %s; confirmed MOVED",
          first.batchId, first.applicationName, deployment.id());
      return;
    }
    String reason =
        deployment.status() == PdDeploymentStatus.QUEUED || deployment.status() == PdDeploymentStatus.STARTING
            ? "the deployer restarted before deployment " + deployment.id() + " was live"
            : "deployment " + deployment.id() + " ended " + deployment.status() + " before it was live";
    RolledBack database = rollBack(awaiting, reason);
    if (!database.complete()) {
      return; // said at ERROR on the rows; the next pass tries the way back again
    }
    String batch = first.batchId;
    if (!atBoot && !startDue(batch)) {
      return;
    }
    Started started = startStopped(database.stopped(), deployment);
    settleRollback(database.ids(), started.owed());
    if (started.owed() != null) {
      startAttempts.put(batch, Instant.now());
      LOG.errorf(
          "The database move %s of %s is rolled back onto its source, but not every service it stopped"
              + " runs again; the next pass tries again: %s",
          batch, first.applicationName, started.owed());
      return;
    }
    startAttempts.remove(batch);
    String stamp =
        "[rolled back: deployment "
            + deployment.id()
            + " did not go live after its database move switched, so the move was undone ("
            + database.summary()
            + ") and "
            + started.summary()
            + "]";
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDeployment row = deployments.findById(deployment.id());
              if (row == null) {
                return;
              }
              if (row.status == PdDeploymentStatus.QUEUED
                  || row.status == PdDeploymentStatus.STARTING
                  || row.status == PdDeploymentStatus.ACTIVE) {
                row.status = PdDeploymentStatus.FAILED;
                row.finishedAt = Instant.now();
              }
              row.detail = row.detail == null || row.detail.isBlank() ? stamp : stamp + "\n" + row.detail;
            });
    LOG.warnf(
        "Rolled back the database move %s of %s after %s: %s; %s",
        batch, first.applicationName, reason, database.summary(), started.summary());
  }

  /** {@link #confirm(String)} for one managed row: {@code SWITCHED} → {@code MOVED}. */
  private boolean confirm(PdDatabaseMove row) {
    if (row == null || row.state != PdDatabaseMoveState.SWITCHED) {
      return false;
    }
    row.state = PdDatabaseMoveState.MOVED;
    row.finishedAt = Instant.now();
    row.dropAfter = row.keptDatabase == null ? null : row.finishedAt.plus(retention);
    return true;
  }

  /** The deployment the rows ran for, or for rows written before V24 the place's newest. */
  private Judged deploymentOf(List<PdDatabaseMove> rows) {
    PdDatabaseMove first = rows.get(0);
    String id = rows.stream().map(row -> row.deploymentId).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    PdDeployment deployment;
    if (id != null) {
      deployment = deployments.findById(id);
    } else {
      deployment =
          environments.list().stream()
              .filter(environment -> first.environmentName.equals(environment.name))
              .findFirst()
              .flatMap(tier -> deployments.newestForPlace(first.applicationName, tier.id))
              .orElse(null);
    }
    return deployment == null
        ? null
        : new Judged(
            deployment.id,
            deployment.applicationName,
            deployment.environmentId,
            deployment.status,
            deployment.imageTag(),
            deployment.version);
  }

  /** What {@link #startStopped} did: a sentence for the deployment row, and what is still owed. */
  private record Started(String summary, String owed) {}

  /**
   * The services a rolled-back batch stopped, started again on their source (qits-2249). Asked of
   * the runtime per service, because after a restart nothing in memory says what was applied:
   *
   * <ul>
   *   <li>it runs a spec that is NOT the failed deployment's — untouched, or reverted by the
   *       orchestrator to the one the move scaled to zero, naming the source — so it is SCALED back
   *       to the replicas the move recorded;
   *   <li>it runs the failed deployment's own spec, which names the target, or it is gone (a rename's
   *       stop-old removed its predecessor) — so it is STARTED from its newest {@code ACTIVE}
   *       deployment through the ordinary deploy path on the claims as they now are ({@link
   *       #startOnClaims}, the start door's own path).
   * </ul>
   */
  private Started startStopped(Map<String, Integer> stopped, Judged failed) {
    List<String> started = new ArrayList<>();
    List<String> owed = new ArrayList<>();
    for (Map.Entry<String, Integer> entry : stopped.entrySet()) {
      String service = entry.getKey();
      int replicas = entry.getValue();
      Optional<DeploymentDriver.RunningImage> running;
      try {
        running = driver.runningImage(service);
      } catch (RuntimeException e) {
        owed.add(service + " could not be inspected: " + e.getMessage());
        continue;
      }
      boolean failedSpec =
          running.isPresent()
              && failed.imageTag() != null
              && ImageRefs.carries(running.get().imageRef(), failed.imageTag());
      if (running.isPresent() && !failedSpec) {
        DeploymentDriver.ScaleResult scaled;
        try {
          scaled = driver.scale(service, replicas);
        } catch (RuntimeException e) {
          scaled = new DeploymentDriver.ScaleResult(DeploymentDriver.ScaleOutcome.REFUSED, e.toString());
        }
        if (scaled.applied()) {
          started.add(service + " scaled back to " + replicas + " on its original spec");
        } else {
          owed.add(service + " could NOT be scaled back to " + replicas + ": " + scaled.detail());
        }
        continue;
      }
      String problem = startFromActive(service, failed);
      if (problem == null) {
        started.add(service + " started from its last ACTIVE deployment on its claims");
      } else {
        owed.add(problem);
      }
    }
    return new Started(
        started.isEmpty() ? "nothing was running to start again" : String.join("; ", started),
        owed.isEmpty() ? null : String.join("; ", owed));
  }

  /**
   * Start {@code service} from the newest {@code ACTIVE} deployment that ran under its name, on the
   * claims as they are now: null when that redeploy went live, otherwise why not.
   */
  private String startFromActive(String service, Judged failed) {
    PdDeployment active =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    deployments
                        .find(
                            "containerName = ?1 and status = ?2 and id <> ?3 order by createdAt desc",
                            service,
                            PdDeploymentStatus.ACTIVE,
                            failed.id())
                        .firstResultOptional()
                        .orElse(null));
    if (active == null) {
      return service + " has no ACTIVE deployment to start it from";
    }
    String application = active.applicationName;
    String environmentId = active.environmentId;
    try {
      PdEnvironment tier = environments.require(environmentId);
      Live live = QuarkusTransaction.requiringNew().call(() -> coordinates(application, active));
      startOnClaims(application, tier.name, live);
    } catch (RuntimeException e) {
      return service + " could not be started from " + active.id + ": " + e.getMessage();
    }
    PdDeployment outcome =
        QuarkusTransaction.requiringNew()
            .call(() -> deployments.newestForPlace(application, environmentId).orElse(null));
    if (outcome != null && outcome.status == PdDeploymentStatus.ACTIVE) {
      return null;
    }
    return service
        + " was not started: the redeploy of "
        + application
        + "@"
        + versionOf(active)
        + " ended "
        + (outcome == null ? "nowhere" : outcome.status + (outcome.detail == null ? "" : ": " + firstLine(outcome.detail)));
  }

  private static String versionOf(PdDeployment row) {
    return row.version != null ? row.version : row.imageTag();
  }

  /**
   * When the start of a rolled-back batch's services last failed, by batch — memory, on purpose: a
   * start through the deploy path reads a spec and pulls an image, so a pass retries it no sooner
   * than {@code start-retry} after a failed one, while a cheap scale is retried on every pass. A
   * restart forgets it and tries at once, which is what a boot should do.
   */
  private final Map<String, Instant> startAttempts = new ConcurrentHashMap<>();

  /** How long a failed start of a rolled-back batch's services waits before the next pass retries it. */
  @ConfigProperty(name = "qits.deployments.database-move.start-retry")
  Duration startRetry;

  private boolean startDue(String batch) {
    Instant last = startAttempts.get(batch);
    return last == null || !Instant.now().isBefore(last.plus(startRetry));
  }

  // --- starting an application on its claims (qits-2249) --------------------------------------

  /**
   * The applications being started on their claims right now, by {@code <application>|<tier>} —
   * what {@link #plan} reads to plan NO move for them. Written and read on the worker alone, like
   * {@link #held}.
   */
  private final Set<String> stayingPut = ConcurrentHashMap.newKeySet();

  /**
   * Redeploy {@code live} through the ordinary deploy path, on the worker and synchronously, with
   * every postgres resource provisioned where its claim IS (qits-2249): {@link #plan} plans no move
   * for it, so the bindings name the claims' current databases whatever this version's spec
   * resolves. The break-glass start, and the rollback's start of a service whose spec was the
   * failed deployment's. Must run on the worker.
   */
  void startOnClaims(String applicationName, String environmentName, Live live) {
    onClaims(
        applicationName,
        environmentName,
        () ->
            worker.redeploy(
                live.repository(), live.releasedName(), live.version(), live.packageName()));
  }

  /**
   * Run {@code deploy} — a deployment of {@code applicationName} in {@code environmentName}, on the
   * worker and synchronously — with NO database move planned for that place: every postgres
   * resource is provisioned where its claim is. {@link #startOnClaims}' bracket, and the rollback
   * door's (qits-2779): a rollback puts the CODE back, never the data, so an earlier version whose
   * spec resolved its databases elsewhere is still started on the claims as they are. Must run on
   * the worker.
   */
  void onClaims(String applicationName, String environmentName, Runnable deploy) {
    String key = applicationName + "|" + environmentName;
    stayingPut.add(key);
    try {
      deploy.run();
    } finally {
      stayingPut.remove(key);
    }
  }

  /** What the start door queued: the {@code ACTIVE} deployment it redeploys, and its version. */
  public record StartQueued(String deploymentId, String version) {}

  /**
   * The start door's half (qits-2249, {@code POST /applications/{id}/start}): the coordinates of the
   * place's newest {@code ACTIVE} deployment read now, on the request thread — a release no request
   * is on record for is a 409 here rather than a log line — then {@link #startOnClaims} queued on
   * the worker. The caller has already refused a place with anything in flight.
   */
  public StartQueued queueStart(PdDeployment active, String environmentName, String actor) {
    String application = active.applicationName;
    Live live = QuarkusTransaction.joiningExisting().call(() -> coordinates(application, active));
    worker.enqueueOperation(
        "Starting " + application + "@" + live.version() + " on its claims",
        () -> startOnClaims(application, environmentName, live));
    LOG.infof(
        "%s asked to start %s in %s: redeploying %s@%s on its current claims",
        actor == null ? "An operator" : actor, application, environmentName, application, live.version());
    return new StartQueued(active.id, live.version());
  }

  /**
   * Queue a redeploy of the version serving {@code application} in {@code tier} — found the way
   * the move door finds it ({@link #live}) — through {@link DeployService#redeploy}, the manual
   * door's semantics, behind whatever the worker already holds. The egress secret hand-over's
   * second step ({@link EgressSecretHandOvers}, qits-2523): the next update {@code --env-rm}s a
   * setting the store no longer holds. A place with nothing serving is a {@link ConflictException}.
   *
   * @return the version queued
   */
  String queueRedeployOfLive(String application, PdEnvironment tier, String description) {
    Live live = live(application, tier);
    worker.enqueueOperation(
        description + ": redeploying " + application + "@" + live.version(),
        () ->
            worker.redeploy(
                live.repository(), live.releasedName(), live.version(), live.packageName()));
    return live.version();
  }

  /**
   * Drop every kept copy whose retention is over — and, when no claim on that server still uses it,
   * the role that owned it — and stamp {@code dropped_at}. A failure is a WARN and the next tick
   * tries again; nothing is stamped that was not dropped.
   */
  public void sweepExpired() {
    List<PdDatabaseMove> expired =
        QuarkusTransaction.requiringNew().call(() -> moves.listExpired(Instant.now()));
    for (PdDatabaseMove row : expired) {
      DatabaseServer source = DatabaseServer.parse(row.sourceServer);
      boolean roleUnused =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      resources.list("roleName = ?1 and server = ?2", row.sourceDatabase, row.sourceServer).isEmpty());
      DatabaseContainers.Outcome dropped =
          safely(
              () ->
                  admin(
                      source,
                      row.environmentName,
                      DatabaseScripts.drop(row.keptDatabase, roleUnused ? row.sourceDatabase : null)));
      if (!dropped.ok()) {
        LOG.warnf(
            "Could not drop the kept copy %s of a database move (%s): %s",
            row.keptDatabase, row.id, tail(dropped.output()));
        continue;
      }
      update(row.id, moved -> moved.droppedAt = Instant.now());
      LOG.infof(
          "Dropped %s, the copy %s left behind when it moved to %s%s",
          where(source, row.keptDatabase),
          row.applicationName,
          where(DatabaseServer.parse(row.targetServer), row.targetDatabase),
          roleUnused ? ", and its role " + row.sourceDatabase : "");
    }
  }

  // --- the operator's door ----------------------------------------------------------------------

  /** What the door answers: the queued move, and a note when it overrides the spec. */
  public record Accepted(PdDatabaseMove move, String note) {}

  /**
   * An operator's move, queued: {@code POST /database-moves}. Decided here, on the request thread, so
   * every refusal is an answer rather than a log line under a 202 — then queued on the deploy worker
   * as a REDEPLOY of the version that is live, whose provisioning step runs the move against this
   * target and whose deployment then starts the service against it.
   *
   * <p><b>A redeploy, because a moved database is only half a move.</b> The running service's spec
   * holds the old address; nothing short of a deployment hands it the new one. And a deployment is
   * where a move already runs — so this door does not run a move of its own, it hands the deployment
   * a target ({@link #held}) for one resource.
   *
   * <p>The target defaults to the rule and {@code resolve()} of the LIVE version's spec, read from
   * the git host now. {@code server} and {@code database} override it; an override the spec disagrees
   * with is accepted, and the answer says the next deployment moves it back.
   */
  public Accepted request(
      String applicationName, String resourceName, String server, String database, String actor) {
    String application = PdIdentifiers.requireName(applicationName, "application name");
    String resource = resourceName == null ? null : PdIdentifiers.requireResourceName(resourceName);
    DatabaseServer overrideServer;
    try {
      overrideServer = server == null ? null : DatabaseServer.parse(server);
    } catch (IllegalArgumentException wrong) {
      throw new BadRequestException(wrong.getMessage());
    }
    String overrideDatabase = database == null ? null : PdIdentifiers.requireDatabaseName(database);
    if (BootResourceRegistration.APPLICATION.equals(application)) {
      throw new ConflictException(
          BootResourceRegistration.APPLICATION
              + "'s own databases move only with its own deployment, when its exposure changes:"
              + " its successor moves them before it starts (qits-2209)");
    }
    PdEnvironment tier =
        environments
            .platformEnvironment()
            .orElseThrow(
                () -> new ConflictException("no environment is designated, so nothing is deployed to move"));

    List<PdResource> claims =
        QuarkusTransaction.joiningExisting()
            .call(
                () ->
                    resources.listByApplication(application, tier.name).stream()
                        .filter(row -> ResourceProvisioning.RESOURCE_TYPE.equals(row.resourceType))
                        .filter(row -> row.databaseName != null)
                        .toList());
    if (claims.isEmpty()) {
      throw new NotFoundException(application + " holds no database in " + tier.name);
    }
    PdResource claim;
    if (resource != null) {
      claim =
          claims.stream()
              .filter(row -> row.resourceName.equals(resource))
              .findFirst()
              .orElseThrow(
                  () ->
                      new NotFoundException(
                          application + " holds no database as `" + resource + "` in " + tier.name));
    } else if (claims.size() == 1) {
      claim = claims.get(0);
    } else {
      throw new BadRequestException(
          application
              + " holds "
              + claims.size()
              + " databases ("
              + claims.stream().map(row -> row.resourceName).sorted().collect(Collectors.joining(", "))
              + ") — name one with `resource`");
    }

    Live live = live(application, tier);
    SpecSource.DeploymentSpec spec = liveSpec(live);
    DatabaseServer specServer = DatabaseServer.forExposure(spec.exposure());
    String specDatabase =
        ResourceProvisioning.resolve(application, spec.resources()).stream()
            .filter(r -> r.type() == ResourceSpec.Type.POSTGRESQL)
            .filter(r -> r.name().equals(claim.resourceName))
            .map(ResourceProvisioning.Resolved::database)
            .findFirst()
            .orElseThrow(
                () ->
                    new ConflictException(
                        application
                            + "@"
                            + live.version()
                            + " no longer declares `"
                            + claim.resourceName
                            + "`, so a redeploy would not provision it"));
    DatabaseServer targetServer = overrideServer != null ? overrideServer : specServer;
    String targetDatabase = overrideDatabase != null ? overrideDatabase : specDatabase;
    DatabaseServer claimServer = DatabaseServer.parse(claim.server);
    if (claimServer == targetServer && claim.databaseName.equals(targetDatabase)) {
      throw new ConflictException(
          "nothing to move: `" + claim.resourceName + "` of " + application + " already is " + where(targetServer, targetDatabase));
    }
    if (targetServer != claimServer && !admin.deployed(targetServer, tier.name)) {
      throw new ConflictException(
          "the move of `"
              + claim.resourceName
              + "` of "
              + application
              + " is "
              + deferral(targetServer, tier.name));
    }
    resources.listByDatabase(targetDatabase).stream()
        .filter(row -> !row.id.equals(claim.id))
        // Only a claim on the target server itself: each tier has its own servers (qits-2261).
        .filter(row -> tier.name.equals(row.environmentName))
        .filter(row -> DatabaseServer.parse(row.server) == targetServer)
        .findFirst()
        .ifPresent(
            row -> {
              throw new ConflictException(
                  "`" + targetDatabase + "` is already provisioned for " + row.applicationName);
            });

    PdDatabaseMove row = new PdDatabaseMove();
    row.id = Ids.newId().toString();
    row.batchId = row.id;
    row.applicationName = application;
    row.environmentName = tier.name;
    row.resourceName = claim.resourceName;
    row.sourceServer = claimServer.wire();
    row.sourceDatabase = claim.databaseName;
    row.targetServer = targetServer.wire();
    row.targetDatabase = targetDatabase;
    row.specServer = specServer.wire();
    row.specDatabase = specDatabase;
    row.origin = PdDatabaseMove.Origin.OPERATOR;
    row.requestedBy = actor;
    row.state = PdDatabaseMoveState.QUEUED;
    row.createdAt = Instant.now();
    QuarkusTransaction.requiringNew().run(() -> moves.persist(row));

    String key = key(application, tier.name, claim.resourceName);
    String moveId = row.id;
    worker.enqueueOperation(
        "The database move " + moveId + " of " + application,
        () -> {
          held.put(key, moveId);
          try {
            worker.redeploy(live.repository(), live.releasedName(), live.version(), live.packageName());
          } finally {
            held.remove(key);
            settleUnconsumed(moveId, application, tier.id, live.version());
          }
        });
    LOG.infof(
        "%s asked to move `%s` of %s from %s to %s; queued as move %s with a redeploy of %s",
        actor == null ? "An operator" : actor,
        claim.resourceName,
        application,
        where(claimServer, claim.databaseName),
        where(targetServer, targetDatabase),
        moveId,
        live.version());
    String note =
        targetServer == specServer && targetDatabase.equals(specDatabase)
            ? null
            : "this overrides the spec: the next deployment of "
                + application
                + " moves it back to "
                + where(specServer, specDatabase)
                + ", which its spec resolves to";
    return new Accepted(row, note);
  }

  /**
   * What is live for an application in a tier, and the coordinates to redeploy it by.
   * Package-private for the rollback door ({@link ApplicationScaling#rollback}, qits-2779), which
   * resolves an earlier served row's coordinates the same way.
   */
  record Live(
      String version,
      String variant,
      RepositoryRef repository,
      String releasedName,
      String packageName) {}

  /** The words of a deployment that served its place — what the door redeploys. */
  private static final Set<PdDeploymentStatus> SERVED =
      Set.of(PdDeploymentStatus.ACTIVE, PdDeploymentStatus.SCALED_TO_ZERO);

  /**
   * The words of an attempt that ended without going live — skipped, newest first, on the way to the
   * deployment that served before it. A deployment that failed AFTER its move switched leaves the
   * service stopped and a {@code FAILED} row on top (qits-orchestrator, 2026-11-13); the door has to
   * see past it, or the one recovery an operator has — a move back, redeploying the version that
   * served — would be a 409.
   */
  private static final Set<PdDeploymentStatus> DID_NOT_GO_LIVE =
      Set.of(
          PdDeploymentStatus.FAILED,
          PdDeploymentStatus.ROLLED_BACK,
          PdDeploymentStatus.IMAGE_MISSING);

  /**
   * The newest deployment of the place that served it: the newest row when it is {@code ACTIVE} or
   * {@code SCALED_TO_ZERO}, else the first such row under a run of attempts that did not go live.
   * Anything else on the way — a deployment in flight, a decommissioned or retired place — is a 409.
   */
  private Live live(String application, PdEnvironment tier) {
    return QuarkusTransaction.joiningExisting()
        .call(
            () -> {
              PdDeployment serving = null;
              for (PdDeployment row : deployments.listForPlaceNewestFirst(application, tier.id)) {
                if (SERVED.contains(row.status)) {
                  serving = row;
                  break;
                }
                if (!DID_NOT_GO_LIVE.contains(row.status)) {
                  break;
                }
              }
              if (serving == null) {
                throw new ConflictException(
                    application
                        + " has no deployment serving in "
                        + tier.name
                        + " to redeploy against the moved database");
              }
              return coordinates(application, serving);
            });
  }

  /**
   * The coordinates to redeploy one deployment row's version by, off its deployment request — never
   * off anything a caller sent. Package-private for the rollback door ({@link
   * ApplicationScaling#rollback}, qits-2779), whose target row is an earlier served one rather than
   * the live one; a row no request is on record for is the same 409 here as for the start door.
   */
  Live coordinates(String application, PdDeployment serving) {
    PdDeploymentRequest request =
        requests
            .find("deploymentId = ?1", serving.id)
            .firstResultOptional()
            .orElseThrow(
                () ->
                    new ConflictException(
                        "no release request is on record for "
                            + application
                            + "@"
                            + serving.version
                            + ", so there is nothing to redeploy"));
    if (request.repoId == null || serving.version == null) {
      throw new ConflictException(
          application + "'s live deployment names no released version of a repository");
    }
    PdOwedRelease named = named(request, serving.version);
    String packageName =
        request.packageName != null ? request.packageName : named == null ? null : named.packageName;
    String projectId =
        request.projectId != null ? request.projectId : named == null ? null : named.projectId;
    String released = PackageNames.applicationOf(packageName);
    return new Live(
        serving.version,
        request.variant,
        new RepositoryRef(request.repoId, projectId, named == null ? null : named.repoName),
        released != null ? released : application,
        packageName);
  }

  /**
   * The newest accepted release that names the live deployment's repository — the only place this
   * component learns a repository's NAME, which the spec read needs: the git host serves {@code
   * /git/<repoId>} to qits-projects alone, so an id-addressed read is a 403 for this caller.
   *
   * <p><b>Three tries, most exact first.</b> The release that put this very version live, by its
   * package. Then any release of the same repository: the request row of a redeploy through the
   * manual door ({@code POST /events/software-released} — qits-projects' "deploy again", a replay)
   * records no package and opens no obligation, so an exact match is absent for exactly the
   * deployments a person last touched (qits-2175, qits-orchestrator@2026.1113.141108). The rename
   * subscriber keeps every row of a repository on its current name, so the newest is as good as the
   * one that matched. Last, any release of the same package, for a repository whose own rows carry
   * no name. Null when the deployer has never been told a name for it.
   *
   * <p>Package-private because the approval of a held request reads its spec by the same name
   * ({@code DeployService.approve}, qits-2268).
   */
  PdOwedRelease named(PdDeploymentRequest request, String version) {
    if (request.packageName != null) {
      Optional<PdOwedRelease> exact =
          owed.find(
                  "packageName = ?1 and version = ?2 and repoName is not null",
                  request.packageName,
                  version)
              .firstResultOptional();
      if (exact.isPresent()) {
        return exact.get();
      }
    }
    Optional<PdOwedRelease> sameRepository = owed.newestNamedOfRepository(request.repoId);
    if (sameRepository.isPresent()) {
      return sameRepository.get();
    }
    return request.packageName == null
        ? null
        : owed.newestNamedOfPackage(request.packageName).orElse(null);
  }

  private SpecSource.DeploymentSpec liveSpec(Live live) {
    try {
      String path =
          live.variant() == null ? SpecSource.SPEC_PATH : SpecSource.variantPath(live.variant());
      return specs.read(live.repository(), SpecSource.tagRev(live.version()), path).spec();
    } catch (RuntimeException unreadable) {
      if (!live.repository().nameAddressed()) {
        LOG.warnf(
            "The spec of %s@%s was asked for by repository id %s, having no name on record: %s",
            live.releasedName(), live.version(), live.repository().repoId(), unreadable.getMessage());
        throw new BadGatewayException(
            "could not read the spec of the live version "
                + live.version()
                + ": the name of its repository "
                + live.repository().repoId()
                + " is unknown here — no release this deployer accepted names it — and the git host"
                + " serves a spec by repository id to qits-projects only",
            unreadable);
      }
      throw new BadGatewayException(
          "could not read the spec of the live version " + live.version() + ": " + unreadable.getMessage(),
          unreadable);
    }
  }

  /** An operator's move its redeploy never reached: refused, naming what the deployment said. */
  private void settleUnconsumed(String moveId, String application, String environmentId, String version) {
    PdDatabaseMove row = read(moveId);
    if (row == null || row.state != PdDatabaseMoveState.QUEUED) {
      return;
    }
    String what =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    deployments
                        .newestForPlace(application, environmentId)
                        .map(d -> d.status + (d.detail == null ? "" : ": " + d.detail))
                        .orElse("no deployment"));
    refuse(row, "the redeploy of " + application + "@" + version + " never reached its provisioning — " + what);
  }

  /**
   * An operator's abort of a running move: {@code POST /database-moves/{id}/abort} (qits-2243). It
   * runs on the request thread, because the worker is the thread a running extract or ingest blocks:
   * it records who asked, then kills the one-shots of every move of the batch ({@link
   * DatabaseContainers#kill}). The worker sees the flag after its step — the killed one returns at
   * once — and aborts the batch the way every failure does ({@link #abortBatch}): the target dropped,
   * the source re-opened, the volume removed, the service scaled back, the row {@code ABORTED} with
   * {@code aborted by <actor>}.
   *
   * <p>Accepted from {@code STOPPING} to {@code VERIFIED}. Refused with a 409: a {@code QUEUED} move —
   * nothing of it runs yet, and its redeploy refuses it if it cannot run (refusing it here instead
   * would race that redeploy for the row); a terminal one; and one at {@code SWITCHING} or later,
   * where the claim already points at the target and an abort would strand it.
   *
   * @return the move as it was when the abort was asked
   */
  public PdDatabaseMove abort(String id, String actor) {
    String who = actor == null || actor.isBlank() ? "an operator" : actor;
    PdDatabaseMove row;
    List<String> batch;
    synchronized (abortLock) {
      row = QuarkusTransaction.requiringNew().call(() -> moves.findById(id));
      if (row == null) {
        throw new NotFoundException("no database move " + id);
      }
      if (row.state == PdDatabaseMoveState.QUEUED) {
        throw new ConflictException(
            "the move " + id + " is still QUEUED behind its redeploy: nothing of it runs yet to abort");
      }
      if (PdDatabaseMoveState.TERMINAL.contains(row.state)) {
        throw new ConflictException("the move " + id + " is already " + row.state);
      }
      if (row.state.switched() || switching.contains(id)) {
        throw new ConflictException(
            "the move "
                + id
                + " is past its switch: the claim already points at the target, so an abort would"
                + " strand it — it finishes with its deployment, or is rolled back when that does not"
                + " go live");
      }
      aborts.putIfAbsent(id, who);
      String batchId = row.batchId;
      batch =
          QuarkusTransaction.requiringNew()
              .call(() -> moves.list("batchId = ?1", batchId).stream().map(r -> r.id).toList());
    }
    LOG.warnf(
        "%s asked to abort the database move %s of %s at %s", who, id, row.applicationName, row.state);
    for (String member : batch) {
      try {
        containers.kill(member);
      } catch (RuntimeException e) {
        LOG.warnf("Could not kill the one-shots of the move %s: %s", member, e.getMessage());
      }
    }
    return row;
  }

  // --- the read surface -------------------------------------------------------------------------

  public List<PdDatabaseMove> list(String applicationName) {
    return QuarkusTransaction.joiningExisting()
        .call(
            () ->
                applicationName == null
                    ? moves.listAll(LIST_LIMIT)
                    : moves.listByApplication(applicationName, LIST_LIMIT));
  }

  public Optional<PdDatabaseMove> find(String id) {
    return QuarkusTransaction.joiningExisting().call(() -> moves.findByIdOptional(id));
  }

  // --- small things -----------------------------------------------------------------------------

  /** One statement against a server's {@code postgres} database, as the admin, in a one-shot. */
  private DatabaseContainers.Outcome admin(DatabaseServer server, String environmentName, String script) {
    String image = admin.image(server, environmentName);
    return containers.run(
        admin.shot("admin", server, environmentName, image, null, Map.of(), script),
        ContainerResourceProvisioner.TIMEOUT);
  }

  private static DatabaseContainers.Outcome safely(java.util.function.Supplier<DatabaseContainers.Outcome> step) {
    try {
      return step.get();
    } catch (RuntimeException e) {
      return new DatabaseContainers.Outcome(-1, String.valueOf(e.getMessage()), false);
    }
  }

  private void recordRefusal(Planned move, String refusal, String batch, MoveSpace.Measured measured) {
    if (move.operatorRow() != null) {
      if (measured != null) {
        update(
            move.operatorRow().id,
            row -> {
              row.sourceBytes = measured.sourceBytes();
              row.targetFreeBytes = measured.targetFreeBytes();
              row.volumeFreeBytes = measured.volumeFreeBytes();
            });
      }
      refuse(move.operatorRow(), refusal);
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = new PdDatabaseMove();
              row.id = move.id();
              row.batchId = batch;
              row.applicationName = move.applicationName();
              row.environmentName = move.environmentName();
              row.resourceName = move.resourceName();
              row.sourceServer = move.sourceServer().wire();
              row.sourceDatabase = move.sourceDatabase();
              row.targetServer = move.targetServer().wire();
              row.targetDatabase = move.targetDatabase();
              row.origin = PdDatabaseMove.Origin.DEPLOYMENT;
              row.state = PdDatabaseMoveState.REFUSED;
              row.detail = refusal;
              if (measured != null) {
                row.sourceBytes = measured.sourceBytes();
                row.targetFreeBytes = measured.targetFreeBytes();
                row.volumeFreeBytes = measured.volumeFreeBytes();
              }
              row.createdAt = Instant.now();
              row.finishedAt = row.createdAt;
              moves.persist(row);
            });
  }

  private void refuse(PdDatabaseMove row, String detail) {
    update(
        row.id,
        moved -> {
          moved.state = PdDatabaseMoveState.REFUSED;
          moved.finishedAt = Instant.now();
          moved.detail = detail;
        });
    LOG.warnf("Database move %s of %s refused: %s", row.id, row.applicationName, detail);
  }

  private PdDatabaseMove read(String id) {
    return QuarkusTransaction.requiringNew().call(() -> moves.findById(id));
  }

  private void update(String id, java.util.function.Consumer<PdDatabaseMove> change) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              PdDatabaseMove row = moves.findById(id);
              if (row != null) {
                change.accept(row);
              }
            });
  }

  private String write(Map<String, Long> counts) {
    try {
      return json.writeValueAsString(new TreeMap<>(counts));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("a manifest that will not serialise", e);
    }
  }

  private long totalOf(String counts) {
    if (counts == null) {
      return 0;
    }
    try {
      return DatabaseScripts.total(json.readValue(counts, COUNTS));
    } catch (JsonProcessingException e) {
      return -1;
    }
  }

  static String key(String application, String environment, String resource) {
    return application + "|" + environment + "|" + resource;
  }

  static String where(DatabaseServer server, String database) {
    return server.wire() + "/" + database;
  }

  private static String verdict(DatabaseContainers.Outcome outcome) {
    return outcome.timedOut() ? "timed out" : "exit " + outcome.exitCode();
  }

  private static String tail(String output) {
    String text = output == null ? "" : output.strip();
    return text.length() <= 800 ? text : "…" + text.substring(text.length() - 800);
  }

  /** A step of the move failed; the batch aborts with this sentence. */
  private static final class MoveFailure extends RuntimeException {
    MoveFailure(String message) {
      super(message, null, false, false);
    }
  }
}
