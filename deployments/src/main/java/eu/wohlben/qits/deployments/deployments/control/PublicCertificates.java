package eu.wohlben.qits.deployments.deployments.control;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The public certificate a {@code tls: wildcard} service is handed at each deployment (qits-3258,
 * task G2.1), and the names it serves.
 *
 * <ul>
 *   <li>{@link #binding} fetches the certificate from qits-certificates ({@link
 *       PublicCertificateSource}) and returns it as the resource {@code certificate}: {@code
 *       QITS_RESOURCE_CERTIFICATE_PEM}, {@code _KEY} and {@code _SERIAL}. A fetch that fails is one
 *       WARN and no binding: a deployment never waits for or fails on the certificate. An update
 *       then keeps the values the service already carries, as every {@code QITS_RESOURCE_*}.
 *   <li>{@link #servedHosts} composes the full names from the same {@code host:} the route tables
 *       carry: {@code <host>.<project>.<domain>}, and {@code <project>.<domain>} for {@code host:
 *       landing}. For a project other than {@code qits} the environment form {@code
 *       <host>.<env>.<project>.<domain>} is listed too: this component does not know whether that
 *       project has environments, and a name too many only means one reload too many.
 * </ul>
 */
@ApplicationScoped
public class PublicCertificates {

  private static final Logger LOG = Logger.getLogger(PublicCertificates.class);

  /** The project every platform service belongs to, and the answer when none is recorded. */
  static final String PLATFORM_PROJECT = "qits";

  /** The reserved host label that means the project's own door. */
  static final String LANDING = "landing";

  @Inject PublicCertificateSource source;

  @Inject ProjectSlugs projectSlugs;

  @ConfigProperty(name = "qits.deployments.platform-domain")
  Optional<String> platformDomain;

  /** The certificate as a resource binding, or empty when it cannot be fetched. Never throws. */
  public Optional<DeploymentDriver.ResourceBinding> binding(String applicationName) {
    return held(applicationName)
        .map(held -> DeploymentDriver.ResourceBinding.certificate(held.chainPem(), held.keyPem(), held.serial()));
  }

  /** The certificate qits-certificates holds, or empty with one WARN. Never throws. */
  public Optional<PublicCertificateSource.Held> held(String forApplication) {
    try {
      PublicCertificateSource.Held held = source.fetch();
      if (held == null
          || blank(held.serial())
          || blank(held.chainPem())
          || blank(held.keyPem())) {
        LOG.warnf(
            "qits-certificates answered no whole certificate for %s; it is deployed without one"
                + " and fetches it itself",
            forApplication);
        return Optional.empty();
      }
      return Optional.of(held);
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not fetch the public certificate for %s; it is deployed without a new one and"
              + " keeps what it carries: %s",
          forApplication, e.getMessage());
      return Optional.empty();
    }
  }

  /** The full names {@code applicationName} serves at {@code hostLabel}; empty without either. */
  public List<String> servedHosts(String applicationName, String environmentName, String hostLabel) {
    String domain = platformDomain.map(String::strip).orElse("");
    if (blank(hostLabel) || domain.isEmpty()) {
      return List.of();
    }
    String project = null;
    try {
      project = projectSlugs.ofApplication(applicationName);
    } catch (RuntimeException e) {
      LOG.debugf(e, "No project for %s; its names are the platform's", applicationName);
    }
    return compose(hostLabel.strip(), environmentName, blank(project) ? PLATFORM_PROJECT : project, domain);
  }

  static List<String> compose(String host, String environment, String project, String domain) {
    List<String> names = new ArrayList<>();
    String tail = project + "." + domain;
    names.add(LANDING.equals(host) ? tail : host + "." + tail);
    if (!PLATFORM_PROJECT.equals(project) && !blank(environment)) {
      String envTail = environment + "." + tail;
      names.add(LANDING.equals(host) ? envTail : host + "." + envTail);
    }
    return List.copyOf(names);
  }

  /**
   * Whether {@code names} cover {@code host}: an equal name, or a {@code *.} wildcard whose rest
   * equals the host without its first label (one label only, as TLS matches). Case does not
   * matter.
   */
  public static boolean covers(Collection<String> names, String host) {
    if (names == null || blank(host)) {
      return false;
    }
    String wanted = host.strip().toLowerCase(Locale.ROOT);
    int dot = wanted.indexOf('.');
    String parent = dot < 0 ? null : wanted.substring(dot + 1);
    for (String name : names) {
      if (name == null) {
        continue;
      }
      String candidate = name.strip().toLowerCase(Locale.ROOT);
      if (candidate.equals(wanted)) {
        return true;
      }
      if (candidate.startsWith("*.") && parent != null && candidate.substring(2).equals(parent)) {
        return true;
      }
    }
    return false;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
