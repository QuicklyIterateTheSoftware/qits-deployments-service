package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jboss.logging.Logger;

/**
 * <b>{@code certificate_reload: restart}</b> (qits-3258, task G2.1): a {@code tls: wildcard}
 * service that cannot swap a certificate in memory is redeployed by the deployer, which hands it
 * the new one. No person is involved.
 *
 * <p>The services are found by their labels ({@link DeploymentDriver#CERTIFICATE_RELOAD_LABEL},
 * {@link DeploymentDriver#CERTIFICATE_SERIAL_LABEL}, {@link DeploymentDriver#SERVED_HOSTS_LABEL}),
 * written by their last deployment, so nothing here is lost when this process restarts.
 *
 * <ul>
 *   <li><b>{@code CertificateIssued}</b>: a service is redeployed when the new certificate covers
 *       one of its served names that the certificate it holds does not (the SAN rule). The held
 *       names are the new names without {@code addedNames} and with {@code removedNames} when the
 *       service holds {@code previousSerial}; a service on another serial, or on none, compares
 *       with no names, so any covered name redeploys it.
 *   <li><b>{@code CertificateExpiring}</b>: every service whose serial is the expiring one is
 *       redeployed while a newer one is current. The event names one holder, but this deployer
 *       fetches for all its restart services under its own principal, so the serial decides.
 * </ul>
 *
 * <p>One redeploy per service and target serial: a second event for the same pair within {@link
 * #DEDUPE} queues nothing. A redeploy that cannot be queued is a WARN; the next event or the daily
 * {@code CertificateExpiring} tries again. Never throws.
 */
@ApplicationScoped
public class CertificateRollout {

  private static final Logger LOG = Logger.getLogger(CertificateRollout.class);

  /** How long one queued redeploy stands for its service and serial. */
  static final Duration DEDUPE = Duration.ofMinutes(30);

  /** {@code CertificateIssued}, as read off the bus (a local copy of qits-certificates' E1). */
  public record Issued(
      String serial,
      String previousSerial,
      List<String> names,
      List<String> addedNames,
      List<String> removedNames,
      Boolean staging) {
    public Issued {
      names = names == null ? List.of() : List.copyOf(names);
      addedNames = addedNames == null ? List.of() : List.copyOf(addedNames);
      removedNames = removedNames == null ? List.of() : List.copyOf(removedNames);
    }
  }

  /** {@code CertificateExpiring} (E2): {@code serial} expires, {@code currentSerial} is current. */
  public record Expiring(String holder, String serial, String currentSerial) {}

  /** One restart service, as its labels say. */
  /**
   * One service a certificate may be rolled out to.
   *
   * @param pinned its certificate mount holds one generation (a {@code tls: wildcard} service while
   *     {@code qits.deployments.tls.volume-subpath} is set): only a new task sees a new certificate
   */
  record Target(
      String service,
      String application,
      String environmentId,
      String serial,
      List<String> hosts,
      boolean restart,
      boolean pinned) {}

  /** How a redeploy is queued: {@link DatabaseMoves#queueRedeployOfLive}; swapped by the suite. */
  interface Queue {
    String redeploy(String application, PdEnvironment tier, String description);
  }

  @Inject DeploymentDriver driver;
  @Inject EnvironmentService environments;
  @Inject DatabaseMoves databaseMoves;

  /**
   * The mounted directory of the certificate volume. docker resolves the {@code current} symlink
   * when a task starts, so while one is set every {@code tls: wildcard} service holds the
   * generation it started with, and each new serial redeploys it (qits-3260 review).
   */
  @org.eclipse.microprofile.config.inject.ConfigProperty(
      name = "qits.deployments.tls.volume-subpath")
  Optional<String> tlsVolumeSubpath = Optional.of("current");

  volatile Queue queue;

  Clock clock = Clock.systemUTC();

  private final Map<String, Instant> queued = new ConcurrentHashMap<>();

  /** Tests: where redeploys go, through a method because the bean is reached through a proxy. */
  void useQueue(Queue queue) {
    this.queue = queue;
  }

  /** Tests: whether the certificate mount pins a generation. */
  void usePinnedMounts(boolean pinned) {
    this.tlsVolumeSubpath = pinned ? Optional.of("current") : Optional.empty();
  }

  /** Tests: the clock the dedupe window reads. */
  void useClock(Clock clock) {
    this.clock = clock;
  }

