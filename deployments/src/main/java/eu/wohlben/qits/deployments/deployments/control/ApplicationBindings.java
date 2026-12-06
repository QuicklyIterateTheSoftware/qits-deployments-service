package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.entity.PdDecommission;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * Which repository an application belongs to (qits-3259).
 *
 * <p>A file's {@code application:} is chosen by whoever writes the file, so it proves nothing. The
 * repository that released the application before is the identity the writer cannot choose: an
 * application is bound to the repository of its newest deployment request that names one, and a
 * release of the same application from another repository is refused. A decommission after that
 * request lets the name go, so an application can move to a new repository on purpose: retire it,
 * then release it from the new one.
 *
 * <p>Two references are the same repository when their storage ids match, or when their project and
 * name match (a git host may re-key its storage). They differ only when one of those pairs is known
 * on both sides and neither matches; a row that knows too little binds nothing. Only rows written
 * from V30 on, which carry the repository's name, bind at all ({@code
 * PdDeploymentRequestRepository#latestWithRepositoryOf}).
 */
@ApplicationScoped
public class ApplicationBindings {

  private static final Logger LOG = Logger.getLogger(ApplicationBindings.class);

  @Inject PdDeploymentRequestRepository requests;

  @Inject ProjectSlugs projectSlugs;

  /**
   * Why {@code repository} may not release {@code application}, or empty when it may. A read that
   * fails answers empty: the binding is a guard against squatting, never a reason an outage stops
   * every deploy.
   */
  public Optional<String> conflict(String application, RepositoryRef repository) {
    if (application == null || repository == null) {
      return Optional.empty();
    }
    try {
      return QuarkusTransaction.joiningExisting()
          .call(
              () -> {
                Optional<PdDeploymentRequest> bound = requests.latestWithRepositoryOf(application);
                if (bound.isEmpty() || decommissionedSince(application, bound.get().createdAt)) {
                  return Optional.<String>empty();
                }
                PdDeploymentRequest row = bound.get();
                if (!differ(row.repoId, row.projectId, row.repoName, repository)) {
                  return Optional.<String>empty();
                }
                return Optional.of(
                    "the application "
                        + application
                        + " belongs to "
                        + describe(row.repoId, row.projectId, row.repoName)
                        + ", and "
                        + describe(repository.repoId(), repository.projectId(), repository.repoName())
                        + " may not deploy it — an application is bound to the repository that"
                        + " released it; decommission it first to move it (qits-3259)");
              });
    } catch (RuntimeException e) {
      LOG.warnf("Could not read the repository %s is bound to: %s", application, e.getMessage());
      return Optional.empty();
    }
  }

  private boolean differ(String repoId, String projectId, String repoName, RepositoryRef other) {
    boolean idsKnown = repoId != null && other.repoId() != null;
    String otherProject = canonical(other.projectId());
    String boundProject = canonical(projectId);
    boolean namesKnown = repoName != null && other.repoName() != null && boundProject != null
        && otherProject != null;
    boolean sameId = idsKnown && repoId.equals(other.repoId());
    boolean sameName =
        namesKnown && repoName.equals(other.repoName()) && boundProject.equals(otherProject);
    return (idsKnown || namesKnown) && !sameId && !sameName;
  }

  private String canonical(String projectId) {
    if (projectId == null) {
      return null;
    }
    String id = projectSlugs.idOf(projectId);
    return id != null ? id : projectId;
  }

  private boolean decommissionedSince(String application, Instant since) {
    if (since == null) {
      return false;
    }
    return PdDecommission.count(
            "applicationName = ?1 and decommissionedAt > ?2", application, since)
        > 0;
  }

  private String describe(String repoId, String projectId, String repoName) {
    if (repoName != null) {
      String slug = projectId == null ? null : projectSlugs.slugOf(projectId);
      slug = slug != null ? slug : projectId;
      return "the repository " + (slug == null ? "" : slug + "/") + repoName;
    }
    return "the repository " + Objects.requireNonNullElse(repoId, "(unknown)");
  }
}
