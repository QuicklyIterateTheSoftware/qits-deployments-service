package eu.wohlben.qits.deployments.deployments.control;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * <b>A deployment the edge would refuse the route table for fails before it is applied</b>
 * (qits-3186). On 2026-12-04 both private edges refused every new private table from 19:58 until the
 * edge fix ("The dev route /githost is published by both qits-githost and qits-githost-goservice").
 * The deployment that caused it went ACTIVE, and the only trace was one WARN from {@link
 * EdgeRoutePusher}. Nothing reached the private edges after that.
 *
 * <p><b>The edge judges, by its own rules.</b> {@link EdgeRouteTables#prospective} builds every table
 * the apply would change, as it would then be. Each target carrying one is asked {@code POST
 * /edge-route-table/check} ({@link EdgeRouteClient#check}), the push's dry run, which runs the very
 * validation a push does against that edge's own config. Nothing here restates a rule, so the rules
 * keep one home.
 *
 * <p><b>It never blocks what it cannot blame.</b>
 *
 * <ul>
 *   <li>An edge that cannot be asked (unreachable, or one from before the door, which answers
 *       something else) is a WARN, and the deployment goes ahead as it did before.
 *   <li>A table the edge already refuses without this deployment is not this deployment's doing. If
 *       the stored table is refused for the same reason, the deployment goes ahead, so the fix for
 *       some other application's clash is never blocked by that clash.
 *   <li>An edge's own deployment changes no table, and is never checked: it may be the fix.
 *   <li>A label read that fails, or anything else that throws here, checks nothing.
 * </ul>
 */
@ApplicationScoped
public class EdgeRouteCheck {

  private static final Logger LOG = Logger.getLogger(EdgeRouteCheck.class);

  @Inject EdgeRouteTables tables;

  @Inject EdgeRouteClient client;

  /**
   * Null when applying {@code deploying} may go ahead. Otherwise the bracketed
   * sentence the deployment is failed with, carrying the edge's reason. Never throws.
   */
  public String refusal(EdgeRouteTables.Deploying deploying) {
    if (EdgeRouteTables.isEdgeApplication(deploying.applicationName())) {
      return null;
    }
    String service = deploying.service();
    try {
      Optional<List<EdgeRouteTables.Prospect>> prospects =
          tables.prospective(deploying, Instant.now());
      if (prospects.isEmpty()) {
        LOG.warnf(
            "The services' labels could not be read; the route tables %s would make are not checked",
            service);
        return null;
      }
      for (EdgeRouteTables.Prospect prospect : prospects.get()) {
        for (String target : EdgeRouteTables.targetsOf(prospect.table())) {
          if (!EdgeRouteTables.PUSH_TARGETS.contains(target)) {
            continue; // the public edge is sent no table any more (qits-3262), so it is not asked
          }
          String reason = refusedBy(target, prospect.body());
          if (reason == null) {
            continue;
          }
          if (prospect.storedBody() != null
              && reason.equals(refusedBy(target, prospect.storedBody()))) {
            LOG.warnf(
                "The %s edge refuses the %s route table with or without %s, so it is not this"
                    + " deployment's doing: %s",
                target, prospect.table(), service, reason);
            continue;
          }
          LOG.errorf(
              "%s would make the %s edge refuse the %s route table: %s",
              service, target, prospect.table(), reason);
          return "[the "
              + target
              + " edge would refuse the "
              + prospect.table()
              + " route table this deployment makes: "
              + reason
              + "]";
        }
      }
      return null;
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not check the route tables %s would make; it goes ahead", service);
      return null;
    }
  }

  /** The target's reason for refusing {@code table}, or null when it accepts it or cannot say. */
  private String refusedBy(String target, String table) {
    EdgeRouteClient.Checked answer;
    try {
      answer = client.check(target, table);
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not ask the %s edge whether it would accept a route table: %s",
          target, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
      return null;
    }
    return switch (answer) {
      case EdgeRouteClient.Accepted ignored -> null;
      case EdgeRouteClient.Refused refused -> refused.reason();
    };
  }
}