  /** A new certificate: redeploy the restart services it newly covers a name of. */
  public void issued(Issued event) {
    if (event == null || blank(event.serial()) || Boolean.TRUE.equals(event.staging())) {
      return;
    }
    Set<String> previous = new HashSet<>(event.names());
    event.addedNames().forEach(previous::remove);
    previous.addAll(event.removedNames());
    for (Target target : targets()) {
      if (Serials.same(event.serial(), target.serial())) {
        continue;
      }
      if (target.pinned()) {
        redeploy(
            target,
            event.serial(),
            "The certificate " + event.serial() + " is new and " + target.application()
                + "'s mount holds one generation");
        continue;
      }
      Set<String> held =
          Serials.same(event.previousSerial(), target.serial()) ? previous : Set.of();
      String newlyCovered =
          target.hosts().stream()
              .filter(host -> PublicCertificates.covers(event.names(), host))
              .filter(host -> !PublicCertificates.covers(held, host))
              .findFirst()
              .orElse(null);
      if (newlyCovered == null) {
        LOG.debugf(
            "%s's certificate already covers every name it serves; %s changes nothing for it",
            target.application(), event.serial());
        continue;
      }
      redeploy(
          target,
          event.serial(),
          "The certificate " + event.serial() + " covers " + newlyCovered);
    }
  }

  /** A held certificate expires: redeploy the restart services that hold it. */
  public void expiring(Expiring event) {
    if (event == null
        || blank(event.serial())
        || blank(event.currentSerial())
        || Serials.same(event.serial(), event.currentSerial())) {
      return;
    }
    for (Target target : targets()) {
      if (Serials.same(event.serial(), target.serial())) {
        redeploy(
            target,
            event.currentSerial(),
            "The certificate " + event.serial() + " expires; " + event.currentSerial() + " is current");
      }
    }
  }

  private void redeploy(Target target, String serial, String why) {
    String key = target.environmentId() + "|" + target.application() + "|" + Serials.canonical(serial);
    Instant now = clock.instant();
    Instant before = queued.get(key);
    if (before != null && now.isBefore(before.plus(DEDUPE))) {
      LOG.debugf("%s: a redeploy for %s is queued already", target.application(), serial);
      return;
    }
    try {
      PdEnvironment tier =
          QuarkusTransaction.requiringNew().call(() -> environments.require(target.environmentId()));
      Queue through = queue == null ? databaseMoves::queueRedeployOfLive : queue;
      String version = through.redeploy(target.application(), tier, why);
      queued.put(key, now);
      LOG.infof(
          "%s: %s@%s in %s is redeployed with the new certificate (certificate_reload: restart)",
          why, target.application(), version, tier.name);
    } catch (RuntimeException e) {
      LOG.warnf(
          "%s, but %s could not be redeployed: %s; the next certificate event tries again",
          why, target.application(), e.getMessage());
    }
  }

  /** Every live service labelled {@code certificate_reload: restart}. */
  List<Target> targets() {
    Optional<List<DeploymentDriver.LabelledService>> services;
    try {
      services = driver.labelledServices();
    } catch (RuntimeException e) {
      LOG.warnf("Could not list the services to roll a certificate out to: %s", e.getMessage());
      return List.of();
    }
    if (services.isEmpty()) {
      LOG.warn("The runtime could not list its services; no certificate is rolled out now");
      return List.of();
    }
    List<Target> targets = new ArrayList<>();
    boolean pins = tlsVolumeSubpath != null && tlsVolumeSubpath.filter(v -> !v.isBlank()).isPresent();
    for (DeploymentDriver.LabelledService service : services.get()) {
      boolean restart = "restart".equals(service.label(DeploymentDriver.CERTIFICATE_RELOAD_LABEL));
      boolean pinned = pins && "wildcard".equals(service.label(DeploymentDriver.TLS_LABEL));
      if (!restart && !pinned) {
        continue;
      }
      String application = service.label(DeploymentDriver.APP_NAME_LABEL);
      String environment = service.label(DeploymentDriver.ENVIRONMENT_LABEL);
      if (blank(application) || blank(environment)) {
        continue;
      }
      String hosts = service.label(DeploymentDriver.SERVED_HOSTS_LABEL);
      targets.add(
          new Target(
              service.service(),
              application,
              environment,
              service.label(DeploymentDriver.CERTIFICATE_SERIAL_LABEL),
              blank(hosts)
                  ? List.of()
                  : Arrays.stream(hosts.split(",")).map(String::strip).filter(h -> !h.isEmpty()).toList(),
              restart,
              pinned));
    }
    return targets;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  /** Serial text compared as qits-certificates does: hex, any case, leading zeros ignored. */
  static final class Serials {
    private Serials() {}

    static String canonical(String serial) {
      if (serial == null) {
        return null;
      }
      String value = serial.strip().toLowerCase(java.util.Locale.ROOT).replace(":", "");
      int start = 0;
      while (start < value.length() - 1 && value.charAt(start) == '0') {
        start++;
      }
      return value.substring(start);
    }

    static boolean same(String a, String b) {
      return a != null && b != null && canonical(a).equals(canonical(b));
    }
  }
}
