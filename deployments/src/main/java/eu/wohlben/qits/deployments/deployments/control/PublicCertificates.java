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
 *   <li>{@link #fetch} fetches the certificate from qits-certificates ({@link
 *       PublicCertificateSource}) and returns it, or why it could not. What a deployment does
 *       without one is {@code DeployService}'s decision (qits-3261).
 *   <li>{@link #servedHosts} composes the full names from the same {@code host:} labels the host rule
 *       reads: {@code <host>.<project>.<domain>}, and {@code <project>.<domain>} for {@code host:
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

  @Inject DeploymentDriver driver;

  /**
   * The application that serves the certificate (qits-3261, qits-3708) — {@code
   * qits-certificates-goservice} shipped. Its own deployment never needs a fetch from itself: see
   * {@link #forDeploy}.
   */
  @ConfigProperty(
      name = "qits.deployments.certificates.application",
      defaultValue = "qits-certificates-goservice")
  String certificatesApplication = "qits-certificates-goservice";

  @ConfigProperty(name = "qits.deployments.platform-domain")
  Optional<String> platformDomain;

  /**
   * One fetch: the certificate, or why there is none. Exactly one of the two is set.
   *
   * @param held the whole certificate qits-certificates answered
   * @param failure why it could not be fetched; never carries the key
   */
  public record Fetched(PublicCertificateSource.Held held, String failure) {

    /** The certificate as a resource binding, or null without one. */
    public DeploymentDriver.ResourceBinding binding() {
      return held == null
          ? null
          : DeploymentDriver.ResourceBinding.certificate(held.chainPem(), held.keyPem(), held.serial());
    }
  }

  /** The certificate qits-certificates holds now, or why not, with one WARN. Never throws. */
  public Fetched fetch(String forApplication) {
    try {
      PublicCertificateSource.Held held = source.fetch();
      if (held == null
          || blank(held.serial())
          || blank(held.chainPem())
          || blank(held.keyPem())) {
        LOG.warnf("qits-certificates answered no whole certificate for %s", forApplication);
        return new Fetched(null, "qits-certificates answered no whole certificate");
      }
      return new Fetched(held, null);
    } catch (RuntimeException e) {
      LOG.warnf("Could not fetch the public certificate for %s: %s", forApplication, e.getMessage());
      return new Fetched(null, String.valueOf(e.getMessage()));
    }
  }

  /**
   * What one deployment hands a {@code tls: wildcard} service: a certificate binding, none, or a
   * refusal. At most one of the two is set; both null hands no certificate.
   */
  public record Choice(DeploymentDriver.ResourceBinding binding, String failure) {

    static final Choice NONE = new Choice(null, null);
  }

  /**
   * The certificate a deployment of {@code application}, served as {@code service}, hands
   * (qits-3261). There is no volume to fall back on any more:
   *
   * <ol>
   *   <li>qits-certificates answers: its certificate.
   *   <li>It does not, and this IS qits-certificates: the certificate its live service holds,
   *       whose swarm secrets exist because the service uses them, else none. A broken or stopped
   *       qits-certificates can always be deployed again.
   *   <li>It does not, and no live service holds a certificate yet: none, with a WARN. That is a
   *       cold boot, where services deploy before qits-certificates holds one. Each such service
   *       is labelled {@code tls=wildcard} with no serial, so {@code CertificateRollout} redeploys
   *       it with the first certificate issued.
   *   <li>Otherwise the deployment fails with the reason, and the live service keeps running.
   * </ol>
   */
  public Choice forDeploy(String application, String service) {
    Fetched fetched = fetch(application);
    if (fetched.held() != null) {
      return new Choice(fetched.binding(), null);
    }
    Optional<List<DeploymentDriver.LabelledService>> live = live();
    if (isCertificatesApplication(application)) {
      return keepHeld(application, service, live, fetched.failure());
    }
    if (live.isPresent() && live.get().stream().noneMatch(PublicCertificates::holdsCertificate)) {
      LOG.warnf(
          "%s is deployed without a certificate: no service holds one yet, and qits-certificates"
              + " answered: %s. It is redeployed with the first certificate issued",
          application, fetched.failure());
      return Choice.NONE;
    }
    return new Choice(
        null,
        "[certificate unavailable: "
            + application
            + " declares `tls: wildcard` and qits-certificates gave no certificate ("
            + fetched.failure()
            + "); nothing was changed, the running service keeps its certificate]");
  }

  /**
   * The certificate a restore hands: a fetched one, else the one the live service holds, else
   * none. A restore puts back what served before and never fails on the certificate.
   */
  public Choice forRestore(String application, String service) {
    Fetched fetched = fetch(application);
    if (fetched.held() != null) {
      return new Choice(fetched.binding(), null);
    }
    return keepHeld(application, service, live(), fetched.failure());
  }

  private Choice keepHeld(
      String application,
      String service,
      Optional<List<DeploymentDriver.LabelledService>> live,
      String why) {
    String serial = live.flatMap(services -> heldSerial(services, service)).orElse(null);
    if (serial != null) {
      LOG.warnf(
          "%s keeps the certificate %s it holds: qits-certificates answered: %s",
          application, serial, why);
      return new Choice(DeploymentDriver.ResourceBinding.heldCertificate(serial), null);
    }
    LOG.warnf(
        "%s is deployed without a certificate: it holds none, and qits-certificates answered: %s",
        application, why);
    return Choice.NONE;
  }

  /** Whether {@code application} is the one that serves the certificate. */
  boolean isCertificatesApplication(String application) {
    return application != null
        && certificatesApplication != null
        && application.equals(certificatesApplication.strip());
  }

  private Optional<List<DeploymentDriver.LabelledService>> live() {
    try {
      Optional<List<DeploymentDriver.LabelledService>> read = driver.labelledServices();
      return read == null ? Optional.empty() : read;
    } catch (RuntimeException e) {
      LOG.debugf(e, "Could not list the services");
      return Optional.empty();
    }
  }

  private static boolean holdsCertificate(DeploymentDriver.LabelledService service) {
    return service.label(DeploymentDriver.CERTIFICATE_SERIAL_LABEL) != null;
  }

  /** The serial label of the service named {@code service}, if it carries one. */
  static Optional<String> heldSerial(
      List<DeploymentDriver.LabelledService> services, String service) {
    return services.stream()
        .filter(candidate -> candidate.service().equals(service))
        .map(candidate -> candidate.label(DeploymentDriver.CERTIFICATE_SERIAL_LABEL))
        .filter(serial -> serial != null)
        .findFirst();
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
