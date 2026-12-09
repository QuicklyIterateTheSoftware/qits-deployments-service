package eu.wohlben.qits.deployments.swarmhost;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Health;
import eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Mount;
import eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Publish;
import eu.wohlben.qits.containers.driver.swarm.ServiceSpec.UpdatePolicy;
import eu.wohlben.qits.containers.driver.swarm.ServiceUpdate;
import eu.wohlben.qits.deployments.deployments.control.AccessShape;
import eu.wohlben.qits.deployments.deployments.control.DatabaseMoves;
import eu.wohlben.qits.deployments.deployments.control.DeclaredShape;
import eu.wohlben.qits.deployments.deployments.control.DeployedIdentity;
import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.DeploymentExtrasSource;
import eu.wohlben.qits.deployments.deployments.control.DeploymentIdentifiers;
import eu.wohlben.qits.deployments.deployments.control.DeploymentSpecParser;
import eu.wohlben.qits.deployments.deployments.control.ExtrasSnapshot;
import eu.wohlben.qits.deployments.deployments.control.HealthGate;
import eu.wohlben.qits.deployments.deployments.control.DockerCredentialFile;
import eu.wohlben.qits.deployments.deployments.control.ResourceProvisioning;
import eu.wohlben.qits.deployments.deployments.control.SelfMove;
import eu.wohlben.qits.deployments.deployments.control.ServiceExtras;
import eu.wohlben.qits.deployments.environments.control.PdIdentifiers;
import eu.wohlben.qits.deployments.environments.control.PdNetworks;
import eu.wohlben.qits.deployments.deployments.control.PublicClaimTables;
import eu.wohlben.qits.trust.TrustAnchors;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The swarm implementation of {@link DeploymentDriver}: a deployed application is a <b>service</b>,
 * and a replace is {@code docker service update --image} on it.
 *
 * <p><b>The whole cutover is flags.</b> {@code --update-order start-first} is the overlap, {@code
 * --update-monitor} is the gate window, {@code --update-failure-action rollback} is the rollback,
 * {@code --rollback-order} is the same overlap on the way back, {@code --stop-grace-period} is how
 * long a stopped task is given before SIGKILL (see {@link #updateFlags}), and a task does not
 * enter DNS until its healthcheck passes — measured on this host: while a task was {@code
 * Starting}, {@code getent hosts} answered nothing for its name while the VIP already existed. So there is no predecessor to find, nothing to stop, nothing to
 * restart and nobody to referee: this class issues one command and then reads a verdict.
 *
 * <p><b>The name is the address, and that is the one thing to keep in mind reading this.</b> {@code
 * container_name} does not exist in swarm — a task container is {@code
 * <service>.<slot>.<taskid>} — so the service NAME is what peers resolve, which makes it the wire
 * alias and makes a replace an update of the same service rather than a second container beside the
 * first. Every question this component asks afterwards ({@code awaitConverged}, {@code observe},
 * the environment teardown) is a service query, never a container name match.
 *
 * <p><b>The topology collapses to two overlays, and it is not a simplification for its own
 * sake.</b> {@code service update --network-add} recreates the task, so a hub-and-spoke topology —
 * one network per application, joined after the fact by every hub — would turn a single deployment
 * into a restart storm across the platform. So a service declares its whole membership at create
 * time, and the membership is ONE overlay: {@code qits.deployments.swarm.flat-network}
 * (attachable, so plain {@code docker run} containers — CI steps, workspaces, agents — keep working
 * on it) — or, for a {@code private} service, the encrypted {@code
 * qits.deployments.swarm.private-network}, and <b>never the two at once</b> (qits-2174): a service on
 * both would be a bridge between them, so {@link #apply} refuses any argv that attaches both, and
 * the one network is written on the service as {@link #PLACEMENT_LABEL}. {@code qits-platform} was a
 * third, and went with the plane whose services ran on it; {@link #removeLeftoverPlatformNetwork}
 * removes the overlay once nothing is left on it, and a service still attached to it is drift. The
 * per-application networks the caller asks for are dropped, deliberately and out loud.
 *
 * <p><b>What a service keeps across an update</b> is its mounts, its networks and its published
 * ports: {@link #buildUpdateArgv} changes the image, the identity labels, the environment and the
 * update policy, and nothing else — bar a mount in {@link #RETIRED_MOUNT_TARGETS} nothing states
 * any more, which it removes (qits-2266), and whose named volumes {@link #removeRetiredVolumes}
 * then removes once nothing uses them. Changing the SHAPE of a service — another port, a new alias —
 * is therefore a {@code service rm} and a redeploy, which is the honest reading of it: a change of
 * shape is not a deployment.
 *
 * <p><b>A DECLARED volume is the one shape change a deployment performs for itself</b>, and the
 * distinction is what a repository said rather than what an operator did: {@code volumes:} in
 * {@code .config/qits/deployments.yml} is the application stating the storage it needs, and a
 * statement no deployment can ever honour would be worse than no key at all. So {@link #apply}
 * asks whether the live service has each declared volume, and a missing one makes this deployment
 * a {@code service rm} and a create — never an update with a mount bolted on, which swarm has no
 * flag for. The rule is one-directional and the asymmetry is load-bearing: see {@link
 * #missingDeclaredVolume}.
 *
 * <p><b>A declared network ALIAS is the second, and it arrived for the same reason</b>: an
 * attachment is restated whole or not at all, {@link #buildUpdateArgv} states no networks, and so
 * an alias reaches a LIVE service only on its next create. So {@link #apply} asks the same question
 * of the aliases, one-directionally and with the same refusal to act on an inspect that failed, and
 * each service recreates once, on its own next deployment, and matches for good afterwards. See
 * {@link #missingDeclaredAlias}. <b>The declarations are deployment config's alone now</b> — the
 * derived half was the environment-qualified alias a platform service was granted beside its bare
 * name, which was the staged half of the plane's own deletion and has nothing left to stage.
 *
 * <p><b>Two verbs here are not swarm-shaped at all</b>, and they are kept for what they answer:
 * {@code docker pull} classifies a missing image (swarm pulls on its own, but a task that never
 * starts is a much worse way to learn that nothing published this build), and {@code docker network
 * ls} reads the membership bookkeeping back whatever created the networks.
 *
 * <p><b>What a deployment adds beyond its image</b> — mounts, published ports, groups, environment
 * — is {@link ServiceExtras}, stated in deployment config and rendered here in swarm's own words.
 * Nothing translates a {@code docker run} argv any more: config states the intent, and the one
 * intent swarm cannot express — a publish bound to an ip — is refused rather than widened. The
 * repository's own {@code binds:}, {@code publishes:} and {@code aliases:} ({@link DeclaredShape})
 * are folded into the same statement first, the declaration winning wherever both name one target,
 * port or alias — see {@link #shapeOf}. They follow the extras' rules exactly: rendered by the
 * create only, and a declared alias missing from a live service forces the recreate.
 *
 * <p><b>There is no plane to read at all.</b> Every spec that reaches this class carries a tier, the
 * environment label and {@code QITS_ENVIRONMENT} are written for all of them, the wire alias is
 * {@code <env>-<app>} for all of them, and {@code qits.platform.deployments.target} is written by
 * nothing and read by nothing — the environment teardown reaps by the environment label alone again,
 * because the second filter existed only to keep a platform service from going down with a tier it
 * merely served. See {@link #removeEnvironmentContainers}.
 *
 * <p><b>One consequence of that rename is not handled here and cannot be.</b> A service is found by
 * NAME, the name is the wire alias, and the nine services that were the plane are running under
 * their old bare names — so the first deployment of each under this code finds nothing, CREATES
 * {@code <env>-<app>}, and leaves the bare-named service running. {@link #reap} is a no-op under
 * swarm (a replace is an update of the same service), so nothing retires it. That is an operator's
 * hand step, in a stated order, and AGENTS.md's <i>Retiring the plane's bare-named services</i> is
 * the whole of it.
 *
 * <p><b>The one piece of a self-update swarm does not do for us is the row.</b> The instance that
 * issues the update on its own service dies before the outcome exists, so the deployment stays
 * {@code STARTING} until an instance boots that can settle it — from {@link #runningImage}, the
 * image the service is running, which is the only reading that tells a completed succession from a
 * rolled-back one.
 */
@ApplicationScoped
public class SwarmDeploymentDriver implements DeploymentDriver {

  private static final Logger LOG = Logger.getLogger(SwarmDeploymentDriver.class);

  private static final Duration APPLY_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration INSPECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(30);

  /** How often {@link #awaitConverged} asks swarm where the update got to. */
  private static final Duration CONVERGE_POLL = Duration.ofSeconds(1);

  /**
   * How often a removed service's task containers are asked after (qits-2118). How LONG is the
   * spec's own: its {@code stop_grace_period} plus {@link DeploymentDriver#RECREATE_DRAIN_MARGIN} —
   * see {@link #drainDeadline}. The fixed ten one-second polls this replaced were shorter than the
   * thirty-second grace a postgres is given, so the give-up arm was the ordinary path for exactly
   * the service it existed to protect.
   */
  private static final Duration TWIN_DRAIN_WAIT = Duration.ofSeconds(1);

  /**
   * A network is removable roughly a second after the services on it go, not immediately —
   * measured. So a teardown retries rather than reporting a failure that is only a moment early.
   */
  private static final int NETWORK_REMOVE_ATTEMPTS = 5;

  private static final Duration NETWORK_REMOVE_WAIT = Duration.ofSeconds(1);

  /** Lines of service log kept as a failed convergence's diagnosis. */
  private static final int LOG_TAIL_LINES = 200;

  /**
   * Lines of ONE failed task's own log kept beside the service-wide tail — smaller, because there
   * are up to {@link #FAILED_TASKS_KEPT} of them and a task that died at boot says why in a few.
   */
  private static final int TASK_LOG_TAIL_LINES = 100;

  /** {@code docker service ps}'s filter for the current generation's tasks. */
  private static final String DESIRED_RUNNING = "desired-state=running";

  /** {@code docker service ps}'s template for a task's state phrase alone. */
  private static final String CURRENT_STATE_FORMAT = "{{.CurrentState}}";

  /** How many of the deployed image's failed tasks a failure detail names, newest first. */
  static final int FAILED_TASKS_KEPT = 3;

  /**
   * One task per line, for {@link #failedTasks}: id | image | desired state | current state |
   * error. The error is docker's free text and the one field that could carry a {@code |}, so it
   * is last and read as the remainder of the line.
   */
  static final String TASK_EVIDENCE_FORMAT =
      "{{.ID}}|{{.Image}}|{{.DesiredState}}|{{.CurrentState}}|{{.Error}}";

  /**
   * What swarm calls the update it is in the middle of, what it says about it, and <b>when it
   * started</b>. A service that has never been updated has no {@code UpdateStatus} at all, which is
   * why the format prints an empty state rather than failing — see {@link #awaitConverged}.
   *
   * <p><b>{@code StartedAt} sits in the middle on purpose.</b> The message is free text from the
   * daemon and is the one field that could contain a {@code |}, so it is read as the remainder of
   * the line; a timestamp behind it would be whatever the message left over.
   */
  static final String UPDATE_STATUS_FORMAT =
      "{{if .UpdateStatus}}{{.UpdateStatus.State}}|{{.UpdateStatus.StartedAt}}"
          + "|{{.UpdateStatus.Message}}{{else}}||{{end}}";

  /**
   * The startup sweep's evidence: what the service runs, then the same update status as wording.
   * One format because both fields sit on the object one {@code service inspect} returns.
   */
  static final String RUNNING_IMAGE_FORMAT =
      "{{.Spec.TaskTemplate.ContainerSpec.Image}}|" + UPDATE_STATUS_FORMAT;

  /**
   * The environment the live service carries, one {@code KEY=VALUE} per line — what an update
   * diffs against so it can state a REMOVAL as well as an addition. It reads the SPEC rather than a
   * running task: the spec is what the next task would inherit, and it is what an update rewrites.
   */
  static final String SPEC_ENV_FORMAT =
      "{{range .Spec.TaskTemplate.ContainerSpec.Env}}{{println .}}{{end}}";

  /**
   * The mounts the live service carries, one {@code <source>|<target>} per line — what a declared
   * volume is looked for in. It reads the SPEC rather than a running task for {@link
   * #SPEC_ENV_FORMAT}'s reason: the spec is what the next task would inherit.
   *
   * <p>A service with no mounts prints nothing, which is the honest answer and the one that makes a
   * declaration reach an application that never had a volume.
   */
  static final String SPEC_MOUNTS_FORMAT =
      "{{range .Spec.TaskTemplate.ContainerSpec.Mounts}}{{.Source}}|{{.Target}}{{println}}{{end}}";

  /**
   * Mount targets a live service sheds on its next UPDATE when nothing it is deployed with still
   * mounts them (qits-2266) — the one exception to an update stating no mounts. See {@link
   * #retiredMountRemovals}.
   *
   * <p>{@code /work/config} is the bootstrap seed stack's {@code qits-<x>-config} volume, the
   * docker config the deployer, qits-containers and qits-system were seeded with. Nothing declares
   * it any more and its contents are dead — every puller now writes its own credential under
   * {@code /tmp/qits-docker} at boot — but an in-place update keeps every mount, so it rode along
   * forever, and Quarkus, whose working directory is {@code /work}, still loaded its stale {@code
   * application.properties}. A list of named targets and never a diff: see {@link
   * #missingDeclaredVolume} for why "remove what nothing declares" would be an estate-wide outage.
   *
   * <p>The mount's volumes go too, once nothing uses them: {@link #RETIRED_VOLUMES}.
   */
  static final Set<String> RETIRED_MOUNT_TARGETS = Set.of("/work/config");

  /**
   * The named volumes behind {@link #RETIRED_MOUNT_TARGETS} — the seed stack's three {@code
   * qits-<x>-config} — which {@link #removeRetiredVolumes} removes once no service spec mounts them
   * and no live container holds them (qits-2266). Named, never a pattern and never "volumes nothing
   * uses": a volume nothing mounts this minute is very often somebody's data.
   */
  static final List<String> RETIRED_VOLUMES =
      List.of("qits-deployments-config", "qits-containers-config", "qits-system-config");

  /**
   * Every service's name, then each mount source it states, {@code |}-separated — one line per
   * service of one {@code service inspect}: what {@link #retiredVolumeVerdict} looks a retired
   * volume up in.
   */
  static final String SERVICE_MOUNT_SOURCES_FORMAT =
      "{{.Spec.Name}}{{range .Spec.TaskTemplate.ContainerSpec.Mounts}}|{{.Source}}{{end}}";

  /** A container's id and its state word, for {@link #retiredVolumeVerdict}. */
  static final String CONTAINER_STATE_FORMAT = "{{.ID}} {{.State}}";

  /**
   * The container states a retired volume's holder may be in and still be removed: swarm keeps the
   * old spec's dead tasks as history, and {@code volume rm} refuses while any of them exists.
   */
  private static final Set<String> SPENT_CONTAINER_STATES = Set.of("exited", "dead", "created");

  /** Set once a sweep found every {@link #RETIRED_VOLUMES} gone: no further sweep asks anything. */
  private volatile boolean retiredVolumesGone;

  /**
   * Every network alias the live service carries, one per line, across all of its attachments —
   * what a declared alias is looked for in. It reads the SPEC for {@link #SPEC_ENV_FORMAT}'s
   * reason: the spec is what the next task inherits, and it is the half an operator's {@code
   * --network-rm}/{@code --network-add} rewrites.
   *
   * <p><b>The attachment's network is deliberately not printed, and not matched on.</b> The daemon
   * resolves a network NAME to its id when it stores the spec, so {@code .Target} here is an id
   * like {@code n0mb1...} and never {@code qits-net} — matching the shared overlay by name would
   * match nothing on every service alive, read as "no aliases at all", and recreate the estate. The
   * union over attachments is the safe reading and costs nothing in truth: this driver emits
   * aliases on the shared overlay and nowhere else, so the union IS that attachment's set.
   *
   * <p>A service with no aliases prints nothing, which is the honest answer and the one that makes
   * a declaration reach a service that never had one — every platform service today.
   */
  static final String SPEC_NETWORK_ALIASES_FORMAT =
      "{{range .Spec.TaskTemplate.Networks}}{{range .Aliases}}{{println .}}{{end}}{{end}}";

  /**
   * The networks a live service's spec attaches it to, one per line. <b>The daemon stores the
   * network's ID here, not its name</b> — the CLI resolves a name when it writes the spec — so
   * every reader matches a line against both a network's name and its ID ({@link #networkId}).
   */
  static final String SPEC_CAPABILITIES_FORMAT =
      "{{range .Spec.TaskTemplate.ContainerSpec.CapabilityAdd}}{{println .}}{{end}}";

  static final String SPEC_NETWORK_TARGETS_FORMAT =
      "{{range .Spec.TaskTemplate.Networks}}{{println .Target}}{{end}}";

  /**
   * The resolvers a live service's spec hands its tasks (qits-2117), as JSON — {@code
   * {"Nameservers":["10.231.0.5","1.1.1.1"]}}, or {@code {}}/{@code null} for a service created with
   * no {@code --dns}. Read for the order, which is the whole point: the private edge's VIP has to be
   * FIRST. See {@link #nameservers}.
   */
  static final String SPEC_DNS_FORMAT = "{{json .Spec.TaskTemplate.ContainerSpec.DNSConfig}}";

  /**
   * A service's virtual IPs, one {@code <NetworkID> <Addr>} line each — the runner's {@code
   * PrivateEdge.VIPS_FORMAT}, read by hand for the same reason: the native image is spared a JSON
   * binding for three fields.
   */
  static final String VIPS_FORMAT =
      "{{range .Endpoint.VirtualIPs}}{{.NetworkID}} {{.Addr}}{{\"\\n\"}}{{end}}";

  /**
   * A service's name, off {@code service inspect} — what {@link #derivedUpstreams} asks for right
   * after {@code service ls -q} answers a service's id (qits-2586). {@code service ls -q} TRUNCATES
   * that id to 12 characters, while the {@code com.docker.swarm.service.name} label swarm puts on
   * every task container carries it in full, so filtering a task lookup on the truncated id never
   * matches: the name is what both sides can agree on.
   */
  static final String SERVICE_NAME_FORMAT = "{{.Spec.Name}}";

  /** The comment line docker writes into a container's resolv.conf naming its upstream servers. */
  static final String EXT_SERVERS = "# ExtServers:";

  /**
   * The public edge's application name. It and its variants ({@code qits-edge-<variant>}) never
   * get resolvers: the edge resolves the world for the world, and its variants resolve for
   * themselves until they are retired (qits-3261).
   */
  static final String PUBLIC_EDGE_APPLICATION = "qits-edge";

  /** A docker object id as {@code network inspect} and {@code service ls -q} print one. */
  private static final Pattern DOCKER_ID = Pattern.compile("[0-9a-z]{1,128}");

  /** The {@code host(x)} spelling docker uses for a server reached from the host's namespace. */
  private static final Pattern HOST_FORM = Pattern.compile("host\\((.*)\\)");

  /** A dotted-quad, before {@link InetAddress#ofLiteral} decides whether it is one. */
  private static final Pattern IPV4_LITERAL = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}");

  /** Hex, colons and an optional embedded dotted-quad — never a zone or a name. */
  private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

  /** The quoted strings of the {@code Nameservers} array in {@link #SPEC_DNS_FORMAT}'s output. */
  private static final Pattern NAMESERVERS =
      Pattern.compile("\"Nameservers\"\\s*:\\s*\\[([^\\]]*)\\]");

  private static final Pattern QUOTED = Pattern.compile("\"([^\"]*)\"");

  /**
   * The DESIRED task count the service spec holds. Guarded by {@code if}, because a global-mode
   * service has no {@code Replicated} block at all and the template would print {@code <no value>}
   * — an empty answer is "this service has no replica count", which {@link #parseReplicas} reads as
   * "cannot say" rather than as zero.
   */
  static final String REPLICAS_FORMAT =
      "{{if .Spec.Mode.Replicated}}{{.Spec.Mode.Replicated.Replicas}}{{end}}";

  /**
   * The live service's {@code stop_grace_period}, off its spec, as JSON. The field is a Go {@code
   * *time.Duration}: a plain template prints it as Go duration text ({@code 10m0s}), which the first
   * reader took for a count of nanoseconds and read as nothing, so the move waited its two-minute
   * floor and aborted the public edge's rename (qits-2174, 2026-11-14). {@code json} prints the
   * integer count of nanoseconds, or {@code null} for a service created with none stated. {@link
   * #stopGracePeriod} is the one reader, for a database move's drain wait (qits-2228), and it reads
   * the duration text as well.
   */
  static final String STOP_GRACE_PERIOD_FORMAT =
      "{{json .Spec.TaskTemplate.ContainerSpec.StopGracePeriod}}";

  /** Go's duration text, as {@code time.Duration.String()} writes it: {@code 1h2m3.5s}, {@code 500ms}. */
  private static final java.util.regex.Pattern GO_DURATION_PART =
      java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)(h|ms|m|us|\u00b5s|ns|s)");

  /**
   * How many tasks a service this component deploys runs: the repository's {@code replicas:}
   * (qits-2523), one when it says nothing. One is the default because most applications here bind
   * host ports from inside the task or write to stores with a single writer, and the parser refuses
   * more than one beside either statement.
   *
   * <p>It is stated twice — the create declares it, and an update <b>restates</b> it, so an
   * operator's scale lasts until the next deployment puts the declared count back. See {@link
   * #buildUpdateArgv} for why the update must. The fresh-create and resumed-from-zero verdicts wait
   * for this many tasks to run.
   */
  static int deployedReplicas(ServiceSpec spec) {
    return spec.shape().replicas();
  }

  /**
   * The update parallelism a service of more than one task is rolled with: one task at a time, so
   * the others keep serving while each is replaced start-first (the parser refuses {@code
   * stop-first} beside {@code replicas:}). A one-task service carries no flag at all — docker's
   * default is the same 1, and the argv of every application that does not declare {@code
   * replicas:} stays byte-identical.
   */
  static final String UPDATE_PARALLELISM = "1";

  // The variables this driver writes for the deployer itself — QITS_ENVIRONMENT, QITS_APPLICATION,
  // QITS_VARIANT, QITS_DOMAIN and the telemetry four — and the QITS_RESOURCE_ prefix are spelled on
  // the seam (DeploymentDriver.DEPLOYER_OWN_VARIABLES and its neighbours) since qits-2048, because
  // the spec parser refuses an image_defaults: key of that family and must ask the same set this
  // driver's update diff exempts. They are inherited here under the names they always had.

  /**
   * How far an update's {@code StartedAt} may sit <i>before</i> the moment this process issued it
   * and still be believed to be that update.
   *
   * <p>Five seconds, and the asymmetry is the argument. In real time the daemon stamps {@code
   * StartedAt} <b>after</b> the CLI returned, so the only thing that can make it look earlier is
   * the two clocks disagreeing — an NTP-disciplined host is inside milliseconds and a daemon
   * reached over the network is inside a second or two. What this tolerance has to stay well under
   * is the distance to the update it must reject: the <i>previous</i> cutover of the same service,
   * which is another deployment and therefore minutes to months old. Five seconds is far above the
   * first number and far below the second, so no plausible skew makes a fresh status look stale and
   * no stale status can pass as fresh.
   */
  private static final Duration ISSUE_SKEW = Duration.ofSeconds(5);

  /**
   * How long an issued update is remembered when nobody ever came back for the verdict. Only a
   * deployment that never reached {@link #awaitConverged} can leave one behind (a crash between the
   * two calls), so this is a leak stop rather than a working value — an hour is far beyond any
   * health timeout, and pruning on write is what keeps the map bounded without a sweeper.
   */
  private static final Duration ISSUE_RETENTION = Duration.ofHours(1);

  /**
   * When this process issued the update swarm is now running, per service name — written by {@link
   * #apply}, read and cleared by {@link #awaitConverged}, which is the same "one orchestrator, one
   * seam" carry the retired docker driver used for its in-flight cutover state: both calls land on
   * this one {@code @ApplicationScoped} bean.
   *
   * <p>Concurrent because a bean is shared, not because the callers race: deployments run one at a
   * time on {@code pd-deploy-worker}.
   */
  private final Map<String, Instant> issuedUpdates = new ConcurrentHashMap<>();

  /**
   * The image this process last asked swarm to run, per service name — written by {@link #apply}
   * (update and create alike), read and cleared by {@link #awaitConverged}. It is what tells the
   * failed tasks of THIS deployment from the predecessor's in a failure detail; see {@link
   * #failedTasks}. Bounded by the number of services, since a name is overwritten, never added
   * twice.
   */
  private final Map<String, String> issuedImages = new ConcurrentHashMap<>();

  /**
   * The task count this process last asked swarm to run, per service name (qits-2523) — written
   * beside {@link #issuedImages} and cleared with it. The two verdicts that read tasks rather than
   * swarm's {@code UpdateStatus} (a fresh create, an update from zero) converge once this many run:
   * one running task of a two-task service is half a deployment.
   */
  private final Map<String, Integer> issuedReplicas = new ConcurrentHashMap<>();

  /**
   * The last spec this process applied, per service, for every {@code private} or {@code both}
   * service that takes the private edge as resolver (qits-2117) — what {@link
   * #reapplyBehindPrivateEdge} re-applies when the edge's VIP moves. Memory, on purpose and with the
   * {@code specRetries} trade: a deployer restart forgets it, and a service it forgot is put right
   * by its own next deployment, whose resolver drift recreates it. Bounded by the number of
   * services, since a name is overwritten, never added twice.
   */
  private final Map<String, ServiceSpec> resolverSpecs = new ConcurrentHashMap<>();

  /**
   * The private edge's VIP as it was before this process applied the edge, per edge service name —
   * written by {@link #apply}, read and cleared by {@link #awaitConverged}. Empty string for "there
   * was none". It is how a converged edge deployment tells a recreate (a new VIP) from an update.
   */
  private final Map<String, String> edgeVipsBefore = new ConcurrentHashMap<>();

  /**
   * The services this process updated while they stood at 0 desired replicas — a database move's
   * stop (qits-2228) or an operator's pause — written by {@link #apply}, read and cleared by {@link
   * #awaitConverged} (qits-2234). Swarm's updater rolls only the slots that hold a task, and a
   * service at 0 has none: the orchestrator creates the restored replica straight at the new spec,
   * and the update never writes an {@code UpdateStatus} at all. Measured live on 2026-11-14:
   * dev-qits-maintenance, stopped by its move, answered "no update status" for the whole 180 s
   * while its new task ran healthy. For these services ONLY, an empty status is read off the
   * tasks — there is no predecessor whose {@code Running} could be mistaken for the successor's.
   */
  private final Set<String> updatedFromZero = ConcurrentHashMap.newKeySet();

  /** The wait between two polls of a stopping task. A seam so the suite's clock moves instead. */
  @FunctionalInterface
  interface Pause {
    void pause(Duration duration) throws InterruptedException;
  }

  /** {@link Thread#sleep} in production; the suite advances its own {@link #clock} instead. */
  Pause pause = duration -> Thread.sleep(duration.toMillis());

  /**
   * The clock the issue instant is read from. A field so the suite can pin it — a test that
   * compared a scripted {@code StartedAt} against the wall clock would be timing the build host.
   */
  Clock clock = Clock.systemUTC();

  /**
   * Go's {@code time.Time.String()}, which is what {@code docker service inspect --format} prints
   * for {@code .UpdateStatus.StartedAt} — measured on docker 29.7.2: {@code 2026-08-13
   * 10:21:12.655795838 +0000 UTC}. <b>The JSON body of the same inspect says RFC3339 instead</b>
   * ({@code 2026-08-13T10:21:12.655795838Z}), so the parser takes both and this is only the first
   * of the two. The trailing zone name — and Go's monotonic {@code m=+...} suffix, which a value
   * decoded from the API never carries — are matched and dropped.
   */
  private static final Pattern GO_TIMESTAMP =
      Pattern.compile("^(\\d{4}-\\d{2}-\\d{2}) (\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?) ([+-]\\d{2}:?\\d{2})(?:\\s.*)?$");

  /** The label swarm itself puts on a task container, naming the service it belongs to. */
  private static final String SWARM_SERVICE_LABEL = "com.docker.swarm.service.name";

  /**
   * The seed stack's namespace. The bootstrap deploys the seed as {@code docker stack deploy …
   * qits}, and a stack prefixes every service it creates — so the seed twin of {@code dev-qits-ci}
   * is {@code qits_dev-qits-ci}. Two things follow, and both live in {@link #apply}: the twin IS
   * this process when the deployer still runs as the seed (a self-update targets the stack-named
   * service), and for every other application the twin must be REMOVED at cutover — it holds the
   * wire alias and any host-mode ports, so a successor beside it schedules never (the port) or
   * serves half the traffic (the alias round-robins).
   */
  static final String SEED_STACK_PREFIX = "qits_";

  /** Task states that mean the task is not coming up. Everything else is patience. */
  private static final Set<String> TERMINAL_TASK_STATES =
      Set.of("failed", "rejected", "shutdown", "orphaned", "complete", "remove");

  /**
   * What docker says when the registry answered "no such image". Matched case-insensitively over
   * the pull's combined output — brittle by nature (docker's wording is not an API), so the match
   * errs toward {@code ERROR}: an unrecognized failure is a failed deployment, never a false
   * "nothing published an image".
   */
  private static final List<String> IMAGE_MISSING_MARKERS =
      List.of("manifest unknown", "not found", "name unknown", "repository does not exist");

  /**
   * What docker says when the registry <b>refused</b> the pull. Matched the same way and read
   * <b>before</b> {@link #IMAGE_MISSING_MARKERS}, which is the whole point of the order: docker's
   * own refusal reads {@code pull access denied for <image>, repository does not exist or may
   * require 'docker login'}, so it carries a missing-image marker inside it and a first-match-wins
   * list would keep calling a refusal a missing image.
   *
   * <p>Which is what it did. The platform's registry sits behind the edge proxy, and the day reads
   * there stop being anonymous every deployment would have been recorded as "nothing published this
   * build" — sending an operator to a pipeline that had published perfectly well, while the thing
   * to fix is the credential the daemon reads.
   *
   * <p>The narrowness rule is unchanged: anything neither list recognises is {@code ERROR}.
   */
  /**
   * What the node's own image store says when it failed while unpacking (qits-3261): a containerd
   * snapshot race reads {@code failed to cleanup "extract-…": snapshot … does not exist: not found},
   * which carries {@link #IMAGE_MISSING_MARKERS}' {@code not found} but is a transient ERROR of this
   * node, not an answer of the registry. Read before that list.
   */
  private static final List<String> LOCAL_STORE_MARKERS =
      List.of("failed to register layer", "failed to extract layer", "failed to cleanup", "snapshot");

  private static final List<String> AUTH_REFUSED_MARKERS =
      List.of(
          "pull access denied",
          "docker login",
          "authorization failed",
          "no basic auth credentials",
          "unauthorized",
          "authentication required");

  @ConfigProperty(name = "qits.deployments.container-runtime")
  String runtime;

  @ConfigProperty(name = "qits.deployments.pull-timeout-seconds")
  long pullTimeoutSeconds;

  @ConfigProperty(name = "qits.deployments.health-interval-seconds")
  long healthIntervalSeconds;

  @ConfigProperty(name = "qits.deployments.health-retries")
  int healthRetries;

  @ConfigProperty(name = "qits.deployments.health-start-period-seconds")
  long healthStartPeriodSeconds;

  /** What a successor that moves its own databases first adds to its start period (qits-2209). */
  @ConfigProperty(name = DatabaseMoves.SELF_TIMEOUT_KEY)
  Duration selfMoveTimeout;

  @ConfigProperty(name = "qits.deployments.swarm.update-monitor-seconds")
  long updateMonitorSeconds;

  @ConfigProperty(name = "qits.deployments.swarm.flat-network")
  String flatNetwork;

  /**
   * The encrypted overlay a {@code private} or {@code both} service joins — {@code qits-private}
   * shipped. Created by {@link #ensureNetwork} the first time a service needs it, attachable so a
   * host container can join it later, and {@code --opt encrypted} from birth because a swarm
   * network cannot be switched to encrypted without detaching everything on it.
   */
  @ConfigProperty(name = "qits.deployments.swarm.private-network")
  String privateNetwork;

  /**
   * The private overlay's subnet, fixed rather than drawn from docker's pool, because the private
   * edge's allow-list names it. {@code 10.231.0.0/20} shipped.
   *
   * <p>It is also what {@link #insidePrivateSubnet} tests an upstream candidate against (qits-2588):
   * an address on this subnet is the private overlay's own, so it is never an upstream resolver —
   * a former resolver VIP, superseded by a later {@link #resolverVip}, that still sits in a
   * resolv.conf's {@code # ExtServers:} line is exactly that, and handing it on as an upstream
   * means it is never dropped from a live service's {@code --dns} once it stops being the VIP. A
   * null, blank or unparseable value answers {@code false} for everything, which is {@link
   * #upstreamsBesides} and {@link #derivedUpstreams}'s behaviour before qits-2588: filter the named
   * VIP alone.
   */
  @ConfigProperty(name = "qits.deployments.swarm.private-network.subnet")
  String privateNetworkSubnet;

  /**
   * The applications a private service may resolve through, in order of preference (qits-2304) —
   * {@code qits-dns} shipped (qits-3261). The first that has a swarm service labelled
   * {@link DeploymentDriver#APP_NAME_LABEL}{@code =<it>} with a VIP on {@link #privateNetwork} is the
   * private service's first resolver ({@link #resolverVip}); an application with no such service is
   * skipped. qits-containers' {@code PrivateEdgeResolver} and the runner's {@code PrivateEdge} must
   * look in the same order. Every one of them is a resolver: never handed resolvers, its VIP move
   * re-applies the services behind it, its monitor is floored at its start period. Empty: no
   * resolver, and no {@code --dns}.
   */
  @ConfigProperty(name = "qits.deployments.swarm.private-edge.resolver-applications")
  Optional<List<String>> resolverApplications;

  /**
   * Where this process's own resolvers are read from (qits-2117): the upstreams that follow the
   * private edge's VIP in a private service's {@code --dns} list. {@code /etc/resolv.conf} shipped;
   * another path is for a suite.
   *
   * <p>An address this file names is an upstream only when it is outside {@link
   * #privateNetworkSubnet} (qits-2588, {@link #upstreamsBesides}): docker's {@code ExtServers} line
   * does not age out a VIP that moved, so an installation that has resolved through more than one
   * private-edge VIP over its life can carry a stale one here indefinitely, and nothing short of
   * recognising it as an address on the private overlay — rather than comparing it to the one VIP a
   * call happens to name — ever drops it.
   */
  @ConfigProperty(name = "qits.deployments.swarm.private-edge.resolv-conf")
  String resolvConf;

  /**
   * The volume the deployer mounted at {@link DeploymentDriver#TLS_MOUNT_TARGET} for {@code tls:
   * wildcard} until qits-3261. Nothing mounts it any more; an update removes a live mount of it
   * there ({@link #tlsDelta}), and a whole-volume mount elsewhere that nothing declares ({@link
   * #undeclaredCertificateMounts}). The volume itself is the edge's and qits-certificates', and
   * stays.
   */
  static final String LEGACY_TLS_VOLUME = "qits-edge-letsencrypt";

  /**
   * How long a {@link #derivedUpstreams} answer is reused (qits-2586): a burst of applies costs the
   * three docker calls once, and a moved VIP or a minute is enough to ask again.
   */
  static final Duration DERIVED_UPSTREAMS_TTL = Duration.ofSeconds(60);

  /** A resolver edge's resolv.conf, read inside its task container. */
  static final String EDGE_RESOLV_CONF = "/etc/resolv.conf";

  /**
   * The last successful {@link #derivedUpstreams} answer, with the VIP it was derived for and when.
   * Never a failure: a miss asks again on the next apply.
   */
  private volatile DerivedUpstreams derivedUpstreams;

  private record DerivedUpstreams(String vip, String edgeService, List<String> servers, Instant at) {}

  /**
   * Set once {@link #insidePrivateSubnet} has WARNed about an unparseable {@link
   * #privateNetworkSubnet} (qits-2588): one log line per process life, not one per {@link
   * #upstreamsBesides}/{@link #derivedUpstreams} call.
   */
  private final AtomicBoolean badPrivateNetworkSubnetWarned = new AtomicBoolean();

  /**
   * The platform's one domain, handed to every container as {@link #DOMAIN_VARIABLE}. See that
   * constant for why it is one value rather than five composed spellings.
   *
   * <p>{@code Optional} because the key ships with an empty default and SmallRye reads an empty
   * value as absent — an installation that has not stated its domain must get no variable rather
   * than a wrong one, so that every consumer falls back to whatever default it ships. See {@link
   * #environment} for the guard.
   */
  @ConfigProperty(name = "qits.deployments.platform-domain")
  Optional<String> platformDomain;

  /**
   * Whether a service create and a service update carry {@code --with-registry-auth}. False
   * shipped, and then every argv here is what it was byte for byte.
   *
   * <p><b>What the flag does.</b> It serialises the credential the CLI holds for the registry into
   * the service spec, so the swarm agent authenticates the task's own pull. Without it only the
   * warm-up {@link #pull} is authenticated — that one runs as this process, with this
   * process's {@code DOCKER_CONFIG} — and the node-side pull the task then performs carries nothing
   * and is refused. The image being present in the local image store is not a substitute: swarm
   * re-pulls per node, and this platform being one node is a coincidence rather than a contract.
   *
   * <p><b>Why it is a key rather than always on.</b> The platform's registry reads are anonymous
   * today, so the flag has nothing to serialise and would only put an empty auth block on every
   * service spec. The key is what lets the deployer ship ahead of the flip and be turned on with
   * the deployment that mounts a {@code config.json} — one restart rather than a release.
   *
   * <p><b>It does not conflict with {@code --no-resolve-image}.</b> The two answer different
   * questions: no-resolve tells the CLI not to ask the registry to turn the tag into a digest (the
   * manager keeps the tag as written, which is what the seed's registry-less {@code qits/*} tags
   * need), and this one hands the agents a credential for the pull they perform later. Nothing
   * about carrying auth makes the manager resolve a digest again.
   */
  @ConfigProperty(name = "qits.deployments.registry-auth")
  boolean registryAuth;

  /**
   * The admin password the deployer provisions with on both postgres servers — and therefore the
   * superuser password the private one is initialised with, which this driver writes as {@link
   * DeploymentDriver#SERVER_PASSWORD_VARIABLE} for that one application (qits-2175). Absent, its
   * deployment has already failed naming the key in {@code ResourceProvisioning.ensureAll}.
   */
  @ConfigProperty(name = "qits.deployments.postgres.admin-password")
  Optional<String> postgresAdminPassword = Optional.empty();

  /**
   * The host HTTP port this installation was bootstrapped on — what {@code ${QITS_PORT}} in a
   * repository's {@code publishes:} becomes ({@link DeclaredShape#publishesFor}). 8080 shipped.
   */
  @ConfigProperty(name = "qits.deployments.qits-port")
  int qitsPort;

  @ConfigProperty(name = "qits.deployments.output-max-chars")
  int outputMaxChars;

  /**
   * Where this component's own docker credential is written when it was handed an idp client — see
   * {@code DockerCredentialFile}. Every CLI call here hands {@link ContainerProcess} the environment
   * {@link DockerCredentialFile#dockerEnvironment} derives from it — {@code DOCKER_CONFIG} set to it
   * only when a {@code config.json} is actually there, so the warm-up
   * pull and the {@code --with-registry-auth} the create and update serialise for the agents read
   * the same credential.
   */
  @ConfigProperty(name = "qits.deployments.docker-config-dir")
  Optional<String> dockerConfigDir;

  /**
   * Where the extras are read from, ONCE PER ARGV — see {@link DeploymentExtrasSource} and, for the
   * staleness a boot snapshot costs, {@link ExtrasSnapshot}. The settings store answers it in
   * production ({@code SettingsExtrasSource}); the suite states a snapshot in a lambda.
   */
  @Inject DeploymentExtrasSource extrasSource;

  /**
   * The platform's CA bundle (qits-trust-core, epic qits-2524), written as {@link
   * DeploymentDriver#TRUST_ANCHORS_VARIABLE} into every service once one is held — see {@link
   * #environment}. Read on every argv, never compared with anything: a new bundle reaches a service
   * on its next deployment and rolls nothing by itself (qits-2633).
   */
  @Inject TrustAnchors trustAnchors;

  /**
   * The docker socket THIS process has mounted, whose group a declared socket bind earns — see
   * {@link #socketGroup}. A field rather than a constant so the suite can point it at a file of its
   * own; package-private and set through {@link #scriptDockerSocket} for the proxy reason {@link
   * #scriptCli} gives.
   */
  private volatile Path dockerSocket = Path.of(DeclaredShape.DOCKER_SOCKET);

  void scriptDockerSocket(Path socket) {
    this.dockerSocket = socket;
  }

  /**
   * One docker CLI call. A seam so the suite can script the conversation: the argv IS the contract
   * with swarm, and asserting it — and the verdicts read back out of it — needs no daemon.
   */
  @FunctionalInterface
  interface Cli {
    ContainerProcess.Result run(List<String> argv, Duration timeout);

    /** The same call with {@code input} on stdin — how a secret's content travels, never argv. */
    default ContainerProcess.Result runWithInput(
        List<String> argv, String input, Duration timeout) {
      return run(argv, timeout);
    }
  }

  private volatile Cli cli;

  /**
   * Package-private, and a method rather than a field write, because an injected reference is a CDI
   * client proxy: a field set on the proxy would never reach the bean.
   */
  void scriptCli(Cli scripted) {
    this.cli = scripted;
  }

  private ContainerProcess.Result run(List<String> argv, Duration timeout) {
    Cli scripted = cli;
    return scripted != null
        ? scripted.run(argv, timeout)
        : ContainerProcess.run(
            null,
            argv,
            DockerCredentialFile.dockerEnvironment(dockerConfigDir),
            timeout,
            outputMaxChars);
  }

  /** {@link #run} with {@code input} fed to stdin; the input is never logged. */
  private ContainerProcess.Result runWithInput(List<String> argv, String input, Duration timeout) {
    Cli scripted = cli;
    if (scripted != null) {
      return scripted.runWithInput(argv, input, timeout);
    }
    ContainerProcess.Separated separated =
        ContainerProcess.runSeparate(
            argv,
            DockerCredentialFile.dockerEnvironment(dockerConfigDir),
            input,
            timeout,
            outputMaxChars);
    return new ContainerProcess.Result(
        separated.exitCode(),
        safe(separated.stdout()) + safe(separated.stderrTail()),
        separated.timedOut(),
        separated.stdoutTruncated());
  }

  // --- the public certificate as swarm secrets (qits-3258) ---------------------------------------

  /**
   * The certificate as variables, which an earlier build of this branch wrote: removed from every
   * service an update touches, though {@code QITS_RESOURCE_*} is otherwise kept when unstated.
   */
  static final Set<String> RETIRED_CERTIFICATE_VARIABLES =
      Set.of(RESOURCE_PREFIX + "CERTIFICATE_PEM", RESOURCE_PREFIX + "CERTIFICATE_KEY");

  /** The secret file names, under {@code /run/secrets} in the task. */
  static final String SECRET_CERT_FILE = "qits-tls.crt";

  static final String SECRET_KEY_FILE = "qits-tls.key";

  static final String SECRETS_DIRECTORY = "/run/secrets";

  /** Prefix of every certificate secret this component creates; one pair per serial. */
  static final String CERTIFICATE_SECRET_PREFIX = "qits-tls-";

  /** The live secrets of a service, {@code <secret name>|<file name>} per line. */
  static final String SPEC_SECRETS_FORMAT =
      "{{range .Spec.TaskTemplate.ContainerSpec.Secrets}}{{.SecretName}}|{{.File.Name}}{{println}}"
          + "{{end}}";

  /**
   * The owner and mode of the two secret files in the task, docker's {@code --secret} options —
   * {@code uid=0,gid=0,mode=0440} shipped: readable by root and by the root group, which the
   * platform's {@code USER 1001} images run in, as the edge volume's key file is today.
   */
  @ConfigProperty(name = "qits.deployments.tls.secret-options", defaultValue = "uid=0,gid=0,mode=0440")
  String tlsSecretOptions = "uid=0,gid=0,mode=0440";

  private static final java.util.regex.Pattern SECRET_OPTIONS =
      java.util.regex.Pattern.compile("(uid=[0-9]+|gid=[0-9]+|mode=0[0-7]{3})(,(uid=[0-9]+|gid=[0-9]+|mode=0[0-7]{3}))*");

  /** {@link #tlsSecretOptions}, checked. Throws on a value docker could read as something else. */
  String secretOptions() {
    String value = tlsSecretOptions == null ? "" : tlsSecretOptions.strip();
    if (!SECRET_OPTIONS.matcher(value).matches()) {
      throw new IllegalArgumentException(
          "qits.deployments.tls.secret-options must be uid=, gid= and mode= options, not " + value);
    }
    return value;
  }

  /** The secret of one serial: {@code part} is {@code crt} or {@code key}. Null without a serial. */
  static String certificateSecretName(String serial, String part) {
    if (serial == null) {
      return null;
    }
    String canonical =
        serial.toLowerCase(Locale.ROOT).replaceAll("[^0-9a-f]", "").replaceFirst("^0+(?=.)", "");
    if (canonical.isEmpty()) {
      return null;
    }
    if (canonical.length() > 40) {
      canonical = canonical.substring(0, 40);
    }
    return CERTIFICATE_SECRET_PREFIX + canonical + "-" + part;
  }

  /** The certificate binding of {@code spec}, or null. */
  static ResourceBinding certificateBinding(ServiceSpec spec) {
    for (ResourceBinding binding : spec.resources()) {
      if (CERTIFICATE_RESOURCE.equals(binding.name())) {
        return binding;
      }
    }
    return null;
  }

  /** {@link #withCertificateSecrets}' answer: the spec to apply, or why it cannot be applied. */
  record CertificateSecrets(ServiceSpec spec, String refusal) {}

  /**
   * Makes sure the two secrets of the handed-out certificate exist — created from stdin, labelled
   * with the serial — and answers {@code spec}. There is no volume to fall back on (qits-3261): a
   * certificate whose secrets cannot be made refuses the deployment before anything changes. A
   * {@link ResourceBinding#heldCertificate} names secrets that must already exist; when they do not,
   * the binding is dropped with a WARN and the service gets no certificate, because only
   * qits-certificates itself and a restore hand one, and neither may fail on it.
   */
  CertificateSecrets withCertificateSecrets(ServiceSpec spec) {
    ResourceBinding binding = certificateBinding(spec);
    if (binding == null || !spec.access().tlsWildcard()) {
      return new CertificateSecrets(binding == null ? spec : withoutCertificate(spec), null);
    }
    String serial = certificateSerial(spec);
    if (serial == null || certificateSecretName(serial, "crt") == null) {
      return new CertificateSecrets(
          spec, "[certificate unavailable: the certificate for " + spec.wireAlias() + " has no serial]");
    }
    if (binding.isHeldCertificate()) {
      if (secretExists(certificateSecretName(serial, "crt"))
          && secretExists(certificateSecretName(serial, "key"))) {
        return new CertificateSecrets(spec, null);
      }
      LOG.warnf(
          "%s holds the certificate %s, but its secrets are gone; it is deployed without one",
          spec.wireAlias(), serial);
      return new CertificateSecrets(withoutCertificate(spec), null);
    }
    String failure = ensureSecret(certificateSecretName(serial, "crt"), serial, binding.value("PEM"));
    if (failure == null) {
      failure = ensureSecret(certificateSecretName(serial, "key"), serial, binding.value("KEY"));
    }
    if (failure != null) {
      return new CertificateSecrets(
          spec,
          "[certificate unavailable: the secrets of the certificate for "
              + spec.wireAlias()
              + " could not be made: "
              + failure
              + "]");
    }
    return new CertificateSecrets(spec, null);
  }

  private boolean secretExists(String name) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.secretInspect(runtime, List.of(name), "{{.ID}}"), INSPECT_TIMEOUT);
    return inspected.exitCode() == 0 && !inspected.timedOut();
  }

  private static ServiceSpec withoutCertificate(ServiceSpec spec) {
    return spec.withResources(
        spec.resources().stream().filter(b -> !CERTIFICATE_RESOURCE.equals(b.name())).toList());
  }

  /** Null when the secret exists or was created; otherwise why not. Never logs the content. */
  private String ensureSecret(String name, String serial, String content) {
    if (secretExists(name)) {
      return null;
    }
    ContainerProcess.Result created =
        runWithInput(
            List.of(
                runtime,
                "secret",
                "create",
                "--label",
                CERTIFICATE_SERIAL_LABEL + "=" + serial,
                name,
                "-"),
            content,
            INSPECT_TIMEOUT);
    if (created.exitCode() != 0 || created.timedOut()) {
      return "docker secret create " + name + " answered " + safe(created.output()).strip();
    }
    LOG.infof("Created the certificate secret %s", name);
    return null;
  }

  /** The {@code --secret}/{@code --secret-add} spellings of the two secrets of {@code spec}. */
  List<String> certificateSecretSpellings(ServiceSpec spec) {
    String serial = certificateSerial(spec);
    if (!spec.access().tlsWildcard() || certificateBinding(spec) == null || serial == null) {
      return List.of();
    }
    String options = secretOptions();
    return List.of(
        "source=" + certificateSecretName(serial, "crt") + ",target=" + SECRET_CERT_FILE + "," + options,
        "source=" + certificateSecretName(serial, "key") + ",target=" + SECRET_KEY_FILE + "," + options);
  }

  /** {@code argv} with {@code flag value} per value, right after {@code --detach}. */
  static List<String> withFlagsAfterDetach(List<String> argv, String flag, List<String> values) {
    if (values.isEmpty()) {
      return argv;
    }
    List<String> flags = new ArrayList<>();
    for (String value : values) {
      flags.add(flag);
      flags.add(value);
    }
    int at = argv.indexOf("--detach");
    int insert = at < 0 ? Math.min(3, argv.size()) : at + 1;
    List<String> spliced = new ArrayList<>(argv.subList(0, insert));
    spliced.addAll(flags);
    spliced.addAll(argv.subList(insert, argv.size()));
    return List.copyOf(spliced);
  }

  /** What one update does to a live service's certificate secrets. */
  record SecretDelta(List<String> removals, List<String> additions) {}

  /**
   * The live certificate secrets that are not wanted go ({@code --secret-rm}, by secret name);
   * the wanted ones not live come ({@code --secret-add}). Only secrets this component made, by
   * prefix or by file name, are ever removed. Package-private for the argv test.
   */
  static SecretDelta secretDelta(List<String> liveLines, List<String> wantedSpellings) {
    Set<String> wantedNames = new java.util.LinkedHashSet<>();
    for (String spelling : wantedSpellings) {
      String source = spelling.substring("source=".length(), spelling.indexOf(','));
      wantedNames.add(source);
    }
    Set<String> liveNames = new java.util.LinkedHashSet<>();
    List<String> removals = new ArrayList<>();
    for (String line : liveLines) {
      int bar = line.indexOf('|');
      String secret = (bar < 0 ? line : line.substring(0, bar)).strip();
      String file = bar < 0 ? "" : line.substring(bar + 1).strip();
      if (secret.isEmpty()) {
        continue;
      }
      liveNames.add(secret);
      boolean ours =
          secret.startsWith(CERTIFICATE_SECRET_PREFIX)
              || file.equals(SECRET_CERT_FILE)
              || file.equals(SECRET_KEY_FILE);
      if (ours && !wantedNames.contains(secret)) {
        removals.add(secret);
      }
    }
    List<String> additions = new ArrayList<>();
    for (String spelling : wantedSpellings) {
      String source = spelling.substring("source=".length(), spelling.indexOf(','));
      if (!liveNames.contains(source)) {
        additions.add(spelling);
      }
    }
    return new SecretDelta(List.copyOf(removals), List.copyOf(additions));
  }

  /** {@code argv} of an update with the certificate secrets moved to what {@code spec} wants. */
  private List<String> withSecretDelta(List<String> argv, ServiceSpec spec, String name) {
    List<String> wanted = certificateSecretSpellings(spec);
    List<String> live;
    if (!spec.access().tlsWildcard() && wanted.isEmpty()) {
      // Asked only of a service that may still hold them: one that had the key before.
      live = liveSecrets(name).orElse(List.of());
    } else {
      Optional<List<String>> read = liveSecrets(name);
      if (read.isEmpty()) {
        LOG.warnf("Could not read the secrets of %s; its certificate secrets are added as wanted", name);
      }
      live = read.orElse(List.of());
    }
    SecretDelta delta = secretDelta(live, wanted);
    return withFlagsAfterDetach(
        withFlagsAfterDetach(argv, "--secret-add", delta.additions()),
        "--secret-rm",
        delta.removals());
  }

  private Optional<List<String>> liveSecrets(String name) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, name, SPEC_SECRETS_FORMAT), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0 || inspected.timedOut()) {
      return Optional.empty();
    }
    return Optional.of(lines(inspected.output()));
  }

  /**
   * Removes the certificate secrets of every serial but {@code keep}. A secret a service still
   * uses is refused by docker and stays until a later pass; nothing else is ever removed.
   */
  void pruneCertificateSecrets(String keep) {
    ContainerProcess.Result listed =
        run(
            List.of(
                runtime,
                "secret",
                "ls",
                "--filter",
                "label=" + CERTIFICATE_SERIAL_LABEL,
                "--format",
                "{{.Name}}"),
            INSPECT_TIMEOUT);
    if (listed.exitCode() != 0 || listed.timedOut()) {
      LOG.debugf("Could not list the certificate secrets: %s", listed.output());
      return;
    }
    Set<String> kept =
        Set.of(
            String.valueOf(certificateSecretName(keep, "crt")),
            String.valueOf(certificateSecretName(keep, "key")));
    for (String secret : lines(listed.output())) {
      String name = secret.strip();
      if (!name.startsWith(CERTIFICATE_SECRET_PREFIX) || kept.contains(name)) {
        continue;
      }
      ContainerProcess.Result removed = run(List.of(runtime, "secret", "rm", name), INSPECT_TIMEOUT);
      if (removed.exitCode() == 0) {
        LOG.infof("Removed the certificate secret %s of an older serial", name);
      } else {
        LOG.debugf("The certificate secret %s stays: %s", name, removed.output());
      }
    }
  }

  /** A swarm service's name IS its address, so the wire alias is the name. */
  @Override
  public String nameOf(ServiceSpec spec) {
    return spec.wireAlias();
  }

  @Override
  public ApplyResult apply(ServiceSpec requested) {
    // The certificate's chain and key as swarm secrets (qits-3258), made before any argv: the
    // argv names them. Secrets that cannot be made refuse the deployment (qits-3261).
    CertificateSecrets secrets = withCertificateSecrets(requested);
    if (secrets.refusal() != null) {
      LOG.warnf("Refusing to deploy %s: %s", requested.wireAlias(), secrets.refusal());
      return new ApplyResult(ApplyOutcome.REFUSED, secrets.refusal());
    }
    ServiceSpec spec = secrets.spec();
    String name = spec.wireAlias();
    List<String> networks = collapse(spec);
    for (String network : networks) {
      ensureNetwork(
          new Network(
              network, null, NetworkKind.BUNDLE, null));
    }

    // Asked BEFORE the update, because after it this process may not exist to ask anything: the
    // manager stops this task the moment the new one is healthy. `own` is the service label on
    // this very container: when the deployer still runs as the SEED STACK's service, that label
    // is the stack-prefixed name, and the self-update must target that service — creating a
    // bare-named sibling instead would leave two deployers on one registry.
    String own = ownServiceName();
    boolean self = own.equals(name) || own.equals(SEED_STACK_PREFIX + name);
    String target = self ? own : name;
    if (self && spec.renamedFrom() != null) {
      // The deploy service refuses this before anything is provisioned; this is the belt. A rename
      // cutover retires the predecessor's service, and the deployer cannot retire the one it is.
      String refusal = DeploymentDriver.selfRenameRefusal(spec.applicationName(), spec.renamedFrom());
      LOG.warnf("Refusing to deploy %s: %s", name, refusal);
      return new ApplyResult(ApplyOutcome.REFUSED, refusal);
    }
    boolean exists = serviceExists(target);
    // A declared volume the live service does not have can only reach it through a CREATE — see
    // `missingDeclaredVolume`. Never for a self-update: removing the service this process answers
    // on would leave nothing to create the successor.
    String missingVolume = exists && !self ? missingDeclaredVolume(spec, target) : null;
    // The same sentence about aliases, and for the same reason — see `missingDeclaredAlias`. Asked
    // only when the volumes did not already decide it: the answer would change nothing, and a
    // recreate spends no second inspect to learn it is still a recreate. `!self` is what keeps the
    // deployer's own succession out of it, exactly as above.
    String missingAlias =
        exists && !self && missingVolume == null ? missingDeclaredAlias(spec, target, networks) : null;
    // ...and the networks themselves, for a service whose exposure class changed — see
    // `networkDrift`. Asked last, and never for a self-update, exactly as the two above. A service
    // on its placement network AND others is not drift of that kind: it leaves the others by a
    // rolling update (qits-2174), so `extraNetworks` is what the update argv removes.
    NetworkDrift networkState =
        exists && !self && missingVolume == null && missingAlias == null
            ? networkDrift(target, networks, spec.exposure() == Exposure.ISOLATED)
            : NetworkDrift.NONE;
    String drift = networkState.recreate();
    // The private edge as resolver (qits-2117): asked once, for a private service that is not an
    // edge, and used three ways — the drift below, the create's --dns, and a self-update's
    // --dns-rm/--dns-add. Every other service spends no CLI call on it.
    Resolvers resolvers = privateEdgeResolvers(spec);
    // ...and the resolver list itself, last of the four, under the same rules: never for a
    // self-update, and only when the wanted list could be established at all — a missing edge must
    // not recreate every private service on the platform into a create with no --dns.
    // A drift is applied by a rolling `--dns-rm`/`--dns-add` update where the CLI's sorted result
    // still asks the VIP first, which keeps the service's own VIP (qits-3256 B2); only a list the
    // sort would reorder recreates, as before.
    ResolverMove resolverMove =
        exists
                && !self
                && missingVolume == null
                && missingAlias == null
                && drift == null
                && resolvers.found()
            ? resolverMove(target, resolvers.servers())
            : ResolverMove.NONE;
    String resolverDrift = resolverMove.recreate();
    boolean recreate =
        missingVolume != null || missingAlias != null || drift != null || resolverDrift != null;
    boolean updating = exists && !recreate;
    if (isResolverEdge(spec) && !self) {
      // The resolver VIP before, so the verdict can tell whether what private services ask first
      // moved: a recreate of the edge they resolve through (a new VIP), or the first deployment of
      // a preferred one (qits-2304: qits-edge-overlay arriving takes over from qits-edge-private).
      // An update of either, or a recreate of the one nobody asks first, keeps it.
      edgeVipsBefore.put(target, Optional.ofNullable(resolverVip().vip()).orElse(""));
    }
    if (!updating && !self && resolvers.upstreamMissing()) {
      // A create — a first one, or a recreate about to remove the live service — for a private
      // service whose edge answered and whose upstreams nobody could work out (qits-2586). Issued
      // anyway it would carry no --dns, and its private names would resolve to the public wildcard:
      // the outage this rule exists to prevent, bought by removing a service that worked. Refused
      // before anything below removes, reaps or runs, so the live service is untouched. A missing
      // edge is not this: that is the bootstrap, and it still creates with no --dns and one WARN.
      LOG.warnf("Refusing to deploy %s: %s", name, resolvers.why());
      return new ApplyResult(ApplyOutcome.REFUSED, resolvers.why());
    }
    if (updating
        && !self
        && wantsPrivateEdgeResolvers(spec)
        && !resolvers.found()
        && resolvers != NOT_ASKED) {
      // The create and self-update paths already log this through dnsFlags/buildSelfUpdateArgv; an
      // ordinary update never calls either, so without this an operator watching a live private
      // service's log has no clue it is resolving with no --dns at all (qits-2586).
      LOG.warnf("%s gets no private-edge resolver: %s", target, resolvers.why());
    }
    List<String> argv;
    try {
      if (!updating) {
        argv = buildCreateArgv(spec, target, networks, resolvers);
      } else if (self) {
        argv = buildSelfUpdateArgv(spec, target, networks, resolvers);
      } else {
        argv =
            buildUpdateArgv(
                spec, target, recreate ? List.of() : networkState.extras(), resolverMove);
      }
    } catch (ServiceExtras.Refused | IllegalArgumentException e) {
      // Deployment config said something swarm cannot express — or a value failed one of
      // qits-containers-driver's belts (SwarmIdentifiers), which is the same sentence one layer
      // down. Nothing was applied — the argv is built before the command runs — so this deployment
      // changed nothing.
      LOG.warnf("Refusing to deploy %s: %s", name, e.getMessage());
      return new ApplyResult(ApplyOutcome.REFUSED, e.getMessage());
    }
    // A service sits on one network (qits-2174): an argv that would leave it on the flat one AND
    // the private one is a bridge between them, and it is refused before anything below removes,
    // reaps or runs. There is no exception — not for the deployer, not for an edge.
    String bridge = bridgeRefusal(target, argv);
    if (bridge != null) {
      LOG.warnf("Refusing to deploy %s: %s", name, bridge);
      return new ApplyResult(ApplyOutcome.REFUSED, bridge);
    }
    if (updating && !self) {
      for (String extra : networkState.extras()) {
        LOG.warnf(
            "%s leaves %s: a service sits on %s alone",
            target, extra, networks.isEmpty() ? "no network" : networks.get(0));
      }
    }
    // `takes_over_publishes_from:` (qits-3259 T1.3): the image is already pulled (by digest when
    // stop-first); the yielding application gives the ports up and its old task exits; only then
    // does this service get them — created with them, or updated with --publish-add. BEFORE the
    // recreate's removal and the seed twin's: a take-over that fails refuses with this service
    // untouched, and the yielding one is rolled back to its own spec (2026-12-07 cutover).
    TakeOver takeOver = TakeOver.NONE;
    if (!self && spec.access().takesOverPublishesFrom() != null) {
      List<ServiceExtras.Publish> wanted = shapeOf(spec, extrasOf(spec)).publishes();
      takeOver = takeOverPorts(spec, wanted);
      if (takeOver.failure() != null) {
        return new ApplyResult(ApplyOutcome.REFUSED, takeOver.failure());
      }
    }
    if (recreate) {
      // Destructive, and announced before it happens: the writable layer of the running task goes
      // with the service. Everything an application is supposed to keep is on a volume — which is
      // exactly what this deployment is putting right — but the sentence is what a person reads
      // afterwards to know why a container they were looking at is gone. Removed after the argv is
      // built, like the seed twin below, so a REFUSED deployment changes nothing.
      if (drift != null) {
        LOG.warnf(
            "Recreating service %s: %s. A service update states no networks, so the service is"
                + " removed and created again on the networks its exposure names — its writable"
                + " layer goes with it. It recreates once: afterwards the networks match.",
            target, drift);
      } else if (resolverDrift != null) {
        // An update cannot state the order: the CLI applies --dns-add, then --dns-rm (a removal
        // wins), and then SORTS the list by address. The order is the point — the private edge's
        // VIP has to be asked first — so a drift the sort would put out of order recreates; a
        // create keeps the --dns order it is given. Every other drift was a rolling update above.
        LOG.warnf(
            "Recreating service %s: its resolvers are %s and should be %s",
            target, resolverDrift, resolvers.servers());
      } else if (missingVolume != null) {
        LOG.warnf(
            "Recreating service %s: it declares the volume %s and the live service does not have it."
                + " A service update cannot add a mount, so the service is removed and created"
                + " again — its writable layer goes with it.",
            target, missingVolume);
      } else {
        LOG.warnf(
            "Recreating service %s: it declares the network alias %s and the live service does not"
                + " answer to it. A service update states no networks and swarm has no"
                + " add-an-alias, so the service is removed and created again — its writable layer"
                + " goes with it. It recreates once: afterwards the alias is live and every later"
                + " deployment is an ordinary update.",
            target, missingAlias);
      }
      String stillStopping = removeForRecreate(spec, target);
      if (stillStopping != null) {
        // The service is gone and its task is not: creating now would be a second writer on the
        // volume. It stays absent, and the next deployment takes the create path.
        LOG.warnf("Refusing to deploy %s: %s", name, stillStopping);
        return new ApplyResult(ApplyOutcome.REFUSED, withYieldUndone(takeOver, stillStopping));
      }
    }
    if (!self) {
      // The seed twin dies at cutover, and it dies FIRST. It holds the wire alias (DNS would
      // round-robin between seed and successor — measured: a step's ci-daemon registered with the
      // instance that had not launched it and exited 6) and any host-mode ports (the successor's
      // task then sits Pending on "port already in use" forever). Removed after the argv is built,
      // so a REFUSED deployment changes nothing; if the create still fails, the task the twin ran
      // is what the last boot's stack file restores.
      String twinStillStopping = reapSeedTwin(spec, name);
      if (twinStillStopping != null) {
        LOG.warnf("Refusing to deploy %s: %s", name, twinStillStopping);
        return new ApplyResult(ApplyOutcome.REFUSED, withYieldUndone(takeOver, twinStillStopping));
      }
    }
    if (takeOver.yielded()) {
      takenOver.put(target, takeOver.asCreated(!updating || recreate));
    }
    // The published ports, to exactly what a create would publish (2026-12-07): a live port
    // nothing declares any more goes — a taker at its standby version, a port taken over from this
    // one, a publish a repository dropped — and a declared one the live service lacks comes. Each
    // in docker's long form with its mode, which is what makes a host-mode removal real.
    if (updating && !self) {
      Optional<List<String>> live = livePortsRead(target);
      if (live.isEmpty()) {
        LOG.warnf("Could not read the ports of %s, so this update leaves them as they are", target);
      } else {
        PublishDelta ports =
            publishDelta(live.get(), shapeOf(spec, extrasOf(spec)).publishes(), spec.publishMode());
        if (!ports.removals().isEmpty()) {
          LOG.infof("%s stops publishing %s, which it does not declare", target, ports.removals());
          argv = withPublishRemovals(argv, ports.removals());
        }
        if (!ports.additions().isEmpty()) {
          LOG.infof(
              "%s publishes %s",
              target,
              ports.additions().stream().map(ServiceExtras.Publish::portKey).toList());
          argv = withPublishAdditions(argv, ports.additions(), spec.publishMode());
        }
      }
    }
    // Asked before the update, which restores the replica count: a service standing at 0 has no
    // slot for swarm's updater to roll, so its update writes no UpdateStatus (qits-2234).
    boolean stoodAtZero =
        updating && !self && parseReplicas(inspectReplicas(target).output()).orElse(-1) == 0;
    ContainerProcess.Result result = run(argv, APPLY_TIMEOUT);
    if (result.exitCode() != 0 || result.timedOut()) {
      LOG.warnf(
          "Could not %s service %s: %s", updating ? "update" : "create", name, result.output());
      return new ApplyResult(ApplyOutcome.REFUSED, withYieldUndone(takeOver, result.output()));
    }
    if (!self && certificateBinding(spec) != null) {
      pruneCertificateSecrets(certificateSerial(spec));
    }
    if (!self) {
      // WHICH image the verdict is about — the failure detail picks this image's tasks out of the
      // predecessor's. Never for a self-update: nothing here waits for its verdict.
      issuedImages.put(target, spec.imageRef());
      issuedReplicas.put(target, deployedReplicas(spec));
      // What the private edge's next move re-applies — see `reapplyBehindPrivateEdge`.
      if (wantsPrivateEdgeResolvers(spec)) {
        resolverSpecs.put(target, spec);
      } else {
        resolverSpecs.remove(target);
      }
    }
    if (updating && !self) {
      // WHICH update the verdict is about, recorded the only place that knows. See
      // `awaitConverged`: a service that has been cut over before answers with the PREVIOUS
      // update's terminal state until the daemon has replaced it, and one poll of that is a
      // deployment declared live 43 milliseconds after it was issued.
      rememberIssued(target);
      if (stoodAtZero) {
        updatedFromZero.add(target);
      } else {
        updatedFromZero.remove(target);
      }
    } else if (!updating) {
      updatedFromZero.remove(target);
      // A create has no update to wait for, and a service that was removed and made again must not
      // inherit the removed one's issue instant — its empty status would then never settle. That
      // second sentence is the recreate above, which is exactly such a service.
      issuedUpdates.remove(target);
    }
    if (self) {
      // The self-update, and the arbiter is what makes it possible at all: the manager lives in
      // the daemon rather than in a container this process owns, so it can stop this task, start the
      // successor and revert the spec if the successor never goes healthy. Nothing here waits for
      // that — this process is what is being replaced.
      LOG.infof(
          "Self-update issued on service %s: the swarm manager finishes it, and the row stays"
              + " STARTING until the instance that survives records it",
          target);
      if (updating && resolvers.found()) {
        checkSelfResolverOrder(target, resolvers);
      }
      return new ApplyResult(
          ApplyOutcome.HANDED_OFF, "the swarm manager arbitrates this service's own succession");
    }
    return new ApplyResult(ApplyOutcome.APPLIED, null);
  }

  /**
   * A live service's published ports, one {@code <published>:<target>/<protocol> <mode>} per line.
   * The mode is read because {@code --publish-rm} needs it: docker matches a port to remove by
   * target, protocol AND mode, and the short {@code 47812:47812/udp} means mode ingress, so it left
   * a host-mode port in place and answered 0 (measured on docker 29, 2026-12-07: the gateway
   * cutover's yield removed nothing). See {@link #publishRmSpelling}.
   */
  static final String SPEC_PORTS_FORMAT =
      "{{range .Spec.EndpointSpec.Ports}}{{.PublishedPort}}:{{.TargetPort}}/{{.Protocol}}"
          + " {{.PublishMode}}{{println}}{{end}}";

  /**
   * The {@code --publish-rm} value for one {@link #SPEC_PORTS_FORMAT} line, in docker's long form
   * with the port's own mode: {@code mode=host,published=47812,target=47812,protocol=udp}. A line
   * without a mode is an ingress port, docker's default. Package-private for the argv test.
   */
  static String publishRmSpelling(String line) {
    String value = line.strip();
    String mode = "ingress";
    int space = value.indexOf(' ');
    if (space > 0) {
      String named = value.substring(space + 1).strip();
      if (!named.isEmpty()) {
        mode = named;
      }
      value = value.substring(0, space);
    }
    int colon = value.indexOf(':');
    int slash = value.indexOf('/');
    if (colon < 1 || slash < colon) {
      throw new IllegalArgumentException("not a published port: " + line);
    }
    return "mode="
        + mode
        + ",published="
        + value.substring(0, colon)
        + ",target="
        + value.substring(colon + 1, slash)
        + ",protocol="
        + value.substring(slash + 1);
  }

  /** How long the yielding application's old task is waited for before this one goes ahead. */
  static final Duration TAKEOVER_DEADLINE = Duration.ofMinutes(5);

  /**
   * Steps 2 and 3 of a take-over (qits-3259 T1.3): the yielding application's service is updated
   * with {@code --publish-rm} for each port this spec publishes that it holds and {@code
   * --stop-grace-period 2s}, and with {@code --update-order start-first} only when it holds no
   * host-mode port afterwards (else its live order is restated); then its old task containers are waited
   * for until they are gone, so the port is free. No yielding service, or one that holds none of
   * the ports (a cold boot, a second deployment), is a plain deploy. A failure is a WARN: the new
   * task then waits for the port, which swarm schedules by itself.
   */
  /**
   * What a take-over did: the yielding service and the port keys it gave up, or {@code failure}
   * when it did not let go — then it has been put back on its own spec ({@link #undoYield}).
   */
  record TakeOver(String yielding, Set<String> ports, String failure, boolean created) {
    static final TakeOver NONE = new TakeOver(null, Set.of(), null, false);

    TakeOver(String yielding, Set<String> ports, String failure) {
      this(yielding, ports, failure, false);
    }

    TakeOver asCreated(boolean created) {
      return new TakeOver(yielding, ports, failure, created);
    }

    boolean yielded() {
      return yielding != null && failure == null;
    }
  }

  TakeOver takeOverPorts(ServiceSpec spec, List<ServiceExtras.Publish> wanted) {
    String from = spec.access().takesOverPublishesFrom();
    String yielding = PdNetworks.alias(spec.environmentName(), from);
    if (wanted.isEmpty() || !serviceExists(yielding)) {
      LOG.infof("%s takes over from %s, which holds nothing: a plain deploy", spec.wireAlias(), yielding);
      return TakeOver.NONE;
    }
    Set<String> keys = new HashSet<>();
    wanted.forEach(publish -> keys.add(publish.portKey()));
    List<String> held = new ArrayList<>();
    for (String port : livePorts(yielding)) {
      if (keys.contains(portKeyOfLive(port))) {
        held.add(port);
      }
    }
    if (held.isEmpty()) {
      LOG.infof("%s holds none of %s: nothing to take over", yielding, keys);
      return TakeOver.NONE;
    }
    Set<String> heldKeys = new java.util.TreeSet<>();
    held.forEach(port -> heldKeys.add(portKeyOfLive(port)));
    List<String> before = lines(taskContainers(yielding));
    List<String> argv = new ArrayList<>(List.of(runtime, "service", "update", "--detach"));
    for (String port : held) {
      argv.add("--publish-rm");
      argv.add(publishRmSpelling(port));
    }
    // Start-first only when the yielding service holds no host-mode port after this: a host port
    // has one binder per node, so a start-first update of a service still holding one would
    // collide with itself. Otherwise its own live order stays (qits-3259 review).
    String order = keepsHostPort(yielding, held) ? liveUpdateOrder(yielding) : "start-first";
    if (order != null) {
      argv.addAll(List.of("--update-order", order));
    }
    argv.addAll(List.of("--stop-grace-period", "2s", yielding));
    LOG.infof("%s takes %s over from %s", spec.wireAlias(), held, yielding);
    ContainerProcess.Result yielded = run(List.copyOf(argv), APPLY_TIMEOUT);
    if (yielded.exitCode() != 0 || yielded.timedOut()) {
      return failedTakeOver(
          spec, yielding, heldKeys, yielding + " could not give up " + heldKeys + ": "
              + safe(yielded.output()).strip(), false);
    }
    // docker answers 0 to a --publish-rm that matched nothing: read the spec back.
    List<String> still = new ArrayList<>();
    List<String> after = livePorts(yielding);
    for (String port : after) {
      if (heldKeys.contains(portKeyOfLive(port))) {
        still.add(port.strip());
      }
    }
    if (still.isEmpty() && after.isEmpty() && !portsReadable(yielding)) {
      still.add("(its ports could not be read)");
    }
    if (!still.isEmpty()) {
      return failedTakeOver(
          spec,
          yielding,
          heldKeys,
          yielding + " still publishes " + still + " after its update removed them",
          true);
    }
    Instant started = clock.instant();
    while (true) {
      List<String> now = lines(taskContainers(yielding));
      if (now.stream().noneMatch(before::contains)) {
        LOG.infof("%s's old task is gone: %s is free", yielding, heldKeys);
        return new TakeOver(yielding, heldKeys, null);
      }
      if (Duration.between(started, clock.instant()).compareTo(TAKEOVER_DEADLINE) >= 0) {
        return failedTakeOver(
            spec,
            yielding,
            heldKeys,
            yielding + "'s old task still runs after " + TAKEOVER_DEADLINE.toSeconds() + "s",
            true);
      }
      try {
        pause.pause(TWIN_DRAIN_WAIT);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return failedTakeOver(spec, yielding, heldKeys, "interrupted while waiting for " + yielding, true);
      }
    }
  }

  /** {@code detail}, after the yielding service of a performed take-over was rolled back. */
  private String withYieldUndone(TakeOver takeOver, String detail) {
    if (!takeOver.yielded()) {
      return detail;
    }
    return detail + "\n[" + undoYield(takeOver.yielding()) + "]";
  }

  /** Whether {@code service}'s ports can be read at all — an empty answer is then "none". */
  private boolean portsReadable(String service) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, service, SPEC_PORTS_FORMAT), INSPECT_TIMEOUT);
    return inspected.exitCode() == 0 && !inspected.timedOut();
  }

  /** A take-over that did not happen: the yielder rolled back when it was updated, and why. */
  private TakeOver failedTakeOver(
      ServiceSpec spec, String yielding, Set<String> ports, String why, boolean updated) {
    String sentence =
        "[take-over refused: " + why + "; " + spec.wireAlias() + " was not touched";
    if (updated) {
      sentence += "; " + undoYield(yielding);
    }
    sentence += "]";
    LOG.errorf("%s", sentence);
    return new TakeOver(yielding, ports, sentence);
  }

  /**
   * Puts the yielding service back on the spec it had before it gave its ports up: {@code docker
   * service rollback} to its previous spec, which still publishes them. Under a stuck start-first
   * update this also ends the Pending task. Answers the sentence that says what happened.
   */
  String undoYield(String yielding) {
    ContainerProcess.Result rolled =
        run(List.of(runtime, "service", "rollback", "--detach", yielding), APPLY_TIMEOUT);
    if (rolled.exitCode() != 0 || rolled.timedOut()) {
      LOG.errorf("Could not roll %s back to its own spec: %s", yielding, rolled.output());
      return yielding + " could NOT be rolled back to its own spec: " + safe(rolled.output()).strip();
    }
    LOG.infof("%s rolled back to its own spec, its ports with it", yielding);
    return yielding + " rolled back to its own spec, its ports with it";
  }

  /** The take-overs this process performed, taker service → what it took, until it converges. */
  private final Map<String, TakeOver> takenOver = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The taker lets go first — a host port has one binder per node, so the yielding service's
   * rolled-back task could not bind it while the taker's still does: a taker this apply created is
   * removed (its last ACTIVE spec is the caller's to restore), an updated one loses the taken ports
   * by {@code --publish-rm} (swarm's own rollback may already have done that, and then it matches
   * nothing). Then the yielding service is rolled back to its own spec.
   */
  @Override
  public Optional<TakeOverUndo> undoTakeOver(ServiceSpec spec) {
    String target = nameOf(spec);
    TakeOver taken = takenOver.remove(target);
    if (taken == null || !taken.yielded()) {
      return Optional.empty();
    }
    String taker;
    if (taken.created()) {
      String stillStopping = removeForRecreate(spec, target);
      taker =
          stillStopping == null
              ? target + " removed, its taken ports with it"
              : target + " removed, but " + stillStopping;
    } else {
      List<String> argv = new ArrayList<>(List.of(runtime, "service", "update", "--detach"));
      for (String port : livePorts(target)) {
        if (taken.ports().contains(portKeyOfLive(port))) {
          argv.add("--publish-rm");
          argv.add(publishRmSpelling(port));
        }
      }
      if (argv.size() == 4) {
        taker = target + " publishes none of " + taken.ports() + " any more";
      } else {
        argv.add(target);
        ContainerProcess.Result released = run(List.copyOf(argv), APPLY_TIMEOUT);
        taker =
            released.exitCode() == 0 && !released.timedOut()
                ? target + " gave " + taken.ports() + " up"
                : target + " could NOT give " + taken.ports() + " up: "
                    + safe(released.output()).strip();
      }
    }
    LOG.warnf("Undoing the take-over of %s: %s", taken.ports(), taker);
    return Optional.of(
        new TakeOverUndo(taker + "; " + undoYield(taken.yielding()), taken.ports()));
  }

  @Override
  public void tookOverSettled(ServiceSpec spec) {
    takenOver.remove(spec.wireAlias());
  }

  /** What an update does to the published ports: live lines to remove, publishes to add. */
  record PublishDelta(List<String> removals, List<ServiceExtras.Publish> additions) {}

  /**
   * The publish delta of one update, package-private for the argv test: each live port ({@link
   * #SPEC_PORTS_FORMAT} line) that no wanted publish states — same published port, target,
   * protocol and mode — goes, and each wanted publish no live port states comes. A port whose
   * target or mode changed is both.
   */
  static PublishDelta publishDelta(
      List<String> live, List<ServiceExtras.Publish> wanted, PublishMode mode) {
    Map<String, ServiceExtras.Publish> wantedLines = new LinkedHashMap<>();
    for (ServiceExtras.Publish publish : wanted) {
      wantedLines.put(
          publish.published()
              + ":"
              + publish.target()
              + "/"
              + (publish.protocol() == null ? "tcp" : publish.protocol())
              + " "
              + mode.spelling(),
          publish);
    }
    Set<String> liveLines = new HashSet<>();
    List<String> removals = new ArrayList<>();
    for (String line : live) {
      String value = line.strip();
      if (value.isEmpty()) {
        continue;
      }
      String normal = value.indexOf(' ') < 0 ? value + " ingress" : value;
      liveLines.add(normal);
      if (!wantedLines.containsKey(normal)) {
        removals.add(normal);
      }
    }
    List<ServiceExtras.Publish> additions = new ArrayList<>();
    wantedLines.forEach(
        (line, publish) -> {
          if (!liveLines.contains(line)) {
            additions.add(publish);
          }
        });
    return new PublishDelta(List.copyOf(removals), List.copyOf(additions));
  }

  /** {@code argv} with {@code --publish-rm} per live port line, right after {@code --detach}. */
  static List<String> withPublishRemovals(List<String> argv, List<String> removals) {
    if (removals.isEmpty()) {
      return argv;
    }
    List<String> flags = new ArrayList<>();
    for (String port : removals) {
      flags.add("--publish-rm");
      flags.add(publishRmSpelling(port));
    }
    int at = argv.indexOf("--detach");
    int insert = at < 0 ? Math.min(3, argv.size()) : at + 1;
    List<String> spliced = new ArrayList<>(argv.subList(0, insert));
    spliced.addAll(flags);
    spliced.addAll(argv.subList(insert, argv.size()));
    return List.copyOf(spliced);
  }

  /** A live service's published ports with their mode, {@code <published>/<protocol> <mode>}. */
  static final String SPEC_PORT_MODES_FORMAT =
      "{{range .Spec.EndpointSpec.Ports}}{{.PublishedPort}}/{{.Protocol}} {{.PublishMode}}"
          + "{{println}}{{end}}";

  /** A live service's update order, {@code start-first} or {@code stop-first}. */
  static final String UPDATE_ORDER_FORMAT = "{{.Spec.UpdateConfig.Order}}";

  /** Whether {@code service} keeps a host-mode port once {@code released} are removed. */
  private boolean keepsHostPort(String service, List<String> released) {
    Set<String> gone = new HashSet<>();
    released.forEach(port -> gone.add(portKeyOfLive(port)));
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, service, SPEC_PORT_MODES_FORMAT), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return true;
    }
    for (String line : lines(safe(inspected.output()))) {
      String[] parts = line.strip().split(" ");
      if (parts.length == 2 && "host".equals(parts[1]) && !gone.contains(parts[0])) {
        return true;
      }
    }
    return false;
  }

  /** {@code service}'s live update order, or null when it cannot be read (then none is stated). */
  private String liveUpdateOrder(String service) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, service, UPDATE_ORDER_FORMAT), INSPECT_TIMEOUT);
    String order = inspected.exitCode() == 0 ? safe(inspected.output()).strip() : "";
    return order.equals("start-first") || order.equals("stop-first") ? order : null;
  }

  private String taskContainers(String service) {
    ContainerProcess.Result tasks =
        run(
            SwarmArgv.psQuiet(runtime, List.of(SwarmArgv.labelFilter(SWARM_SERVICE_LABEL, service))),
            INSPECT_TIMEOUT);
    return tasks.exitCode() == 0 ? safe(tasks.output()) : "";
  }

  /**
   * {@code service}'s live port lines, or empty when they cannot be read — a failed inspect, or an
   * answer with a line that is not a {@link #SPEC_PORTS_FORMAT} line.
   */
  private Optional<List<String>> livePortsRead(String service) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, service, SPEC_PORTS_FORMAT), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0 || inspected.timedOut()) {
      return Optional.empty();
    }
    List<String> live = lines(safe(inspected.output()));
    for (String line : live) {
      if (!line.isBlank() && !LIVE_PORT_LINE.matcher(line.strip()).matches()) {
        return Optional.empty();
      }
    }
    return Optional.of(live);
  }

  /** One {@link #SPEC_PORTS_FORMAT} line: {@code <published>:<target>/<protocol>[ <mode>]}. */
  static final java.util.regex.Pattern LIVE_PORT_LINE =
      java.util.regex.Pattern.compile("\\d+:\\d+/[a-z]+( (host|ingress))?");

  private List<String> livePorts(String service) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, service, SPEC_PORTS_FORMAT), INSPECT_TIMEOUT);
    return inspected.exitCode() == 0 ? lines(safe(inspected.output())) : List.of();
  }

  /** {@code <published>/<protocol>} of a {@link #SPEC_PORTS_FORMAT} line. */
  static String portKeyOfLive(String line) {
    String value = line.strip();
    int space = value.indexOf(' ');
    if (space > 0) {
      value = value.substring(0, space);
    }
    int colon = value.indexOf(':');
    int slash = value.indexOf('/');
    if (colon < 1 || slash < colon) {
      return value;
    }
    return value.substring(0, colon) + value.substring(slash);
  }

  /** {@code argv} with {@code --publish-add} per publish, right after {@code --detach}. */
  static List<String> withPublishAdditions(
      List<String> argv, List<ServiceExtras.Publish> publishes, PublishMode mode) {
    if (publishes.isEmpty()) {
      return argv;
    }
    List<String> flags = new ArrayList<>();
    for (ServiceExtras.Publish publish : publishes) {
      flags.add("--publish-add");
      flags.add(
          "published="
              + publish.published()
              + ",target="
              + publish.target()
              + ",protocol="
              + (publish.protocol() == null ? "tcp" : publish.protocol())
              + ",mode="
              + mode.spelling());
    }
    int at = argv.indexOf("--detach");
    int insert = at < 0 ? Math.min(3, argv.size()) : at + 1;
    List<String> spliced = new ArrayList<>(argv.subList(0, insert));
    spliced.addAll(flags);
    spliced.addAll(argv.subList(insert, argv.size()));
    return List.copyOf(spliced);
  }

  /**
   * Swarm's own verdict on the update, polled from {@code .UpdateStatus.State}.
   *
   * <ul>
   *   <li>{@code completed} — the successor is running and healthy; DNS points at it.
   *   <li>{@code rollback_completed} — the successor never went healthy, swarm reverted the spec,
   *       and under {@code start-first} the predecessor never stopped serving. A failed deployment
   *       with nothing lost. The detail carries the evidence: swarm's own message, then {@code
   *       service ps} and the log tail.
   *   <li>{@code paused} / {@code rollback_paused} — swarm stopped trying and is waiting for a
   *       person. A failure, with its message as the diagnosis.
   *   <li>{@code updating} / {@code rollback_started} — keep waiting.
   * </ul>
   *
   * <p><b>A freshly created service has no {@code UpdateStatus} at all</b>, and that is the one
   * case this cannot read off a single field: the first deployment of an application is a {@code
   * service create}, and swarm records an update status only from the first {@code update} onward.
   * So an empty state falls through to the task itself — a task is {@code Running} only once its
   * healthcheck has passed, which is the same statement the field would have made.
   *
   * <p><b>The field says nothing about WHICH update it describes, and reading it as though it did
   * was a live defect.</b> {@code UpdateStatus} holds the most recent update of the service, and
   * {@code service update --detach} returns before the daemon has replaced it — so the first poll
   * after an update reads either the PREVIOUS cutover's terminal state or, in the window where
   * swarm has cleared it, nothing at all. Both were read as an answer: qits-docs was recorded
   * {@code ACTIVE} 43ms after its update was issued, off a {@code completed} left by an earlier
   * deployment, and its predecessor was decommissioned while swarm was still rolling the successor
   * back. The empty arm was as wrong for the same reason — under {@code start-first} the
   * predecessor's task is still {@code Running}, so the task fallback answered "converged" about
   * the deployment being replaced.
   *
   * <p>So an update this process ISSUED is matched by {@code StartedAt}: a status stamped before
   * the issue instant (less {@link #ISSUE_SKEW}) belongs to the update before this one and is
   * <b>pending</b>, an absent or unreadable stamp is <b>pending</b>, and the task fallback is
   * reached only where it is still true — a service this process has just created. Nothing here
   * waits forever: the caller's deadline ends it either way, and the timeout detail names what was
   * last seen, so an update whose status never arrives fails as an update rather than passing as
   * one.
   *
   * <p><b>Every failing arm carries its own evidence, because the row is all anybody gets.</b> The
   * detail is what {@code DeployService} writes onto the deployment, and by the time a person reads
   * it swarm has already reverted the spec — the failed task is gone, and its logs go with it. The
   * timeout arm always captured {@code service ps} and the log tail; {@code rollback_completed},
   * the arm a failed deployment ACTUALLY reaches, captured neither, and its one line ({@code
   * "update rolled back due to failure…"}) says that something failed without saying what. It
   * cost a whole investigation of the 2026-09-14 dev-qits-projects rollback, which could not
   * establish what state the task had been left in. So it captures the same two things, in the same
   * order — both bounded by {@code qits.deployments.output-max-chars}, which every {@link
   * #run} already truncates to, on top of the {@code --tail} the log capture asks for.
   *
   * <p><b>And the deployed image's failed tasks come first, each with its own log tail</b>, because
   * the service-wide tail is not the failed task's: it interleaves every task swarm remembers, and
   * the long-running predecessor fills it. A 2026-10-26 rollback of qits-containers stored a detail
   * whose tail was all predecessor while the task that exited 1 within half a second had none of
   * its output in it. So every failing arm reads: swarm's sentence, then {@link
   * #failedTaskEvidence}, then {@code service ps}, then (where it was captured before) the
   * service-wide tail last — anything that ever cuts the detail cuts that tail first.
   */
  @Override
  public Convergence awaitConverged(String name, Duration timeout) {
    Convergence verdict = awaitVerdict(name, timeout);
    // A resolver edge's own deployment, now that it is serving: if the resolver VIP moved, every
    // private service this process deployed still asks the old one first (qits-2117, qits-2304).
    String vipBefore = edgeVipsBefore.remove(name);
    if (vipBefore != null && verdict.outcome() == ConvergenceOutcome.CONVERGED) {
      String vipAfter = resolverVip().vip();
      if (vipAfter != null && !vipAfter.equals(vipBefore)) {
        reapplyBehindPrivateEdge(vipAfter);
      }
    }
    return verdict;
  }

  private Convergence awaitVerdict(String name, Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    // Null when nothing issued an update for this service — the first deployment of an
    // application, or an instance that did not perform the update it is asking about.
    Instant issued = issuedUpdates.get(name);
    boolean fromZero = updatedFromZero.contains(name);
    String last = "(never inspected)";
    try {
      while (true) {
        ContainerProcess.Result inspected =
            run(
                SwarmArgv.serviceInspect(runtime, name, UPDATE_STATUS_FORMAT),
                INSPECT_TIMEOUT);
        if (inspected.exitCode() != 0) {
          // Not a state at all: swarm has no such service. There is nothing to keep waiting for.
          return Convergence.failed("no service " + name + ": " + safe(inspected.output()));
        }
        String[] parts = safe(inspected.output()).strip().split("\\|", 3);
        String state = parts[0].strip().toLowerCase(Locale.ROOT);
        String startedAt = parts.length > 1 ? parts[1].strip() : "";
        String message = parts.length > 2 ? parts[2].strip() : "";
        String stale = issued == null ? null : notThisUpdate(state, startedAt, issued);
        if (stale != null && fromZero && state.isEmpty()) {
          // An update of a service that stood at 0: swarm never writes a status for it, and there
          // is no predecessor, so the tasks at the issued image are the verdict (qits-2234).
          last = "not started yet (no update status, and no task of the issued image running)";
          Convergence resumed = resumedFromZeroVerdict(name);
          if (resumed != null) {
            return resumed;
          }
        } else if (stale != null) {
          // Somebody else's update, or not this one yet. Keep waiting, and remember the wording so
          // the timeout can say what it kept seeing.
          last = stale;
        } else {
          last = state.isEmpty() ? "created" : state;
          switch (state) {
            case "completed" -> {
              return Convergence.converged(List.of());
            }
            case "rollback_completed" -> {
              // The evidence, in the same shape the timeout below uses: swarm's sentence, then the
              // tasks, then the log tail. This is the arm a failed deployment actually lands in.
              return Convergence.rolledBack(
                  "swarm rolled "
                      + name
                      + " back to its predecessor: "
                      + (message.isBlank() ? "the successor never went healthy" : message)
                      + "\n"
                      + failedTaskEvidence(name)
                      + tasks(name)
                      + "\n"
                      + logs(name));
            }
            case "paused", "rollback_paused" -> {
              return Convergence.failed(
                  "swarm paused the update of "
                      + name
                      + ": "
                      + message
                      + "\n"
                      + failedTaskEvidence(name)
                      + tasks(name));
            }
            case "" -> {
              // A service nothing has updated yet — the first deployment of this application.
              Convergence fresh = freshCreateVerdict(name);
              if (fresh != null) {
                return fresh;
              }
            }
            default -> {
              /* updating, rollback_started: keep waiting */
            }
          }
        }
        if (System.nanoTime() >= deadline) {
          break;
        }
        try {
          Thread.sleep(CONVERGE_POLL.toMillis());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return Convergence.failed("interrupted while waiting for " + name + " to converge");
        }
      }
      return Convergence.failed(
          "service "
              + name
              + " was still "
              + last
              + " after "
              + timeout.toSeconds()
              + "s\n"
              + failedTaskEvidence(name)
              + tasks(name)
              + "\n"
              + logs(name));
    } finally {
      // The verdict is reached, however it went: this update is nobody's in-flight state now.
      issuedUpdates.remove(name);
      issuedImages.remove(name);
      issuedReplicas.remove(name);
      updatedFromZero.remove(name);
    }
  }

  /**
   * The verdict of an update of a service that stood at 0 replicas, read off its tasks: converged
   * once a task desired {@code Running} runs the issued image and is {@code Running} — healthy,
   * since swarm holds a task in {@code Starting} until its healthcheck passes, which is the same
   * reading {@link #observe} gives the observation pass. Null (keep waiting) otherwise: a task that
   * failed is replaced by swarm, and the caller's deadline is what ends the wait.
   */
  private Convergence resumedFromZeroVerdict(String name) {
    String image = issuedImages.get(name);
    if (image == null || image.isBlank()) {
      return null;
    }
    ContainerProcess.Result listed =
        run(
            SwarmArgv.servicePs(runtime, name, List.of(DESIRED_RUNNING), true, TASK_EVIDENCE_FORMAT),
            INSPECT_TIMEOUT);
    if (listed.exitCode() != 0) {
      return null;
    }
    long serving =
        taskRows(listed.output()).stream()
            .filter(row -> row.running() && sameImage(row.image(), image))
            .count();
    return serving >= wantedTasks(name) ? Convergence.converged(List.of()) : null;
  }

  /**
   * Why this {@code UpdateStatus} is not the verdict of the update that was issued at {@code
   * issued} — or null when it is, and may be read.
   *
   * <p>Every arm here is a reason to keep waiting rather than to fail: the caller's deadline is
   * what ends the wait, and it carries the returned wording into the failure detail.
   */
  private static String notThisUpdate(String state, String startedAt, Instant issued) {
    if (state.isEmpty()) {
      // Swarm clears the field while it takes the update in. The task fallback is NOT reachable
      // here: under start-first the predecessor is still Running, so it would answer "converged"
      // about the deployment being replaced.
      return "not started yet (no update status)";
    }
    Instant stamped = parseStartedAt(startedAt);
    if (stamped == null) {
      // Never a crash and never a verdict: a stamp this cannot read is a stamp it cannot match, and
      // the raw text is what a person needs to see in the timeout.
      return state + " with an unreadable StartedAt '" + startedAt + "'";
    }
    if (stamped.isBefore(issued.minus(ISSUE_SKEW))) {
      return state + " from the earlier update started " + startedAt;
    }
    return null;
  }

  /**
   * Docker's two spellings of the same instant — Go's {@code time.Time.String()} from {@code
   * --format} and RFC3339 from the JSON body — or null for anything else, {@code <nil>} and {@code
   * <no value>} included.
   *
   * <p>Package-private for the parsing test.
   */
  static Instant parseStartedAt(String value) {
    String raw = safe(value).strip();
    if (raw.isEmpty()) {
      return null;
    }
    Matcher go = GO_TIMESTAMP.matcher(raw);
    if (go.matches()) {
      String offset = go.group(3);
      if (offset.length() == 5) {
        offset = offset.substring(0, 3) + ":" + offset.substring(3); // +0000 -> +00:00
      }
      raw = go.group(1) + "T" + go.group(2) + offset;
    }
    try {
      return OffsetDateTime.parse(raw).toInstant();
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Record that this process just issued an update of {@code service}, pruning whatever an earlier
   * deployment left behind — see {@link #ISSUE_RETENTION}.
   */
  private void rememberIssued(String service) {
    Instant now = clock.instant();
    issuedUpdates.entrySet().removeIf(entry -> entry.getValue().isBefore(now.minus(ISSUE_RETENTION)));
    issuedUpdates.put(service, now);
  }

  /**
   * The first deployment's verdict, read off the tasks: {@code Running} is healthy (swarm holds a
   * task in {@code Starting} until its healthcheck passes) once as many run as were issued
   * ({@link #wantedTasks}), a generation whose tasks have all ended is a failure, and anything else
   * is still pending.
   */
  private Convergence freshCreateVerdict(String name) {
    List<String> states = runningGenerationStates(name);
    if (states.isEmpty()) {
      return null;
    }
    if (states.stream().filter("running"::equals).count() >= wantedTasks(name)) {
      return Convergence.converged(List.of());
    }
    if (states.stream().allMatch(TERMINAL_TASK_STATES::contains)) {
      return Convergence.failed(
          "no task of "
              + name
              + " came up: "
              + String.join(", ", states)
              + "\n"
              + failedTaskEvidence(name)
              + tasks(name));
    }
    return null;
  }

  /**
   * How many running tasks a task-read verdict waits for: the count {@link #apply} issued, and one
   * for a service this process did not apply (the count every service had before qits-2523).
   */
  private int wantedTasks(String name) {
    return issuedReplicas.getOrDefault(name, DeclaredShape.DEFAULT_REPLICAS);
  }

  /**
   * One observation of the service, in the {@code <status>/<health>} spelling the gate and the
   * observer both read.
   *
   * <p>The mapping is swarm's task state, and it carries the health in it rather than beside it: a
   * task is {@code Starting} until its healthcheck passes and {@code Running} afterwards, so
   * {@code running/healthy} and {@code starting/unhealthy} are exact rather than approximate. A
   * service the daemon does not have is {@code gone}, which is a structural fact rather than a
   * wording match.
   */
  @Override
  public HealthGate.Poll observe(String name) {
    ContainerProcess.Result listed = observeTasks(name);
    if (listed.exitCode() != 0) {
      // The application may live under the seed stack's name — the deployer's own self-update
      // keeps its stack-named service. Asking only the bare alias flipped a healthy self-updated
      // deployer to FAILED: two observation passes read "no such service" while
      // qits_dev-qits-deployments served. The same fallback runningImage already has.
      listed = observeTasks(SEED_STACK_PREFIX + name);
    }
    if (listed.exitCode() != 0) {
      return HealthGate.Poll.gone(listed.output());
    }
    List<String> states = taskStates(listed.output());
    if (states.stream().anyMatch("running"::equals)) {
      return HealthGate.Poll.of("running/healthy");
    }
    if (states.stream().anyMatch(state -> !TERMINAL_TASK_STATES.contains(state))) {
      return HealthGate.Poll.of("starting/unhealthy");
    }
    return HealthGate.Poll.of("exited/unhealthy");
  }

  /**
   * The desired task count, off the service spec — asked under the bare alias first and under the
   * seed stack's name second, the fallback {@link #observe} and {@link #runningImage} both have.
   */
  @Override
  public OptionalInt desiredReplicas(String name) {
    ContainerProcess.Result inspected = inspectReplicas(name);
    if (inspected.exitCode() != 0) {
      inspected = inspectReplicas(SEED_STACK_PREFIX + name);
    }
    return inspected.exitCode() != 0 ? OptionalInt.empty() : parseReplicas(inspected.output());
  }

  private ContainerProcess.Result inspectReplicas(String service) {
    return run(
        SwarmArgv.serviceInspect(runtime, service, REPLICAS_FORMAT),
        INSPECT_TIMEOUT);
  }

  /**
   * Package-private for the parsing test. Anything that is not a whole number is <b>empty</b> and
   * never zero: {@code <no value>}, a blank line from a global-mode service and a daemon that
   * answered nonsense all mean "this cannot say what the count is", and reading any of them as a
   * deliberate scale-to-zero would silence the very demotion the observer exists to make.
   */
  static OptionalInt parseReplicas(String output) {
    String raw = safe(output).strip();
    try {
      return OptionalInt.of(Integer.parseInt(raw));
    } catch (NumberFormatException e) {
      return OptionalInt.empty();
    }
  }

  /**
   * {@code service update --replicas <n>}, which is what {@code docker service scale} is underneath
   * — spelled as an update because every other command this class issues is one, and because {@code
   * scale} blocks on convergence by default while this component reads its own verdicts.
   *
   * <p><b>Scaling this process's own service to zero is refused</b>, and the refusal is the point:
   * it would stop the only thing that could ever scale it back up, and it would do so at the moment
   * the operator is holding the API that would have done it. Scaling it UP is allowed and is a
   * no-op — the count is already one.
   */
  @Override
  public ScaleResult scale(String name, int replicas) {
    if (replicas < 0) {
      return new ScaleResult(ScaleOutcome.REFUSED, "a replica count cannot be negative");
    }
    String target = resolveService(name);
    if (target == null) {
      return new ScaleResult(ScaleOutcome.REFUSED, "the orchestrator has no service " + name);
    }
    boolean self = isSelf(target);
    if (self && replicas == 0) {
      return new ScaleResult(
          ScaleOutcome.REFUSED,
          "refusing to scale "
              + target
              + " to 0: that is this deployer's own service, and nothing would be left to scale it"
              + " back up");
    }
    return issue(
        target,
        self,
        SwarmArgv.serviceScale(runtime, target, replicas),
        "scale " + name + " to " + replicas);
  }

  /**
   * {@code service update --force}, swarm's canonical bounce: the spec is unchanged, so the manager
   * simply replaces the tasks — under {@code start-first} with an overlap, under {@code stop-first}
   * with a gap, exactly as a deployment of the same service would.
   *
   * <p><b>A service scaled to zero has no task to force</b>, and swarm answers such an update
   * happily while nothing at all happens. That is refused here rather than reported as a bounce, so
   * an operator is told to scale it up instead of being told a stopped application was restarted.
   */
  @Override
  public ScaleResult restart(String name) {
    String target = resolveService(name);
    if (target == null) {
      return new ScaleResult(ScaleOutcome.REFUSED, "the orchestrator has no service " + name);
    }
    OptionalInt declared = parseReplicas(inspectReplicas(target).output());
    if (declared.isPresent() && declared.getAsInt() == 0) {
      return new ScaleResult(
          ScaleOutcome.REFUSED,
          target + " is declared to run 0 tasks, so there is nothing to replace — scale it up");
    }
    return issue(
        target,
        isSelf(target),
        SwarmArgv.serviceForceUpdate(runtime, target),
        "restart " + name);
  }

  /**
   * One operator-issued {@code service update}, and the one bookkeeping line it owes.
   *
   * <p><b>It CLEARS the issue instant rather than recording one.</b> {@code issuedUpdates} is
   * {@code awaitConverged}'s way of telling this deployment's verdict from the previous one, and
   * nothing waits for a scale — so remembering this update would leave an instant no verdict ever
   * consumes, while forgetting the deployment's would be worse: the two cannot overlap (both run on
   * {@code pd-deploy-worker}), so what is in the map at this point is always stale.
   */
  private ScaleResult issue(String target, boolean self, List<String> argv, String what) {
    ContainerProcess.Result result = run(argv, APPLY_TIMEOUT);
    if (result.exitCode() != 0 || result.timedOut()) {
      LOG.warnf("Could not %s: %s", what, result.output());
      return new ScaleResult(ScaleOutcome.REFUSED, safe(result.output()));
    }
    issuedUpdates.remove(target);
    if (self) {
      LOG.infof(
          "Issued %s on this process's own service %s: the swarm manager finishes it, and the"
              + " instance that survives is the one that sees the result",
          what, target);
      return new ScaleResult(
          ScaleOutcome.HANDED_OFF, "the swarm manager arbitrates this service's own succession");
    }
    LOG.infof("Issued %s on service %s", what, target);
    return new ScaleResult(ScaleOutcome.SCALED, null);
  }

  /**
   * The name the daemon actually holds this application under — the bare wire alias, or the seed
   * stack's twin of it — or null when it holds neither.
   *
   * <p>The caller passes the name the deployment ROW carries, which is the alias; resolving the twin
   * here is the same fallback {@link #observe} and {@link #runningImage} make, and it is what keeps
   * an operator's restart working on a platform whose deployer still runs as the seed.
   */
  private String resolveService(String name) {
    if (serviceExists(name)) {
      return name;
    }
    String twin = SEED_STACK_PREFIX + name;
    return serviceExists(twin) ? twin : null;
  }

  @Override
  public Optional<String> ownService() {
    String own = ownServiceName();
    return own.isBlank() ? Optional.empty() : Optional.of(own);
  }

  /** The seed stack's twin counts: it is the deployer too, under the stack's prefix. */
  @Override
  public boolean isOwnService(String name) {
    String own = ownServiceName();
    return !own.isBlank() && (own.equals(name) || own.equals(SEED_STACK_PREFIX + name));
  }

  /**
   * The union {@link #buildCreateArgv} would render — the repository's {@code publishes:} and
   * deployment config's — so a rename cutover orders itself by what the service will actually bind.
   * An extras read that refuses answers with the declaration alone: the deployment reaches the same
   * refusal at the argv build a moment later and changes nothing.
   */
  @Override
  public boolean publishesPorts(ServiceSpec spec) {
    try {
      return !shapeOf(spec, extrasOf(spec)).publishes().isEmpty();
    } catch (ServiceExtras.Refused e) {
      return !spec.shape().publishes().isEmpty();
    }
  }

  /** Whether the named service is the one this process is a task of. False outside a container. */
  private boolean isSelf(String service) {
    String own = ownServiceName();
    return !own.isBlank() && own.equals(service);
  }

  private ContainerProcess.Result observeTasks(String service) {
    return run(
        SwarmArgv.servicePs(
            runtime, service, List.of(DESIRED_RUNNING), true, CURRENT_STATE_FORMAT),
        INSPECT_TIMEOUT);
  }

  /**
   * Nothing to reap: a replace is in place, so the predecessor and the successor are one service.
   *
   * <p>Removing what the caller names here would remove the deployment that just went live, which
   * is why this is a stated no-op rather than a delegation to {@code service rm}.
   */
  @Override
  public void reap(List<String> names) {
    if (!names.isEmpty()) {
      LOG.debugf("Nothing to reap for %s: a swarm replace is an update of the same service", names);
    }
  }

  /**
   * One {@code service rm}, and the whole of it.
   *
   * <p><b>There is deliberately no task-drain wait here, and {@link #reapSeedTwin} has one.</b> That
   * one removes a service whose alias and host ports a SUCCESSOR is about to take, so seconds of
   * shutdown overlap are two writers on one volume — measured twice, and paid for in a corrupted
   * WAL. Nothing starts under this name: the application is already serving from the platform
   * plane, under the bare alias, out of a different service. So the seconds the daemon spends
   * stopping the task overlap nothing, and waiting for them would only park the deploy worker after
   * the deployment that queued this has finished.
   *
   * <p><b>{@code service rm} removes the service object, and nothing else.</b> Volumes are not the
   * service's to remove and swarm does not touch them — which is the property that makes this safe
   * to run at all: the tier service being retired and the plane service now serving are two
   * addresses over one store.
   *
   * <p><b>The self guard is a belt, and it is the one {@link #scale} wears.</b> The conversion
   * cannot reach it — this component's own flip is {@code HANDED_OFF} to the swarm manager and the
   * successor's startup sweep is what records it, so the code below never runs in the process being
   * replaced — but a driver that could remove the service answering the API is a driver one caller
   * away from a platform with no deployer, and the refusal costs one inspect.
   */
  @Override
  public void removeService(String name) {
    if (isSelf(name)) {
      LOG.warnf(
          "Refusing to remove service %s: it is this deployer's own service, and there would be"
              + " nothing left to answer for it — the scale-to-zero stance, for the same reason",
          name);
      return;
    }
    if (!serviceExists(name)) {
      LOG.infof("No service %s to remove: already absent", name);
      return;
    }
    ContainerProcess.Result removed = run(SwarmArgv.serviceRm(runtime, name), CLEANUP_TIMEOUT);
    if (removed.exitCode() != 0 || removed.timedOut()) {
      LOG.warnf(
          "Could not remove service %s — remove it by hand (docker service rm %s): %s",
          name, name, removed.output());
    } else {
      LOG.infof("Removed service %s", name);
    }
  }

  /**
   * What the service runs now, and swarm's own account of the update that put it there — one
   * inspect, because the two fields sit on one object.
   *
   * <p><b>The image is the verdict and {@code UpdateStatus} is only the wording</b>, which is the
   * whole reason the sweep asks this rather than reading the status alone: that field holds the
   * most recent update, so a later deployment overwrites what it said about the one a row is about.
   * The image a service is running cannot be out of date in that way.
   */
  @Override
  public Optional<RunningImage> runningImage(String name) {
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.serviceInspect(runtime, name, RUNNING_IMAGE_FORMAT),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      // The application may live under the seed stack's name: the deployer's own self-update
      // targets the stack-named service it runs as, so the successor's startup sweep must read
      // its evidence from the same place — asking only the bare alias settled the self-update's
      // row as "interrupted" while the service ran the row's exact image.
      inspected =
          run(
              SwarmArgv.serviceInspect(runtime, SEED_STACK_PREFIX + name, RUNNING_IMAGE_FORMAT),
              INSPECT_TIMEOUT);
    }
    if (inspected.exitCode() != 0) {
      return Optional.empty(); // swarm has no such service under either name
    }
    // image | state | startedAt | message — the sweep wants the first two words and the last; WHEN
    // the update started is `awaitConverged`'s business, and reading past it here is what keeps the
    // message whole.
    String[] parts = safe(inspected.output()).strip().split("\\|", 4);
    String image = parts[0].strip();
    if (image.isEmpty()) {
      return Optional.empty();
    }
    String state = parts.length > 1 ? parts[1].strip() : "";
    String message = parts.length > 3 ? parts[3].strip() : "";
    return Optional.of(
        new RunningImage(image, state.isEmpty() ? null : (state + ": " + message).strip()));
  }

  /**
   * The service this task belongs to — the label swarm puts on every task container
   * ({@value #SWARM_SERVICE_LABEL}), read via this container's own id. Empty outside a container,
   * which is every local run.
   *
   * <p>Asked by {@link #apply} alone, and it answers one question: may this process wait for the
   * verdict, or is it what is being replaced. The NAME matters as much as the yes: a deployer
   * still running as the seed stack's service must update that stack-named service in place.
   * Whether the succession then WORKED is a different question, asked of the image by the next
   * instance to boot ({@link #runningImage}) — "am I this service" is true of the successor and of
   * a predecessor swarm rolled back to, alike.
   */
  private String ownServiceName() {
    String hostname = selfContainerId();
    if (hostname.isBlank()) {
      return "";
    }
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.containerInspect(
                runtime, hostname, "{{index .Config.Labels \"" + SWARM_SERVICE_LABEL + "\"}}"),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return "";
    }
    String service = safe(inspected.output()).strip();
    return service.isBlank() || "<no value>".equals(service) ? "" : service;
  }

  /**
   * Remove the seed stack's service for this application, when one is still there — and WAIT for
   * its task containers to be gone before returning.
   * <p>
   * The wait is not about ports: a successor whose host port is briefly still held sits
   * {@code Pending} and schedules by itself. It is about VOLUMES. {@code service rm} returns
   * while the task is still shutting down, and a successor created in that window starts beside
   * it — for a stateless service an overlap of seconds is nothing, for postgres on its data
   * volume it is two writers on one cluster. Measured twice: the un-reaped twin corrupted the WAL
   * over hours, and the first reap-then-create did the same in its seconds of overlap — both
   * boots ended in "could not locate a valid checkpoint record" at the next cold start.
   *
   * <p><b>And when the wait runs out, it is {@link #removeForRecreate}'s rule</b> (qits-2118): a
   * spec holding a {@code private:} volume is refused rather than created beside the twin's task —
   * the sentence is returned, and the caller turns it into the REFUSED deployment. Without one the
   * successor is created anyway, with the WARN. Null is "go ahead".
   */
  private String reapSeedTwin(ServiceSpec spec, String name) {
    String twin = SEED_STACK_PREFIX + name;
    if (!serviceExists(twin)) {
      return null;
    }
    ContainerProcess.Result removed = run(SwarmArgv.serviceRm(runtime, twin), CLEANUP_TIMEOUT);
    if (removed.exitCode() != 0) {
      LOG.warnf(
          "Could not remove the seed service %s — the successor may wait on its ports: %s",
          twin, removed.output());
      return null;
    }
    Duration deadline = drainDeadline(spec);
    if (awaitTasksGone(twin, deadline)) {
      LOG.infof("Removed the seed service %s: %s takes the alias and the ports", twin, name);
      return null;
    }
    String volume = privateVolume(spec);
    if (volume != null) {
      return stillStopping(twin, deadline, volume);
    }
    LOG.warnf(
        "The seed service %s is removed but its task is still stopping after %ss — the successor"
            + " may start beside it",
        twin, deadline.toSeconds());
    return null;
  }

  /**
   * How long a removed service's task is waited for: its {@code stop_grace_period} — the moment
   * swarm SIGKILLs it — plus {@link DeploymentDriver#RECREATE_DRAIN_MARGIN} for the daemon to take
   * the container away (qits-2118). {@code DeployService.convergenceTimeout} counts the same sum.
   */
  static Duration drainDeadline(ServiceSpec spec) {
    return spec.stopGracePeriod().plus(DeploymentDriver.RECREATE_DRAIN_MARGIN);
  }

  /** The first {@code private:} volume the spec mounts, or null when it holds none. */
  private static String privateVolume(ServiceSpec spec) {
    return spec.volumes().stream()
        .filter(volume -> !volume.shared())
        .map(VolumeMount::source)
        .findFirst()
        .orElse(null);
  }

  /** The refusal sentence, one spelling for both callers. */
  private static String stillStopping(String service, Duration deadline, String volume) {
    return service
        + " is still stopping after "
        + deadline.toSeconds()
        + "s; not creating beside it on "
        + volume;
  }

  /**
   * Whether the removed service's task containers are gone yet, waited on for at most {@code
   * deadline} — polled every {@link #TWIN_DRAIN_WAIT}, the time read off {@link #clock}.
   *
   * <p>{@code service rm} returns while the task is still shutting down, and the wait is about
   * VOLUMES rather than ports — see {@link #reapSeedTwin}, which measured it twice on postgres.
   * Both callers remove a service whose successor is created on the same storage, so both owe the
   * same wait. The give-up arm exists so a wedged task cannot hold every deployment hostage, and
   * what each caller does with it depends on the volume: a private one is a refusal, never a
   * second writer (qits-2118).
   */
  private boolean awaitTasksGone(String service, Duration deadline) {
    Instant started = clock.instant();
    while (true) {
      ContainerProcess.Result tasks =
          run(
              SwarmArgv.psQuiet(
                  runtime, List.of(SwarmArgv.labelFilter(SWARM_SERVICE_LABEL, service))),
              INSPECT_TIMEOUT);
      if (tasks.exitCode() == 0 && safe(tasks.output()).strip().isEmpty()) {
        return true;
      }
      if (Duration.between(started, clock.instant()).compareTo(deadline) >= 0) {
        return false;
      }
      try {
        pause.pause(TWIN_DRAIN_WAIT);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }

  /**
   * Where this task container's own id is read from. A field rather than a constant so the suite
   * can point it at a file of its own — a test that depended on the build host having an
   * {@code /etc/hostname} would be asserting something about the host.
   */
  Path hostnameFile = Path.of("/etc/hostname");

  /** This task container's own id. Blank outside a container, which is every local run. */
  private String selfContainerId() {
    try {
      return Files.readString(hostnameFile).strip();
    } catch (Exception e) {
      return "";
    }
  }

  /**
   * Create the overlay when it is missing — and <b>only</b> the two the collapse keeps.
   *
   * <p>A per-application or per-environment network would be a network no service is ever on: the
   * membership is declared at create time and a later join costs a task restart, so building the
   * hub-and-spoke topology under swarm would be paying that price on every deployment. The caller
   * still asks for them (the state machine computes a membership without knowing who runs it),
   * and the answer here is a
   * debug line rather than an overlay nothing uses.
   */
  @Override
  public boolean ensureNetwork(Network spec) {
    if (!collapsed(spec.name())) {
      LOG.debugf(
          "Not creating '%s': under swarm the topology is %s, declared at service create",
          spec.name(), flatNetwork);
      return false;
    }
    if (run(SwarmArgv.networkInspect(runtime, spec.name(), null), CLEANUP_TIMEOUT).exitCode()
        == 0) {
      // Already there, labels and all — including one the bootstrap made. The labels are how this
      // component FINDS the networks it made, not a claim of ownership over every network.
      return false;
    }
    ContainerProcess.Result created = run(buildNetworkCreateArgv(spec), CLEANUP_TIMEOUT);
    if (created.exitCode() != 0) {
      LOG.warnf("Could not ensure overlay '%s': %s", spec.name(), created.output());
      return false;
    }
    LOG.infof("Created attachable overlay %s (%s)", spec.name(), spec.kind());
    return true;
  }

  /**
   * Package-private for the argv test. {@code --attachable} is the load-bearing flag: it is what
   * lets plain {@code docker run} containers — CI steps, workspace containers, project agents —
   * live on the same network as the services, which is the whole reason the platform can move one
   * component at a time.
   */
  List<String> buildNetworkCreateArgv(Network spec) {
    if (isPrivateNetwork(spec.name())) {
      // The private overlay is the platform's, not an environment's or an application's, so it
      // carries the one label that says what it is for. Encrypted at birth — see `privateNetwork` —
      // and on a fixed subnet the private edge's allow-list names.
      return SwarmArgv.overlayNetworkCreate(
          runtime,
          spec.name(),
          true,
          true,
          privateNetworkSubnet.strip(),
          List.of(NETWORK_LABEL + "=private"));
    }
    List<String> labels = new ArrayList<>();
    labels.add(NETWORK_LABEL + "=" + spec.kind().name().toLowerCase(Locale.ROOT));
    if (spec.environmentId() != null) {
      labels.add(ENVIRONMENT_LABEL + "=" + spec.environmentId());
    }
    if (spec.applicationName() != null) {
      labels.add(APP_NAME_LABEL + "=" + spec.applicationName());
    }
    return SwarmArgv.overlayNetworkCreate(runtime, spec.name(), true, false, null, labels);
  }

  /**
   * Remove the network, retrying for a few seconds.
   *
   * <p>Measured: a network is removable about a second after the services on it are gone, not
   * immediately — the tasks' endpoints outlive the {@code service rm} that ordered them away. A
   * single attempt would report a failure that is only early.
   */
  @Override
  public void removeNetwork(String network) {
    for (int attempt = 1; attempt <= NETWORK_REMOVE_ATTEMPTS; attempt++) {
      ContainerProcess.Result removed =
          run(SwarmArgv.networkRm(runtime, network), CLEANUP_TIMEOUT);
      if (removed.exitCode() == 0) {
        return;
      }
      String output = safe(removed.output()).toLowerCase(Locale.ROOT);
      if (output.contains("not found") || output.contains("no such network")) {
        return; // somebody already did
      }
      if (attempt == NETWORK_REMOVE_ATTEMPTS) {
        LOG.debugf("Could not remove network '%s': %s", network, removed.output());
        return;
      }
      try {
        Thread.sleep(NETWORK_REMOVE_WAIT.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * Every network this component labelled, read back from the daemon.
   *
   * <p>{@code network ls} is the same command whatever created the networks — a bridge a retired
   * docker path made and an overlay this class made answer it alike — so the labels stay the one
   * record of the membership.
   */
  @Override
  public List<Network> networks() {
    ContainerProcess.Result listed =
        run(
            SwarmArgv.networkLs(
                runtime, List.of(SwarmArgv.labelFilter(NETWORK_LABEL)), "{{.Name}}|{{.Labels}}"),
            CLEANUP_TIMEOUT);
    if (listed.exitCode() != 0) {
      LOG.debugf("Could not list this component's networks: %s", listed.output());
      return List.of();
    }
    return parseNetworks(listed.output());
  }

  /** Package-private for the parsing test: one {@code name|k=v,k=v} line per network. */
  static List<Network> parseNetworks(String output) {
    List<Network> networks = new ArrayList<>();
    for (String line : safe(output).split("\\R")) {
      String[] parts = line.trim().split("\\|", 2);
      if (parts.length < 2 || parts[0].isEmpty()) {
        continue;
      }
      String environmentId = null;
      String applicationName = null;
      NetworkKind kind = null;
      for (String label : parts[1].split(",")) {
        int equals = label.indexOf('=');
        if (equals < 0) {
          continue;
        }
        String key = label.substring(0, equals).trim();
        String value = label.substring(equals + 1).trim();
        switch (key) {
          case ENVIRONMENT_LABEL -> environmentId = value;
          case APP_NAME_LABEL -> applicationName = value;
          case NETWORK_LABEL -> kind = kind(value);
          default -> {
            /* someone else's label */
          }
        }
      }
      if (kind != null) {
        networks.add(new Network(parts[0], environmentId, kind, applicationName));
      }
    }
    return List.copyOf(networks);
  }

  private static NetworkKind kind(String value) {
    for (NetworkKind candidate : NetworkKind.values()) {
      if (candidate.name().equalsIgnoreCase(value)) {
        return candidate;
      }
    }
    return null;
  }

  /**
   * Nothing to detach. A service's networks are declared when it is created and a teardown does not
   * reshape one; what makes the networks removable is the services going, which the reap before
   * this already ordered, and {@link #removeNetwork}'s retry loop waits for.
   *
   * <p>The name is the seam's and the seam's question outlived the platform plane it was asked
   * about; see {@code DeploymentDriver.reap}.
   */
  @Override
  public void detachPlatformPlane(List<String> networks) {
    LOG.debugf("Nothing to detach from %s: a service's networks are declared, not joined", networks);
  }

  /**
   * The environment's services, by the one label that means "this tier's own".
   *
   * <p><b>There was a second filter and it went with the plane.</b> It demanded {@code
   * qits.platform.deployments.target=environment} beside the environment id, because a platform
   * service carried a tier's label while serving every tier, and a teardown of the designated tier
   * would otherwise have taken the whole plane with it. There is no service that serves a tier it
   * does not belong to any more, so the environment label is the whole question again.
   */
  @Override
  public int removeEnvironmentContainers(String environmentId) {
    ContainerProcess.Result listed =
        run(
            SwarmArgv.serviceLsQuiet(
                runtime, List.of(SwarmArgv.labelFilter(ENVIRONMENT_LABEL, environmentId))),
            CLEANUP_TIMEOUT);
    if (listed.exitCode() != 0) {
      LOG.debugf("Could not list services of environment %s: %s", environmentId, listed.output());
      return 0;
    }
    List<String> ids = lines(listed.output());
    if (ids.isEmpty()) {
      return 0;
    }
    run(SwarmArgv.serviceRm(runtime, ids), CLEANUP_TIMEOUT);
    return ids.size();
  }

  /**
   * One {@code docker volume ls -q --filter name=^<name>$}, read for an exact line.
   *
   * <p><b>A list rather than {@code volume inspect}</b>, because the list tells its two answers apart
   * by output and keeps the exit code for the third: an inspect of a missing volume exits non-zero
   * exactly as a daemon that is down does, and telling the two apart would mean matching wording.
   * Here exit zero is an answer — the name on a line of its own is present, anything else absent
   * (docker's {@code name} filter is a substring/regex match, so the exact line is the check and the
   * anchors only keep the output short) — and a non-zero exit or a timeout is {@code UNKNOWN} with
   * the CLI's own words.
   *
   * <p>The name is validated as a mount source first, like every name {@link #volumeFlags} renders:
   * one that could not be mounted is not a question worth asking the runtime, and the refusal comes
   * back as {@code UNKNOWN} so the deployment fails naming it.
   *
   * <p>The volume list is the node's this CLI talks to. That is where a private volume lives on the
   * single-node swarm this deployer drives, and it is the same daemon {@link #apply} creates the
   * service through.
   */
  @Override
  public VolumePresence volumeExists(String name) {
    String volume;
    try {
      volume = DeploymentIdentifiers.requireVolumeSource(name);
    } catch (RuntimeException e) {
      return VolumePresence.unknown(e.getMessage());
    }
    ContainerProcess.Result listed =
        run(
            DockerArgv.volumeLsByName(runtime, volume),
            INSPECT_TIMEOUT);
    if (listed.exitCode() != 0 || listed.timedOut()) {
      return VolumePresence.unknown(
          listed.timedOut()
              ? "docker volume ls timed out after " + INSPECT_TIMEOUT.toSeconds() + "s"
              : safe(listed.output()).strip());
    }
    return lines(listed.output()).contains(volume)
        ? VolumePresence.present()
        : VolumePresence.absent();
  }

  /**
   * Classifying a missing image is ours, not swarm's — see the class javadoc.
   *
   * <p>The wording match is deliberately narrow: anything it does not recognise is {@code ERROR},
   * so a daemon that is down never reads as "nothing published this build".
   *
   * <p><b>A refusal is asked about first</b>, because docker's refusal wording contains a
   * missing-image marker — see {@link #AUTH_REFUSED_MARKERS}.
   */
  @Override
  public PullResult pull(String imageRef) {
    List<String> argv;
    try {
      argv = DockerArgv.pull(runtime, imageRef);
    } catch (IllegalArgumentException refused) {
      // The library's image belt: a reference no registry could answer for. Nothing ran, and it is
      // not a missing image — a deployment that names nothing pullable is an ERROR saying so.
      return new PullResult(PullOutcome.ERROR, refused.getMessage());
    }
    ContainerProcess.Result result = run(argv, Duration.ofSeconds(pullTimeoutSeconds));
    if (result.exitCode() == 0 && !result.timedOut()) {
      return new PullResult(PullOutcome.OK, null);
    }
    String output = safe(result.output());
    String lowered = output.toLowerCase(Locale.ROOT);
    // The detail starts with the error, never with the first progress line (qits-3261): a row's
    // detail is read by its first line, and `<tag>: Pulling from qits/<app>` says nothing.
    String detail =
        result.timedOut()
            ? "docker pull timed out after " + pullTimeoutSeconds + "s\n" + output
            : pullError(output);
    if (AUTH_REFUSED_MARKERS.stream().anyMatch(lowered::contains)) {
      return new PullResult(PullOutcome.AUTH_REFUSED, detail);
    }
    boolean missing =
        LOCAL_STORE_MARKERS.stream().noneMatch(lowered::contains)
            && IMAGE_MISSING_MARKERS.stream().anyMatch(lowered::contains);
    return new PullResult(missing ? PullOutcome.IMAGE_MISSING : PullOutcome.ERROR, detail);
  }

  /** A line of {@code docker pull}'s progress: a layer's state, or the summary at the end. */
  private static final java.util.regex.Pattern PULL_PROGRESS =
      java.util.regex.Pattern.compile(
          "^(?:\\S+: (?:Pulling from .*|Pulling fs layer|Waiting|Downloading.*|Verifying Checksum"
              + "|Download complete|Extracting.*|Pull complete|Already exists|Retrying in .*)"
              + "|Digest: .*|Status: .*)$");

  /**
   * What a failed {@code docker pull} printed, error first: the lines that are not progress, then
   * the whole output for the record. The CLI prints the daemon's {@code errorDetail} as a line of
   * its own; when no such line is there, the last line stands in for it. Package-private.
   */
  static String pullError(String output) {
    List<String> errors = new ArrayList<>();
    String last = null;
    for (String line : output.split("\\R")) {
      String stripped = line.strip();
      if (stripped.isEmpty()) {
        continue;
      }
      last = stripped;
      if (!PULL_PROGRESS.matcher(stripped).matches()) {
        errors.add(stripped);
      }
    }
    if (errors.isEmpty()) {
      if (last == null) {
        return "docker pull failed and printed nothing";
      }
      errors.add(last);
    }
    String error = String.join("\n", errors);
    return error.equals(output.strip()) ? error : error + "\n--- docker pull output ---\n" + output.strip();
  }

  /** The registry digests of a local image, one {@code <repo>@sha256:…} per line. */
  static final String REPO_DIGESTS_FORMAT = "{{range .RepoDigests}}{{println .}}{{end}}";

  /**
   * {@code imageRef} as {@code <repo>:<tag>@sha256:…}, from the digest the local store recorded
   * when it pulled that repository (qits-3259 T1.2). Empty when the store holds none for it.
   */
  @Override
  public Optional<String> localDigest(String imageRef) {
    ContainerProcess.Result inspected =
        run(
            List.of(runtime, "image", "inspect", "--format", REPO_DIGESTS_FORMAT, imageRef),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0 || inspected.timedOut()) {
      return Optional.empty();
    }
    return pinnedTo(imageRef, lines(safe(inspected.output())));
  }

  /** The digest line of {@code imageRef}'s own repository, appended to it. Package-private. */
  static Optional<String> pinnedTo(String imageRef, List<String> repoDigests) {
    if (imageRef == null || imageRef.contains("@")) {
      return Optional.empty();
    }
    int colon = imageRef.lastIndexOf(':');
    String repository =
        colon > imageRef.lastIndexOf('/') ? imageRef.substring(0, colon) : imageRef;
    for (String line : repoDigests) {
      String entry = line.strip();
      int at = entry.indexOf("@sha256:");
      if (at > 0 && entry.substring(0, at).equals(repository)) {
        return Optional.of(imageRef + entry.substring(at));
      }
    }
    return Optional.empty();
  }

  // --- the argv ------------------------------------------------------------------------------

  /**
   * Package-private for the argv test: the whole service, declared at once.
   *
   * <p>{@code --detach} because this component reads the verdict itself ({@link #awaitConverged});
   * without it the CLI blocks on convergence and the deployment's timeout would be the CLI's.
   * {@code --no-resolve-image} because the seed's {@code qits/*} tags exist only on this host and no
   * registry can resolve them to a digest.
   */
  List<String> buildCreateArgv(ServiceSpec spec, String name, List<String> networks) {
    return buildCreateArgv(spec, name, networks, privateEdgeResolvers(spec));
  }

  /**
   * The create, with the private edge's resolvers already looked up — {@link #apply} asks once and
   * hands the same answer to the drift check and here. See {@link #dnsFlags}.
   */
  List<String> buildCreateArgv(
      ServiceSpec spec, String name, List<String> networks, Resolvers resolvers) {
    // Read once, off ONE snapshot: the same refusal would otherwise be reached twice, the aliases
    // belong to the membership while everything else belongs to the flags below it, and one
    // snapshot is what keeps every reading of one deployment in agreement.
    //
    // The repository's declared shape (binds, publishes, aliases) is folded in here, ONCE, with the
    // socket's group when it binds the socket: from this line on there is one statement of what the
    // service needs from the host, and nothing below can render a target, a port or an alias twice.
    ServiceExtras extras = withSocketGroup(spec, shapeOf(spec, extrasOf(spec)));
    eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service =
        eu.wohlben.qits.containers.driver.swarm.ServiceSpec.builder(name, spec.imageRef())
            .replicas(deployedReplicas(spec))
            .noResolveImage(true)
            .withRegistryAuth(registryAuth);
    // The FULL membership, here and nowhere else: every later --network-add recreates the task.
    networkFlags(service, networks, extras.aliases());
    // ...and who answers its lookups, for a service on the private overlay (qits-2117).
    dnsFlags(service, spec, name, resolvers);
    // A deployed application outlives the daemon's restart.
    service.restartCondition("any");
    // PID 1 in the image is this repository's own binary, not an init that reaps orphans: a
    // detached grandchild adopted by PID 1 — `git maintenance run --auto --detach`, which git
    // 2.47+ leaves behind on every fetch and commit — is never reaped and piles up as a zombie.
    // qits-projects held 3,639 of them after 3.5h (qits-1066); qits-ci hit the same mechanism
    // (qits-965). `--init` runs docker-init/tini as PID 1 instead, which reaps on every SIGCHLD.
    // Unconditional: there is no application here for which an unreaped grandchild is desired.
    service.init(true);
    memoryFlag(service, spec);
    capabilityFlags(service, spec);
    sysctlFlags(service, spec);
    // Each label lands on the service AND its task container (SwarmArgv renders the pair), so
    // `docker ps --filter label=` still reads the platform the way a person and the environment
    // teardown both expect.
    service.labels(labels(spec));
    healthFlags(service, spec, extras.env());
    updateFlags(service, spec);
    service.env(environment(spec));
    // The repository's own volumes first, and what they cover is what deployment config no longer
    // contributes. See `volumeFlags` for why the order and the dedupe are the whole migration.
    Set<String> declaredTargets = volumeFlags(service, spec);
    extras(service, extras, spec.publishMode(), declaredTargets);
    // The placement and routing labels, on the SERVICE alone (qits-2174) — see `serviceLabels`.
    return withFlagsAfterDetach(
        withServiceLabels(
            withUpdateParallelism(SwarmArgv.serviceCreate(runtime, service.build()), spec),
            labelsOf(spec, networks),
            "--label",
            List.of()),
        // The certificate's chain and key as swarm secrets, files under /run/secrets (qits-3258).
        // `tls: wildcard` mounts no volume (qits-3261).
        "--secret",
        certificateSecretSpellings(spec));
  }

  /**
   * The volumes the repository DECLARED, as {@code --mount type=volume}, and the targets they
   * occupy.
   *
   * <p>Every mount here is a named volume by construction: the repository's grammar has no host
   * bind in it, because a host path is a statement about the machine rather than about the
   * application. So there is no kind to decide — {@code type=volume} is not a default, it is the
   * only thing this can be.
   *
   * <p><b>The names are re-validated here, at the last line before the argv</b>, which is the
   * health path's rule: the source is a derived name and the target is repository-authored, and
   * both are spliced into a comma-separated {@code --mount} argument where a stray comma would
   * forge a field.
   *
   * <p><b>The returned targets are what makes the migration safe</b>, and the caller is what uses
   * them: an application whose {@code deployments.yml} declares {@code /data} while the platform's
   * deployment config still carries a {@code mounts[0]} for {@code /data} would otherwise get two
   * {@code --mount} flags for one directory and a {@code service create} that fails outright. With
   * the dedupe, the declaration lands and is provably inert for as long as config supplies the same
   * value — which is the estate's two-step rule applied to this family:
   * ship the declaration, watch it change nothing, then retire the config entry.
   */
  private Set<String> volumeFlags(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service, ServiceSpec spec) {
    Set<String> targets = new LinkedHashSet<>();
    for (VolumeMount volume : spec.volumes()) {
      // This component's own belts first, so a refusal names the field the way it always did;
      // Mount.volume belts the same two values again inside the library.
      String source = DeploymentIdentifiers.requireVolumeSource(volume.source());
      String target = DeploymentIdentifiers.requireMountTarget(volume.target());
      service.mount(Mount.volume(source, target, volume.readOnly()));
      targets.add(target);
    }
    return targets;
  }

  /**
   * Every alias this service's attachment carries: what deployment config declared, plus what the
   * naming rule derives.
   *
   * <p><b>There is no derived half left.</b> It was the environment-qualified name a PLATFORM
   * service was granted beside its bare one — the additive first half of the plane's deletion, so a
   * dialer could move to {@code dev-qits-platform-idp} while {@code qits-platform-idp} still
   * answered. The plane is deleted and the qualified name is the service's own NAME now, so the
   * derivation could only ever produce an alias equal to the name, which is a line swarm has no use
   * for. What a service answers to beyond its name is deployment config's statement and nothing
   * else.
   *
   * <p>An application that declares no aliases therefore produces the byte-identical short-form argv
   * it always produced — and every application does, unless config says otherwise.
   */
  private List<String> aliasesOf(ServiceSpec spec, ServiceExtras extras, List<String> networks) {
    return shapeOf(spec, extras).aliases();
  }

  /**
   * The predecessor's wire address, when the repository declares {@code renamed_from:} — or null.
   * Derived from the spec, never written to deployment config: a dialer that still holds the old
   * name reaches the successor once the predecessor's service is gone. Never equal to the service's
   * own name, because the parser refuses a file that names itself as its predecessor.
   */
  private static String predecessorAlias(ServiceSpec spec) {
    String renamedFrom = spec.renamedFrom();
    return renamedFrom == null || renamedFrom.isBlank()
        ? null
        : PdNetworks.alias(spec.environmentName(), renamedFrom);
  }

  /**
   * Deployment config's extras with the repository's declared shape folded in — the UNION of the
   * two, the declaration winning wherever both speak about one thing:
   *
   * <ul>
   *   <li>a mount by TARGET — every declared bind, then every config mount on a target no bind
   *       holds (two mounts on one target is a create swarm refuses);
   *   <li>a publish by published port and PROTOCOL ({@link ServiceExtras.Publish#portKey}) —
   *       every declared one with {@code ${QITS_PORT}} resolved against {@link #qitsPort}, then
   *       every config one on a port none of them holds;
   *   <li>an alias by NAME — every declared one with {@code ${QITS_ENVIRONMENT}} resolved against
   *       this deployment's tier, then every config one not already among them.
   * </ul>
   *
   * <p>Groups and env are config's alone here; the socket's group is {@link #withSocketGroup}'s,
   * asked by the create only. <b>A spec that declares nothing returns {@code extras} itself</b>, so
   * every application that has not written one of the three keys gets the argv it always got, byte
   * for byte. While qits-1393 has not retired the extras source both sides say the same thing on
   * the estate, and the union is what makes that inert rather than a refused create.
   *
   * @throws ServiceExtras.Refused when a declared alias does not resolve to one name in this tier,
   *     or a declared publish is not one (or names a port twice) once its port is put in
   */
  private ServiceExtras shapeOf(ServiceSpec spec, ServiceExtras extras) {
    DeclaredShape shape = spec.shape();
    String predecessor = predecessorAlias(spec);
    if (shape.binds().isEmpty()
        && shape.publishes().isEmpty()
        && shape.aliases().isEmpty()
        && predecessor == null) {
      return extras;
    }
    List<ServiceExtras.Mount> mounts = new ArrayList<>(shape.binds());
    Set<String> targets = new HashSet<>();
    shape.binds().forEach(bind -> targets.add(bind.target()));
    for (ServiceExtras.Mount mount : extras.mounts()) {
      if (targets.add(mount.target())) {
        mounts.add(mount);
      }
    }
    List<ServiceExtras.Publish> declaredPublishes = shape.publishesFor(qitsPort);
    List<ServiceExtras.Publish> publishes = new ArrayList<>(declaredPublishes);
    Set<String> ports = new HashSet<>();
    declaredPublishes.forEach(publish -> ports.add(publish.portKey()));
    for (ServiceExtras.Publish publish : extras.publishes()) {
      if (ports.add(publish.portKey())) {
        publishes.add(publish);
      }
    }
    Set<String> aliases = new LinkedHashSet<>(shape.aliasesFor(spec.environmentName()));
    aliases.addAll(extras.aliases());
    if (predecessor != null) {
      // Last, so a service that declares nothing else keeps every other alias where it was.
      aliases.add(predecessor);
    }
    return new ServiceExtras(
        mounts, publishes, extras.groups(), extras.env(), List.copyOf(aliases));
  }

  /**
   * {@code extras} with the docker socket's group added when the repository BINDS the socket —
   * deduplicated by gid, because deployment config still sends {@code groups[0]=<gid>} for the
   * same socket until qits-1393, and two {@code --group} flags of one gid is noise at best.
   *
   * <p>The gid is a fact about the HOST, so no file states it: it is read off the socket this
   * process has mounted itself, which is the same host socket the bind hands the container. A
   * socket that cannot be read adds NO group and says so in a WARN — the container then gets the
   * bind without the permission to use it, which is a failure a person can read about, where a
   * guessed gid is one they cannot.
   */
  private ServiceExtras withSocketGroup(ServiceSpec spec, ServiceExtras extras) {
    if (!spec.shape().bindsDockerSocket()) {
      return extras;
    }
    String gid = socketGroup();
    if (gid == null || extras.groups().contains(gid)) {
      return extras;
    }
    List<String> groups = new ArrayList<>(extras.groups());
    groups.add(gid);
    return new ServiceExtras(
        extras.mounts(), extras.publishes(), groups, extras.env(), extras.aliases());
  }

  /** The socket's owning gid, or null — with a WARN — when it cannot be read. */
  private String socketGroup() {
    Path socket = dockerSocket;
    try {
      Object gid = Files.getAttribute(socket, "unix:gid");
      return String.valueOf(gid);
    } catch (Exception e) {
      LOG.warnf(
          "Could not read the group of %s, so a declared bind of the docker socket gets no --group:"
              + " %s",
          socket, e.toString());
      return null;
    }
  }

  /**
   * The membership, and the aliases that ride the shared network's attachment.
   *
   * <p><b>The short form is what a service with no aliases gets, byte for byte.</b> {@code
   * --network <net>} and {@code --network name=<net>} mean the same thing to swarm, but only one of
   * them is what every service on this platform was created with, and a shape change with no
   * intent behind it is a diff a reader has to rule out.
   *
   * <p><b>The network the exposure attaches carries them</b> — the flat one or the private one, and
   * only ever one (qits-2174). An alias is an address, and the address has to be on the network the
   * service is reachable on. A network this driver does not manage keeps the
   * short form; under swarm none reaches here, because {@link #collapse} drops them.
   *
   * <p><b>Aliases with no network to hold them are a REFUSAL</b>, the publish-with-an-ip
   * stance: a name that was asked for and quietly not registered is a peer resolving nothing, and
   * that failure surfaces as somebody else's outage hours later.
   */
  private void networkFlags(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service,
      List<String> networks,
      List<String> aliases) {
    List<String> managed = managedNetworks();
    boolean carried = false;
    for (String network : networks) {
      if (aliases.isEmpty() || !managed.contains(network)) {
        // The short form, `--network <net>` — NetworkAttachment.createForm with no alias.
        service.network(network);
        continue;
      }
      // The attached managed network carries them — the flat one or the private one: an address
      // has to resolve wherever the service is reachable. The long form, `name=<net>,alias=<a>...`.
      service.network(network, aliases);
      carried = true;
    }
    if (!aliases.isEmpty() && !carried) {
      throw new ServiceExtras.Refused(
          "aliases "
              + aliases
              + " are declared, and this service joins no network to hold them: an alias is an"
              + " address on qits.deployments.swarm.flat-network or"
              + " qits.deployments.swarm.private-network");
    }
  }


  // --- the private edge as resolver (qits-2117) ---------------------------------------------------

  /**
   * The resolvers a service on the private overlay is handed, in order — the private edge's VIP,
   * then this process's own upstreams — or none, with {@code why} saying which half was missing.
   * {@link #NOT_ASKED} is the answer for every service the rule does not cover (public, or an edge).
   *
   * <p>{@code upstreamMissing} says WHICH half (qits-2586): the edge's VIP was found and no upstream
   * could be worked out, neither from {@link #resolvConf} nor from a resolver edge's own resolv.conf
   * ({@link #derivedUpstreams}). That
   * is the one state in which {@link #apply} refuses a create or recreate; an edge that is missing
   * or absent is the bootstrap, and leaves it false.
   */
  record Resolvers(List<String> servers, String why, boolean upstreamMissing) {

    Resolvers {
      servers = servers == null ? List.of() : List.copyOf(servers);
    }

    Resolvers(List<String> servers, String why) {
      this(servers, why, false);
    }

    boolean found() {
      return !servers.isEmpty();
    }

    /** The VIP, which is the first server — or null when none were found. */
    String vip() {
      return servers.isEmpty() ? null : servers.get(0);
    }
  }

  /** A service the rule does not cover: no lookup was made, so there is nothing to say. */
  static final Resolvers NOT_ASKED = new Resolvers(List.of(), null);

  /**
   * A resolver edge's VIP on the overlay, or null with the reason — and {@code absent}: whether the
   * reason is only that no swarm service carries the application, the one answer {@link
   * #resolverVip} walks past to the next preference.
   */
  record EdgeVip(String vip, String why, boolean absent, String application) {

    EdgeVip(String vip, String why, boolean absent) {
      this(vip, why, absent, null);
    }

    EdgeVip(String vip, String why) {
      this(vip, why, false, null);
    }
  }

  /**
   * Whether this spec takes the private edge as resolver: {@code private}, and not an edge. An
   * edge on the overlay would resolve through itself or its sibling, and the public edge resolves
   * the world for the world — none of the three gets one.
   */
  boolean wantsPrivateEdgeResolvers(ServiceSpec spec) {
    return spec.exposure() == Exposure.PRIVATE && !isEdge(spec);
  }

  private boolean isEdge(ServiceSpec spec) {
    return isEdgeApplication(spec.applicationName()) || isResolverEdge(spec);
  }

  /** {@code qits-edge} or one of its variants, {@code qits-edge-<variant>}. */
  static boolean isEdgeApplication(String application) {
    return application != null
        && (application.equals(PUBLIC_EDGE_APPLICATION)
            || application.startsWith(PUBLIC_EDGE_APPLICATION + "-"));
  }

  /**
   * Whether the spec declares {@code dns_resolver: true} (qits-3256): qits-dns. It is a resolver
   * itself, so it is never handed {@code --dns}, and it counts as a resolver edge for the VIP-move
   * re-apply and the update-monitor floor.
   */
  private static boolean declaresResolver(ServiceSpec spec) {
    return spec.access().dnsResolver();
  }

  /**
   * Whether this spec deploys a resolver private services ask — one of {@link
   * #resolverApplications} (qits-2304) or a {@code dns_resolver: true} service: the ones whose VIP
   * move re-applies the services behind them, and whose monitor is floored at their start period.
   */
  private boolean isResolverEdge(ServiceSpec spec) {
    return declaresResolver(spec)
        || resolverApplications().contains(spec.applicationName());
  }

  /**
   * {@link #resolverApplications}, stripped and without blanks, in order.
   */
  List<String> resolverApplications() {
    List<String> listed = new ArrayList<>();
    List<String> configured =
        resolverApplications == null ? List.of() : resolverApplications.orElse(List.of());
    for (String application : configured) {
      if (application != null && !application.isBlank() && !listed.contains(application.strip())) {
        listed.add(application.strip());
      }
    }
    return List.copyOf(listed);
  }

  /**
   * The resolvers for this spec — {@link #NOT_ASKED} when the rule does not cover it, else the
   * lookup. <b>All or nothing</b>, the runner's {@code PrivateEdge} rule: only the VIP <em>and</em>
   * at least one upstream make a list. {@code --dns} REPLACES the upstream rather than prepending to
   * it, so a VIP-only list would have docker's embedded resolver answer every public name with the
   * edge's REFUSED; and upstreams alone would put back exactly the resolution that answers a
   * private app's name with the public wildcard, which is why this exists. The upstreams are
   * {@link #resolvConf}'s, or — when it names none besides the VIP, which is the deployer's own state
   * once it resolves through the edge — {@link #derivedUpstreams}, read off a resolver edge's task
   * (qits-2586); with neither the answer is {@code upstreamMissing}, and {@code why} carries every
   * resolver edge's own miss so a production log need not be set to DEBUG to learn which one.
   * Never throws.
   */
  Resolvers privateEdgeResolvers(ServiceSpec spec) {
    if (!wantsPrivateEdgeResolvers(spec)) {
      return NOT_ASKED;
    }
    return wantedResolvers();
  }

  /** The resolver list a private service gets now — see {@link #privateEdgeResolvers}. */
  Resolvers wantedResolvers() {
    try {
      EdgeVip edge = resolverVip();
      if (edge.vip() == null) {
        return new Resolvers(List.of(), edge.why());
      }
      List<String> upstreams = upstreamsBesides(edge.vip());
      List<String> misses = List.of();
      if (upstreams.isEmpty()) {
        UpstreamDerivation derived = derivedUpstreams(edge);
        upstreams = derived.servers();
        misses = derived.misses();
      }
      if (upstreams.isEmpty()) {
        String why =
            "no upstream resolver besides the private edge's VIP "
                + edge.vip()
                + " is named, neither by "
                + resolvConf
                + " nor by any resolver edge's resolv.conf, and a resolver list holding only the"
                + " VIP would answer every public name REFUSED";
        if (!misses.isEmpty()) {
          why += "; resolver edges: " + misses;
        }
        return new Resolvers(List.of(), why, true);
      }
      List<String> servers = new ArrayList<>();
      servers.add(edge.vip());
      servers.addAll(upstreams);
      return new Resolvers(servers, null);
    } catch (RuntimeException e) {
      return new Resolvers(List.of(), String.valueOf(e.getMessage()));
    }
  }

  /**
   * The resolver drift report (qits-3256): every private service this component deployed that is
   * not an edge, with its live {@code --dns} list and what its next deployment does about it
   * ({@link #resolverMove(List, List)}). Read-only: one {@code service inspect} per service, no
   * write. When the services cannot be listed, the report lists none and {@code why} says so.
   */
  @Override
  public Optional<eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto> resolverDrift() {
    Optional<List<LabelledService>> services = labelledServices();
    Resolvers wanted = wantedResolvers();
    if (services.isEmpty()) {
      return Optional.of(
          new eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto(
              clock.instant().toString(),
              resolverApplications(),
              wanted.servers(),
              "the runtime could not list its services"
                  + (wanted.found() ? "" : "; " + wanted.why()),
              List.of()));
    }
    Set<String> edges = new HashSet<>(resolverApplications());
    List<LabelledService> ordered = new ArrayList<>(services.get());
    ordered.sort(java.util.Comparator.comparing(LabelledService::service));
    List<eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto.DriftedService> rows =
        new ArrayList<>();
    for (LabelledService service : ordered) {
      String application = service.label(APP_NAME_LABEL);
      if (application == null
          || edges.contains(application)
          || isEdgeApplication(application)
          || Exposure.PUBLIC.wire().equals(service.label(EXPOSURE_LABEL))
          || Exposure.ISOLATED.wire().equals(service.label(EXPOSURE_LABEL))) {
        continue;
      }
      Optional<List<String>> live = liveNameservers(service.service());
      String verdict;
      if (live.isEmpty()) {
        verdict = "unreadable";
      } else if (live.get().isEmpty()) {
        verdict = "none";
      } else if (!wanted.found()) {
        verdict = "unknown";
      } else {
        ResolverMove move = resolverMove(live.get(), wanted.servers());
        verdict = move.recreate() != null ? "recreate" : move.rolling() ? "rolling" : "match";
      }
      rows.add(
          new eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto.DriftedService(
              service.service(), application, live.orElse(List.of()), verdict));
    }
    return Optional.of(
        new eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto(
            clock.instant().toString(),
            resolverApplications(),
            wanted.servers(),
            wanted.found() ? null : wanted.why(),
            rows));
  }

  @Override
  public Optional<List<String>> alignResolvers() {
    Resolvers wanted = wantedResolvers();
    if (!wanted.found()) {
      return Optional.of(List.of("nothing moved: no resolver list can be made now (" + wanted.why() + ")"));
    }
    Optional<eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto> report = resolverDrift();
    if (report.isEmpty()) {
      return Optional.empty();
    }
    String own = ownServiceName();
    List<String> sentences = new ArrayList<>();
    for (var row : report.get().services()) {
      if (!"rolling".equals(row.verdict())) {
        if (!"match".equals(row.verdict())) {
          sentences.add(row.service() + " left to its next deployment (" + row.verdict() + ")");
        }
        continue;
      }
      if (row.service().equals(own) || own.equals(SEED_STACK_PREFIX + row.service())) {
        sentences.add(row.service() + " left: this deployer moves its resolvers by its own deployment");
        continue;
      }
      sentences.add(moveResolvers(row.service(), resolverMove(row.live(), wanted.servers())));
    }
    if (!sentences.isEmpty()) {
      LOG.infof("Resolver alignment to %s: %s", wanted.servers(), sentences);
    }
    return Optional.of(List.copyOf(sentences));
  }

  /** One rolling {@code --dns-rm}/{@code --dns-add} update of {@code service}; its sentence. */
  private String moveResolvers(String service, ResolverMove move) {
    if (!move.rolling()) {
      return service + " left: its move is no longer a rolling update";
    }
    List<String> argv = new ArrayList<>(List.of(runtime, "service", "update", "--detach"));
    for (String server : move.removals()) {
      argv.add("--dns-rm");
      argv.add(server);
    }
    for (String server : move.additions()) {
      argv.add("--dns-add");
      argv.add(server);
    }
    argv.add(service);
    ContainerProcess.Result updated = run(List.copyOf(argv), APPLY_TIMEOUT);
    if (updated.exitCode() != 0 || updated.timedOut()) {
      LOG.warnf("Could not move the resolvers of %s: %s", service, updated.output());
      return service + " failed: " + safe(updated.output()).strip();
    }
    return service + " moved from " + move.live() + ": --dns-rm " + move.removals() + " --dns-add " + move.additions();
  }

  /**
   * The VIP private services resolve through first (qits-2304): {@link #resolverApplications} in
   * order, the first one {@link #edgeVipOf} finds. An application with no swarm service at all is
   * walked past — qits-edge-overlay before its first deployment, so qits-edge-private's VIP stands
   * until then. <b>Any other failure stops the walk with no VIP</b>, never falls through: an inspect
   * that timed out for the overlay edge would otherwise hand the next deployment the private edge's
   * VIP, its resolver drift would recreate it onto the fallback, and the one after that back again.
   * No VIP is the fail-safe the drift check already honours. Never throws.
   */
  EdgeVip resolverVip() {
    if (privateNetwork == null || privateNetwork.isBlank()) {
      return new EdgeVip(null, "qits.deployments.swarm.private-network names no network");
    }
    List<String> applications = resolverApplications();
    if (applications.isEmpty()) {
      return new EdgeVip(
          null,
          "qits.deployments.swarm.private-edge.resolver-applications names nothing");
    }
    String network = privateNetwork.strip();
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.networkInspect(runtime, network, "{{.Id}}"),
            INSPECT_TIMEOUT);
    List<String> idLines = inspected.exitCode() == 0 ? lines(inspected.output()) : List.of();
    String networkId = idLines.isEmpty() ? "" : idLines.get(idLines.size() - 1);
    if (!DOCKER_ID.matcher(networkId).matches()) {
      return new EdgeVip(
          null, "the network " + network + " has no id: " + safe(inspected.output()).strip());
    }
    List<String> absent = new ArrayList<>();
    for (String application : applications) {
      EdgeVip edge = edgeVipOf(application, network, networkId);
      if (!edge.absent()) {
        return edge;
      }
      absent.add(edge.why());
    }
    return new EdgeVip(null, String.join("; ", absent), true);
  }

  /**
   * Where one resolver edge is on the overlay — qits-containers' {@code PrivateEdgeResolver} and
   * the runner's {@code PrivateEdge}, step for step, after {@link #resolverVip} read the overlay's
   * id ({@code docker network inspect --format {{.Id}} <private-network>}):
   *
   * <ol>
   *   <li>{@code docker service ls -q --filter label=<APP_NAME_LABEL>=<application>} — which must
   *       answer exactly one service; none at all is {@code absent};
   *   <li>{@code docker service inspect} over {@code .Endpoint.VirtualIPs} — the entry whose {@code
   *       NetworkID} is the overlay's, its {@code /prefix} stripped.
   * </ol>
   *
   * Read-only; a step that fails says why. Never throws.
   */
  private EdgeVip edgeVipOf(String application, String network, String networkId) {
    ContainerProcess.Result listed =
        run(
            SwarmArgv.serviceLsQuiet(
                runtime, List.of(SwarmArgv.labelFilter(APP_NAME_LABEL, application))),
            INSPECT_TIMEOUT);
    if (listed.exitCode() != 0) {
      return new EdgeVip(null, "docker service ls answered " + safe(listed.output()).strip());
    }
    List<String> services = lines(listed.output());
    if (services.size() != 1 || !DOCKER_ID.matcher(services.get(0)).matches()) {
      return new EdgeVip(
          null,
          "expected exactly one swarm service labelled "
              + APP_NAME_LABEL
              + "="
              + application
              + ", found "
              + services.size(),
          services.isEmpty());
    }
    String service = services.get(0);
    ContainerProcess.Result vips =
        run(
            SwarmArgv.serviceInspect(runtime, service, VIPS_FORMAT),
            INSPECT_TIMEOUT);
    if (vips.exitCode() != 0) {
      return new EdgeVip(
          null, "docker service inspect " + service + " answered " + safe(vips.output()).strip());
    }
    Optional<String> vip = vipOn(vips.output(), networkId);
    if (vip.isEmpty()) {
      return new EdgeVip(
          null,
          "the service " + service + " has no single virtual IP on " + network + " (" + networkId
              + ")");
    }
    return new EdgeVip(vip.get(), null, false, application);
  }

  /**
   * The {@code Addr} of the one line whose {@code NetworkID} is the overlay's, without its prefix;
   * empty when no line or more than one names it, or the address is not a literal.
   */
  static Optional<String> vipOn(String vipLines, String networkId) {
    List<String> found = new ArrayList<>();
    for (String line : lines(vipLines)) {
      String[] fields = line.split("\\s+");
      if (fields.length == 2 && fields[0].equals(networkId)) {
        int slash = fields[1].indexOf('/');
        found.add(slash < 0 ? fields[1] : fields[1].substring(0, slash));
      }
    }
    return found.size() == 1 ? dnsServer(found.get(0)) : Optional.empty();
  }

  /**
   * This process's upstreams, read from {@link #resolvConf}, without {@code vip} and without any
   * address {@link #insidePrivateSubnet} (qits-2588) — a former resolver VIP left in {@code
   * ExtServers} by an earlier {@link #resolverVip} answer is on the private overlay too, and
   * {@code vip} alone no longer names it.
   */
  private List<String> upstreamsBesides(String vip) {
    String text;
    try {
      text = Files.readString(Path.of(resolvConf), StandardCharsets.UTF_8);
    } catch (Exception e) {
      LOG.debugf("Could not read %s: %s", resolvConf, e.toString());
      return List.of();
    }
    return upstreams(text).stream()
        .filter(server -> !server.equals(vip) && !insidePrivateSubnet(server))
        .toList();
  }

  /**
   * The upstreams a resolver edge's own task resolves through (qits-2586), for when {@link
   * #resolvConf} names none besides {@code edge}'s VIP — the deployer's own state once it resolves
   * through the private edge and docker wrote only the VIP into its {@code ExtServers}. No edge is
   * ever handed {@code --dns}, so each one's {@code /etc/resolv.conf} holds exactly what the daemon
   * gives a container: the host's upstreams. Asked of the edge whose VIP was chosen first, then the
   * other {@link #resolverApplications}, then {@link #PUBLIC_EDGE_APPLICATION}; the first that
   * names one wins. Per edge: its one swarm service ({@code service ls -q --filter
   * label=<APP_NAME_LABEL>=<app>}), that service's NAME ({@code service inspect --format
   * {{.Spec.Name}}}, {@link #SERVICE_NAME_FORMAT}) — {@code service ls -q} answers a TRUNCATED
   * 12-character id, while the {@code com.docker.swarm.service.name} label swarm puts on every task
   * container carries the service's name in full, so a task lookup filtered on the truncated id
   * never matched a thing (qits-2586) — a running task container of it on this node ({@code ps
   * --filter label=com.docker.swarm.service.name=<name> --filter status=running}, first line), and
   * its resolv.conf ({@link #edgeResolvConf}), parsed by {@link #upstreams} without loopback, the
   * VIP, or any address {@link #insidePrivateSubnet} (qits-2588) — this edge's own resolv.conf can
   * carry a former VIP in {@code ExtServers} exactly as the deployer's can.
   *
   * <p>A success is reused for {@link #DERIVED_UPSTREAMS_TTL} while the VIP is the same, and logged
   * once at INFO when it is derived; a failure is never cached and is a WARN naming every resolver
   * edge's own miss (qits-2586) — the only place production ever learns why, on the path {@link
   * #apply} takes for everything but a create or a self-update. Never throws.
   */
  UpstreamDerivation derivedUpstreams(EdgeVip edge) {
    String vip = edge.vip();
    DerivedUpstreams cached = derivedUpstreams;
    Instant now = clock.instant();
    if (cached != null
        && cached.vip().equals(vip)
        && now.isBefore(cached.at().plus(DERIVED_UPSTREAMS_TTL))) {
      return new UpstreamDerivation(cached.servers(), List.of());
    }
    List<String> applications = new ArrayList<>();
    if (edge.application() != null) {
      applications.add(edge.application());
    }
    for (String application : resolverApplications()) {
      if (!applications.contains(application)) {
        applications.add(application);
      }
    }
    if (!applications.contains(PUBLIC_EDGE_APPLICATION)) {
      applications.add(PUBLIC_EDGE_APPLICATION);
    }
    List<String> misses = new ArrayList<>();
    for (String application : applications) {
      try {
        ContainerProcess.Result listed =
            run(
                SwarmArgv.serviceLsQuiet(
                    runtime, List.of(SwarmArgv.labelFilter(APP_NAME_LABEL, application))),
                INSPECT_TIMEOUT);
        List<String> services = listed.exitCode() == 0 ? lines(listed.output()) : List.of();
        if (services.size() != 1 || !DOCKER_ID.matcher(services.get(0)).matches()) {
          misses.add(
              application + ": " + services.size() + " service(s)" + bracketed(listed.output()));
          continue;
        }
        String service = services.get(0);
        ContainerProcess.Result inspected =
            run(SwarmArgv.serviceInspect(runtime, service, SERVICE_NAME_FORMAT), INSPECT_TIMEOUT);
        String name = inspected.exitCode() == 0 ? safe(inspected.output()).strip() : "";
        if (name.isBlank()) {
          misses.add(
              application
                  + ": its service name could not be read: "
                  + truncated(inspected.output()));
          continue;
        }
        ContainerProcess.Result tasks =
            run(
                DockerArgv.ps(
                    runtime,
                    false,
                    List.of(SwarmArgv.labelFilter(SWARM_SERVICE_LABEL, name), "status=running"),
                    "{{.ID}}"),
                INSPECT_TIMEOUT);
        List<String> containers = tasks.exitCode() == 0 ? lines(tasks.output()) : List.of();
        if (containers.isEmpty() || !DOCKER_ID.matcher(containers.get(0)).matches()) {
          misses.add(application + ": no running task on this node" + bracketed(tasks.output()));
          continue;
        }
        ResolvConfRead read = edgeResolvConf(containers.get(0));
        if (read.text() == null) {
          misses.add(
              application + ": its resolv.conf could not be read" + bracketed(read.error()));
          continue;
        }
        List<String> servers =
            upstreams(read.text()).stream()
                .filter(server -> !server.equals(vip) && !insidePrivateSubnet(server))
                .toList();
        if (servers.isEmpty()) {
          misses.add(
              application + ": its resolv.conf names no upstream" + bracketed(flattened(read.text())));
          continue;
        }
        derivedUpstreams = new DerivedUpstreams(vip, application, servers, now);
        LOG.infof(
            "%s names no upstream besides %s: using %s's %s", resolvConf, vip, application, servers);
        return new UpstreamDerivation(servers, List.of());
      } catch (RuntimeException e) {
        misses.add(application + ": " + e.getMessage());
      }
    }
    LOG.warnf("No resolver edge names an upstream besides %s: %s", vip, misses);
    return new UpstreamDerivation(List.of(), List.copyOf(misses));
  }

  /**
   * {@code servers} plus every resolver edge's own miss (qits-2586): empty on a cache hit or a
   * success, since nothing failed to explain.
   */
  record UpstreamDerivation(List<String> servers, List<String> misses) {}

  /**
   * {@link #EDGE_RESOLV_CONF} inside this container, or the reason it could not be read: {@code
   * docker cp} into a temp file here — the CLI runs against the host's daemon, so this needs no
   * tool inside the edge's image — read, and the file deleted. Exactly one of {@code text}/{@code
   * error} is non-null. Package-private for the suite.
   */
  record ResolvConfRead(String text, String error) {}

  ResolvConfRead edgeResolvConf(String containerId) {
    Path file = null;
    try {
      file = Files.createTempFile("qits-edge-resolv", ".conf");
      ContainerProcess.Result copied =
          run(
              DockerArgv.cpOut(runtime, containerId, EDGE_RESOLV_CONF, file.toString()),
              INSPECT_TIMEOUT);
      if (copied.exitCode() != 0 || copied.timedOut()) {
        String reason =
            copied.timedOut() ? "docker cp timed out" : "docker cp exited " + copied.exitCode();
        String output = truncated(copied.output());
        String error = output.isEmpty() ? reason : reason + ": " + output;
        LOG.debugf(
            "Could not copy %s out of %s: %s",
            EDGE_RESOLV_CONF, containerId, safe(copied.output()).strip());
        return new ResolvConfRead(null, error);
      }
      return new ResolvConfRead(Files.readString(file, StandardCharsets.UTF_8), null);
    } catch (Exception e) {
      LOG.debugf("Could not read %s of %s: %s", EDGE_RESOLV_CONF, containerId, e.toString());
      return new ResolvConfRead(null, e.toString());
    } finally {
      if (file != null) {
        try {
          Files.deleteIfExists(file);
        } catch (Exception e) {
          LOG.debugf("Could not delete %s: %s", file, e.toString());
        }
      }
    }
  }

  /**
   * The servers of the first {@code # ExtServers: [a b host(c)]} line — {@code host(x)} is {@code
   * x} — when docker wrote one, else every {@code nameserver} line's, in order. Loopback and
   * anything that is not an address literal are dropped, repeats kept once. On a user-defined
   * network the {@code nameserver} is docker's embedded {@code 127.0.0.11} and the comment holds the
   * real upstreams; this process's loopback is not a task's. The runner's {@code
   * PrivateEdge.upstreams}, byte for byte in what it answers.
   */
  static List<String> upstreams(String resolvConfText) {
    List<String> lines = resolvConfText.lines().map(String::strip).toList();
    List<String> candidates = new ArrayList<>();
    Optional<String> ext = lines.stream().filter(l -> l.startsWith(EXT_SERVERS)).findFirst();
    if (ext.isPresent()) {
      String rest = ext.get().substring(EXT_SERVERS.length()).strip();
      if (rest.startsWith("[")) {
        rest = rest.substring(1);
      }
      int close = rest.lastIndexOf(']');
      if (close >= 0) {
        rest = rest.substring(0, close);
      }
      for (String token : rest.strip().split("\\s+")) {
        Matcher host = HOST_FORM.matcher(token);
        candidates.add(host.matches() ? host.group(1) : token);
      }
    } else {
      for (String line : lines) {
        String[] fields = line.split("\\s+");
        if (fields.length >= 2 && fields[0].equals("nameserver")) {
          candidates.add(fields[1]);
        }
      }
    }
    List<String> servers = new ArrayList<>();
    for (String candidate : candidates) {
      dnsServer(candidate)
          .filter(server -> !loopback(server) && !servers.contains(server))
          .ifPresent(servers::add);
    }
    return List.copyOf(servers);
  }

  /** The candidate when it is an IPv4 or IPv6 literal, else empty — never a name to resolve. */
  private static Optional<String> dnsServer(String candidate) {
    if (candidate == null
        || !(IPV4_LITERAL.matcher(candidate).matches()
            || (candidate.contains(":") && IPV6_LITERAL.matcher(candidate).matches()))) {
      return Optional.empty();
    }
    try {
      // A literal never reaches a resolver: ofLiteral parses and nothing else.
      InetAddress.ofLiteral(candidate);
      return Optional.of(candidate);
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  /** 127.0.0.0/8 or ::1, of a value {@link #dnsServer} passed. */
  private static boolean loopback(String literal) {
    try {
      return InetAddress.ofLiteral(literal).isLoopbackAddress();
    } catch (IllegalArgumentException e) {
      return true;
    }
  }

  /**
   * Whether {@code address} is an IPv4 literal inside {@link #privateNetworkSubnet} (qits-2588) —
   * the private overlay's own range, so an address there is never an upstream resolver however it
   * got into a resolv.conf: it is a former {@link #resolverVip} answer, superseded by a later one,
   * that {@code ExtServers} never ages out on its own.
   *
   * <p>An IPv6 literal is never inside it — the subnet this process is configured with is IPv4 only,
   * by {@link #privateNetworkSubnet}'s own contract, so there is nothing to compare an IPv6 address
   * against. A null, blank or unparseable {@link #privateNetworkSubnet} answers {@code false} for
   * every address — the behaviour {@link #upstreamsBesides} and {@link #derivedUpstreams} had before
   * qits-2588, filtering the named VIP alone — with one WARN naming the bad value, logged once
   * ({@link #badPrivateNetworkSubnetWarned}) rather than on every call. Never throws.
   */
  private boolean insidePrivateSubnet(String address) {
    String subnet = privateNetworkSubnet;
    if (subnet == null || subnet.isBlank() || address == null) {
      return false;
    }
    int[] network = parsePrivateSubnet(subnet);
    if (network == null) {
      return false;
    }
    if (!IPV4_LITERAL.matcher(address).matches()) {
      return false;
    }
    try {
      byte[] candidate = InetAddress.ofLiteral(address).getAddress();
      if (candidate.length != 4) {
        return false;
      }
      int mask = network[1];
      return (toInt(candidate) & mask) == network[0];
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /**
   * {@code {network bits, mask}} of {@link #privateNetworkSubnet}, or {@code null} on anything
   * unparseable — logged once at WARN ({@link #badPrivateNetworkSubnetWarned}), never per call.
   */
  private int[] parsePrivateSubnet(String subnet) {
    try {
      String stripped = subnet.strip();
      int slash = stripped.indexOf('/');
      if (slash < 0) {
        throw new IllegalArgumentException("no /prefix");
      }
      byte[] network = InetAddress.ofLiteral(stripped.substring(0, slash).strip()).getAddress();
      int prefix = Integer.parseInt(stripped.substring(slash + 1).strip());
      if (network.length != 4 || prefix < 0 || prefix > 32) {
        throw new IllegalArgumentException("not an IPv4 CIDR");
      }
      int mask = prefix == 0 ? 0 : (int) (0xFFFFFFFFL << (32 - prefix));
      return new int[] {toInt(network) & mask, mask};
    } catch (IllegalArgumentException e) {
      if (badPrivateNetworkSubnetWarned.compareAndSet(false, true)) {
        LOG.warnf(
            "qits.deployments.swarm.private-network.subnet (%s) is not a parseable IPv4 CIDR (%s);"
                + " an upstream resolver is filtered by its VIP alone",
            subnet,
            e.getMessage());
      }
      return null;
    }
  }

  /** The four bytes of an IPv4 address, big-endian, as one {@code int}. */
  private static int toInt(byte[] address) {
    return ((address[0] & 0xFF) << 24)
        | ((address[1] & 0xFF) << 16)
        | ((address[2] & 0xFF) << 8)
        | (address[3] & 0xFF);
  }

  /**
   * The {@code Nameservers} of {@link #SPEC_DNS_FORMAT}'s output, in order — empty for {@code {}},
   * {@code null} or a config with none, which is every service created before qits-2117.
   */
  static List<String> nameservers(String dnsConfigJson) {
    Matcher array = NAMESERVERS.matcher(safe(dnsConfigJson));
    if (!array.find()) {
      return List.of();
    }
    List<String> servers = new ArrayList<>();
    Matcher quoted = QUOTED.matcher(array.group(1));
    while (quoted.find()) {
      servers.add(quoted.group(1));
    }
    return List.copyOf(servers);
  }

  /** The live service's resolvers, in order — or empty when the inspect cannot answer. */
  private Optional<List<String>> liveNameservers(String service) {
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.serviceInspect(runtime, service, SPEC_DNS_FORMAT),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return Optional.empty();
    }
    return Optional.of(nameservers(inspected.output()));
  }

  /**
   * The live resolver list when it is not {@code wanted} — or null. Fail-safe like {@link
   * #networkDrift}: an inspect that cannot answer recreates nothing, and the caller asks only once
   * the wanted list is established, so a private edge that is missing for a moment never turns
   * into every private service on the platform recreated without a resolver.
   */
  private ResolverMove resolverMove(String service, List<String> wanted) {
    Optional<List<String>> live = liveNameservers(service);
    if (live.isEmpty()) {
      LOG.warnf(
          "Could not read the resolvers of %s, so nothing is recreated over them — the next"
              + " deployment asks again",
          service);
      return ResolverMove.NONE;
    }
    return resolverMove(live.get(), wanted);
  }

  /**
   * How a live resolver list becomes {@code wanted} (qits-3256 B2) — package-private for the test.
   *
   * <ul>
   *   <li>{@link ResolverMove#NONE} when it already is, or when it holds the same servers with the
   *       same first one: that is what a rolling update leaves, since the CLI sorts the list.
   *   <li>A rolling update — {@code --dns-rm} each live server not wanted, {@code --dns-add} each
   *       wanted one not live — when the CLI's sorted result asks the VIP ({@code wanted}'s first)
   *       first. The CLI applies additions, then removals, so a server in both would be lost: that
   *       is why the delta is minimal rather than "remove all, add all". A rolling update keeps the
   *       service's VIP; a recreate does not.
   *   <li>A recreate otherwise: the sort would ask an upstream first, and a private name would get
   *       the public answer.
   * </ul>
   */
  static ResolverMove resolverMove(List<String> live, List<String> wanted) {
    if (live.equals(wanted) || wanted.isEmpty()) {
      return ResolverMove.NONE;
    }
    String vip = wanted.get(0);
    boolean sameServers = new HashSet<>(live).equals(new HashSet<>(wanted));
    if (sameServers && !live.isEmpty() && live.get(0).equals(vip)) {
      return ResolverMove.NONE;
    }
    List<String> removals = live.stream().filter(server -> !wanted.contains(server)).distinct().toList();
    List<String> additions = wanted.stream().filter(server -> !live.contains(server)).distinct().toList();
    List<String> sorted = new ArrayList<>(new TreeSet<>(wanted));
    if (sameServers || !sorted.get(0).equals(vip)) {
      return new ResolverMove(live.toString(), List.of(), List.of(), live);
    }
    return new ResolverMove(null, removals, additions, live);
  }

  /**
   * One deployment's answer to resolver drift: nothing, a rolling delta, or a recreate ({@code
   * recreate} names the live list for the WARN).
   */
  record ResolverMove(
      String recreate, List<String> removals, List<String> additions, List<String> live) {
    static final ResolverMove NONE = new ResolverMove(null, List.of(), List.of(), List.of());

    ResolverMove {
      removals = removals == null ? List.of() : List.copyOf(removals);
      additions = additions == null ? List.of() : List.copyOf(additions);
      live = live == null ? List.of() : List.copyOf(live);
    }

    boolean rolling() {
      return recreate == null && (!removals.isEmpty() || !additions.isEmpty());
    }
  }

  /**
   * {@code --dns <server>} per resolver, in order, on a create — and the one line a person (or a
   * verification, since {@code qits:agent} cannot inspect the swarm) reads to know which way it
   * went: INFO naming the resolvers, or WARN naming why there are none. Nothing at all for a service
   * the rule does not cover.
   */
  private void dnsFlags(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service,
      ServiceSpec spec,
      String name,
      Resolvers resolvers) {
    if (resolvers == NOT_ASKED || !wantsPrivateEdgeResolvers(spec)) {
      return;
    }
    if (!resolvers.found()) {
      LOG.warnf("%s gets no private-edge resolver: %s", name, resolvers.why());
      return;
    }
    service.dns(resolvers.servers());
    LOG.infof("%s resolves through the private edge: resolvers %s", name, resolvers.servers());
  }

  /**
   * The deployer's own update (qits-2119): {@link #buildUpdateArgv}, plus the two things an
   * ordinary update never states and a self-update cannot get any other way, because a self-update
   * is never recreated — removing the service this process answers on would leave nothing to
   * create the successor.
   *
   * <ul>
   *   <li><b>Its networks.</b> Every network the live service is on ({@link #liveNetworks}, so a
   *       leftover {@code qits-platform} too), against the one its exposure names: {@code
   *       --network-rm <net>} for each one extra, {@code --network-add name=<net>} for the one
   *       missing — in ONE update, so the move from qits-net to qits-private never passes through a
   *       bridged state (qits-2119, kept by qits-2174) — with {@code alias=<a>} for each alias its shape
   *       declares, since an attachment carries its aliases. Swarm registers the service name on
   *       every attached network, so the name needs none. One INFO names the move. A live list that
   *       cannot be read moves nothing — {@link #networkDrift}'s fail-safe.
   *   <li><b>Its labels</b>: the placement and routing labels every service carries (qits-2174),
   *       as {@code --label-add}.
   *   <li><b>Its resolvers</b>, when it is {@code private} and the private edge answered: the
   *       minimal delta (qits-2586) — {@code --dns-rm} each live server that is not wanted, {@code
   *       --dns-add} each wanted server that is not live, and nothing when the two are the same SET.
   *       The CLI applies the additions, then the removals — a removal wins, so a server named by
   *       both would be lost — and then sorts the list by address. The order is therefore not
   *       stateable here, and that is accepted for this one service — its own lookups of private
   *       names are its FQDN client calls — and checked after the hand-off ({@link
   *       #checkSelfResolverOrder}).
   * </ul>
   *
   * Package-private for the argv test.
   */
  List<String> buildSelfUpdateArgv(
      ServiceSpec spec, String name, List<String> networks, Resolvers resolvers) {
    ServiceUpdate.Builder delta = ServiceUpdate.builder();
    eu.wohlben.qits.containers.driver.swarm.ServiceSpec service = updateSpec(spec, name, delta);
    Optional<Set<String>> live = liveNetworks(name, managedNetworkIds());
    if (live.isPresent()) {
      List<String> managed = managedNetworks();
      Set<String> wanted = new LinkedHashSet<>();
      networks.stream().filter(managed::contains).forEach(wanted::add);
      List<String> extra = live.get().stream().filter(net -> !wanted.contains(net)).toList();
      List<String> missing = wanted.stream().filter(net -> !live.get().contains(net)).toList();
      if (!extra.isEmpty() || !missing.isEmpty()) {
        LOG.infof("%s moves itself from %s to %s", spec.applicationName(), live.get(), wanted);
        extra.forEach(delta::networkRemoval);
        List<String> aliases =
            missing.isEmpty() ? List.of() : shapeOf(spec, extrasOf(spec)).aliases();
        // Always the long form, `name=<net>[,alias=<a>]*` — what a --network-add is spelled as.
        missing.forEach(network -> delta.networkAddition(network, aliases));
      }
    }
    if (resolvers.found()) {
      Optional<List<String>> liveDns = liveNameservers(name);
      if (liveDns.isPresent()) {
        List<String> wanted = resolvers.servers();
        List<String> removals =
            liveDns.get().stream().filter(server -> !wanted.contains(server)).distinct().toList();
        List<String> additions =
            wanted.stream().filter(server -> !liveDns.get().contains(server)).toList();
        if (!removals.isEmpty()) {
          delta.dnsRemovals(removals);
        }
        if (!additions.isEmpty()) {
          delta.dnsAdditions(additions);
        }
        if (!removals.isEmpty() || !additions.isEmpty()) {
          LOG.infof(
              "%s resolves through the private edge: resolvers %s", name, resolvers.servers());
        }
      }
    } else if (wantsPrivateEdgeResolvers(spec)) {
      LOG.warnf("%s gets no private-edge resolver: %s", name, resolvers.why());
    }
    MountDelta mounts = mountDelta(spec, name, false);
    // The certificate secrets as on every other update (qits-3485): updateSpec already points
    // QITS_TLS_CERT_FILE and QITS_TLS_KEY_FILE at /run/secrets, so without them the successor
    // cannot read its certificate, fails to start and swarm rolls the deployer back.
    return withSecretDelta(
        withMountAdditions(
            withMountRemovals(
                withServiceLabels(
                    withUpdateParallelism(
                        SwarmArgv.serviceUpdate(runtime, service, delta.build()), spec),
                    labelsOf(spec, networks),
                    "--label-add",
                    absentLabels(spec)),
                mounts.removals()),
            mounts.additions()),
        spec,
        name);
  }

  /**
   * After the self-update is handed off, whether the spec swarm now holds asks the private edge
   * first — the order an update cannot state, since the CLI sorts the list by address after the
   * additions and removals. A WARN when it does not; this process is
   * being replaced, so there is nothing else to do about it here, and the next self-deploy asks
   * again.
   */
  private void checkSelfResolverOrder(String service, Resolvers resolvers) {
    Optional<List<String>> live = liveNameservers(service);
    if (live.isEmpty()) {
      return;
    }
    if (live.get().isEmpty() || !live.get().get(0).equals(resolvers.vip())) {
      LOG.warnf(
          "%s's resolvers are %s after its self-update: the private edge's VIP %s is not first, so"
              + " a private name may be answered by an upstream first",
          service, live.get(), resolvers.vip());
    }
  }

  /**
   * After the private edge was deployed and its VIP moved — which only a recreate does; an
   * ordinary release is a {@code service update} and keeps it — every private or both service this
   * process deployed whose first resolver is not the new VIP is applied again from its last spec.
   * Its resolver drift then moves it to the new list by a rolling update, which keeps its own VIP
   * (qits-3256 B2), or recreates it when the CLI's sorted order would not ask the new VIP first. Each failure is a WARN and never fails
   * the edge's own deployment, which has already converged. A service whose live resolvers cannot
   * be read is left to its next deployment.
   */
  private void reapplyBehindPrivateEdge(String vip) {
    reapplyKnownSpecs(vip);
    // Every other private service — one this process did not deploy, or did before a restart
    // emptied the specs it keeps (qits-3270): its resolvers alone, by a rolling update.
    try {
      alignResolvers();
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not align the resolvers behind %s", vip);
    }
  }

  private void reapplyKnownSpecs(String vip) {
    List<ServiceSpec> stale = new ArrayList<>();
    for (Map.Entry<String, ServiceSpec> entry : resolverSpecs.entrySet()) {
      Optional<List<String>> live = liveNameservers(entry.getKey());
      if (live.isEmpty()) {
        continue;
      }
      if (live.get().isEmpty() || !live.get().get(0).equals(vip)) {
        stale.add(entry.getValue());
      }
    }
    if (stale.isEmpty()) {
      return;
    }
    LOG.infof(
        "Re-applying %d service(s) after their resolver edge moved to %s", stale.size(), vip);
    for (ServiceSpec spec : stale) {
      try {
        ApplyResult result = apply(spec);
        if (result.outcome() == ApplyOutcome.REFUSED) {
          LOG.warnf(
              "Could not re-apply %s behind the private edge: %s",
              spec.wireAlias(), result.detail());
        }
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not re-apply %s behind the private edge", spec.wireAlias());
      } finally {
        // Nobody awaits these verdicts: the edge's deployment is the one being recorded.
        issuedImages.remove(spec.wireAlias());
        issuedReplicas.remove(spec.wireAlias());
        issuedUpdates.remove(spec.wireAlias());
      }
    }
  }

  /**
   * Package-private for the argv test: the replace, which is this and nothing more.
   *
   * <p><b>Mounts, networks and published ports are deliberately absent.</b> A service update keeps
   * every part of the spec it is not asked to change, so re-stating them would at best be noise and
   * at worst would append a second copy of a mount. What changes on a deployment is the image, the
   * identity this deployment stamps on the service, the replica count, and the policy the update
   * itself runs under.
   *
   * <p><b>The one exception is a RETIRED mount</b> (qits-2266): a target in {@link
   * #RETIRED_MOUNT_TARGETS} the live service carries and nothing it is deployed with states any
   * more is {@code --mount-rm}'d — {@link #retiredMountRemovals}. A named list, never a diff.
   *
   * <p><b>A declared volume that is missing does not change that — it means this argv is never
   * built.</b> {@link #apply} asks the question before it chooses, and a volume the live service
   * lacks makes the deployment a {@code service rm} and a {@link #buildCreateArgv}. Nothing was
   * added to the update path, and nothing should be: swarm has no add-a-mount, and a mount stated
   * here would be a second copy of one the service already holds. See {@link
   * #missingDeclaredVolume} for why the question is asked in one direction only.
   *
   * <p><b>The replica count is restated and that is a decision, not symmetry with the create.</b> It
   * is desired state rather than shape — see the flag's own comment below — and leaving it alone
   * would let a deployment onto a service an operator had scaled to 0 report a green {@code ACTIVE}
   * row with nothing running behind it.
   *
   * <p><b>The publish MODE rides with the ports, so changing it is not a deployment.</b> A
   * repository that starts saying {@code publish_mode: ingress} is describing a different shape of
   * service, and an existing service keeps the mode it was created with until it is removed and
   * created again — the {@code service rm} and redeploy every shape change here takes.
   *
   * <p><b>The network ALIASES ride with the networks, so changing them is not a deployment
   * either.</b> An attachment is restated as a whole or not at all: swarm has no add-an-alias, and
   * {@code --network-add} of a network the service is already on is an error. So a service that is
   * gaining or losing an alias takes {@code service update --network-rm <net> --network-add
   * name=<net>,alias=…} by hand — which recreates the task — or the {@code service rm} and redeploy.
   * A deployment after that keeps whatever the service holds, which is why a declared alias reaches
   * a LIVE service only on its next create.
   *
   * <p><b>Which is why a missing one means this argv is never built</b>, exactly as a missing volume
   * does. {@link #apply} asks before it chooses, and an alias the live service lacks makes the
   * deployment a {@code service rm} and a {@link #buildCreateArgv} — never an update with a network
   * bolted on. Nothing was added to the update path and nothing should be: see {@link
   * #missingDeclaredAlias} for why the question is asked in one direction only.
   *
   * <p><b>The environment is the exception, and it is re-stated in full</b> — this component's own
   * variables and the deployment config's alike. A variable is a value rather than a shape: config
   * naming a new address is a change the next deployment is supposed to carry, and {@code
   * --env-add} of an existing key replaces it.
   *
   * <p><b>Re-stated in full means REMOVALS too</b>, which it did not until 2026-08-17: see {@link
   * #envRemovals}. The environment is the one part of the spec this argv owns, so owning it means
   * the service ends up carrying what config states and nothing else.
   */
  List<String> buildUpdateArgv(ServiceSpec spec, String name) {
    return buildUpdateArgv(spec, name, List.of());
  }

  /**
   * The update, leaving {@code extraNetworks} on the way (qits-2174): a service on its placement
   * network and others besides takes {@code --network-rm} for each other one in the same rolling
   * update, under its own {@code update_order} — a start-first service leaves with no outage. The
   * placement and routing labels ride every update as {@code --label-add}, and an optional label
   * the spec no longer states is {@code --label-rm}'d.
   */
  List<String> buildUpdateArgv(ServiceSpec spec, String name, List<String> extraNetworks) {
    return buildUpdateArgv(spec, name, extraNetworks, ResolverMove.NONE);
  }

  /**
   * The update, also moving the resolvers by {@code resolvers}' rolling delta (qits-3256 B2) — a
   * {@code --dns-rm} per server to drop and a {@code --dns-add} per server to add.
   */
  List<String> buildUpdateArgv(
      ServiceSpec spec, String name, List<String> extraNetworks, ResolverMove resolvers) {
    ServiceUpdate.Builder delta = ServiceUpdate.builder();
    eu.wohlben.qits.containers.driver.swarm.ServiceSpec service = updateSpec(spec, name, delta);
    extraNetworks.forEach(delta::networkRemoval);
    if (resolvers.rolling()) {
      if (!resolvers.removals().isEmpty()) {
        delta.dnsRemovals(resolvers.removals());
      }
      if (!resolvers.additions().isEmpty()) {
        delta.dnsAdditions(resolvers.additions());
      }
      LOG.infof(
          "%s moves its resolvers from %s by a rolling update: --dns-rm %s, --dns-add %s",
          name, resolvers.live(), resolvers.removals(), resolvers.additions());
    }
    MountDelta mounts = mountDelta(spec, name, true);
    return withSecretDelta(
        withMountAdditions(
            withMountRemovals(
                withServiceLabels(
                    withUpdateParallelism(
                        SwarmArgv.serviceUpdate(runtime, service, delta.build()), spec),
                    labelsOf(spec, collapse(spec)),
                    "--label-add",
                    absentLabels(spec)),
                mounts.removals()),
            mounts.additions()),
        spec,
        name);
  }

  /**
   * The {@link #RETIRED_MOUNT_TARGETS} the live service still carries, for {@code --mount-rm} —
   * asked by both update argvs, the deployer's own included, since the seed-era volume sits on the
   * deployer too. One inspect per update; an inspect that cannot answer removes nothing, with a
   * WARN, and the next deployment asks again. The extras snapshot is read only when there is a
   * candidate, so a service without the retired mount costs exactly that inspect.
   */
  private MountDelta mountDelta(ServiceSpec spec, String name, boolean undeclaredGo) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, name, SPEC_MOUNTS_FORMAT), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0 || inspected.timedOut()) {
      LOG.warnf(
          "Could not read the mounts of %s, so a retired mount it may still carry stays one more"
              + " deployment: %s",
          name, inspected.output());
      return MountDelta.NONE;
    }
    List<String> live = lines(inspected.output());
    List<String> removals = new ArrayList<>(retiredMountRemovals(spec, name, live));
    // The certificate volume mounted whole at another target that nothing states any more: a
    // repository that moved from a `volumes: shared:qits-edge-letsencrypt:…` line to `tls:
    // wildcard` would otherwise keep the whole volume, the ACME account key with it, until a
    // recreate (qits-3260 review). Named by source, never a diff of everything undeclared.
    for (String target : undeclaredCertificateMounts(spec, LEGACY_TLS_VOLUME, live)) {
      LOG.infof("%s no longer declares the certificate volume at %s; that mount goes", name, target);
      removals.add(target);
    }
    if (undeclaredGo) {
      // A shared volume this application does not own and nothing states any more goes too, by a
      // rolling --mount-rm (2026-12-07: the gateway's standby version kept the edge's wireguard
      // volume, so the tunnel's key stayed in it). Only shared volumes: an undeclared mount of an
      // application's OWN volume may be its data, supplied by the seed stack, and removing it
      // would start it empty — see the estate test. Not the deployer's own update.
      // The extras are read only when a candidate is live, so every other update costs nothing.
      boolean candidate =
          !undeclaredSharedMounts(live, Set.of(), spec.applicationName()).isEmpty();
      for (String target :
          candidate
              ? undeclaredSharedMounts(live, desiredMountTargets(spec), spec.applicationName())
              : List.<String>of()) {
        if (!removals.contains(target)) {
          LOG.infof("%s no longer declares the mount at %s; it goes", name, target);
          removals.add(target);
        }
      }
    }
    // The certificate volume the deployer mounted for `tls: wildcard` until qits-3261 goes by a
    // rolling --mount-rm, unless the repository states a mount there itself.
    TlsDelta tls =
        tlsDelta(
            volumesDeclare(spec, TLS_MOUNT_TARGET),
            // Asked only when the answer decides a removal: it reads the extras snapshot.
            () -> bindsOrConfigDeclare(spec, TLS_MOUNT_TARGET),
            LEGACY_TLS_VOLUME,
            live);
    if (!tls.removals().isEmpty()) {
      LOG.infof(
          "%s no longer mounts the certificate volume at %s; it reads its certificate from"
              + " secrets",
          name, TLS_MOUNT_TARGET);
    }
    removals.addAll(tls.removals());
    return new MountDelta(List.copyOf(removals), List.of());
  }

  /**
   * The targets other than {@link DeploymentDriver#TLS_MOUNT_TARGET} where {@code liveMounts} hold
   * {@code tlsVolume} and nothing the spec states puts a mount (declared volumes, binds, deployment
   * config). Package-private for the argv test.
   */
  List<String> undeclaredCertificateMounts(ServiceSpec spec, String tlsVolume, List<String> live) {
    List<String> found = new ArrayList<>();
    // An edge owns the volume: never touched here, whatever a snapshot read says.
    String application = spec.applicationName();
    if (application == null
        || isEdgeApplication(application)
        || resolverApplications().contains(application)) {
      return found;
    }
    for (String line : live) {
      int bar = line.lastIndexOf('|');
      if (bar <= 0) {
        continue;
      }
      String source = line.substring(0, bar).strip();
      String target = line.substring(bar + 1).strip();
      if (!source.equals(tlsVolume) || target.equals(TLS_MOUNT_TARGET)) {
        continue;
      }
      if (volumesDeclare(spec, target) || bindsOrConfigDeclare(spec, target)) {
        continue;
      }
      found.add(target);
    }
    return found;
  }

  /**
   * Every target a create of {@code spec} would mount: declared {@code volumes:}, declared binds
   * and deployment config's mounts, and the certificate target, which {@link #tlsDelta} decides.
   */
  private Set<String> desiredMountTargets(ServiceSpec spec) {
    Set<String> desired = new HashSet<>();
    spec.volumes().forEach(volume -> desired.add(volume.target()));
    shapeOf(spec, extrasOf(spec)).mounts().forEach(mount -> desired.add(mount.target()));
    desired.add(TLS_MOUNT_TARGET);
    return desired;
  }

  /**
   * The targets among {@code liveMounts} ({@link #SPEC_MOUNTS_FORMAT} lines) that hold a shared
   * volume {@code application} does not own and that no target in {@code desired} holds, for
   * {@code --mount-rm}. Package-private for the argv test.
   */
  static List<String> undeclaredSharedMounts(
      List<String> liveMounts, Set<String> desired, String application) {
    Set<String> removals = new LinkedHashSet<>();
    for (String line : liveMounts) {
      int bar = line.lastIndexOf('|');
      if (bar <= 0) {
        continue;
      }
      String source = line.substring(0, bar).strip();
      String target = line.substring(bar + 1).strip();
      if (!target.isEmpty()
          && !desired.contains(target)
          && DeploymentSpecParser.isSharedVolumeNotOwnedBy(source, application)) {
        removals.add(target);
      }
    }
    return List.copyOf(removals);
  }

  /** Whether the repository's own {@code volumes:} put a mount at {@code target}. */
  private static boolean volumesDeclare(ServiceSpec spec, String target) {
    return spec.volumes().stream().anyMatch(volume -> target.equals(volume.target()));
  }

  /** Whether a declared bind or a deployment config mount sits at {@code target}. */
  private boolean bindsOrConfigDeclare(ServiceSpec spec, String target) {
    return spec.shape().binds().stream().anyMatch(bind -> target.equals(bind.target()))
        || extrasOf(spec).mounts().stream().anyMatch(mount -> target.equals(mount.target()));
  }

  /** The certificate mount's share of one update's mount delta: removals only (qits-3261). */
  record TlsDelta(List<String> removals) {}

  /**
   * What an update does to the mount at {@link DeploymentDriver#TLS_MOUNT_TARGET} (qits-3261): the
   * deployer adds nothing there any more, and removes a live mount of {@code legacyVolume}, the one
   * it used to add, with or without {@code tls: wildcard}. It never touches a mount the
   * repository's own {@code volumes:}, a bind or deployment config states at the target: removing
   * one left qits-public's new task without its certificate (2026-12-07). Any other source there
   * was never the deployer's and stays.
   *
   * <p>A {@code --mount-rm} is a rolling update: no recreate. Package-private for the argv test.
   */
  static TlsDelta tlsDelta(
      boolean volumesDeclare,
      java.util.function.BooleanSupplier bindsOrConfigDeclare,
      String legacyVolume,
      List<String> liveMounts) {
    TlsDelta none = new TlsDelta(List.of());
    if (volumesDeclare
        || !legacyVolume.equals(liveSourceAt(liveMounts, TLS_MOUNT_TARGET))
        || bindsOrConfigDeclare.getAsBoolean()) {
      return none;
    }
    return new TlsDelta(List.of(TLS_MOUNT_TARGET));
  }

  /** What one update adds to and removes from a live service's mounts, by target. */
  record MountDelta(List<String> removals, List<String> additions) {
    static final MountDelta NONE = new MountDelta(List.of(), List.of());
  }

  /** The source of the live mount at {@code target}, or null when there is none. */
  static String liveSourceAt(List<String> liveMounts, String target) {
    for (String line : liveMounts) {
      int bar = line.lastIndexOf('|');
      if (bar > 0 && line.substring(bar + 1).strip().equals(target)) {
        return line.substring(0, bar).strip();
      }
    }
    return null;
  }

  /** {@code argv} with {@code --mount-add <spelling>} per addition, right after {@code --detach}. */
  static List<String> withMountAdditions(List<String> argv, List<String> additions) {
    if (additions.isEmpty()) {
      return argv;
    }
    List<String> flags = new ArrayList<>();
    for (String spelling : additions) {
      flags.add("--mount-add");
      flags.add(spelling);
    }
    int at = argv.indexOf("--detach");
    int insert = at < 0 ? Math.min(3, argv.size()) : at + 1;
    List<String> spliced = new ArrayList<>(argv.subList(0, insert));
    spliced.addAll(flags);
    spliced.addAll(argv.subList(insert, argv.size()));
    return List.copyOf(spliced);
  }

  private List<String> retiredMountRemovals(ServiceSpec spec, String name, List<String> live) {
    if (retiredMountRemovals(live, Set.of()).isEmpty()) {
      return List.of();
    }
    Set<String> desired = new HashSet<>();
    spec.volumes().forEach(volume -> desired.add(volume.target()));
    spec.shape().binds().forEach(bind -> desired.add(bind.target()));
    extrasOf(spec).mounts().forEach(mount -> desired.add(mount.target()));
    List<String> removals = retiredMountRemovals(live, desired);
    for (String target : removals) {
      LOG.infof("%s drops the retired mount at %s (qits-2266)", name, target);
    }
    return removals;
  }

  /**
   * The targets among {@code liveMounts} ({@link #SPEC_MOUNTS_FORMAT} lines) that are in {@link
   * #RETIRED_MOUNT_TARGETS} and that no mount in {@code desiredTargets} holds — everything a
   * create would render: declared {@code volumes:}, declared binds and deployment config's mounts.
   * A retired target something still states is kept. Every other live mount is never even
   * considered: the rule names targets, and is not the symmetric diff {@link
   * #missingDeclaredVolume} forbids. Package-private for the argv test.
   */
  static List<String> retiredMountRemovals(List<String> liveMounts, Set<String> desiredTargets) {
    Set<String> removals = new LinkedHashSet<>();
    for (String line : liveMounts) {
      int bar = line.lastIndexOf('|');
      String target = bar < 0 ? line.strip() : line.substring(bar + 1).strip();
      if (RETIRED_MOUNT_TARGETS.contains(target) && !desiredTargets.contains(target)) {
        removals.add(target);
      }
    }
    return List.copyOf(removals);
  }

  /**
   * {@code argv} with {@code --update-parallelism 1} right after its {@code --update-order} pair,
   * for a service of more than one task — see {@link #UPDATE_PARALLELISM}. Unchanged otherwise.
   */
  static List<String> withUpdateParallelism(List<String> argv, ServiceSpec spec) {
    if (deployedReplicas(spec) <= 1) {
      return argv;
    }
    int at = argv.indexOf("--update-order");
    int insert = at < 0 ? Math.min(3, argv.size()) : at + 2;
    List<String> spliced = new ArrayList<>(argv.subList(0, insert));
    spliced.add("--update-parallelism");
    spliced.add(UPDATE_PARALLELISM);
    spliced.addAll(argv.subList(insert, argv.size()));
    return List.copyOf(spliced);
  }

  /** {@code argv} with {@code --mount-rm <target>} per removal, right after {@code --detach}. */
  static List<String> withMountRemovals(List<String> argv, List<String> removals) {
    if (removals.isEmpty()) {
      return argv;
    }
    List<String> flags = new ArrayList<>();
    for (String target : removals) {
      flags.add("--mount-rm");
      flags.add(target);
    }
    int at = argv.indexOf("--detach");
    int insert = at < 0 ? Math.min(3, argv.size()) : at + 1;
    List<String> spliced = new ArrayList<>(argv.subList(0, insert));
    spliced.addAll(flags);
    spliced.addAll(argv.subList(insert, argv.size()));
    return List.copyOf(spliced);
  }

  /**
   * What {@link #buildUpdateArgv} restates, as the library's service, with {@code delta}'s {@code
   * --env-rm}s filled in — the self-update adds its network and resolver moves to the same delta.
   * The CLI calls it makes (the capability and environment inspects) happen here, in that order.
   */
  private eu.wohlben.qits.containers.driver.swarm.ServiceSpec updateSpec(
      ServiceSpec spec, String name, ServiceUpdate.Builder delta) {
    eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service =
        eu.wohlben.qits.containers.driver.swarm.ServiceSpec.builder(name, spec.imageRef())
            .noResolveImage(true)
            // AND THE REPLICA COUNT, which is the one piece of desired state an update owns beside
            // the image. An operator's scale-to-0 is a pause, and a service left at 0 takes a
            // `service update --image` without complaint: swarm has no task to converge, so the
            // update completes at once and the deployment is recorded ACTIVE while nothing runs.
            // Restating it is what makes a deployment mean "this application should be serving
            // this image" rather than "this image is what it would run if it ran". Nothing here
            // scales beyond the repository's own `replicas:` — see deployedReplicas.
            .replicas(deployedReplicas(spec))
            .withRegistryAuth(registryAuth)
            // --label-add and --container-label-add, each.
            .labels(labels(spec));
    // One snapshot for this argv, as the create's is — read here because the health gate needs
    // its TLS switch (qits-3603); everything else reads it further down.
    ServiceExtras extras = extrasOf(spec);
    healthFlags(service, spec, extras.env());
    updateFlags(service, spec);
    // Unconditional, same as the create and for the same reason — see that flag's own comment: a
    // service created before this line shipped is still running its old PID 1, so the update has
    // to restate `--init` for an already-live service to converge onto a reaping one.
    service.init(true);
    // The memory limit is restated like the replica count, so a changed `memory:` rolls out with
    // this update. One the file STOPS declaring is left on the service — see `memoryFlag`.
    memoryFlag(service, spec);
    // Capabilities ARE restated, unlike the rest of the shape: `--cap-add` of a cap the service
    // already holds is a no-op, so a cap a repository starts declaring reaches its live service
    // here, without a recreate. A cap it STOPS declaring is not dropped — see `capabilityRemovals`.
    capabilityFlags(service, spec);
    capabilityRemovals(spec, name);
    // Sysctls are restated for the same reason: `--sysctl-add` of a pair the service already has
    // is a no-op. One it STOPS declaring is left as it is, and deliberately not inspected for — an
    // extra inspect on every update would buy a WARN; `--sysctl-rm` by hand or a recreate does it.
    sysctlFlags(service, spec);
    service.env(environment(spec));
    // One snapshot for this argv, as the create's is: an update states the environment and nothing
    // else, so this is the whole of what deployment config contributes here. Rendered after this
    // component's own, which is the precedence rule: the last assignment of a key wins, so what
    // config says outranks what this component defaults.
    service.envOverrides(extras.env());
    // ...and what the service still carries that nothing above states any more. See envRemovals:
    // an update that only ever added is why a deleted entry outlived every deployment.
    delta.envRemovals(envRemovals(name, extras, spec));
    return service.build();
  }

  /**
   * {@code --limit-memory <size>} when the repository's {@code memory:} declares one (qits-2986),
   * on the create and the update alike; nothing at all otherwise, so the argv of every application
   * that does not declare it stays byte-identical. The native images size their maximum heap from
   * this cgroup limit, so it bounds heap and RSS together. Re-checked against the parser's grammar
   * at the last line before the argv, the health path's rule. A limit the file stops declaring is
   * not lifted — nothing here inspects for it; {@code --limit-memory 0} by hand or a recreate does.
   */
  private void memoryFlag(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service, ServiceSpec spec) {
    String memory = spec.shape().memory();
    if (memory == null) {
      return;
    }
    if (DeploymentSpecParser.memoryBytes(memory) < 0) {
      throw new ServiceExtras.Refused("memory: `" + memory + "` is not a memory limit");
    }
    service.memoryLimit(memory);
  }

  /**
   * {@code --cap-add <CAP>} per capability the repository's {@code cap_add:} grants, in its order.
   * Re-checked against the parser's closed list at the last line before the argv, the health path's
   * rule: a capability is a privilege, and nothing but the reviewed file may name one.
   */
  private void capabilityFlags(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service, ServiceSpec spec) {
    for (String capability : spec.shape().capAdd()) {
      if (!DeploymentSpecParser.ALLOWED_CAPABILITIES.contains(capability)) {
        throw new ServiceExtras.Refused(
            "cap_add: `" + capability + "` is not a capability this platform grants");
      }
      service.capAdd(capability);
    }
  }

  /**
   * {@code <flag> <name>=<value>} per pair the repository's {@code sysctls:} sets, in its order —
   * {@code --sysctl} on the create, {@code --sysctl-add} on the update. Re-checked against the
   * parser's closed list at the argv, as capabilities are: only turning forwarding off is allowed.
   */
  private void sysctlFlags(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service, ServiceSpec spec) {
    for (String sysctl : spec.shape().sysctls()) {
      if (!DeploymentSpecParser.ALLOWED_SYSCTLS.contains(sysctl)) {
        throw new ServiceExtras.Refused(
            "sysctls: `" + sysctl + "` is not a kernel parameter this platform sets");
      }
      service.sysctl(sysctl);
    }
  }

  /**
   * A capability the live service holds that the spec no longer grants is LOGGED and kept, never
   * dropped: {@code --cap-drop} is a second statement with its own review, and a deployment that
   * silently took a privilege away from a running service is a failure nobody would trace to a
   * deleted line. An inspect that cannot answer says nothing.
   */
  private void capabilityRemovals(ServiceSpec spec, String name) {
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.serviceInspect(runtime, name, SPEC_CAPABILITIES_FORMAT),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return;
    }
    for (String live : lines(inspected.output())) {
      String capability = live.startsWith("CAP_") ? live.substring(4) : live;
      if (!spec.shape().capAdd().contains(capability)) {
        LOG.warnf(
            "%s holds the capability %s, which its spec no longer grants. It is NOT dropped: a"
                + " deployment never removes a capability — `docker service update --cap-drop %s"
                + " %s` by hand, or remove and redeploy the service",
            name, live, capability, name);
      }
    }
  }

  /**
   * The settings variable that switches a {@code tls: wildcard} service's in-process TLS off
   * (qits-ingress-core's {@code DirectIngress.active}): off when its value, stripped and lower-cased,
   * is {@code false}. Read here only to know whether there is a 443 to probe (qits-3603).
   */
  static final String INGRESS_TLS_ENABLED_VARIABLE = "QITS_INGRESS_TLS_ENABLED";

  /**
   * The gate, enforced by docker inside the container — either the repository's own command,
   * passed through as ONE argv element, or the curl template over an allowlist-validated path.
   *
   * <p>The three timings are the {@code qits.deployments.health-*} keys, and they describe
   * the probe alone. The deadline is not among them: the window is these plus {@code
   * --update-monitor}, and both want measuring per application rather than deriving from one
   * platform-wide number.
   *
   * <p><b>A service that terminates TLS itself is probed on 443 too</b> (qits-3603). A {@code tls:
   * wildcard} service handed a certificate serves its callers on 443 alone, and the plain 8080
   * probe never touches that listener — so when qits-3558's OOM inside Netty's TLS engine left
   * every later TLS response a {@code bad record MAC}, the task stayed green and swarm never
   * replaced it. The second curl asks for the first served name ({@code --resolve} pins it to the
   * task itself; any other Host is a 421) with {@code -k}, because what is probed is the handshake
   * and the record layer, not trust. It is ANDed onto the plain probe, which stays in every case.
   * A declared {@code 443:<target>} publish moves the probe to the target port, where TLS listens
   * in the container; and for the public host ({@code public_name: true}, qits-3523), whose public
   * port serves only claimed paths, the probe asks for a handshake and any HTTP status, not health.
   * Not added when the service has no certificate (it starts without TLS, qits-3261), serves no
   * name, or its settings switch TLS off ({@value #INGRESS_TLS_ENABLED_VARIABLE}{@code =false});
   * a {@code health_cmd} replaces both, as it always replaced the path-shaped probe.
   *
   * @param env the deployment config's own {@code env} entries of this argv's one snapshot, read
   *     for the TLS switch alone
   */
  private void healthFlags(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service,
      ServiceSpec spec,
      List<String> env) {
    // Re-validated here, at the last line before the argv, because this is the value that lands
    // inside a shell string the CONTAINER runs. Which value that is depends on the gate: a
    // repository that named a health_cmd replaced the path-shaped probe, so the path is neither
    // used nor checked. The served host is the same kind of value and gets the same belt.
    String command;
    if (spec.healthCmd() != null) {
      command = DeploymentIdentifiers.requireHealthCmd(spec.healthCmd());
    } else {
      String path = PdIdentifiers.requireHealthPath(spec.healthPath());
      String plain = "curl -fsS http://localhost:8080" + path;
      if (probesTls(spec, env)) {
        String host = DeploymentIdentifiers.requireServedHost(spec.access().servedHosts().get(0));
        // Where TLS listens in the container (qits-3523): a declared 443:<target> mapping moves it.
        int port = tlsContainerPort(spec);
        String authority = port == 443 ? host : host + ":" + port;
        String resolve = " --resolve " + host + ":" + port + ":127.0.0.1 https://" + authority;
        command =
            spec.access().publicName()
                // The public host serves no health on its public port (`/q` is reserved there and
                // every unclaimed path is a 404): a handshake with the right name and any HTTP
                // status passes; a failed handshake does not.
                ? plain + " && curl -sSk -o /dev/null --max-time 5" + resolve + "/ || exit 1"
                : plain + " && curl -fsSk --max-time 5" + resolve + path + " || exit 1";
      } else {
        command = plain + " || exit 1";
      }
    }
    service.health(
        new Health(
            command,
            Duration.ofSeconds(healthIntervalSeconds),
            healthRetries,
            startPeriod(spec)));
  }

  /**
   * Whether the service serves TLS on 443 for {@link #healthFlags} to probe: the certificate rule
   * {@link #environment} writes the TLS variables under, a served name to ask for, and no settings
   * row switching TLS off — the LAST entry of that key, the one the container gets.
   */
  static boolean probesTls(ServiceSpec spec, List<String> env) {
    if (!spec.access().tlsWildcard()
        || certificateBinding(spec) == null
        || spec.access().servedHosts().isEmpty()) {
      return false;
    }
    String enabled = null;
    for (String variable : env) {
      if (variable.startsWith(INGRESS_TLS_ENABLED_VARIABLE + "=")) {
        enabled = variable.substring(INGRESS_TLS_ENABLED_VARIABLE.length() + 1);
      }
    }
    return enabled == null || !"false".equals(enabled.strip().toLowerCase(Locale.ROOT));
  }

  /**
   * The container port the service's TLS listens on (qits-3523): the target of the repository's own
   * TCP publish of host port 443, else 443. qits-public publishes {@code 443:8443}.
   */
  int tlsContainerPort(ServiceSpec spec) {
    for (ServiceExtras.Publish publish : spec.shape().publishesFor(qitsPort)) {
      if (publish.published() == 443
          && (publish.protocol() == null || "tcp".equals(publish.protocol()))) {
        return publish.target();
      }
    }
    return 443;
  }

  /** The {@code --health-start-period} of a spec's service. */
  private Duration startPeriod(ServiceSpec spec) {
    Duration startPeriod = Duration.ofSeconds(healthStartPeriodSeconds);
    if (movesBeforeStart(spec)) {
      // The deployer's successor moves its own databases before it listens (qits-2209): its start
      // period covers that move too, or swarm would call it unhealthy half-way through the copy.
      startPeriod = startPeriod.plus(selfMoveTimeout);
    }
    return startPeriod;
  }

  /**
   * The {@code --update-monitor} of a spec's service: {@code qits.deployments.swarm.update-monitor-seconds},
   * and for a resolver ({@link #resolverApplications}, qits-dns) never less than its health start
   * period (qits-2215): a release that cannot start must still be inside the monitor when its
   * health check gives up — or swarm calls the update complete before the task is ever judged, and
   * {@code --update-failure-action rollback} never fires.
   */
  Duration updateMonitor(ServiceSpec spec) {
    Duration monitor = Duration.ofSeconds(updateMonitorSeconds);
    if (isResolverEdge(spec)) {
      Duration startPeriod = startPeriod(spec);
      if (startPeriod.compareTo(monitor) > 0) {
        return startPeriod;
      }
    }
    return monitor;
  }

  /** Whether the spec hands a database move to the process it starts (qits-2209). */
  static boolean movesBeforeStart(ServiceSpec spec) {
    return spec.resources().stream()
        .anyMatch(binding -> binding.value(SelfMove.SUFFIX) != null);
  }

  /**
   * The cutover, as five flags.
   *
   * <p>{@code --update-failure-action rollback} is not configurable and is not meant to be: a
   * successor that never goes healthy must leave the platform running whatever it replaced.
   *
   * <p>{@code --rollback-order} is the repository's {@code update_order} again, deliberately the
   * same word. Docker's own default is {@code stop-first}, so without the flag a {@code
   * start-first} service that fails its gate is rolled back by stopping the successor before the
   * predecessor's spec is started — a window with no task serving, on exactly the path that was
   * supposed to be lossless. And the opposite case rules out simply hard-coding {@code
   * start-first}: an application that declared {@code stop-first} did so because two of it cannot
   * run at once (one binder per host port, one writer per store), and a {@code start-first}
   * rollback would start the predecessor beside the failed successor — which for a host-mode port
   * never comes up, so the rollback deadlocks instead of restoring anything. One answer per
   * application, in both directions.
   *
   * <p>{@code --stop-grace-period} is the repository's {@code stop_grace_period}, thirty seconds
   * when it names none ({@link DeploymentDriver#DEFAULT_STOP_GRACE_PERIOD}). It is how long a task
   * told to stop keeps the transfers it already has: swarm takes it out of the load balancer on
   * SIGTERM and SIGKILLs it when the grace runs out, mid-download or not (qits-1170). Under {@code
   * start-first} it costs the cutover nothing — the update is {@code completed} while the
   * predecessor still drains; see {@code DeployService.convergenceTimeout} for the {@code
   * stop-first} arithmetic.
   *
   * <p>All five are valid on both {@code service create} and {@code service update}, which is why
   * they live here rather than on only one of the two argvs this method is shared by — a flag the
   * update forgot would be reset by nothing, and one the create forgot would be docker's default
   * until the first update.
   */
  private void updateFlags(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service, ServiceSpec spec) {
    service.updatePolicy(
        new UpdatePolicy(
            spec.updateOrder().spelling(),
            spec.updateOrder().spelling(),
            updateMonitor(spec),
            "rollback",
            spec.stopGracePeriod()));
  }

  /**
   * A duration in the spelling docker's flag parser reads ({@code time.ParseDuration}): whole
   * seconds as {@code <n>s}, so the default stays the {@code 30s} it always was on the argv, and
   * anything finer as milliseconds — the finest unit {@code stop_grace_period} can state.
   */
  static String goDuration(Duration duration) {
    return SwarmArgv.goDuration(duration);
  }

  /**
   * The bookkeeping labels — six, and everything that reads them (the environment teardown, a
   * person on the host) reads them by name and does not care what created them, which is what lets
   * a container the bootstrap seeded and a service this class made be found the same way.
   */
  private static List<String> labels(ServiceSpec spec) {
    List<String> labels = new ArrayList<>();
    // EVERY service carries the environment label: the label says which install and which tier a
    // container on the host belongs to, and an environment teardown reaps by it. Its absence used to
    // mean the platform plane, which is why the teardown briefly needed a target label beside it;
    // both the absence and the second label are gone.
    if (spec.environmentId() != null) {
      labels.add(ENVIRONMENT_LABEL + "=" + spec.environmentId());
    }
    labels.add(APPLICATION_LABEL + "=" + spec.applicationId());
    labels.add(DEPLOYMENT_LABEL + "=" + spec.deploymentId());
    labels.add(AVAILABLE_ON_ENV_LABEL + "=" + spec.availableOnEnv());
    labels.add(APP_NAME_LABEL + "=" + spec.applicationName());
    return List.copyOf(labels);
  }

  /**
   * The placement and routing labels (qits-2174), as {@code key=value} — {@link #EXPOSURE_LABEL},
   * {@link #PLACEMENT_LABEL} (the one network the service is put on) and then {@link
   * RouteLabels#labels()}. Written on the SERVICE only: a service label is not part of the task
   * template, so adding or changing one never restarts a task, which is what lets the startup
   * backfill write them onto every live service.
   */
  static List<String> serviceLabels(ServiceSpec spec, List<String> networks) {
    List<String> labels = new ArrayList<>();
    labels.add(EXPOSURE_LABEL + "=" + spec.exposure().wire());
    if (!networks.isEmpty()) {
      labels.add(PLACEMENT_LABEL + "=" + networks.get(0));
    }
    labels.addAll(spec.routing().labels());
    // The direct-access labels (qits-3260, qits-3262), only when they say something: absent is
    // `ingress: edge` and `public_name: false`, so every other service's labels stay as they were.
    if (spec.access().ingressWire() != null) {
      labels.add(INGRESS_LABEL + "=" + spec.access().ingressWire());
    }
    if (spec.access().tlsWildcard()) {
      labels.add(TLS_LABEL + "=wildcard");
    }
    if (spec.access().publicName()) {
      labels.add(PUBLIC_NAME_LABEL + "=true");
    }
    if (spec.access().takesHostFrom() != null) {
      labels.add(TAKES_HOST_FROM_LABEL + "=" + spec.access().takesHostFrom());
    }
    // The certificate labels (qits-3258): what the restart rollout reads back.
    if (spec.access().restartsForCertificate()) {
      labels.add(CERTIFICATE_RELOAD_LABEL + "=restart");
    } else if (spec.access().reloadsInMemory()) {
      labels.add(CERTIFICATE_RELOAD_LABEL + "=memory");
    }
    if (spec.access().tlsWildcard() && !spec.access().servedHosts().isEmpty()) {
      labels.add(SERVED_HOSTS_LABEL + "=" + String.join(",", spec.access().servedHosts()));
    }
    String serial = certificateSerial(spec);
    if (spec.access().tlsWildcard() && serial != null) {
      labels.add(CERTIFICATE_SERIAL_LABEL + "=" + serial);
    }
    // The claim table handed out (qits-3523): what PublicNameRollout compares. Kept when this
    // deployment hands none, like the variable.
    String claims =
        spec.access().publicName()
            ? PublicClaimTables.digestOfBody(spec.access().publicClaimTable())
            : null;
    if (claims != null) {
      labels.add(PUBLIC_CLAIMS_LABEL + "=" + claims);
    }
    return List.copyOf(labels);
  }

  /**
   * {@link #serviceLabels} and, for a {@code public_name} service, the digest of the trust-anchor
   * bundle this deployment hands it (qits-3523).
   */
  List<String> labelsOf(ServiceSpec spec, List<String> networks) {
    List<String> labels = new ArrayList<>(serviceLabels(spec, networks));
    if (spec.access().publicName()) {
      trustAnchorsDigest().ifPresent(digest -> labels.add(TRUST_ANCHORS_LABEL + "=" + digest));
    }
    return List.copyOf(labels);
  }

  @Override
  public Optional<String> trustAnchorsDigest() {
    if (trustAnchors == null) {
      return Optional.empty();
    }
    return trustAnchors
        .envEntry()
        .map(java.util.Map.Entry::getValue)
        .filter(value -> value != null && !value.isBlank())
        .map(SwarmDeploymentDriver::sha256);
  }

  private static String sha256(String value) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The serial of the certificate this spec hands the service, or null when it hands none. */
  static String certificateSerial(ServiceSpec spec) {
    for (ResourceBinding binding : spec.resources()) {
      if (CERTIFICATE_RESOURCE.equals(binding.name())) {
        String serial = binding.value("SERIAL");
        return serial == null || serial.isBlank() ? null : serial;
      }
    }
    return null;
  }

  /**
   * The optional service labels this spec does NOT state — what an update {@code --label-rm}s: the
   * routing ones ({@link RouteLabels#absent()}) and the direct-access ones (qits-3260).
   */
  static List<String> absentLabels(ServiceSpec spec) {
    List<String> absent = new ArrayList<>(spec.routing().absent());
    if (spec.exposure() == Exposure.ISOLATED) {
      // On no network, so the placement a former deployment wrote is no longer true (qits-3523).
      absent.add(PLACEMENT_LABEL);
    }
    if (spec.access().ingressWire() == null) {
      absent.add(INGRESS_LABEL);
    }
    if (!spec.access().tlsWildcard()) {
      absent.add(TLS_LABEL);
    }
    if (!spec.access().publicName()) {
      absent.add(PUBLIC_NAME_LABEL);
      absent.add(PUBLIC_CLAIMS_LABEL);
      absent.add(TRUST_ANCHORS_LABEL);
    }
    if (!spec.access().restartsForCertificate() && !spec.access().reloadsInMemory()) {
      absent.add(CERTIFICATE_RELOAD_LABEL);
    }
    if (spec.access().takesHostFrom() == null) {
      absent.add(TAKES_HOST_FROM_LABEL);
    }
    if (!spec.access().tlsWildcard() || spec.access().servedHosts().isEmpty()) {
      absent.add(SERVED_HOSTS_LABEL);
    }
    // The serial stays when a deployment could not fetch a certificate: the service keeps the
    // one it carries, and the label says which.
    if (!spec.access().tlsWildcard()) {
      absent.add(CERTIFICATE_SERIAL_LABEL);
    }
    return List.copyOf(absent);
  }

  /**
   * {@code argv} with each label as {@code flag key=value} and each of {@code removals} as {@code
   * --label-rm key}, right after {@code --detach}. The library renders every label as a service AND
   * a container label; these must be service labels alone, so they are spliced in here rather than
   * handed to its builder.
   */
  static List<String> withServiceLabels(
      List<String> argv, List<String> labels, String flag, List<String> removals) {
    List<String> flags = new ArrayList<>();
    for (String label : labels) {
      flags.add(flag);
      flags.add(label);
    }
    for (String key : removals) {
      flags.add("--label-rm");
      flags.add(key);
    }
    int at = argv.indexOf("--detach");
    int insert = at < 0 ? Math.min(3, argv.size()) : at + 1;
    List<String> spliced = new ArrayList<>(argv.subList(0, insert));
    spliced.addAll(flags);
    spliced.addAll(argv.subList(insert, argv.size()));
    return List.copyOf(spliced);
  }

  /**
   * Why {@code argv} would leave {@code service} on the flat network AND the private one — or null
   * (qits-2174). Read off the argv itself, the last statement before the command runs: {@code
   * --network} and {@code --network-add} attach, {@code --network-rm} detaches, in either spelling
   * ({@code <net>} or {@code name=<net>,alias=…}). Package-private for the refusal test.
   */
  String bridgeRefusal(String service, List<String> argv) {
    String flat = flatNetwork == null || flatNetwork.isBlank() ? null : flatNetwork.strip();
    String hidden =
        privateNetwork == null || privateNetwork.isBlank() ? null : privateNetwork.strip();
    if (flat == null || hidden == null) {
      return null;
    }
    Set<String> attached = new LinkedHashSet<>();
    for (int i = 0; i + 1 < argv.size(); i++) {
      String flag = argv.get(i);
      if (flag.equals("--network") || flag.equals("--network-add")) {
        attached.add(networkOf(argv.get(i + 1)));
      } else if (flag.equals("--network-rm")) {
        attached.remove(networkOf(argv.get(i + 1)));
      }
    }
    if (attached.contains(flat) && attached.contains(hidden)) {
      return service + " would sit on " + flat + " and " + hidden + " at once; refused (qits-2174)";
    }
    return null;
  }

  /** The network an attachment names: {@code <net>} or {@code name=<net>[,alias=…]}. */
  private static String networkOf(String attachment) {
    if (!attachment.contains("=")) {
      return attachment;
    }
    for (String field : attachment.split(",")) {
      if (field.startsWith("name=")) {
        return field.substring("name=".length());
      }
      if (field.startsWith("target=")) {
        return field.substring("target=".length());
      }
    }
    return attachment;
  }

  /**
   * The deployment config's view of this deployment — ONE snapshot of {@code
   * qits.deployments.extras.<application>.*}, read through the seam at the deployment's place. Every
   * argv reads it through here, so the three readings (create, update, the alias
   * check) and the settings preview ask exactly the same question.
   *
   * <p><b>Less every variable equal to an image default the spec declares</b> (qits-2048). The
   * deployment whose {@code image_defaults:} retires a row is built from the settings store before
   * the retirement runs, so read unfiltered its argv would {@code --env-add} the very variables it
   * is about to delete — and {@link #envRemovals} removes only what the argv does not state, so the
   * running service would keep them until some later, unrelated deployment. Dropped here, the one
   * reading every argv shares, an equal variable is simply no longer stated: a create does not
   * write it, and an update's diff {@code --env-rm}s it from the live service, whose image supplies
   * the same value. A row with any other value is an override and is stated as ever. A spec with no
   * image defaults reads exactly what it always read.
   */
  private ServiceExtras extrasOf(ServiceSpec spec) {
    ServiceExtras own =
        ServiceExtras.of(
            extrasSource.forDeployment(spec.applicationName(), spec.environmentName()),
            spec.applicationName());
    if (!spec.inherited().isEmpty()) {
      // A variant's inherit_settings: (qits-2784) — the main application's rows of the same tier,
      // read in this same build, so a variant and its main never state two values of one key.
      String main = spec.inherited().from();
      if (main == null) {
        throw new ServiceExtras.Refused(
            spec.applicationName() + " inherits settings and names no application to read them from");
      }
      own =
          own.withInheritedEnv(
              ServiceExtras.of(extrasSource.forDeployment(main, spec.environmentName()), main),
              spec.inherited(),
              spec.environmentName());
    }
    return withoutYieldedPorts(spec, own.withoutEnvEqualTo(spec.imageDefaults()));
  }

  /**
   * {@code extras} without the publishes another application took over from this one (qits-3259
   * T1.3, {@code AccessShape#yieldedPorts}), each dropped with a WARN; {@code extras} itself when
   * none is.
   */
  static ServiceExtras withoutYieldedPorts(ServiceSpec spec, ServiceExtras extras) {
    Set<String> yielded = spec.access().yieldedPorts();
    if (yielded.isEmpty() || extras.publishes().isEmpty()) {
      return extras;
    }
    List<ServiceExtras.Publish> kept = new ArrayList<>();
    for (ServiceExtras.Publish publish : extras.publishes()) {
      if (yielded.contains(publish.portKey())) {
        LOG.warnf(
            "%s: deployment config publishes %s, but another application took that port over;"
                + " it is left out",
            spec.applicationName(), publish.portKey());
      } else {
        kept.add(publish);
      }
    }
    return new ServiceExtras(
        extras.mounts(), List.copyOf(kept), extras.groups(), extras.env(), extras.aliases());
  }

  /**
   * {@link #environment}, followed — when {@code includeExtras} — by the deployment config's own
   * {@code env}: exactly the {@code --env}/{@code --env-add} values {@link #buildCreateArgv} and
   * {@link #buildUpdateArgv} state, in the same order, so the last entry of a key is the value the
   * service would get. Without the extras the seam is not asked at all.
   */
  @Override
  public List<String> stagedEnvironment(ServiceSpec spec, boolean includeExtras) {
    List<String> variables = new ArrayList<>(environment(spec));
    if (includeExtras) {
      variables.addAll(extrasOf(spec).env());
    }
    return List.copyOf(variables);
  }

  /**
   * The family {@link #envRemovals} never removes beyond what the argv states: {@link
   * #DEPLOYER_OWN_VARIABLES} and anything under {@link #RESOURCE_PREFIX}. One predicate, read by
   * the update diff and by the settings preview alike.
   */
  @Override
  public boolean keptWhenUnstated(String key) {
    return DeploymentDriver.keptByTheDeployer(key);
  }

  /**
   * The live service's {@link #SPEC_ENV_FORMAT}, one entry per variable. A line with no {@code =}
   * continues the value before it (a value may hold a newline) — {@link #currentSpecEnvKeys}' rule,
   * read for values rather than keys. An inspect that cannot answer is empty: the preview then
   * shows every variable as added, which is the honest reading of "nothing to compare with".
   */
  @Override
  public Optional<List<String>> liveEnvironment(String name) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, name, SPEC_ENV_FORMAT), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return Optional.empty();
    }
    String output = safe(inspected.output());
    // The template's own println ends the last variable with a line break, and the docker CLI adds
    // one more after the whole template; take off both, so the last value is not read as ending in
    // a line break (which made the preview report it as changed).
    for (int breaks = 0; breaks < 2 && output.endsWith("\n"); breaks++) {
      output = output.substring(0, output.length() - 1);
    }
    return Optional.of(specEnvEntries(output.split("\n", -1)));
  }

  /**
   * {@link #SPEC_ENV_FORMAT}'s output as one {@code KEY=VALUE} entry per variable, a multi-line
   * value joined back with its line breaks. A line with no {@code =} continues the value before it;
   * so does EVERY line inside a PEM block (from a {@code -----BEGIN } line to its {@code -----END }
   * line), because base64 ends in {@code =} padding and a line like {@code mQ==} would otherwise be
   * read as a variable named {@code mQ} — which the update diff would {@code --env-rm}, and an
   * {@code --env-rm} of a name that does not exist is a deployment refused by the CLI. {@link
   * DeploymentDriver#TRUST_ANCHORS_VARIABLE} (qits-2633) is the value that made this necessary.
   * Leading lines that continue nothing are dropped.
   */
  static List<String> specEnvEntries(String[] lines) {
    List<String> variables = new ArrayList<>();
    boolean insidePem = false;
    for (String line : lines) {
      int equals = line.indexOf('=');
      String text;
      if (!variables.isEmpty() && (insidePem || equals <= 0)) {
        variables.set(variables.size() - 1, variables.get(variables.size() - 1) + "\n" + line);
        text = line;
      } else if (equals > 0) {
        variables.add(line);
        text = line.substring(equals + 1);
      } else {
        continue;
      }
      if (text.startsWith("-----BEGIN ")) {
        insidePem = true;
      } else if (text.startsWith("-----END ")) {
        insidePem = false;
      }
    }
    return List.copyOf(variables);
  }

  /**
   * Who and where this service is, plus whatever was provisioned for it. Deliberately minimal —
   * application config (datasources, peers) is the image's and the environment's own story.
   */
  private List<String> environment(ServiceSpec spec) {
    List<String> variables = new ArrayList<>();
    // QITS_ENVIRONMENT is written for EVERY service, the platform plane included. It used to be
    // withheld from a platform service on the reasoning that it serves every environment and being
    // told it lived in one would be untrue — which read well and cost the plane the ability to
    // name its own install: no tier in its telemetry, no tier in its resource rows, and every
    // consumer of it having to special-case a null. A platform service is deployed into the
    // designated environment, and this says which one. What stays true of "serves every
    // environment" is the address, which is the wire alias and is bare.
    //
    // The null guard is a guard and not a plane test: a spec without a tier is a mid-bootstrap
    // install with none designated, and QITS_ENVIRONMENT=null is worse than the variable's absence.
    if (spec.environmentName() != null) {
      variables.add(ENVIRONMENT_VARIABLE + "=" + spec.environmentName());
    }
    variables.add(APPLICATION_VARIABLE + "=" + spec.applicationName());
    // QITS_VARIANT only for a variant (qits-1976): it gets no deployment settings and derives its
    // configuration from its declaration, so the one fact it needs is which variant it is. A main
    // deployment gets no variable — not an empty one — and its argv is unchanged by this line.
    if (spec.variant() != null && !spec.variant().isBlank()) {
      variables.add(VARIANT_VARIABLE + "=" + spec.variant());
    }
    // QITS_DOMAIN is written for EVERY service too, and for the same reason QITS_ENVIRONMENT is:
    // the platform's domain is ONE fact, and a service that has to know a hostname derives it from
    // this rather than carrying a composed copy of it in its own configuration. The five composed
    // spellings the bootstrap used to fan out — the edge's ACME domain, the idp's cookie domain,
    // the two browser-host lists, the webauthn origins and the canonical origin — could each go
    // stale on their own, and two of them did, which broke sign-in on the live platform. One value
    // written here cannot diverge from itself.
    //
    // The blank guard is the ENVIRONMENT guard exactly, one word further on: an installation that
    // has not stated its domain gets NO VARIABLE, because QITS_DOMAIN= is worse than the variable's
    // absence. A consumer reading an empty string has been told something — an empty hostname — and
    // will compose nonsense out of it; a consumer finding nothing falls back to the default it
    // ships, which is the behaviour every service had before this line existed.
    platformDomain
        .filter(domain -> !domain.isBlank())
        .ifPresent(domain -> variables.add(DOMAIN_VARIABLE + "=" + domain.trim()));
    // QITS_TRUST_ANCHORS right after the domain, for every service, variants and this deployer
    // included (qits-2633): the PEM bundle of the platform CA, so a container trusts what the
    // platform's own CA signed. Left out — never written empty — until TrustAnchors holds a bundle;
    // the container then starts with the public trust it always had. It is a member of
    // DEPLOYER_OWN_VARIABLES, so an update with no bundle in hand keeps the one the service already
    // carries rather than removing it. The value spans lines; the argv is a list handed to the CLI
    // without a shell, and no log line here prints an environment value.
    if (trustAnchors != null) {
      trustAnchors
          .envEntry()
          .filter(entry -> entry.getValue() != null && !entry.getValue().isBlank())
          .ifPresent(entry -> variables.add(TRUST_ANCHORS_VARIABLE + "=" + entry.getValue()));
    }
    // QITS_PUBLIC_CLAIM_TABLE (qits-3523): the public_name service is on no network, so it is
    // handed its environment's claim table. Absent when this deployment could not build one: the
    // variable is the deployer's own, so the service keeps the table it holds.
    if (spec.access().publicName() && spec.access().publicClaimTable() != null) {
      variables.add(PUBLIC_CLAIM_TABLE_VARIABLE + "=" + spec.access().publicClaimTable());
    }
    String identity =
        DeployedIdentity.resourceAttributes(
            spec.commitSha(), spec.environmentName(), spec.wireAlias());
    variables.add(DeployedIdentity.OTEL_VARIABLE + "=" + identity);
    variables.add(DeployedIdentity.QUARKUS_OTEL_VARIABLE + "=" + identity);
    // service.name is named after the DEPLOYED APPLICATION, never the image (qits-2054): a variant
    // runs its main application's image, and without this a variant's telemetry read as its main
    // application's — qits-edge-private under qits-edge's name. Carried in its own pair of
    // variables rather than folded into the resource-attribute list above: Quarkus' build-time
    // service.name is merged OVER OTEL_RESOURCE_ATTRIBUTES (see DeployedIdentity), so a service.name
    // stated only there would be silently overridden by the image's own stamp.
    String serviceName = DeployedIdentity.serviceName(spec.applicationName());
    variables.add(DeployedIdentity.OTEL_SERVICE_NAME_VARIABLE + "=" + serviceName);
    variables.add(DeployedIdentity.QUARKUS_OTEL_SERVICE_NAME_VARIABLE + "=" + serviceName);
    // What ResourceProvisioning made exist a moment ago, as the generic contract. The name is
    // re-validated HERE, at the last line before the argv, exactly like the health path: it is
    // repository-authored input being spliced into an environment-variable key. The idp resource's
    // name is the reserved constant `idp`, so it passes trivially — the check still runs, because
    // this loop has no reason to know which resource type it is looking at.
    // The private postgres' superuser password, for that application alone (qits-2175): the same
    // value this deployer provisions with, so one admin credential serves both servers by
    // construction. Written like a resource password — a value on the argv, never in a log line.
    if (ResourceProvisioning.PRIVATE_POSTGRES_APPLICATION.equals(spec.applicationName())) {
      postgresAdminPassword
          .map(String::strip)
          .filter(password -> !password.isEmpty())
          .ifPresent(password -> variables.add(SERVER_PASSWORD_VARIABLE + "=" + password));
    }
    // Where `tls: wildcard`'s certificate is: the two swarm secrets (qits-3258), the files and
    // never the key in the env. Without a certificate there are no variables (qits-3261), and
    // the service starts without TLS.
    if (spec.access().tlsWildcard() && certificateBinding(spec) != null) {
      variables.add(TLS_CERT_VARIABLE + "=" + SECRETS_DIRECTORY + "/" + SECRET_CERT_FILE);
      variables.add(TLS_KEY_VARIABLE + "=" + SECRETS_DIRECTORY + "/" + SECRET_KEY_FILE);
    }
    if (spec.access().tlsWildcard()) {
      // The names it serves (qits-3258), for the certificate library's rule.
      if (!spec.access().servedHosts().isEmpty()) {
        variables.add(SERVED_HOSTS_VARIABLE + "=" + String.join(",", spec.access().servedHosts()));
      }
    }
    for (ResourceBinding binding : spec.resources()) {
      String key =
          PdIdentifiers.requireResourceName(binding.name())
              .toUpperCase(Locale.ROOT)
              .replace('-', '_');
      for (ResourceBinding.Value value : binding.values()) {
        // The certificate's chain and key are secrets' content, never variables (qits-3258).
        if (CERTIFICATE_RESOURCE.equals(binding.name()) && !"SERIAL".equals(value.suffix())) {
          continue;
        }
        variables.add(RESOURCE_PREFIX + key + "_" + value.suffix() + "=" + safe(value.value()));
      }
    }
    return List.copyOf(variables);
  }

  /**
   * The first volume this deployment declares that the live service does not have — or null, which
   * is the answer on every deployment this platform performs today.
   *
   * <p><b>Why this exists at all.</b> {@link #buildUpdateArgv} states no mounts, and deliberately:
   * a service update keeps the shape it is not asked to change, and re-stating a mount would append
   * a second copy of it. Swarm has no add-a-mount either. So a volume a repository has just started
   * declaring can reach a running service by exactly one route — {@code service rm} and a create —
   * and a deployment that did not take it would go green while the application kept writing to a
   * container layer that vanishes at the next cutover. Which is the failure this whole change is
   * about: a declared mount that can never arrive.
   *
   * <p><b>The rule is ONE-DIRECTIONAL and that is not a simplification.</b> A declared volume the
   * live service lacks means recreate. Everything else — a mount the live service has and nothing
   * declares, a mount at a different target, an application that declares nothing at all — takes
   * the ordinary update path, untouched. A symmetric "the two sets differ" comparison would be a
   * platform-wide outage on its first run: every service on this estate carries extras-supplied
   * mounts and declares none, so every one of them would be removed and recreated on its next
   * deployment, each losing its writable layer for no reason anybody asked for.
   *
   * <p><b>A mount matches on BOTH halves.</b> The same target fed by a different volume is not this
   * volume — it is the application reading somebody else's storage, or its own under the name it
   * had before — and answering "present" there would leave the declaration permanently unhonoured.
   *
   * <p><b>An inspect that cannot answer recreates NOTHING</b>, with a WARN, which is {@link
   * #currentSpecEnvKeys}' stance one step more strictly: that one risks carrying a stale variable
   * one more deployment, and this one risks destroying a running service over a CLI call that
   * failed. The next deployment asks again.
   */
  private String missingDeclaredVolume(ServiceSpec spec, String name) {
    if (spec.volumes().isEmpty()) {
      // The whole estate today. Not one CLI call is spent on a service that declares nothing.
      return null;
    }
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.serviceInspect(runtime, name, SPEC_MOUNTS_FORMAT),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      LOG.warnf(
          "Could not read the mounts of %s, so this deployment updates it in place — a declared"
              + " volume may still be missing, and the next deployment asks again: %s",
          name, inspected.output());
      return null;
    }
    Set<String> live = new HashSet<>(lines(inspected.output()));
    for (VolumeMount volume : spec.volumes()) {
      if (!live.contains(volume.source() + "|" + volume.target())) {
        return volume.source() + " at " + volume.target();
      }
    }
    return null;
  }

  /**
   * The first alias this deployment declares that the live service does not answer to — or null,
   * which is the answer on every deployment once the fleet has caught up.
   *
   * <p><b>Why this exists at all.</b> {@link #buildUpdateArgv} states no networks, deliberately: a
   * swarm attachment is restated whole or not at all, and {@code --network-add} of a network the
   * service is already on is an error. So an alias reaches a LIVE service by exactly one route — a
   * {@code service rm} and a create — and without this, {@link #aliasesOf}'s
   * environment-qualified alias would reach only services created after it shipped. Measured on the
   * estate the day before this landed: {@code qits-platform-idp} resolved and {@code
   * dev-qits-platform-idp} did not, on a service that had been deployed twice since the alias was
   * declared. A cutover cannot move a single dialer onto a name nothing answers to.
   *
   * <p><b>It is the lever that makes the cutover staggered rather than a big bang.</b> Nobody here
   * has host access to run {@code service rm} by hand, and recreating the platform at once is the
   * thing this staged plan exists to avoid. Deployer-driven, each service recreates once — on its
   * own next deployment, as its own release — and never again, because afterwards its aliases match.
   *
   * <p><b>The rule is ONE-DIRECTIONAL and that is not negotiable</b>, for {@link
   * #missingDeclaredVolume}'s reason exactly. A declared alias the live service LACKS means
   * recreate. Everything else — an alias the service carries that nothing declares, an alias on
   * another attachment, a service that declares none at all — takes the ordinary update path,
   * untouched. A symmetric "the two sets differ" comparison would recreate services across the
   * estate for no reason anybody asked for, each losing its writable layer.
   *
   * <p><b>An inspect that cannot answer recreates NOTHING</b>, with a WARN: the cost of being wrong
   * here is a destroyed service, and the next deployment asks again.
   *
   * <p>Never asked for a self-update — {@link #apply} guards that — because removing the service
   * this process answers on would leave nothing to create the successor. An alias is worth less
   * than a deployer.
   */
  private String missingDeclaredAlias(ServiceSpec spec, String name, List<String> networks) {
    List<String> declared;
    List<String> configAliases;
    try {
      ServiceExtras extras = extrasOf(spec);
      configAliases = extras.aliases();
      declared = aliasesOf(spec, extras, networks);
    } catch (ServiceExtras.Refused e) {
      // Config states something swarm cannot express. The argv build in `apply` reaches the same
      // refusal a line later and returns REFUSED, having changed nothing — so the one thing this
      // must not do is destroy a service on the way there.
      return null;
    }
    String predecessor = predecessorAlias(spec);
    if (predecessor != null
        && !spec.takesOverPredecessor()
        && !spec.shape().aliasesFor(spec.environmentName()).contains(predecessor)
        && !configAliases.contains(predecessor)) {
      // The `renamed_from` address is worth a recreate only while its predecessor is SERVING, the
      // one moment a dialer of the old name exists. A successor whose predecessor is a scaled-down
      // shell (or already retired) gains it on its next create instead: a recreate is a `service
      // rm`, and for qits-edge that is the platform's ingress going dark for an address nothing
      // can have been answering on.
      declared = declared.stream().filter(alias -> !alias.equals(predecessor)).toList();
    }
    if (declared.isEmpty()) {
      // Every environment application that declares no alias of its own. Not one CLI call is spent.
      return null;
    }
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.serviceInspect(runtime, name, SPEC_NETWORK_ALIASES_FORMAT),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      LOG.warnf(
          "Could not read the network aliases of %s, so this deployment updates it in place — a"
              + " declared alias may still be missing, and the next deployment asks again: %s",
          name, inspected.output());
      return null;
    }
    Set<String> live = new HashSet<>(lines(inspected.output()));
    for (String alias : declared) {
      if (!live.contains(alias)) {
        return alias;
      }
    }
    return null;
  }

  /**
   * Remove the service so the create that follows can declare the shape it needs — and WAIT for its
   * task to be gone, for {@link #reapSeedTwin}'s reason and more sharply: the successor is created
   * on the very volumes the predecessor is still writing to, so an overlap of seconds is two
   * writers on one store rather than a moment of duplicated serving.
   *
   * <p><b>The wait is the spec's stop deadline, and running out of it is a REFUSAL for a service
   * that holds a {@code private:} volume</b> (qits-2118). Creating anyway was the 2026-09-05
   * corruption recorded in qits-database-oci's {@code deployments.yml}: a stop-first postgres
   * whose old postmaster had not exited when the new one started on the same data directory. So
   * the sentence comes back and the caller refuses the deployment; the service stays absent, and
   * the next deployment takes the create path. A service with no private volume keeps the old
   * create-anyway behaviour, with the WARN — a stateless overlap of seconds is nothing. Null is "go
   * ahead".
   */
  private String removeForRecreate(ServiceSpec spec, String name) {
    ContainerProcess.Result removed = run(SwarmArgv.serviceRm(runtime, name), CLEANUP_TIMEOUT);
    if (removed.exitCode() != 0) {
      // The create that follows will fail on the name still being taken, and that is the honest
      // outcome: a REFUSED deployment naming what could not be removed, with the predecessor still
      // serving.
      LOG.warnf("Could not remove %s to recreate it with its declared shape: %s",
          name, removed.output());
      return null;
    }
    Duration deadline = drainDeadline(spec);
    if (awaitTasksGone(name, deadline)) {
      return null;
    }
    String volume = privateVolume(spec);
    if (volume != null) {
      return stillStopping(name, deadline, volume);
    }
    LOG.warnf(
        "The service %s is removed but its task is still stopping after %ss — the successor may"
            + " start beside it",
        name, deadline.toSeconds());
    return null;
  }

  /**
   * The environment keys the LIVE service carries, so an update can state what is no longer stated.
   *
   * <p>Read with the same {@code service inspect} the rest of this class asks its questions with.
   * An inspect that cannot answer removes NOTHING: a deployment must not lose an application's
   * environment because one CLI call failed, and the next deployment asks again.
   */
  private List<String> currentSpecEnvKeys(String name) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, name, SPEC_ENV_FORMAT), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      LOG.warnf(
          "Could not read the environment of %s, so this update removes nothing from it: %s",
          name, inspected.output());
      return List.of();
    }
    List<String> keys = new ArrayList<>();
    // A variable's VALUE may hold anything, newlines included, so a line with no `=` in it — or any
    // line of a PEM block, `=` padding and all (qits-2633) — is a continuation rather than a key.
    // Skipping it is what keeps a wrapped value from being read as a variable nobody set — and an
    // --env-rm of a name that does not exist is not free: it is a whole deployment refused by the
    // CLI. See specEnvEntries.
    for (String variable : specEnvEntries(safe(inspected.output()).split("\n"))) {
      keys.add(variable.substring(0, variable.indexOf('=')).strip());
    }
    return keys;
  }

  /**
   * {@code --env-rm} for every key the live service carries that the deployment no longer states.
   *
   * <p><b>This is the other half of "config is platform state".</b> An update only ever added, so a
   * variable removed from an application's extras stayed on the running service until somebody
   * removed the service — measured on 2026-08-17, on the deployment that proved the flip. The diff
   * closes it, and the consequence is the point of the campaign rather than a side effect: a hand
   * {@code service update --env-add} no longer survives the next deployment, because the source of
   * an application's environment is the settings store and nothing else.
   *
   * <p><b>What is never removed is a family rather than a list of exceptions</b>, and it has three
   * members:
   *
   * <ul>
   *   <li>everything the deployment ITSELF states — {@code extras.env()}, which is the whole of
   *       what config says;
   *   <li>{@link #DEPLOYER_OWN_VARIABLES}, this component's identity set: it writes them on every
   *       argv and an operator never states them, so a diff against config alone would remove and
   *       re-add the same values on every deployment ({@link #VARIANT_VARIABLE} on a variant's);
   *   <li>anything under {@link #RESOURCE_PREFIX}, which {@code ResourceProvisioning} injects from
   *       the registry row. Config cannot state a provisioned credential and must not be able to
   *       delete one — a removed datasource triple is an application that cannot boot.
   * </ul>
   *
   * <p><b>Only an update does this.</b> A create has no predecessor to diff against, and {@code
   * service create} has no such flag.
   */
  private List<String> envRemovals(String name, ServiceExtras extras, ServiceSpec spec) {
    Set<String> stated = new HashSet<>();
    // The certificate pair is the deployer's own while it hands a certificate, and removed like
    // any unstated key otherwise (qits-3260): a pair left pointing at the removed volume mount
    // would name files that are gone (qits-3261).
    if (spec.access().tlsWildcard() && certificateBinding(spec) != null) {
      stated.add(TLS_CERT_VARIABLE);
      stated.add(TLS_KEY_VARIABLE);
    }
    if (spec.access().tlsWildcard()) {
      if (!spec.access().servedHosts().isEmpty()) {
        stated.add(SERVED_HOSTS_VARIABLE);
      }
    }
    for (String variable : extras.env()) {
      int equals = variable.indexOf('=');
      stated.add(equals > 0 ? variable.substring(0, equals) : variable);
    }
    // Sorted, so one deployment's argv is the same argv twice and a diff of two run logs is
    // readable. A HashSet's order is not a contract and a reader would read it as one.
    List<String> removals = new ArrayList<>();
    for (String key : new TreeSet<>(currentSpecEnvKeys(name))) {
      // Never stated any more: a value of this kind is key material in the service spec.
      if (RETIRED_CERTIFICATE_VARIABLES.contains(key)) {
        removals.add(key);
        continue;
      }
      if (stated.contains(key) || keptWhenUnstated(key)) {
        continue;
      }
      removals.add(key);
    }
    return removals;
  }

  /**
   * {@link ServiceExtras} in {@code service create}'s vocabulary. Only this application's own keys
   * are read, and that is the security property: one application's socket bind cannot ride along
   * on a sibling's deployment.
   *
   * <p>{@code declaredTargets} is what the repository's own {@code volumes:} already mounted, and a
   * config mount naming one of those targets is <b>dropped</b> rather than rendered beside it — see
   * {@link #volumeFlags}. It is silent by design: during the migration the two state the same
   * thing, so a warning would fire on every deployment of every migrated application and say
   * nothing a person can act on.
   */
  private void extras(
      eu.wohlben.qits.containers.driver.swarm.ServiceSpec.Builder service,
      ServiceExtras extras,
      PublishMode publishMode,
      Set<String> declaredTargets) {
    for (ServiceExtras.Mount mount : extras.mounts()) {
      if (declaredTargets.contains(mount.target())) {
        // The repository declared this directory itself and the flag is already in the argv. Two
        // --mounts for one target is not a duplicate swarm tolerates: it refuses the create.
        continue;
      }
      // Swarm names the kind rather than inferring it from a leading slash, which is what config
      // states — so this is a spelling, not a decision.
      service.mount(
          new Mount(
              mount.kind().name().toLowerCase(Locale.ROOT),
              mount.source(),
              mount.target(),
              mount.readOnly()));
    }
    for (ServiceExtras.Publish publish : extras.publishes()) {
      // The mode is the repository's `publish_mode`, and it defaults to host: the task binds the
      // port per node, like a plain `docker run`, which is what every publishing service does
      // today. `ingress` gives the port to the routing mesh instead, so a replacement can start
      // while the predecessor still holds the door open.
      //
      // AN IP IS A REFUSAL, NOT A WARNING. Swarm's publish syntax has no ip field in either mode
      // — measured: a host-mode publish listens on 0.0.0.0 — so a spec that asks for loopback
      // cannot be honoured, and honouring it approximately would put an endpoint that was
      // deliberately unreachable on every interface of the host.
      if (!publish.bindsAllInterfaces()) {
        throw new ServiceExtras.Refused(
            "swarm cannot publish "
                + publish.published()
                + " on "
                + publish.ip()
                + ": a service publish has no ip field, so this port would be on every interface");
      }
      service.publish(
          new Publish(
              publish.published(), publish.target(), publish.protocol(), publishMode.spelling()));
    }
    service.groups(extras.groups());
    // Last, after the groups and right before the image: what config says outranks this
    // component's own --env, because the last assignment of a key wins.
    service.envOverrides(extras.env());
  }

  // --- reading swarm back ----------------------------------------------------------------------

  /**
   * The ONE overlay a service is on, by its exposure (qits-2174): {@code public} the flat one,
   * {@code private} the private one — the value of its {@link #PLACEMENT_LABEL}. Empty only when
   * that network is not configured. See the class javadoc.
   */
  List<String> collapse(ServiceSpec spec) {
    Set<String> networks = new LinkedHashSet<>();
    String placement = placement(spec.exposure());
    if (placement != null) {
      networks.add(placement);
    }
    List<String> dropped =
        spec.networks().stream().filter(network -> !networks.contains(network)).toList();
    if (!dropped.isEmpty()) {
      LOG.debugf(
          "%s is declared on %s; %s are not made under swarm — a join after create restarts the"
              + " task, so the topology is flat",
          spec.applicationName(), networks, dropped);
    }
    return List.copyOf(networks);
  }

  /**
   * The network an exposure places a service on — null when that network is not configured, and
   * always for {@code isolated}, which is on none (qits-3523).
   */
  private String placement(Exposure exposure) {
    if (exposure == Exposure.ISOLATED) {
      return null;
    }
    String network = exposure == Exposure.PRIVATE ? privateNetwork : flatNetwork;
    return network == null || network.isBlank() ? null : network.strip();
  }

  private boolean collapsed(String network) {
    return (flatNetwork != null && flatNetwork.strip().equals(network)) || isPrivateNetwork(network);
  }

  private boolean isPrivateNetwork(String network) {
    return privateNetwork != null
        && !privateNetwork.isBlank()
        && privateNetwork.strip().equals(network);
  }

  /** The networks this driver attaches services to — the flat one and the private one, named. */
  private List<String> managedNetworks() {
    List<String> managed = new ArrayList<>();
    if (flatNetwork != null && !flatNetwork.isBlank()) {
      managed.add(flatNetwork.strip());
    }
    if (privateNetwork != null && !privateNetwork.isBlank()) {
      managed.add(privateNetwork.strip());
    }
    return managed;
  }

  /**
   * A network's ID as the daemon stores it in a service spec, or null when it cannot say — no such
   * network, or an inspect that failed. Null is never a guess: every caller reads it as "cannot
   * resolve" and decides nothing on it.
   */
  private String networkId(String network) {
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.networkInspect(runtime, network, "{{.ID}}"),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return null;
    }
    String id = inspected.output() == null ? "" : inspected.output().strip();
    return id.isEmpty() || id.contains("\n") ? null : id;
  }

  /**
   * EVERY network the live service is attached to, by NAME, except swarm's {@code ingress}
   * (qits-2174) — or empty when that cannot be established: the inspect failed, it printed nothing,
   * or not one of its lines resolved to a name. A line matching a managed network's name or ID is
   * that network; any other line is asked its name with one {@code network inspect}, so a leftover
   * {@code qits-platform} attachment is seen, and is drift. A line whose name cannot be read is left
   * out rather than guessed at.
   */
  private Optional<Set<String>> liveNetworks(String service, Map<String, String> ids) {
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.serviceInspect(runtime, service, SPEC_NETWORK_TARGETS_FORMAT),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      LOG.warnf(
          "Could not read the networks of %s, so nothing is recreated over them — the next"
              + " deployment asks again: %s",
          service, inspected.output());
      return Optional.empty();
    }
    List<String> live = lines(inspected.output());
    if (live.isEmpty()) {
      return Optional.empty();
    }
    Set<String> attached = new LinkedHashSet<>();
    for (String target : live) {
      String name = null;
      for (Map.Entry<String, String> managed : ids.entrySet()) {
        if (target.equals(managed.getKey()) || target.equals(managed.getValue())) {
          name = managed.getKey();
        }
      }
      if (name == null) {
        name = networkName(target);
      }
      if (name == null) {
        LOG.debugf("Could not name the network %s of %s; it is left out", target, service);
        continue;
      }
      if (!INGRESS_NETWORK.equals(name)) {
        attached.add(name);
      }
    }
    return attached.isEmpty() ? Optional.empty() : Optional.of(attached);
  }

  /** Swarm's routing-mesh network: never a placement, never drift. */
  static final String INGRESS_NETWORK = "ingress";

  /** The network this driver once ran the platform plane on, removed once empty (qits-2174). */
  static final String LEFTOVER_PLATFORM_NETWORK = "qits-platform";

  /** A network's NAME from its ID (or name), or null when the daemon cannot say. */
  private String networkName(String network) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.networkInspect(runtime, network, "{{.Name}}"), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return null;
    }
    String name = inspected.output() == null ? "" : inspected.output().strip();
    return name.isEmpty() || name.contains("\n") ? null : name;
  }

  /** Each managed network's ID, keyed by name — an unresolvable one maps to null. */
  private Map<String, String> managedNetworkIds() {
    Map<String, String> ids = new LinkedHashMap<>();
    for (String network : managedNetworks()) {
      ids.put(network, networkId(network));
    }
    return ids;
  }

  /**
   * Why the live service's networks are not the ones its exposure names — or null, which is the
   * answer on every deployment of a service whose class has not changed, and therefore on every
   * deployment on the estate today.
   *
   * <p><b>Why this exists at all.</b> {@link #buildUpdateArgv} states no networks, and a service
   * update cannot move one: swarm restates an attachment whole or not at all. So a repository that
   * changes its {@code exposure:} reaches its running service by exactly one route — a {@code
   * service rm} and a create — the volume and alias arms' route, for the third shape change a
   * deployment performs for itself.
   *
   * <p><b>Both directions count, unlike those two</b>, because this is not a union a config source
   * adds to: the membership of the two managed networks IS the exposure. A {@code public} service
   * on {@code qits-private} is a private upstream the public edge can reach, and a {@code private}
   * service still on {@code qits-net} is one the move did not move. Only the managed pair is
   * compared — a network this driver never attaches is nobody's statement and decides nothing.
   *
   * <p><b>It is FAIL-SAFE, and that is what keeps the estate still.</b> Every service today
   * declares no exposure, so it is {@code public}, so its desired membership is exactly {@code
   * [qits-net]} — and its live one is too, which compares equal and recreates nothing. Every way
   * the comparison could go wrong answers "no drift": an inspect that fails or prints nothing, a
   * desired network whose ID cannot be resolved, a live list in which no line resolves to a managed
   * network. The daemon stores network IDs rather than names in the spec, so a comparison of names
   * alone would read every service as on no network at all; each line is matched against a managed
   * network's name AND its ID.
   *
   * <p>Never asked for a self-update — {@link #apply} guards that, as for its siblings.
   */
  private NetworkDrift networkDrift(String service, List<String> desired, boolean isolated) {
    if (desired.isEmpty() && !isolated) {
      return NetworkDrift.NONE;
    }
    Map<String, String> ids = managedNetworkIds();
    for (String network : desired) {
      if (ids.get(network) == null) {
        LOG.debugf(
            "Could not resolve the network %s, so %s is not compared against it", network, service);
        return NetworkDrift.NONE;
      }
    }
    Optional<Set<String>> live = liveNetworks(service, ids);
    if (live.isEmpty()) {
      return NetworkDrift.NONE;
    }
    Set<String> wanted = new LinkedHashSet<>(desired);
    if (!live.get().containsAll(wanted)) {
      // The placement network is missing: an update cannot add an attachment without restating
      // it, so this is the recreate it always was.
      return new NetworkDrift(
          "its exposure names the networks " + wanted + " and the live service is on " + live.get(),
          List.of());
    }
    // On its placement and on others besides (qits-2174): it leaves each other one by a rolling
    // update rather than a recreate. An `isolated` service has no placement, so it leaves every
    // network it is on the same way (qits-3523): a move from private to isolated is a start-first
    // update with --network-rm, never a remove and create.
    List<String> extras = live.get().stream().filter(net -> !wanted.contains(net)).toList();
    return new NetworkDrift(null, extras);
  }

  /**
   * What {@link #networkDrift} found: {@code recreate} is why the service is removed and created
   * again (its placement network is missing) or null; {@code extras} are the networks it is on
   * beside its placement, which the update leaves with {@code --network-rm} (qits-2174).
   */
  record NetworkDrift(String recreate, List<String> extras) {
    static final NetworkDrift NONE = new NetworkDrift(null, List.of());
  }

  /**
   * The live service's exposure, off the networks it is attached to: on the flat one (and not the
   * private one) {@code public}, on the private one (and not the flat one) {@code private}. A
   * service on the two is drift, never an exposure (qits-2174): empty, with a WARN. Empty too when
   * it cannot be established, which the caller answers with {@code public}.
   */
  @Override
  public Optional<Exposure> liveExposure(String name) {
    try {
      String service = resolveService(name);
      if (service == null) {
        return Optional.empty();
      }
      Optional<Set<String>> live = liveNetworks(service, managedNetworkIds());
      if (live.isEmpty()) {
        return Optional.empty();
      }
      Optional<Exposure> exposure = exposureOf(live.get());
      if (exposure.isEmpty()) {
        LOG.warnf(
            "%s is on %s: a service sits on one network, so this is drift and not an exposure;"
                + " its next deployment puts it right",
            service, live.get());
      }
      return exposure;
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /**
   * The three direct-access labels of a live service (qits-3260), one per line: {@link
   * DeploymentDriver#INGRESS_LABEL}, {@link DeploymentDriver#TLS_LABEL}, then {@link
   * DeploymentDriver#PUBLIC_NAME_LABEL}. A label the service does not carry prints {@code <no
   * value>}.
   */
  static final String ACCESS_LABELS_FORMAT =
      "{{index .Spec.Labels \"" + INGRESS_LABEL + "\"}}\n{{index .Spec.Labels \""
          + TLS_LABEL + "\"}}\n{{index .Spec.Labels \""
          + PUBLIC_NAME_LABEL + "\"}}";

  /**
   * {@link #ACCESS_LABELS_FORMAT} read back. Empty when the inspect fails or the ingress label
   * holds a word this build does not know.
   */
  @Override
  public Optional<AccessShape> liveAccess(String name) {
    try {
      String service = resolveService(name);
      if (service == null) {
        return Optional.empty();
      }
      ContainerProcess.Result inspected =
          run(SwarmArgv.serviceInspect(runtime, service, ACCESS_LABELS_FORMAT), INSPECT_TIMEOUT);
      if (inspected.exitCode() != 0 || inspected.timedOut()) {
        return Optional.empty();
      }
      return accessOf(safe(inspected.output()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /** The {@link #ACCESS_LABELS_FORMAT} output as an {@link AccessShape}. Package-private for tests. */
  static Optional<AccessShape> accessOf(String output) {
    String[] lines = output.split("\\R", -1);
    String ingress = lines.length > 0 ? labelValue(lines[0]) : null;
    String tls = lines.length > 1 ? labelValue(lines[1]) : null;
    String publicName = lines.length > 2 ? labelValue(lines[2]) : null;
    AccessShape.Ingress parsed = AccessShape.Ingress.of(ingress);
    if (parsed == null) {
      return Optional.empty();
    }
    return Optional.of(
        new AccessShape(
            parsed, "wildcard".equals(tls), "true".equals(publicName), false, null));
  }

  private static String labelValue(String line) {
    String value = line.strip();
    return value.isEmpty() || "<no value>".equals(value) ? null : value;
  }

  /**
   * The live service's own {@code stop_grace_period}, read back as {@link #STOP_GRACE_PERIOD_FORMAT}.
   * Empty on an inspect that fails (no such service, a daemon that cannot answer), on {@code <no
   * value>} (a service created with none stated) and on a parsed {@code 0} — all three mean "this
   * runtime cannot say what the grace is", never "the grace is zero", because a caller reading zero
   * as deliberate would wait only the margin for a service that may hold connections for minutes.
   */
  @Override
  public Optional<Duration> stopGracePeriod(String service) {
    ContainerProcess.Result inspected =
        run(SwarmArgv.serviceInspect(runtime, service, STOP_GRACE_PERIOD_FORMAT), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return Optional.empty();
    }
    String raw = safe(inspected.output()).strip();
    if (raw.isEmpty() || "<no value>".equals(raw) || "null".equals(raw)) {
      return Optional.empty();
    }
    long nanos;
    try {
      nanos = Long.parseLong(raw);
    } catch (NumberFormatException notAnInteger) {
      nanos = goDurationNanos(raw);
    }
    return nanos <= 0 ? Optional.empty() : Optional.of(Duration.ofNanos(nanos));
  }

  /** Go duration text in nanoseconds, or {@code -1} when {@code text} is not one. */
  static long goDurationNanos(String text) {
    java.util.regex.Matcher part = GO_DURATION_PART.matcher(text);
    int at = 0;
    double nanos = 0;
    while (part.find() && part.start() == at) {
      double value = Double.parseDouble(part.group(1));
      nanos +=
          switch (part.group(2)) {
            case "h" -> value * 3_600e9;
            case "m" -> value * 60e9;
            case "s" -> value * 1e9;
            case "ms" -> value * 1e6;
            case "us", "\u00b5s" -> value * 1e3;
            default -> value;
          };
      at = part.end();
    }
    return at == text.length() && at > 0 ? (long) nanos : -1;
  }

  /**
   * The exposure a set of live networks says: the flat network without the private one is {@code
   * public}, the private one without the flat one {@code private}, anything else — the two, or
   * neither — nothing.
   */
  private Optional<Exposure> exposureOf(Set<String> live) {
    boolean flat = flatNetwork != null && live.contains(flatNetwork.strip());
    boolean hidden = privateNetwork != null && live.contains(privateNetwork.strip());
    if (flat == hidden) {
      return Optional.empty();
    }
    return Optional.of(hidden ? Exposure.PRIVATE : Exposure.PUBLIC);
  }

  // --- placement by label: the backfill and the leftover overlay (qits-2174) ---------------------

  /** One service's name and the two labels the backfill asks about, {@code |}-separated. */
  static final String SERVICE_LABELS_FORMAT =
      "{{.Spec.Name}}|{{index .Spec.Labels \""
          + APP_NAME_LABEL
          + "\"}}|{{index .Spec.Labels \""
          + EXPOSURE_LABEL
          + "\"}}";

  @Override
  public List<UnlabelledService> unlabelledServices() {
    ContainerProcess.Result listed =
        run(
            SwarmArgv.serviceLsQuiet(runtime, List.of(SwarmArgv.labelFilter(APP_NAME_LABEL))),
            CLEANUP_TIMEOUT);
    if (listed.exitCode() != 0) {
      LOG.warnf("Could not list the services to label: %s", listed.output());
      return List.of();
    }
    List<UnlabelledService> unlabelled = new ArrayList<>();
    for (String id : lines(listed.output())) {
      ContainerProcess.Result inspected =
          run(SwarmArgv.serviceInspect(runtime, id, SERVICE_LABELS_FORMAT), INSPECT_TIMEOUT);
      if (inspected.exitCode() != 0) {
        continue;
      }
      String[] fields = safe(inspected.output()).strip().split("\\|", -1);
      if (fields.length < 3 || fields[0].isBlank() || fields[1].isBlank()) {
        continue;
      }
      if (fields[2].isBlank()) {
        unlabelled.add(new UnlabelledService(fields[0], fields[1]));
      }
    }
    return List.copyOf(unlabelled);
  }

  /**
   * One line per service of {@link #labelledServices}: its name, a tab, and its service labels as
   * JSON. The name has no tab (it is a DNS label) and the JSON is one line, so the split is exact.
   */
  static final String SERVICE_ALL_LABELS_FORMAT = "{{.Spec.Name}}\t{{json .Spec.Labels}}";

  private static final com.fasterxml.jackson.databind.ObjectMapper LABEL_JSON =
      new com.fasterxml.jackson.databind.ObjectMapper();

  /**
   * The route tables' input (qits-2174): one {@code service ls -q --filter label=<app-name>} and ONE
   * {@code service inspect} of every id it named. Either call failing — or a line that does not
   * read — answers empty rather than a partial list, because a table built from a partial list
   * withdraws the routes of whatever was left out; the next pass asks again.
   */
  @Override
  public Optional<List<LabelledService>> labelledServices() {
    ContainerProcess.Result listed =
        run(
            SwarmArgv.serviceLsQuiet(runtime, List.of(SwarmArgv.labelFilter(APP_NAME_LABEL))),
            CLEANUP_TIMEOUT);
    if (listed.exitCode() != 0 || listed.timedOut()) {
      LOG.debugf("Could not list the services for the route tables: %s", listed.output());
      return Optional.empty();
    }
    List<String> ids = lines(listed.output());
    if (ids.isEmpty()) {
      return Optional.of(List.of());
    }
    ContainerProcess.Result inspected = run(buildInspectAllArgv(ids), INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0 || inspected.timedOut()) {
      LOG.debugf("Could not inspect the services for the route tables: %s", inspected.output());
      return Optional.empty();
    }
    List<LabelledService> services = new ArrayList<>();
    for (String line : lines(inspected.output())) {
      int tab = line.indexOf('\t');
      if (tab <= 0) {
        LOG.debugf("Unreadable service inspect line for the route tables: %s", line);
        return Optional.empty();
      }
      String name = line.substring(0, tab).strip();
      String json = line.substring(tab + 1).strip();
      Map<String, String> labels = new java.util.LinkedHashMap<>();
      if (!json.isEmpty() && !json.equals("null")) {
        try {
          com.fasterxml.jackson.databind.JsonNode node = LABEL_JSON.readTree(json);
          if (node == null || !node.isObject()) {
            return Optional.empty();
          }
          node.fields()
              .forEachRemaining(entry -> labels.put(entry.getKey(), entry.getValue().asText()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) {
          LOG.debugf("Unreadable labels of %s for the route tables: %s", name, json);
          return Optional.empty();
        }
      }
      services.add(new LabelledService(name, labels));
    }
    return Optional.of(List.copyOf(services));
  }

  /**
   * The network check's input (qits-2215): {@link #liveNetworks} of each named service, the managed
   * networks' ids resolved once for all of them. A service whose networks cannot be read is left
   * out.
   */
  @Override
  public Map<String, Set<String>> attachedNetworks(List<String> services) {
    if (services.isEmpty()) {
      return Map.of();
    }
    Map<String, String> ids = managedNetworkIds();
    Map<String, Set<String>> attached = new LinkedHashMap<>();
    for (String service : services) {
      liveNetworks(service, ids).ifPresent(networks -> attached.put(service, Set.copyOf(networks)));
    }
    return attached;
  }

  /**
   * Package-private for the argv test: one {@code service inspect} of every id, one format — the
   * library's argv for the first id ({@code SwarmArgv.serviceInspect} ends with the service), and
   * the other ids after it, as {@code docker service inspect} takes them.
   */
  List<String> buildInspectAllArgv(List<String> ids) {
    List<String> argv =
        new ArrayList<>(SwarmArgv.serviceInspect(runtime, ids.get(0), SERVICE_ALL_LABELS_FORMAT));
    argv.addAll(ids.subList(1, ids.size()));
    return List.copyOf(argv);
  }

  /**
   * The backfill's one write per service: {@code service update --detach --label-add …} and
   * nothing else, so swarm changes no task. The exposure and placement are what the service's
   * network says now; a service on both networks, or on neither, is left for its next deployment
   * to put right — labelling it would be stating a placement it does not have.
   */
  @Override
  public boolean labelService(String service, RouteLabels routing) {
    Optional<Set<String>> live = liveNetworks(service, managedNetworkIds());
    Optional<Exposure> exposure = live.flatMap(this::exposureOf);
    if (exposure.isEmpty()) {
      LOG.warnf(
          "Not labelling %s: it is on %s, not on exactly one of %s",
          service,
          live.map(Object::toString).orElse("networks that cannot be read"),
          managedNetworks());
      return false;
    }
    String placement = placement(exposure.get());
    List<String> labels = new ArrayList<>();
    labels.add(EXPOSURE_LABEL + "=" + exposure.get().wire());
    labels.add(PLACEMENT_LABEL + "=" + placement);
    if (routing != null) {
      labels.addAll(routing.labels());
    }
    ContainerProcess.Result labelled = run(buildLabelArgv(service, labels), APPLY_TIMEOUT);
    if (labelled.exitCode() != 0 || labelled.timedOut()) {
      LOG.warnf("Could not label %s: %s", service, labelled.output());
      return false;
    }
    LOG.infof("labelled %s: exposure=%s placement=%s", service, exposure.get().wire(), placement);
    return true;
  }

  /** Package-private for the argv test: a label-only update, {@code --label-add} per label. */
  List<String> buildLabelArgv(String service, List<String> labels) {
    List<String> argv = new ArrayList<>(List.of(runtime, "service", "update", "--detach"));
    for (String label : labels) {
      argv.add("--label-add");
      argv.add(label);
    }
    argv.add(service);
    return List.copyOf(argv);
  }

  /**
   * The leftover {@code qits-platform} overlay goes once nothing is on it: one {@code network
   * inspect qits-platform --format '{{len .Containers}}'}, and a {@code network rm} when it answers
   * 0. Absent (the inspect fails) and anything but 0 change nothing. This names the one network and
   * never any other.
   */
  @Override
  public void removeLeftoverPlatformNetwork() {
    ContainerProcess.Result inspected =
        run(
            SwarmArgv.networkInspect(runtime, LEFTOVER_PLATFORM_NETWORK, "{{len .Containers}}"),
            INSPECT_TIMEOUT);
    if (inspected.exitCode() != 0) {
      return;
    }
    String count = safe(inspected.output()).strip();
    if (!count.equals("0")) {
      LOG.debugf(
          "The leftover %s overlay still has %s endpoint(s)", LEFTOVER_PLATFORM_NETWORK, count);
      return;
    }
    ContainerProcess.Result removed =
        run(SwarmArgv.networkRm(runtime, LEFTOVER_PLATFORM_NETWORK), CLEANUP_TIMEOUT);
    if (removed.exitCode() != 0) {
      LOG.warnf(
          "Could not remove the leftover %s overlay: %s",
          LEFTOVER_PLATFORM_NETWORK,
          removed.output());
      return;
    }
    LOG.info("removed the leftover qits-platform overlay");
  }

  /**
   * The retired volumes go once nothing uses them (qits-2266): for each of {@link
   * #RETIRED_VOLUMES}, one {@code volume ls -q --filter name=^<name>$} — and when it is there, a
   * {@code service ls -q} and one {@code service inspect} of every service's mount sources, a
   * {@code ps -a --filter volume=<name>}, a {@code rm} of the spent containers holding it, and a
   * {@code volume rm}. Never {@code -f}: a refusal is a kept volume. A service still mounting it or
   * a container still running on it keeps it, with an INFO; a call that fails or times out keeps it
   * with a WARN, and the next sweep asks again. Once a sweep finds all three gone, later sweeps ask
   * nothing. Never throws.
   */
  @Override
  public void removeRetiredVolumes() {
    if (retiredVolumesGone) {
      return;
    }
    boolean allGone = true;
    for (String volume : RETIRED_VOLUMES) {
      try {
        allGone &= removeRetiredVolume(volume);
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not sweep the retired volume %s; the next sweep asks again", volume);
        allGone = false;
      }
    }
    retiredVolumesGone = allGone;
  }

  /** One volume of {@link #removeRetiredVolumes}; true when it is gone, now or already. */
  private boolean removeRetiredVolume(String volume) {
    ContainerProcess.Result listed =
        run(DockerArgv.volumeLsByName(runtime, volume), INSPECT_TIMEOUT);
    if (failed(listed, "list the retired volume " + volume)) {
      return false;
    }
    if (!lines(listed.output()).contains(volume)) {
      return true;
    }
    ContainerProcess.Result services =
        run(SwarmArgv.serviceLsQuiet(runtime, List.of()), CLEANUP_TIMEOUT);
    if (failed(services, "list the services that might mount " + volume)) {
      return false;
    }
    List<String> ids = lines(services.output());
    List<String> mountLines = List.of();
    if (!ids.isEmpty()) {
      ContainerProcess.Result mounts =
          run(buildServiceMountSourcesArgv(ids), INSPECT_TIMEOUT);
      if (failed(mounts, "read the mounts of the services that might mount " + volume)) {
        return false;
      }
      mountLines = lines(mounts.output());
    }
    ContainerProcess.Result holders =
        run(buildVolumeContainersArgv(volume), INSPECT_TIMEOUT);
    if (failed(holders, "list the containers holding " + volume)) {
      return false;
    }
    RetiredVolumeVerdict verdict =
        retiredVolumeVerdict(volume, mountLines, lines(holders.output()));
    if (!verdict.removable()) {
      LOG.infof("%s; kept", verdict.keptBecause());
      return false;
    }
    if (!verdict.spentContainers().isEmpty()) {
      ContainerProcess.Result reaped =
          run(buildContainerRmArgv(verdict.spentContainers()), CLEANUP_TIMEOUT);
      if (failed(reaped, "remove the spent containers holding " + volume)) {
        return false;
      }
    }
    ContainerProcess.Result removed = run(DockerArgv.volumeRm(runtime, volume), CLEANUP_TIMEOUT);
    if (failed(removed, "remove the retired volume " + volume)) {
      return false;
    }
    LOG.infof("Removed the retired volume %s (qits-2266)", volume);
    return true;
  }

  /** A failed or timed-out call, WARNed with its output: the sweep keeps the volume this time. */
  private static boolean failed(ContainerProcess.Result result, String what) {
    if (result.exitCode() == 0 && !result.timedOut()) {
      return false;
    }
    LOG.warnf(
        "Could not %s (%s); it is kept and the next sweep asks again: %s",
        what,
        result.timedOut() ? "timed out" : "exit " + result.exitCode(),
        safe(result.output()).strip());
    return true;
  }

  /**
   * What {@link #retiredVolumeVerdict} answers: kept, and why — or removable, after the spent
   * containers holding it go.
   */
  record RetiredVolumeVerdict(String keptBecause, List<String> spentContainers) {
    boolean removable() {
      return keptBecause == null;
    }

    static RetiredVolumeVerdict kept(String why) {
      return new RetiredVolumeVerdict(why, List.of());
    }
  }

  private static final Pattern CONTAINER_ID = Pattern.compile("[0-9a-f]{12,64}");

  /**
   * The decision of {@link #removeRetiredVolume}, over what the CLI answered: {@code
   * serviceMountLines} in {@link #SERVICE_MOUNT_SOURCES_FORMAT}, {@code containerLines} in {@link
   * #CONTAINER_STATE_FORMAT}. Kept when a service's spec mounts it, when a container holding it is
   * in any state but a spent one ({@link #SPENT_CONTAINER_STATES}), or when a line does not read;
   * otherwise removable after exactly the spent containers go. Package-private for the test.
   */
  static RetiredVolumeVerdict retiredVolumeVerdict(
      String volume, List<String> serviceMountLines, List<String> containerLines) {
    for (String line : serviceMountLines) {
      String[] fields = line.strip().split("\\|", -1);
      for (int i = 1; i < fields.length; i++) {
        if (fields[i].strip().equals(volume)) {
          return RetiredVolumeVerdict.kept(volume + " is still mounted by " + fields[0].strip());
        }
      }
    }
    List<String> spent = new ArrayList<>();
    for (String line : containerLines) {
      String[] fields = line.strip().split("\\s+");
      if (fields.length < 2 || !CONTAINER_ID.matcher(fields[0]).matches()) {
        return RetiredVolumeVerdict.kept(
            volume + " is held by a container that does not read (" + line.strip() + ")");
      }
      String state = fields[1].toLowerCase(Locale.ROOT);
      if (!SPENT_CONTAINER_STATES.contains(state)) {
        return RetiredVolumeVerdict.kept(
            volume + " is still held by container " + fields[0] + ", which is " + state);
      }
      spent.add(fields[0]);
    }
    return new RetiredVolumeVerdict(null, List.copyOf(spent));
  }

  /** One {@code service inspect} of every id, in {@link #SERVICE_MOUNT_SOURCES_FORMAT}. */
  List<String> buildServiceMountSourcesArgv(List<String> ids) {
    List<String> argv =
        new ArrayList<>(
            SwarmArgv.serviceInspect(runtime, ids.get(0), SERVICE_MOUNT_SOURCES_FORMAT));
    argv.addAll(ids.subList(1, ids.size()));
    return List.copyOf(argv);
  }

  /** {@code ps -a --filter volume=<name>}, in {@link #CONTAINER_STATE_FORMAT}. */
  List<String> buildVolumeContainersArgv(String volume) {
    return List.of(
        runtime, "ps", "-a", "--filter", "volume=" + volume, "--format", CONTAINER_STATE_FORMAT);
  }

  /** {@code rm <ids>} — never {@code -f}: only spent containers are named, and a refusal keeps. */
  List<String> buildContainerRmArgv(List<String> ids) {
    List<String> argv = new ArrayList<>(List.of(runtime, "rm"));
    argv.addAll(ids);
    return List.copyOf(argv);
  }

  private boolean serviceExists(String name) {
    return run(
                SwarmArgv.serviceInspect(runtime, name, "{{.ID}}"),
                INSPECT_TIMEOUT)
            .exitCode()
        == 0;
  }

  /** The state word of every task of the current generation, lowercased. */
  private List<String> runningGenerationStates(String name) {
    ContainerProcess.Result listed =
        run(
            SwarmArgv.servicePs(runtime, name, List.of(DESIRED_RUNNING), true, CURRENT_STATE_FORMAT),
            INSPECT_TIMEOUT);
    return listed.exitCode() == 0 ? taskStates(listed.output()) : List.of();
  }

  /**
   * Package-private for the parsing test: {@code docker service ps} prints a phrase ({@code Running
   * 3 minutes ago}, {@code Starting less than a second ago}), and the first word is the state.
   */
  static List<String> taskStates(String output) {
    List<String> states = new ArrayList<>();
    for (String line : lines(output)) {
      String[] words = line.split("\\s+");
      if (words.length > 0 && !words[0].isBlank()) {
        states.add(words[0].toLowerCase(Locale.ROOT));
      }
    }
    return List.copyOf(states);
  }

  /** The tasks as a person would read them — a failed convergence's first diagnosis. */
  private String tasks(String name) {
    ContainerProcess.Result listed =
        run(SwarmArgv.servicePs(runtime, name, List.of(), true, null), INSPECT_TIMEOUT);
    return safe(listed.output());
  }

  /** A bounded tail of the service's own output — the second half of the diagnosis. */
  private String logs(String name) {
    ContainerProcess.Result result =
        run(
            SwarmArgv.serviceLogsTail(runtime, name, LOG_TAIL_LINES), CLEANUP_TIMEOUT);
    return safe(result.output());
  }

  /** One task of the service as {@link #TASK_EVIDENCE_FORMAT} prints it. */
  record TaskRow(String id, String image, String desiredState, String currentState, String error) {

    boolean running() {
      return currentState.toLowerCase(Locale.ROOT).startsWith("running");
    }
  }

  /** Package-private for the parsing test; a line with no id, no image or no state is skipped. */
  static List<TaskRow> taskRows(String output) {
    List<TaskRow> rows = new ArrayList<>();
    for (String line : lines(output)) {
      String[] parts = line.split("\\|", 5);
      if (parts.length < 4 || parts[0].isBlank() || parts[1].isBlank()) {
        continue;
      }
      rows.add(
          new TaskRow(
              parts[0].strip(),
              parts[1].strip(),
              parts[2].strip(),
              parts[3].strip(),
              parts.length > 4 ? parts[4].strip() : ""));
    }
    return List.copyOf(rows);
  }

  /**
   * The tasks a failure detail should name: the ones of the deployed image that are not running,
   * newest first ({@code service ps} lists a slot's tasks newest first), at most {@link
   * #FAILED_TASKS_KEPT}.
   *
   * <p><b>Why this exists at all.</b> {@code service logs <service>} interleaves every task swarm
   * remembers, and the long-running predecessor out-talks a successor that died in half a second:
   * a rollback of qits-containers 2026.1026.210534 stored a detail whose whole log tail was the
   * predecessor's, and the failed task's one line of output was nowhere in it. Asking each failed
   * task for its own logs is what keeps that line.
   *
   * <p>Matched by image when the image is known (this process issued the deployment). When it is
   * not — the verdict asked by an instance that did not apply it — the best reading left is "not
   * running, and not the image a running task runs", which is the predecessor excluded.
   *
   * <p>Package-private for the selection test.
   */
  static List<TaskRow> failedTasks(List<TaskRow> rows, String deployedImage) {
    Set<String> runningImages = new HashSet<>();
    for (TaskRow row : rows) {
      if (row.running()) {
        runningImages.add(withoutDigest(row.image()));
      }
    }
    return rows.stream()
        .filter(row -> !row.running())
        .filter(
            row ->
                deployedImage == null || deployedImage.isBlank()
                    ? !runningImages.contains(withoutDigest(row.image()))
                    : sameImage(row.image(), deployedImage))
        .limit(FAILED_TASKS_KEPT)
        .toList();
  }

  /**
   * Whether a task's image is the one deployed: equal once a pinned digest is dropped (swarm
   * prints {@code ref@sha256:…} when it resolved one), allowing for docker's {@code docker.io/}
   * normalisation on either side.
   */
  static boolean sameImage(String taskImage, String deployedImage) {
    String task = withoutDigest(taskImage);
    String deployed = withoutDigest(deployedImage);
    return task.equals(deployed) || task.endsWith("/" + deployed) || deployed.endsWith("/" + task);
  }

  private static String withoutDigest(String image) {
    String value = safe(image).strip();
    int at = value.indexOf('@');
    return at < 0 ? value : value.substring(0, at);
  }

  /**
   * The failed tasks of the deployed image, each with its id, state, error and ITS OWN log tail —
   * the section a failure detail puts first, so that whatever the detail is cut to later, the
   * service-wide tail behind it goes before this does. Empty when there is nothing to name.
   *
   * <p>Never throws: this is evidence about a failure, and failing to gather it must not turn into
   * a second one.
   */
  private String failedTaskEvidence(String name) {
    try {
      ContainerProcess.Result listed =
          run(
              SwarmArgv.servicePs(runtime, name, List.of(), true, TASK_EVIDENCE_FORMAT),
              INSPECT_TIMEOUT);
      if (listed.exitCode() != 0) {
        return "";
      }
      String deployedImage = issuedImages.get(name);
      List<TaskRow> failed = failedTasks(taskRows(listed.output()), deployedImage);
      if (failed.isEmpty()) {
        return "";
      }
      StringBuilder evidence =
          new StringBuilder("failed tasks")
              .append(deployedImage == null ? "" : " of " + deployedImage)
              .append(" (newest first):\n");
      for (TaskRow task : failed) {
        evidence
            .append("--- task ")
            .append(task.id())
            .append(": ")
            .append(task.currentState());
        if (!task.error().isBlank()) {
          evidence.append(" — ").append(task.error());
        }
        evidence.append('\n');
        ContainerProcess.Result logged =
            run(
                SwarmArgv.serviceLogsTail(runtime, task.id(), TASK_LOG_TAIL_LINES),
                CLEANUP_TIMEOUT);
        String output = safe(logged.output()).strip();
        evidence.append(output.isEmpty() ? "(no output)" : output).append('\n');
      }
      return evidence.append("--- all tasks:\n").toString();
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not gather the failed tasks of %s", name);
      return "";
    }
  }

  private static List<String> lines(String output) {
    return Arrays.stream((output == null ? "" : output).split("\\R"))
        .map(String::trim)
        .filter(line -> !line.isEmpty())
        .toList();
  }

  private static String safe(String value) {
    return value == null ? "" : value;
  }

  /** {@code text}, stripped and cut to 300 characters — a command's output, bounded for a log line. */
  private static String truncated(String text) {
    String stripped = safe(text).strip();
    return stripped.length() > 300 ? stripped.substring(0, 300) : stripped;
  }

  /** {@code " (" + truncated(text) + ")"}, or {@code ""} when there is nothing to show. */
  private static String bracketed(String text) {
    String value = truncated(text);
    return value.isEmpty() ? "" : " (" + value + ")";
  }

  /**
   * {@code text} with every line break replaced by {@code " | "}, cut to 300 characters — what a
   * resolver edge's own resolv.conf wrote, flattened onto one log line.
   */
  private static String flattened(String text) {
    String flat = safe(text).replaceAll("\\R", " | ");
    return flat.length() > 300 ? flat.substring(0, 300) : flat;
  }
}
