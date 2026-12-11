package eu.wohlben.qits.deployments.api;

import eu.wohlben.qits.deployments.deployments.control.RepositoryActiveDeployments;
import eu.wohlben.qits.deployments.deployments.dto.RepositoryActiveDeploymentsDto;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * {@code GET /deployments/api/repositories/{repositoryName}/active} (qits-3743): reports whether a
 * given repository currently has any active (non-decommissioned) deployment or pending deployment
 * request, so peers such as qits-projects can refuse archiving a repository that is still deployed.
 *
 * <p><b>Read-only, accessible to {@code qits:system} alongside persons and agents.</b>
 * qits-projects calls this door with its own service bearer ({@code qits:system}) before archiving
 * a repository; operators, admin-agents, desks and agents may read the same answer.
 */
@Path("/repositories")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({
  "qits:admin",
  "qits:admin-agent",
  "qits:desk-admin",
  "qits:desk",
  "qits:system",
  "qits:agent"
})
public class PdRepositoryController {

  @Inject RepositoryActiveDeployments activeDeployments;
  @Inject PdReadPatience reads;

  @GET
  @Path("/{repositoryName}/active")
  @Operation(
      operationId = "getRepositoryActiveDeployments",
      summary =
          "Whether a repository currently has any active deployment or pending deployment request")
  @APIResponse(
      responseCode = "200",
      description =
          "Active deployed applications and pending deployment requests associated with the"
              + " repository")
  @APIResponse(responseCode = "400", description = "repositoryName is blank")
  public RepositoryActiveDeploymentsDto active(
      @PathParam("repositoryName") String repositoryName) {
    return reads.call(
        "The active deployments of repository " + repositoryName,
        () -> activeDeployments.check(repositoryName));
  }
}
