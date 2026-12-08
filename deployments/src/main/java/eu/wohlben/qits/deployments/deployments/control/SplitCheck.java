package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.dto.SplitCheckDto;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>The split check</b> (epic qits-2174, task qits-2215): that the public/private split holds, as
 * the runtime shows it — not as {@code pd_deployment} says it should.
 *
 * <p><b>Networks</b> ({@link NetworkCheck}): no service on both qits-net and qits-private, and every
 * labelled service on exactly the network its placement label names. One ERROR per finding: {@code
 * network bridge: <svc> on [<nets>]} and {@code network misplaced: <svc> labelled <net> but on
 * [<nets>]}.
 *
 * <p><b>No public-edge probe any more</b> (qits-3262 T8). The check used to ask the public edge at
 * {@code node.<domain>} for every private application. The public edge is stripped (qits-3262 T7)
 * and is gone in qits-3261, so a probe would only report its absence as a fault. {@code
 * privateApps} stays in the answer and is always empty.
 *
 * <p><b>When.</b> On the observation pass, at most every {@code qits.deployments.split-check.every}
 * (10 minutes shipped), and once after each deploy of any of the three edges reaches healthy. Both on the
 * deploy worker, right after the route tables' own rebuild, whose label read this reuses ({@link
 * EdgeRouteTables#lastRead}) — so the check adds no {@code service ls} of its own. A pass whose
 * label read failed checks nothing and keeps the last result; the next pass tries again.
 *
 * <p>{@code GET /deployments/api/split-check} answers {@link #last()} and never runs a check.
 */
@ApplicationScoped
public class SplitCheck {

  private static final Logger LOG = Logger.getLogger(SplitCheck.class);

  @Inject EdgeRouteTables tables;

  @Inject DeploymentDriver driver;

  @ConfigProperty(name = "qits.deployments.split-check.every")
  Duration every;

  @ConfigProperty(name = "qits.deployments.swarm.flat-network")
  String flatNetwork;

  @ConfigProperty(name = "qits.deployments.swarm.private-network")
  String privateNetwork;

  private volatile SplitCheckDto last;

  /** When the last check ran, for the cadence; null before the first. */
  private volatile Instant lastRun;

  /** The last result, or empty before the first check. */
  public Optional<SplitCheckDto> last() {
    return Optional.ofNullable(last);
  }

  /** Forget the last result and the cadence, as a fresh process has neither. For the suite. */
  public void forget() {
    last = null;
    lastRun = null;
  }

  /** The observation pass's call: a check when none ran within {@link #every}. Never throws. */
  public void observe() {
    observe(Instant.now());
  }

  /** {@link #observe()} at {@code now} — public so the suite drives the cadence. */
  public void observe(Instant now) {
    Instant previous = lastRun;
    if (previous != null && now.isBefore(previous.plus(every))) {
      return;
    }
    runSafely(now);
  }

  /** After a deploy of {@code application} reached healthy: a check when it is one of the edges. */
  public void afterDeploy(String application) {
    if (EdgeRouteTables.isEdgeApplication(application)) {
      runSafely(Instant.now());
    }
  }

  private void runSafely(Instant now) {
    try {
      run(now);
    } catch (RuntimeException e) {
      LOG.warnf(e, "The split check failed to run; the next pass tries again");
    }
  }

  /**
   * One check at {@code now}, whatever the cadence: stored as {@link #last()} and returned. Empty —
   * and nothing stored — when the services' labels could not be read. Public so the suite and the
   * golden-master states pin the instant.
   */
  public synchronized Optional<SplitCheckDto> run(Instant now) {
    Optional<List<DeploymentDriver.LabelledService>> services = tables.lastRead();
    if (services.isEmpty()) {
      LOG.debug("The services' labels could not be read; the split check waits for the next pass");
      return Optional.empty();
    }
    List<String> names = services.get().stream().map(DeploymentDriver.LabelledService::service).toList();
    Map<String, Set<String>> attached = driver.attachedNetworks(names);
    NetworkCheck.Findings findings =
        NetworkCheck.check(services.get(), attached, flatNetwork, privateNetwork);
    for (SplitCheckDto.Bridged bridged : findings.bridged()) {
      LOG.errorf("network bridge: %s on %s", bridged.service(), bridged.networks());
    }
    for (SplitCheckDto.Misplaced misplaced : findings.misplaced()) {
      LOG.errorf(
          "network misplaced: %s labelled %s but on %s",
          misplaced.service(), misplaced.placement(), misplaced.networks());
    }
    List<SplitCheckDto.PrivateApp> privateApps = List.of();
    boolean ok = findings.clean();
    SplitCheckDto result =
        new SplitCheckDto(
            now.truncatedTo(ChronoUnit.MILLIS).toString(),
            ok,
            findings.bridged(),
            findings.misplaced(),
            privateApps);
    last = result;
    lastRun = now;
    if (ok) {
      LOG.infof("split check ok: %d services on their placement", names.size());
    } else {
      LOG.errorf(
          "split check FAILED: %d bridged, %d misplaced",
          findings.bridged().size(),
          findings.misplaced().size());
    }
    return Optional.of(result);
  }
}
