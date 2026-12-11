package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.control.PdNetworks;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * <b>Which application holds which host</b> (qits-3261, qits-3560), read off the services' own
 * labels before each apply. qits-dns answers one name per host and environment, so a deployment
 * that would add a second claim of a host, claim an environment's name or another application's
 * platform name is refused before anything stops. See {@link #clash}.
 *
 * <p>The input is the runtime's, never {@code pd_deployment}: one {@link
 * DeploymentDriver#labelledServices()} per check. A read that fails checks nothing.
 */
@ApplicationScoped
public class HostClaims {

  private static final Logger LOG = Logger.getLogger(HostClaims.class);

  @Inject DeploymentDriver driver;

  @Inject EnvironmentService environments;

  /**
   * What a deployment is about to put on the runtime, as far as the host rule cares (qits-3186): the
   * service it applies to (its wire alias, which is the swarm service's name), its place, its
   * exposure and routing labels, its access shape (null: no ingress, no public name), and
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
   * The platform labels qits-dns composes for every tier, and the one application each belongs to.
   */
  static final Map<String, String> PLATFORM_LABELS =
      Map.of("registry", "qits-artifacts", "idp", "qits-idp");

  /**
   * Why {@code deploying} must not be applied, or null (qits-3261): a host is claimed by one
   * application per environment, since qits-dns answers every one of them; a host is no
   * environment name, which would hide that environment's door; and a platform label ({@link
   * #PLATFORM_LABELS}) is only its own application's. One exception (qits-3560): two private
   * {@code ingress: direct} claims of one host are allowed when they are linked, one naming the
   * other in {@code takes_host_from}; qits-dns answers the first by application name. A linked
   * direct claim of a platform label is allowed too, while its owner claims it beside. Never for
   * {@code idp}. A path is unique within its application
   * only (qits-3133), which the spec parser checks. Only a problem this deployment ADDS refuses:
   * one already there without it is someone else's, and is a WARN. Null too when the runtime
   * cannot be read.
   */
  public String clash(Deploying deploying) {
    String application = deploying.applicationName();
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

  /** The host no arbitrary link may share (qits-3560); only qits-idp-goservice may take it from qits-idp (qits-3710). */
  static final String NEVER_SHARED_HOST = "idp";
  static final String IDP_GOSERVICE = "qits-idp-goservice";

  /**
   * Whether two claims of one host may stand side by side (qits-3560, qits-3710): both direct,
   * one naming the other in {@code takes_host_from}, and for {@code idp} only the
   * {@code qits-idp} -> {@code qits-idp-goservice} transition.
   */
  static boolean linked(HostClaim a, HostClaim b, String host) {
    if (!a.direct() || !b.direct()) {
      return false;
    }
    if (NEVER_SHARED_HOST.equals(host)) {
      boolean pair =
          ("qits-idp".equals(a.application()) && IDP_GOSERVICE.equals(b.application()))
              || ("qits-idp".equals(b.application()) && IDP_GOSERVICE.equals(a.application()));
      if (!pair) {
        return false;
      }
    }
    return a.application().equals(b.takesHostFrom()) || b.application().equals(a.takesHostFrom());
  }

  /**
   * Every host the services claim, one per (environment, application), twins settled by {@link
   * #ordered}. A {@code public_name} host needs no route (qits-3523, qits-public), and qits-dns
   * still answers it, so it is still one application's. A service whose environment is unknown
   * claims nothing.
   */
  static List<HostClaim> hostClaims(
      List<DeploymentDriver.LabelledService> services, Map<String, String> environmentNames) {
    Map<String, HostClaim> claims = new LinkedHashMap<>();
    for (DeploymentDriver.LabelledService service : ordered(services, environmentNames)) {
      String app = service.label(DeploymentDriver.APP_NAME_LABEL);
      if (app == null) {
        continue;
      }
      List<String> hosts = split(service.label(DeploymentDriver.HOSTS_LABEL));
      String environment = environmentOf(service, app, environmentNames);
      if (hosts.isEmpty() || environment == null) {
        continue;
      }
      boolean direct =
          DeploymentDriver.Exposure.PRIVATE.wire().equals(service.label(DeploymentDriver.EXPOSURE_LABEL)) && isDirect(service);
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
      boolean isPlatformOwner =
          owner != null
              && (owner.equals(name) || ("idp".equals(host) && IDP_GOSERVICE.equals(name)));
      // A linked direct claim beside the label's owner (qits-3560): qits-dns answers the owner first.
      HostClaim ownerClaim =
          owner == null ? null : byApplication.get(app.environment() + "\n" + host + "\n" + owner);
      boolean besideOwner = ownerClaim != null && linked(app, ownerClaim, host);
      if (ours && owner != null && !isPlatformOwner && !besideOwner) {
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

  /** The labels the apply writes on the service, as {@link #hostClaims} reads them. */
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

  private Map<String, String> environmentNames() {
    Map<String, String> names = new HashMap<>();
    for (PdEnvironment environment : environments.list()) {
      names.put(environment.id, environment.name);
    }
    return names;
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
   * {@code ingress: direct} and no {@code public_name}.
   */
  private static boolean isDirect(DeploymentDriver.LabelledService service) {
    return "direct".equalsIgnoreCase(service.label(DeploymentDriver.INGRESS_LABEL))
        && !"true".equalsIgnoreCase(service.label(DeploymentDriver.PUBLIC_NAME_LABEL));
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

  private static List<String> split(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    return Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
  }
}
