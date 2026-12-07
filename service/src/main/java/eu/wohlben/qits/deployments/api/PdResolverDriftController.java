package eu.wohlben.qits.deployments.api;

import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver;
import eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto;
import eu.wohlben.qits.deployments.environments.error.PdException;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * {@code GET /deployments/api/resolver-drift} (qits-3256): each private service's live {@code
 * --dns} list against the one a deployment would hand it now, and what its next deployment does.
 * Read-only. A changed {@code qits.deployments.swarm.private-edge.resolver-applications} reaches a
 * service only with that service's next deployment; this shows which ones still wait for it.
 */
@Path("/resolver-drift")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({
  "qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:agent"
})
public class PdResolverDriftController {

  @Inject DeploymentDriver driver;

  @GET
  @Operation(
      operationId = "getResolverDrift",
      summary = "Private services whose resolvers differ from what a deployment hands out now")
  @APIResponse(responseCode = "200", description = "The report, made now")
  @APIResponse(responseCode = "503", description = "This runtime hands out no resolvers")
  public ResolverDriftDto get() {
    return driver
        .resolverDrift()
        .orElseThrow(
            () -> new PdException(503, "This runtime hands out no resolvers to compare"));
  }
}
