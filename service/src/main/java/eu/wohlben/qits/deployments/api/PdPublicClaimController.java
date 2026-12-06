package eu.wohlben.qits.deployments.api;

import eu.wohlben.qits.deployments.deployments.control.PublicClaimTables;
import eu.wohlben.qits.deployments.deployments.dto.PublicClaimTableDto;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * {@code GET /deployments/api/public-claims} — the public claim table in force (qits-3262 C2): which
 * application may claim which path prefix on qits-public, and the {@code public.yml} files that were
 * refused. qits-public reads it with its {@code qits:system} bearer and fetches it again before it
 * refuses a claim. See {@link PublicClaimTables} for the rules.
 *
 * <p>The {@code ETag} is the table's version ({@code "12"}); a matching {@code If-None-Match}
 * answers 304. A read, so it is {@link PdReadPatience}-wrapped like the egress grant table.
 */
@Path("/public-claims")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({"qits:system", "qits:admin", "qits:agent"})
public class PdPublicClaimController {

  @Inject PublicClaimTables tables;

  @Inject PdReadPatience patience;

  @GET
  @Operation(
      operationId = "getPublicClaims",
      summary = "The public claim table in force: the path prefixes each application may claim")
  @APIResponse(
      responseCode = "200",
      description = "The table, versioned; the ETag is the version",
      content = @Content(schema = @Schema(implementation = PublicClaimTableDto.class)))
  @APIResponse(responseCode = "304", description = "If-None-Match names the version in force")
  public Response get(@HeaderParam(HttpHeaders.IF_NONE_MATCH) String ifNoneMatch) {
    PublicClaimTableDto table = patience.call("the public claim table", () -> tables.current());
    EntityTag tag = new EntityTag(Long.toString(table.version()));
    if (ifNoneMatch != null && matches(ifNoneMatch, tag.getValue())) {
      return Response.notModified(tag).build();
    }
    return Response.ok(table).tag(tag).build();
  }

  private static boolean matches(String header, String version) {
    for (String part : header.split(",")) {
      String value = part.strip();
      if (value.startsWith("W/")) {
        value = value.substring(2);
      }
      if (value.equals("*") || value.replace("\"", "").equals(version)) {
        return true;
      }
    }
    return false;
  }
}
