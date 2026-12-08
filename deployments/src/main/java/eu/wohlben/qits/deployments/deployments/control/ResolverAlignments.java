package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * {@code POST /deployments/api/resolver-drift/align} (qits-3270): moves every private service the
 * drift report marks {@code rolling} to the resolver list a deployment hands out now, by a rolling
 * {@code --dns-rm}/{@code --dns-add} update ({@link DeploymentDriver#alignResolvers}). The rollout
 * of a changed {@code resolver-applications} without a redeploy of each service, and the repair
 * after a resolver's VIP moved while no deployment of it was watching.
 *
 * <p>Queued on the deploy worker, behind any deployment, so it never races one: two updates of one
 * service at once would refuse one of them. The answer is the report made now, before anything
 * moved; the report asked again afterwards shows the result.
 */
@ApplicationScoped
public class ResolverAlignments {

  private static final Logger AUDIT = Logger.getLogger("eu.wohlben.qits.deployments.audit");

  @Inject DeploymentDriver driver;
  @Inject DeployService worker;

  /** The report before the move, or empty when this runtime hands out no resolvers. */
  public Optional<ResolverDriftDto> queue(String actor) {
    Optional<ResolverDriftDto> before = driver.resolverDrift();
    if (before.isEmpty()) {
      return before;
    }
    worker.enqueueOperation("Aligning the resolvers of private services", driver::alignResolvers);
    AUDIT.infof(
        "%s asked to align the resolvers of private services to %s",
        actor == null || actor.isBlank() ? "An operator" : actor,
        before.get().wanted());
    return before;
  }
}
