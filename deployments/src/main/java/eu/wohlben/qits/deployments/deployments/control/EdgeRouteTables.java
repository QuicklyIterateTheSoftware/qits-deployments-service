package eu.wohlben.qits.deployments.deployments.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.dto.EdgeRouteTableDto;
import eu.wohlben.qits.deployments.deployments.entity.PdEdgeRouteTable;
import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.control.PdNetworks;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import eu.wohlben.qits.deployments.events.NavigationEntry;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * <b>The route table of each edge, built from the services' own labels</b> (epic qits-2174, task
 * qits-2198) and kept in {@code pd_edge_route_table}. {@code GET /deployments/api/edge-routes/{edge}}
 * answers the stored one; the private edge reads it at its own start. Nothing is pushed to an edge
 * any more (qits-3261).
 *
 * <p><b>The input is the runtime's, never {@code pd_deployment}.</b> One {@link
 * DeploymentDriver#labelledServices()} — a {@code service ls} and one {@code service inspect} of all
 * of them — and the labels C1 writes on every create, update and backfill: {@link
 * DeploymentDriver#EXPOSURE_LABEL}, {@link DeploymentDriver#ROUTES_LABEL}, {@link
 * DeploymentDriver#HOSTS_LABEL}, {@link DeploymentDriver#UPSTREAM_PORT_LABEL}, {@link
 * DeploymentDriver#API_DOCS_LABEL} and {@link DeploymentDriver#NAVIGATION_LABEL}. A read that fails
 * builds nothing: a table built from it would withdraw every route the edges serve.
 *
 * <ul>
 *   <li><b>{@code public}</b> (qits-edge): every service with exposure {@code public} and a
 *       non-empty {@code routes} label; every private one with routes is in {@code withdrawn}, by
 *       its host, so the public edge's {@code /main-navigation} leaves it out.
 *   <li><b>{@code private}</b> (qits-edge-private and qits-edge-overlay): every service with
 *       exposure {@code private} and routes; {@code withdrawn} is empty.
 *   <li><b>Never in a table:</b> the edges themselves, and services with no routes.
 * </ul>
 *
 * <p><b>The version only goes up and survives a lost database.</b> A changed content hash gives
 * {@code max(stored + 1, epoch millis now)} ({@link #nextVersion}); an unchanged one keeps it. The
 * millis floor is what makes a deployer whose table row is gone still answer above whatever an edge
 * already holds. Rebuilding is cheap and idempotent, so it runs after every apply, retirement and
 * teardown and on every observation pass.
 */
@ApplicationScoped
public class EdgeRouteTables {

  private static final Logger LOG = Logger.getLogger(EdgeRouteTables.class);

  /** The public table: qits-edge. */
  public static final String PUBLIC = "public";

  /** The private table, which the private edge reads at its start. */
  public static final String PRIVATE = "private";

  /** The tables that are built and stored, one row each — and the door's names. */
  public static final List<String> TABLES = List.of(PUBLIC, PRIVATE);

  /** The public edge's application, which is in no table. */
  public static final String PUBLIC_EDGE_APPLICATION = "qits-edge";

  /**
   * The hash and the body: a plain mapper, so the bytes do not depend on the application's Jackson
   * customisation. Records serialise in declaration order, nulls included.
   */
  private static final ObjectMapper JSON = new ObjectMapper();

  @Inject DeploymentDriver driver;

  @Inject EnvironmentService environments;

  /** What the last {@link #rebuild} read off the runtime; null before the first and after a failure. */
  private volatile List<DeploymentDriver.LabelledService> lastRead;

  /** Whether {@code application} is {@code qits-edge} or a variant of it, which no table routes. */
  public static boolean isEdgeApplication(String application) {
    return application != null
        && (application.equals(PUBLIC_EDGE_APPLICATION)
            || application.startsWith(PUBLIC_EDGE_APPLICATION + "-"));
  }

  /** What one table holds, without its version: what the content hash is over. */
  public record Content(
      List<EdgeRouteTableDto.Application> applications, List<EdgeRouteTableDto.Withdrawn> withdrawn) {}

  /** {@link #rebuild(Instant)} at the current instant. */
  public List<String> rebuild() {
    return rebuild(Instant.now());
  }

  /** {@link #rebuild()}, with a failure logged rather than thrown. */
  public void rebuildQuietly() {
    try {
      rebuild();
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not rebuild the route tables; the next pass tries again");
    }
  }

  /**
   * Build both tables from the labels and store each whose content changed, as a new version.
   * Returns the tables whose version moved, in {@link #TABLES} order; empty when nothing changed or
   * the runtime could not be read. Public, with the instant as an argument, so the suite and the
   * golden-master state can pin the version.
   */
  public synchronized List<String> rebuild(Instant now) {
    Optional<List<DeploymentDriver.LabelledService>> services = driver.labelledServices();
    lastRead = services.orElse(null);
    if (services.isEmpty()) {
      LOG.debug("The services' labels could not be read; the route tables stay as they are");
      return List.of();
    }
    Instant builtAt = now.truncatedTo(ChronoUnit.MILLIS);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Map<String, Content> tables = contentsOf(services.get(), environmentNames());
              List<String> moved = new ArrayList<>();
              for (String edge : TABLES) {
                if (store(edge, tables.get(edge), builtAt)) {
                  moved.add(edge);
                }
              }
              return List.copyOf(moved);
            });
  }

  /**
   * What a deployment is about to put on the runtime, as far as the tables care (qits-3186): the
   * service it applies to (its wire alias, which is the swarm service's name), its place, its
   * exposure and routing labels, its access shape (null: {@code ingress: edge}, no public name), and
   * the predecessor a rename retires, or null.
   */
  public record Deploying(
      String service,
      String environmentId,
      String applicationName,
      DeploymentDriver.Exposure exposure,
      DeploymentDriver.RouteLabels routing,
      AccessShape access,
      String renamedFrom) {

    public Deploying {
      exposure = exposure == null ? DeploymentDriver.Exposure.PUBLIC : exposure;
      routing = routing == null ? DeploymentDriver.RouteLabels.NONE : routing;
    }
  }

  /**
   * The platform labels qits-dns composes for every tier, and the one application each belongs to
   * (qits-edge's {@code PlatformApps}).
   */
  static final Map<String, String> PLATFORM_LABELS =
      Map.of("registry", "qits-artifacts", "idp", "qits-idp");

  /**
   * Why {@code deploying} must not be applied, or null (qits-3261). The check qits-edge's {@code
   * POST /edge-route-table/check} made before, decided here: a host is claimed by one application
   * per environment, across both tables, since qits-dns serves every one of them; a host is no
   * environment name, which would hide that environment's door; and a platform label ({@link
   * #PLATFORM_LABELS}) is only its own application's. One exception (qits-3560): two private
   * {@code ingress: direct} claims of one host are allowed when they are linked, one naming the
   * other in {@code takes_host_from}; qits-dns answers the first by application name. A linked
   * direct claim of a platform label is allowed too, while its owner claims it beside. Never for
   * {@code idp}. A path is unique within its application
   * only (qits-3133), which the spec parser checks. Only a problem this deployment ADDS refuses:
   * one already there without it is someone else's, and is a WARN. The edges themselves are in no
   * table and never refused. Null too when the runtime cannot be read, as the edge's check went
   * ahead when the edge could not be asked.
   */
  public String clash(Deploying deploying) {
    String application = deploying.applicationName();
    if (isEdgeApplication(application)) {
      return null;
    }
    Optional<List<DeploymentDriver.LabelledService>> read = driver.labelledServices();
    if (read.isEmpty()) {
      LOG.warnf(
          "The services' labels could not be read; the hosts %s claims are not checked",
          deploying.service());
      return null;
    }
    List<DeploymentDriver.LabelledService> after = new ArrayList<>();
    for (DeploymentDriver.LabelledService other : read.get()) {
      if (other.service().equals(deploying.service()) || isRetiredBy(other, deploying)) {
        continue;
      }
      after.add(other);
    }
    after.add(labelled(deploying));
    Map<String, String> names = QuarkusTransaction.requiringNew().call(this::environmentNames);
    List<String> added = problems(hostClaims(after, names), names.values(), application);
    if (added.isEmpty()) {
      return null;
    }
    List<String> already = problems(hostClaims(read.get(), names), names.values(), application);
    for (String problem : added) {
      if (already.contains(problem)) {
        LOG.warnf("%s, with or without this deployment of %s", problem, deploying.service());
        continue;
      }
      LOG.errorf("%s refused: %s", deploying.service(), problem);
      return "[" + problem + "; nothing was changed]";
    }
    return null;
  }

  /**
   * One application's host in one environment: what qits-dns composes a name from. {@code direct}:
   * a private {@code ingress: direct} service with no public name, whose host qits-dns answers with
   * the service's own address, first by application name. {@code takesHostFrom}: the application a
   * direct claim may share its host with, or null (qits-3560).
   */
  record HostClaim(
      String environment, String application, String host, boolean direct, String takesHostFrom) {

    HostClaim(String environment, String application, String host) {
      this(environment, application, host, false, null);
    }
  }

  /** The host no link may ever share (qits-3560): the identity provider's. */
  static final String NEVER_SHARED_HOST = "idp";

  /**
   * Whether two claims of one host may stand side by side (qits-3560): both direct, the host not
   * {@link #NEVER_SHARED_HOST}, and one names the other in {@code takes_host_from}.
   */
  static boolean linked(HostClaim a, HostClaim b, String host) {
    return a.direct()
        && b.direct()
        && !NEVER_SHARED_HOST.equals(host)
        && (a.application().equals(b.takesHostFrom()) || b.application().equals(a.takesHostFrom()));
  }

  /**
   * Every host the services claim, one per (environment, application), in the order the tables
   * settle twins. Not only the routed ones in a table: a {@code public_name} host needs no route
   * (qits-3523, qits-public), and qits-dns still answers it, so it is still one application's. The
   * edges and a service whose environment is unknown claim nothing.
   */
  static List<HostClaim> hostClaims(
      List<DeploymentDriver.LabelledService> services, Map<String, String> environmentNames) {
    Map<String, HostClaim> claims = new LinkedHashMap<>();
    for (DeploymentDriver.LabelledService service : ordered(services, environmentNames)) {
      String app = service.label(DeploymentDriver.APP_NAME_LABEL);
      if (app == null || isEdgeApplication(app)) {
        continue;
      }
      List<String> hosts = split(service.label(DeploymentDriver.HOSTS_LABEL));
      String environment = environmentOf(service, app, environmentNames);
      if (hosts.isEmpty() || environment == null) {
        continue;
      }
      boolean direct =
          PRIVATE.equals(service.label(DeploymentDriver.EXPOSURE_LABEL)) && isDirect(service);
      String takesHostFrom = direct ? service.label(DeploymentDriver.TAKES_HOST_FROM_LABEL) : null;
      claims.putIfAbsent(
          environment + "\n" + app,
          new HostClaim(environment, app, hosts.get(0), direct, takesHostFrom));
    }
    return List.copyOf(claims.values());
  }

  /** The host problems of {@code claims} that name {@code application}, by application. */
  static List<String> problems(
      List<HostClaim> claims,
      java.util.Collection<String> environmentNames,
      String application) {
    java.util.Set<String> environments = new java.util.HashSet<>();
    for (String name : environmentNames) {
      if (name != null) {
        environments.add(name.strip().toLowerCase(java.util.Locale.ROOT));
      }
    }
    List<HostClaim> all = new ArrayList<>(claims);
    all.sort(Comparator.comparing(HostClaim::application));
    Map<String, HostClaim> byApplication = new HashMap<>();
    for (HostClaim claim : all) {
      if (claim.host() != null) {
        byApplication.put(
            claim.environment()
                + "\n"
                + claim.host().strip().toLowerCase(java.util.Locale.ROOT)
                + "\n"
                + claim.application(),
            claim);
      }
    }
    Map<String, HostClaim> claimed = new LinkedHashMap<>();
    List<String> found = new ArrayList<>();
    for (HostClaim app : all) {
      String raw = app.host();
      if (raw == null || raw.isBlank()) {
        continue;
      }
      String host = raw.strip().toLowerCase(java.util.Locale.ROOT);
      String name = app.application();
      boolean ours = name.equals(application);
      if (ours && environments.contains(host)) {
        found.add(
            "the host `" + host + "` of " + name + " is an environment name, whose door it would hide");
      }
      String owner = PLATFORM_LABELS.get(host);
      // A linked direct claim beside the label's owner (qits-3560): qits-dns answers the owner first.
      HostClaim ownerClaim =
          owner == null ? null : byApplication.get(app.environment() + "\n" + host + "\n" + owner);
      boolean besideOwner = ownerClaim != null && linked(app, ownerClaim, host);
      if (ours && owner != null && !owner.equals(name) && !besideOwner) {
        found.add("the host `" + host + "` is " + owner + "'s platform name, and " + name + " claims it");
      }
      HostClaim first = claimed.putIfAbsent(app.environment() + "\n" + host, app);
      String incumbent = first == null ? null : first.application();
      // Two linked direct claims are legal: the first by application name holds the host (qits-3560).
      if (incumbent != null
          && !incumbent.equals(name)
          && !linked(first, app, host)
          && (ours || incumbent.equals(application))) {
        found.add(
            "the "
                + app.environment()
                + " host `"
                + host
                + "` is claimed by both "
                + incumbent
                + " and "
                + name);
      }
    }
    return found;
  }

  /** Whether {@code other} is the predecessor the cutover retires: renamed from, same place. */
  private static boolean isRetiredBy(DeploymentDriver.LabelledService other, Deploying deploying) {
    String predecessor = deploying.renamedFrom();
    return predecessor != null
        && !predecessor.isBlank()
        && predecessor.equals(other.label(DeploymentDriver.APP_NAME_LABEL))
        && java.util.Objects.equals(
            deploying.environmentId(), other.label(DeploymentDriver.ENVIRONMENT_LABEL));
  }

  /** The labels the apply writes on the service, as {@link #contentsOf} reads them. */
  static DeploymentDriver.LabelledService labelled(Deploying deploying) {
    Map<String, String> labels = new HashMap<>();
    if (deploying.environmentId() != null) {
      labels.put(DeploymentDriver.ENVIRONMENT_LABEL, deploying.environmentId());
    }
    labels.put(DeploymentDriver.APP_NAME_LABEL, deploying.applicationName());
    labels.put(DeploymentDriver.EXPOSURE_LABEL, deploying.exposure().wire());
    for (String label : deploying.routing().labels()) {
      int equals = label.indexOf('=');
      labels.put(label.substring(0, equals), label.substring(equals + 1));
    }
    // The two access labels the host rule reads (qits-3560), written as the driver writes them.
    AccessShape access = deploying.access();
    if (access != null && access.ingressWire() != null) {
      labels.put(DeploymentDriver.INGRESS_LABEL, access.ingressWire());
    }
    if (access != null && access.publicName()) {
      labels.put(DeploymentDriver.PUBLIC_NAME_LABEL, "true");
    }
    if (access != null && access.takesHostFrom() != null) {
      labels.put(DeploymentDriver.TAKES_HOST_FROM_LABEL, access.takesHostFrom());
    }
    return new DeploymentDriver.LabelledService(deploying.service(), labels);
  }

  /**
   * The services and labels the last {@link #rebuild} read, or empty before the first and after a
   * read that failed — the split check's input (qits-2215), so a check costs no second listing.
   */
  public Optional<List<DeploymentDriver.LabelledService>> lastRead() {
    return Optional.ofNullable(lastRead);
  }

  /** The stored row itself — the door's read, so its DTO is built from the entity. */
  public Optional<PdEdgeRouteTable> storedRow(String edge) {
    return QuarkusTransaction.joiningExisting()
        .call(() -> Optional.ofNullable(PdEdgeRouteTable.<PdEdgeRouteTable>findById(edge)));
  }

  /** The JSON both the push and the door carry, for a table. */
  public static String json(EdgeRouteTableDto table) {
    try {
      return JSON.writeValueAsString(table);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("could not write the route table", e);
    }
  }

  /** The mapper {@link EdgeRouteTableDto#of} reads a stored body with. */
  public static ObjectMapper mapper() {
    return JSON;
  }

  /**
   * The version a changed table gets: one above the stored one, and never below the epoch millis
   * of {@code now} — so a lost table row still never answers below what an edge holds.
   */
  static long nextVersion(Long stored, Instant now) {
    long floor = Math.max(1, now.toEpochMilli());
    return stored == null ? floor : Math.max(stored + 1, floor);
  }

  private boolean store(String edge, Content content, Instant builtAt) {
    String hash = hash(content);
    PdEdgeRouteTable row = PdEdgeRouteTable.findById(edge);
    if (row != null && hash.equals(row.contentHash)) {
      return false;
    }
    Long previous = row == null ? null : row.version;
    long version = nextVersion(previous, builtAt);
    EdgeRouteTableDto table =
        new EdgeRouteTableDto(
            edge, version, builtAt.toString(), content.applications(), content.withdrawn());
    if (row == null) {
      row = new PdEdgeRouteTable();
      row.edge = edge;
      row.version = version;
      row.contentHash = hash;
      row.body = json(table);
      row.builtAt = builtAt;
      row.persist();
    } else {
      row.version = version;
      row.contentHash = hash;
      row.body = json(table);
      row.builtAt = builtAt;
    }
    LOG.infof(
        "route table %s %s -> %d (%d applications, %d withdrawn)",
        edge,
        previous == null ? "0" : previous.toString(),
        version,
        content.applications().size(),
        content.withdrawn().size());
    return true;
  }

  private Map<String, String> environmentNames() {
    Map<String, String> names = new HashMap<>();
    for (PdEnvironment environment : environments.list()) {
      names.put(environment.id, environment.name);
    }
    return names;
  }

  /**
   * Both tables' contents from the labels — static, so every rule is asserted without a boot.
   *
   * <p><b>A direct-ingress host goes to the first claimant by application name</b> (qits-3560).
   * When two or more private {@code ingress: direct} applications of one environment declare the
   * same host and are linked by {@code takes_host_from}, the private table lists the host for the
   * first by application name only; the others are listed without a host. This is the rule qits-dns
   * answers such a name by, so the table and the DNS answer name the same owner. The second claimant
   * owns the name from the first rebuild after the first stops declaring it. Claimants that are not
   * all direct and linked keep their hosts; {@link #clash} refuses such a deployment.
   *
   * @param environmentNames environment id → name, which the {@code environment} label does not
   *     carry; a service whose id is unknown falls back to its own name minus {@code -<app>}
   */
  public static Map<String, Content> contentsOf(
      List<DeploymentDriver.LabelledService> services, Map<String, String> environmentNames) {
    Map<String, EdgeRouteTableDto.Application> publicApps = new LinkedHashMap<>();
    Map<String, EdgeRouteTableDto.Application> privateApps = new LinkedHashMap<>();
    Map<String, EdgeRouteTableDto.Withdrawn> withdrawn = new LinkedHashMap<>();
    Set<String> direct = new HashSet<>();
    Map<String, String> links = new HashMap<>();
    for (DeploymentDriver.LabelledService service : ordered(services, environmentNames)) {
      String app = service.label(DeploymentDriver.APP_NAME_LABEL);
      if (isEdgeApplication(app)) {
        continue;
      }
      List<String> routes = split(service.label(DeploymentDriver.ROUTES_LABEL));
      if (routes.isEmpty()) {
        continue;
      }
      String exposure = service.label(DeploymentDriver.EXPOSURE_LABEL);
      if (!PUBLIC.equals(exposure) && !PRIVATE.equals(exposure)) {
        // Not placed yet (the backfill has not reached it) or a value nobody wrote: no table can
        // say which edge serves it, so neither does.
        LOG.debugf("%s carries no usable exposure label (%s); it is in no route table", service.service(), exposure);
        continue;
      }
      String environment = environmentOf(service, app, environmentNames);
      if (environment == null) {
        LOG.debugf("%s names no environment this component knows; it is in no route table", service.service());
        continue;
      }
      String key = environment + "\n" + app;
      if (publicApps.containsKey(key) || privateApps.containsKey(key)) {
        continue;
      }
      List<String> hosts = split(service.label(DeploymentDriver.HOSTS_LABEL));
      String host = hosts.isEmpty() ? null : hosts.get(0);
      int port = port(service.label(DeploymentDriver.UPSTREAM_PORT_LABEL));
      String upstreamHost = PdNetworks.alias(environment, app);
      List<EdgeRouteTableDto.Endpoint> endpoints = new ArrayList<>();
      for (String route : routes) {
        endpoints.add(new EdgeRouteTableDto.Endpoint(route, upstreamHost, port));
      }
      EdgeRouteTableDto.Application application =
          new EdgeRouteTableDto.Application(
              environment,
              app,
              exposure,
              host,
              service.label(DeploymentDriver.API_DOCS_LABEL),
              endpoints,
              navigation(service));
      if (PUBLIC.equals(exposure)) {
        publicApps.put(key, application);
      } else {
        privateApps.put(key, application);
        if (isDirect(service)) {
          direct.add(key);
          String takesHostFrom = service.label(DeploymentDriver.TAKES_HOST_FROM_LABEL);
          if (takesHostFrom != null && !takesHostFrom.isBlank()) {
            links.put(key, takesHostFrom.strip());
          }
        }
        withdrawn.put(key, new EdgeRouteTableDto.Withdrawn(environment, app, host, exposure));
      }
    }
    firstDirectClaimantKeepsTheHost(privateApps, direct, links);
    Map<String, Content> contents = new LinkedHashMap<>();
    contents.put(PUBLIC, new Content(sorted(publicApps), sortedWithdrawn(withdrawn)));
    contents.put(PRIVATE, new Content(sorted(privateApps), List.of()));
    return contents;
  }

  /**
   * {@code services} by name, so two services of one application (a seed-stack twin, a rename in
   * flight) settle the same way every time: the one whose name is the wire alias first, else the
   * first by name.
   */
  private static List<DeploymentDriver.LabelledService> ordered(
      List<DeploymentDriver.LabelledService> services, Map<String, String> environmentNames) {
    List<DeploymentDriver.LabelledService> ordered = new ArrayList<>(services);
    ordered.sort(Comparator.comparing(DeploymentDriver.LabelledService::service));
    List<DeploymentDriver.LabelledService> byAlias = new ArrayList<>();
    List<DeploymentDriver.LabelledService> others = new ArrayList<>();
    for (DeploymentDriver.LabelledService service : ordered) {
      String app = service.label(DeploymentDriver.APP_NAME_LABEL);
      String environment = environmentOf(service, app, environmentNames);
      if (app != null
          && environment != null
          && PdNetworks.alias(environment, app).equals(service.service())) {
        byAlias.add(service);
      } else {
        others.add(service);
      }
    }
    List<DeploymentDriver.LabelledService> candidates = new ArrayList<>(byAlias);
    candidates.addAll(others);
    return candidates;
  }

  /**
   * Whether qits-dns answers this private service's host with the service's own address:
   * {@code ingress: direct} and no {@code public_name}, which qits-dns sends to the edge.
   */
  private static boolean isDirect(DeploymentDriver.LabelledService service) {
    return "direct".equalsIgnoreCase(service.label(DeploymentDriver.INGRESS_LABEL))
        && !"true".equalsIgnoreCase(service.label(DeploymentDriver.PUBLIC_NAME_LABEL));
  }

  /**
   * The host rule of {@link #contentsOf} (qits-3560). {@code privateApps} is keyed {@code
   * environment\napplication}; {@code direct} holds the keys of the direct-ingress ones, {@code links}
   * their {@code takes_host_from}. Where every claimant of one environment's host is direct and
   * linked, all but the first by application name lose the host in the table. The order is {@link String#compareTo}, as qits-dns sorts.
   */
  private static void firstDirectClaimantKeepsTheHost(
      Map<String, EdgeRouteTableDto.Application> privateApps,
      Set<String> direct,
      Map<String, String> links) {
    Map<String, List<String>> claimants = new HashMap<>();
    for (Map.Entry<String, EdgeRouteTableDto.Application> entry : privateApps.entrySet()) {
      EdgeRouteTableDto.Application application = entry.getValue();
      if (application.browserHost() != null) {
        String host = application.browserHost().toLowerCase(Locale.ROOT);
        claimants
            .computeIfAbsent(application.environment() + "\n" + host, ignored -> new ArrayList<>())
            .add(entry.getKey());
      }
    }
    for (List<String> keys : claimants.values()) {
      if (keys.size() < 2 || !direct.containsAll(keys) || !everyOneLinked(keys, privateApps, links)) {
        continue;
      }
      keys.sort(Comparator.comparing(key -> privateApps.get(key).application()));
      EdgeRouteTableDto.Application first = privateApps.get(keys.get(0));
      for (String key : keys.subList(1, keys.size())) {
        EdgeRouteTableDto.Application later = privateApps.get(key);
        LOG.debugf(
            "%s %s also declares the host `%s`; %s is first by name and keeps it",
            later.environment(), later.application(), later.browserHost(), first.application());
        privateApps.put(
            key,
            new EdgeRouteTableDto.Application(
                later.environment(),
                later.application(),
                later.exposure(),
                null,
                later.apiDocsPath(),
                later.endpoints(),
                later.navigation()));
      }
    }
  }

  /**
   * Whether each claimant of one host names another of them in {@code takes_host_from}, or is named
   * by one, and the host is not {@link #NEVER_SHARED_HOST} (qits-3560).
   */
  private static boolean everyOneLinked(
      List<String> keys,
      Map<String, EdgeRouteTableDto.Application> privateApps,
      Map<String, String> links) {
    Set<String> names = new HashSet<>();
    for (String key : keys) {
      names.add(privateApps.get(key).application());
    }
    String host = privateApps.get(keys.get(0)).browserHost().toLowerCase(Locale.ROOT);
    if (NEVER_SHARED_HOST.equals(host)) {
      return false;
    }
    for (String key : keys) {
      String name = privateApps.get(key).application();
      boolean namesOne = links.containsKey(key) && names.contains(links.get(key));
      boolean namedByOne = false;
      for (String other : keys) {
        namedByOne |= name.equals(links.get(other));
      }
      if (!namesOne && !namedByOne) {
        return false;
      }
    }
    return true;
  }

  private static String environmentOf(
      DeploymentDriver.LabelledService service, String app, Map<String, String> environmentNames) {
    String id = service.label(DeploymentDriver.ENVIRONMENT_LABEL);
    String name = id == null ? null : environmentNames.get(id);
    if (name != null) {
      return name;
    }
    String suffix = "-" + app;
    if (app != null && service.service().endsWith(suffix) && service.service().length() > suffix.length()) {
      return service.service().substring(0, service.service().length() - suffix.length());
    }
    return null;
  }

  private static List<EdgeRouteTableDto.Navigation> navigation(DeploymentDriver.LabelledService service) {
    String label = service.label(DeploymentDriver.NAVIGATION_LABEL);
    List<NavigationEntry> entries;
    try {
      entries = DeploymentSpecParser.parseEntries(label);
    } catch (RuntimeException unreadable) {
      LOG.warnf(
          "%s carries a navigation label this component did not write (%s): %s; it is routed without"
              + " navigation",
          service.service(), label, unreadable.getMessage());
      return List.of();
    }
    return entries.stream()
        .map(e -> new EdgeRouteTableDto.Navigation(e.slot(), e.label(), e.position(), e.subpath()))
        .toList();
  }

  private static List<EdgeRouteTableDto.Application> sorted(
      Map<String, EdgeRouteTableDto.Application> applications) {
    return applications.values().stream()
        .sorted(
            Comparator.comparing(EdgeRouteTableDto.Application::environment)
                .thenComparing(EdgeRouteTableDto.Application::application))
        .toList();
  }

  private static List<EdgeRouteTableDto.Withdrawn> sortedWithdrawn(
      Map<String, EdgeRouteTableDto.Withdrawn> withdrawn) {
    return withdrawn.values().stream()
        .sorted(
            Comparator.comparing(EdgeRouteTableDto.Withdrawn::environment)
                .thenComparing(EdgeRouteTableDto.Withdrawn::application))
        .toList();
  }

  private static List<String> split(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    return Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
  }

  private static int port(String value) {
    if (value == null) {
      return DeploymentDriver.DEFAULT_UPSTREAM_PORT;
    }
    try {
      int port = Integer.parseInt(value.strip());
      return port > 0 && port <= 65535 ? port : DeploymentDriver.DEFAULT_UPSTREAM_PORT;
    } catch (NumberFormatException e) {
      return DeploymentDriver.DEFAULT_UPSTREAM_PORT;
    }
  }

  static String hash(Content content) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(JSON.writeValueAsString(content).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (JsonProcessingException | NoSuchAlgorithmException e) {
      throw new IllegalStateException("could not hash the route table", e);
    }
  }
}
