package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.dto.PublicClaimTableDto;
import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>The {@code public_name} service is redeployed when what it was handed is out of date</b>
 * (qits-3523). qits-public is {@code exposure: isolated}: it can fetch nothing, so it is handed its
 * environment's claim table ({@link DeploymentDriver#PUBLIC_CLAIM_TABLE_VARIABLE}) and the
 * trust-anchor bundle as variables, and its labels say which ({@link
 * DeploymentDriver#PUBLIC_CLAIMS_LABEL}, {@link DeploymentDriver#TRUST_ANCHORS_LABEL}).
 *
 * <p>Every {@link #INTERVAL_KEY}, {@link #check} compares those labels with the table in force and
 * the bundle held, and queues a redeploy of the live version when either differs. A label that is
 * missing differs; a bundle not held yet changes nothing. One redeploy per service and pair of
 * digests within {@link CertificateRollout#DEDUPE}, as {@link CertificateRollout} does. Never
 * throws.
 */
@ApplicationScoped
public class PublicNameRollout {

  private static final Logger LOG = Logger.getLogger(PublicNameRollout.class);

  static final String INTERVAL_KEY = "qits.deployments.public-name-rollout.interval";

  /** One service to compare, as its labels say. */
  record Target(
      String application, String environmentId, String claimsDigest, String anchorsDigest) {}

  @Inject DeploymentDriver driver;
  @Inject EnvironmentService environments;
  @Inject PublicClaimTables tables;
  @Inject DatabaseMoves databaseMoves;

  @ConfigProperty(name = INTERVAL_KEY, defaultValue = "PT1M")
  Duration interval;

  volatile CertificateRollout.Queue queue;

  Clock clock = Clock.systemUTC();

  private final Map<String, Instant> queued = new ConcurrentHashMap<>();

  private ScheduledExecutorService scheduler;

  /** Tests: where redeploys go. */
  void useQueue(CertificateRollout.Queue queue) {
    this.queue = queue;
  }

  /** Tests: the clock the dedupe window reads. */
  void useClock(Clock clock) {
    this.clock = clock;
  }

  void start(@Observes StartupEvent event) {
    long every = Math.max(1, interval.toSeconds());
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "public-name-rollout");
              thread.setDaemon(true);
              return thread;
            });
    scheduler.scheduleWithFixedDelay(this::check, every, every, TimeUnit.SECONDS);
  }

  void stop(@Observes ShutdownEvent event) {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  /** Compares every live {@code public_name} service; queues a redeploy for each out of date. */
  public void check() {
    try {
      List<Target> targets = targets();
      if (targets.isEmpty()) {
        return;
      }
      PublicClaimTableDto table = tables.current();
      Optional<String> anchors = driver.trustAnchorsDigest();
      for (Target target : targets) {
        try {
          compare(target, table, anchors);
        } catch (RuntimeException e) {
          LOG.warnf("%s could not be compared: %s", target.application(), e.getMessage());
        }
      }
    } catch (RuntimeException e) {
      LOG.warnf("The public name rollout could not run now: %s", e.getMessage());
    }
  }

  private void compare(Target target, PublicClaimTableDto table, Optional<String> anchors) {
    PdEnvironment tier =
        QuarkusTransaction.requiringNew().call(() -> environments.require(target.environmentId()));
    String claims =
        PublicClaimTables.digest(PublicClaimTables.forEnvironment(table, tier.name));
    String held = anchors.orElse(target.anchorsDigest());
    List<String> why = new ArrayList<>();
    if (!claims.equals(target.claimsDigest())) {
      why.add("the public claim table changed");
    }
    if (!Objects.equals(held, target.anchorsDigest())) {
      why.add("the trust-anchor bundle changed");
    }
    if (why.isEmpty()) {
      return;
    }
    String key = target.environmentId() + "|" + target.application() + "|" + claims + "|" + held;
    Instant now = clock.instant();
    Instant before = queued.get(key);
    if (before != null && now.isBefore(before.plus(CertificateRollout.DEDUPE))) {
      return;
    }
    String description = String.join(" and ", why);
    try {
      CertificateRollout.Queue through =
          queue == null ? databaseMoves::queueRedeployOfLive : queue;
      String version = through.redeploy(target.application(), tier, description);
      queued.put(key, now);
      LOG.infof(
          "%s: %s@%s in %s is redeployed (qits-3523)",
          description, target.application(), version, tier.name);
    } catch (RuntimeException e) {
      LOG.warnf(
          "%s, but %s could not be redeployed: %s; the next check tries again",
          description, target.application(), e.getMessage());
    }
  }

  /** Every live service labelled {@code public_name}. */
  List<Target> targets() {
    Optional<List<DeploymentDriver.LabelledService>> services = driver.labelledServices();
    if (services.isEmpty()) {
      return List.of();
    }
    List<Target> targets = new ArrayList<>();
    for (DeploymentDriver.LabelledService service : services.get()) {
      if (!"true".equals(service.label(DeploymentDriver.PUBLIC_NAME_LABEL))) {
        continue;
      }
      String application = service.label(DeploymentDriver.APP_NAME_LABEL);
      String environment = service.label(DeploymentDriver.ENVIRONMENT_LABEL);
      if (application == null || environment == null) {
        continue;
      }
      targets.add(
          new Target(
              application,
              environment,
              service.label(DeploymentDriver.PUBLIC_CLAIMS_LABEL),
              service.label(DeploymentDriver.TRUST_ANCHORS_LABEL)));
    }
    return targets;
  }
}
