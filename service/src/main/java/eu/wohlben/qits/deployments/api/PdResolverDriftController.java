package eu.wohlben.qits.deployments.api;

import eu.wohlben.qits.deployments.deployments.control.DeploymentDriver;
import eu.wohlben.qits.deployments.deployments.control.ResolverAlignments;
import eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto;
import eu.wohlben.qits.deployments.environments.error.PdException;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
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
  @Inject ResolverAlignments alignments;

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

  /**
   * Moves every service the report marks {@code rolling} to the list a deployment hands out now,
   * by a rolling {@code --dns-rm}/{@code --dns-add} update that keeps its VIP (qits-3270). Queued on
   * the deploy worker; the answer is the report before the move. Services the report marks {@code
   * recreate}, {@code none} or {@code unreadable}, and this deployer, are left to their next
   * deployment.
   */
  @POST
  @Path("/align")
  @jakarta.annotation.security.RolesAllowed({
    "qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:system"
  })
  @Operation(
      operationId = "alignResolvers",
      summary = "Move every drifting private service to the current resolver list by a rolling update")
  @APIResponse(
      responseCode = "202",
      description = "Queued on the deploy worker; the report before the move")
  @APIResponse(responseCode = "503", description = "This runtime hands out no resolvers")
  public Response align(@Context SecurityContext security) {
    String actor =
        security == null || security.getUserPrincipal() == null
            ? null
            : security.getUserPrincipal().getName();
    ResolverDriftDto before =
        alignments
            .queue(actor)
            .orElseThrow(
                () -> new PdException(503, "This runtime hands out no resolvers to align"));
    return Response.accepted().entity(before).build();
  }
}
