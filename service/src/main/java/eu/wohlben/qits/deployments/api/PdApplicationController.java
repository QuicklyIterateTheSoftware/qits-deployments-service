package eu.wohlben.qits.deployments.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.control.ApplicationRetirement;
import eu.wohlben.qits.deployments.deployments.control.ApplicationScaling;
import eu.wohlben.qits.deployments.deployments.control.ArtifactPurge;
import eu.wohlben.qits.deployments.deployments.dto.PdDecommissionDto;
import eu.wohlben.qits.deployments.environments.control.ServiceCatalog;
import eu.wohlben.qits.deployments.environments.dto.PdApplicationDto;
import eu.wohlben.qits.deployments.environments.error.BadRequestException;
import eu.wohlben.qits.deployments.environments.mapper.EnvironmentMapper;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * Every application this component deploys, in one flat list — the environments' and the platform's
 * together — and the levers an operator has over one of them (the fifth, {@code start}, qits-2249; {@code redeploy}, qits-3185, which applies changed settings).
 *
 * <p>It is flat because a platform service carries no LINK into an environment: reading through the
 * environments would leave qits-platform-idp and this component out of it, which are the two a
 * reader most wants to find. Each row says which plane it is on ({@code target}) and, for an
 * environment application, which tier it is linked into ({@code environmentId}/{@code
 * environmentName}). A platform service is nonetheless deployed into the designated environment —
 * the tier it runs in is on its deployment rows, not here, because "no link" is what makes a tier
 * created tomorrow pick it up.
 *
 * <p><b>The listing is read-only and the catalogue still is</b>: rows here are derived from each
 * repository's own {@code .config/qits/deployments.yml} on every green build, and nothing on this
 * surface creates or renames one. What the first three POSTs below write is not the catalogue —
 * the first two act on the <b>running service</b> an application's newest deployment left behind,
 * and the third writes a word on the <b>deployment row</b> of an application that has none. See
 * {@link ApplicationScaling} and {@link ApplicationRetirement}, which argue the two shapes; the
 * short version is that a restart used to cost a same-sha push and fifteen minutes of rebuild, and
 * that a retired name used to keep a red row for ever. <b>The fourth, {@code retire}, is the one
 * that removes</b> — the whole of an application with no successor, catalogue row included, the
 * rename cutover's retirement with nobody taking the place (qits-765).
 *
 * <p><b>Scale, restart and retire are 202, and that is the component's own idiom rather than a
 * hedge.</b> Every docker call here happens on the single deploy worker, so an operator's action
 * queues behind whatever is deploying — the same place a build-succeeded event goes, for the same
 * reason. The deployment listing is where the result is read. <b>Decommission is 200</b>: it issues
 * no docker call at all, so there is nothing for it to queue behind and nothing to promise.
 *
 * <p><b>All four take {@code qits:admin}, the reader's role, and that is a decision.</b> This
 * is a person's operational action, driven from this component's own web client through the
 * platform edge's forwarded {@code X-Qits-Roles} header — the same caller every read on this surface
 * has. The machine role {@code qits:system} is deliberately NOT granted: the two sets do
 * not overlap, and nothing on the platform should be able to stop an application as a side effect of
 * holding a service token. A machine door for this is a separate decision with a separate argument.
 * {@code qits:admin-agent} is admitted too (qits-628 follow-up); remove it here if this door must
 * stay human-only. {@code qits:desk} is admitted alongside it (qits-1596): the delivery desk's own
 * bearer carries {@code qits:agent} + {@code qits:desk}, and this component's applications carry no
 * project at all — there is nothing to bind the desk's access to — so it is admitted outright, the
 * coordinator's own rule.
 *
 * <p><b>How it differs from {@code GET /services}</b>, which is the same data: this one has one
 * entry per (service, tier) and carries a derived {@code id} the client joins against a
 * deployment's {@code applicationId}; that one has one entry per service, with its link set, and
 * round-trips into the upsert. Two questions, two shapes, one catalogue.
 */
@Path("/applications")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk"})
public class PdApplicationController {

  @Inject ServiceCatalog catalog;
  @Inject EnvironmentMapper mapper;
  @Inject PdReadPatience reads;
  @Inject ApplicationScaling scaling;
  @Inject ApplicationRetirement retirement;
  @Inject ObjectMapper json;

  public record ListApplicationsResponse(List<PdApplicationDto> applications) {}

  /**
   * How many tasks of this application should run. {@code 0} stops it, {@code 1} brings it back.
   *
   * <p>It is an {@code Integer} rather than an {@code int} so an omitted field is a 400 that names
   * itself, instead of a scale to zero nobody asked for.
   */
  public record ScaleRequest(Integer replicas) {}

  /**
   * What was resolved and what was queued — never an outcome, because nothing has been issued when
   * this is written. {@code replicas} is null on a restart, which asks for no count.
   */
  public record OperationResponse(
      String applicationId,
      String applicationName,
      String environmentId,
      String serviceName,
      String deploymentId,
      Integer replicas) {}

  /**
   * What a retirement settled. {@code previousStatus} is the word the current row carried before —
   * the stale one the door exists to replace — and it is reported rather than looked up afterwards
   * because it is the only place that word survives at all.
   *
   * <p>{@code decommissionedIds} is every row this call wrote, newest first: the current one, and
   * any {@code SPEC_UNREADABLE} row whose retry it stopped. {@code removedArtifacts} is what
   * qits-artifacts reported it purged (qits-1941) — empty on a second call, when nothing was left.
   *
   * <p>For a name that was never deployed (qits-3629), {@code currentDeploymentId} and {@code
   * previousStatus} are null and {@code decommissionedIds} is empty: only the purge ran.
   */
  public record RetirementResponse(
      String applicationId,
      String applicationName,
      String environmentId,
      String currentDeploymentId,
      String previousStatus,
      List<String> decommissionedIds,
      List<ArtifactPurge.RemovedArtifact> removedArtifacts) {}

  /**
   * What the start door queued (qits-2249) — never an outcome: {@code deploymentId} is the {@code
   * ACTIVE} deployment whose {@code version} it redeploys on the current claims, and the new
   * deployment row is read from the listing.
   */
  public record StartResponse(
      String applicationId,
      String applicationName,
      String environmentId,
      String deploymentId,
      String version) {}

  /**
   * What the redeploy door queued (qits-3185) — never an outcome: {@code deploymentId} is the NEW
   * deployment it queued, which deploys {@code version} again with the current settings — never the
   * {@code ACTIVE} one it replaces. The row appears once the worker reaches it.
   */
  public record RedeployResponse(
      String applicationId,
      String applicationName,
      String environmentId,
      String deploymentId,
      String version,
      @Schema(description = "The swarm services this redeploy deploys: the application's own, one")
          List<String> services,
      @Schema(description = "For a main application, the ids of its variants in this tier, which"
              + " this redeploy does not move; each is redeployed by its own id")
          List<String> variantsNotRedeployed) {}

  /**
   * What the rollback door is asked (qits-2779): the earlier {@code version} to put back — one that
   * already served this application in this tier — and why. Both are required; {@code reason} is at
   * most {@value ApplicationScaling#MAX_ROLLBACK_REASON} characters and is written to the audit log
   * and the {@code ApplicationRollbackRequested} event, for a person.
   */
  public record RollbackRequest(String version, String reason) {}

  /**
   * What the rollback door queued — never an outcome. {@code fromVersion} was serving when the
   * request was accepted and {@code toVersion} is the one asked for; {@code deploymentId} is the
   * {@code ACTIVE} deployment serving {@code fromVersion}, the row the rollback replaces — the start
   * door's choice, because the new row is written on the deploy worker after this answer and is read
   * from the listing.
   */
  public record RollbackResponse(
      String applicationId,
      String applicationName,
      String environmentId,
      String fromVersion,
      String toVersion,
      String deploymentId) {}

  /**
   * What a decommission may name beside what the release ledger knows: the repositories whose
   * published artifacts are the application's too (qits-1941). Optional — an empty POST is the same
   * request with none.
   */
  public record DecommissionRequest(List<String> repositories) {}

  /**
   * What a retirement with no successor resolved and queued — never an outcome, because nothing has
   * been issued when this is written. {@code serviceName} is the swarm service it removes, {@code
   * deploymentId} the newest row it settles, and {@code previousStatus} the word that row carried
   * when the request was resolved.
   */
  public record RetireResponse(
      String applicationId,
      String applicationName,
      String environmentId,
      String serviceName,
      String deploymentId,
      String previousStatus) {}

  /**
   * Every decommission run of one application, oldest first (qits-1956): what each purge of its
   * published artifacts came to. {@code removed} is null on a {@code FAILED} run and a list —
   * possibly empty — on a {@code PURGED} one; see {@link PdDecommissionDto}.
   */
  public record ListDecommissionsResponse(List<PdDecommissionDto> decommissions) {}

  /** Held through a short database outage rather than answering 500 — see {@link PdReadPatience}. */
  @GET
  @Operation(operationId = "listApplications", summary = "Every application deployed here — environment applications and platform services")
  @APIResponse(responseCode = "200", description = "The applications, one entry per tier")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:agent"})
  public ListApplicationsResponse list() {
    return new ListApplicationsResponse(
        reads.call("The application listing", catalog::allApplications).stream()
            .map(mapper::toDto)
            .toList());
  }

  /**
   * Set how many tasks of this application run — {@code 0} to stop it, {@code 1} to start it again.
   *
   * <p>Scaling to zero keeps the service, its image, its environment, its networks, its mounts and
   * its published ports, so scaling back up is the same deployment coming back rather than a new
   * one. The deployment row keeps its identity either way; what it gains is the word {@code
   * SCALED_TO_ZERO} while the workload is stopped.
   *
   * <p>Deliberately <b>not</b> wrapped in {@link PdReadPatience}: no write on this surface is.
   */
  @POST
  @Path("/{applicationId}/scale")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(operationId = "scaleApplication", summary = "Scale an application's workload — 0 stops it, 1 runs it")
  @APIResponse(responseCode = "202", description = "Queued on the deploy worker")
  @APIResponse(responseCode = "400", description = "No replica count, a negative one, or one above the single task every application here is deployed as")
  @APIResponse(responseCode = "404", description = "Nothing has ever been deployed for this application")
  @APIResponse(responseCode = "409", description = "Its newest deployment never reached the orchestrator")
  public Response scale(
      @PathParam("applicationId") String applicationId,
      ScaleRequest request,
      @Context SecurityContext security) {
    if (request == null || request.replicas() == null) {
      throw new BadRequestException("replicas is required");
    }
    return accepted(scaling.scale(applicationId, request.replicas(), actor(security)));
  }

  /**
   * Replace the tasks running under this application's name, unchanged — the bounce.
   *
   * <p><b>No deployment row is created and none is re-stated.</b> A restart is an operation on a
   * container, not an attempt to put a commit live: the sha, the image, the timestamps and the
   * history stay exactly as the deployment left them, and what a reader sees afterwards is a stamp
   * on that row's detail saying who bounced it and when.
   */
  @POST
  @Path("/{applicationId}/restart")
  @Operation(operationId = "restartApplication", summary = "Restart an application in place — its tasks are replaced, its deployment is not")
  @APIResponse(responseCode = "202", description = "Queued on the deploy worker")
  @APIResponse(responseCode = "400", description = "Not an application id")
  @APIResponse(responseCode = "404", description = "Nothing has ever been deployed for this application")
  @APIResponse(responseCode = "409", description = "Its newest deployment never reached the orchestrator")
  public Response restart(
      @PathParam("applicationId") String applicationId, @Context SecurityContext security) {
    return accepted(scaling.restart(applicationId, actor(security)));
  }

  /**
   * Start an application on its database claims as they are — the break-glass door (qits-2249).
   *
   * <p>The newest {@code ACTIVE} version is redeployed through the ordinary deploy path: provisioning
   * runs, every binding is rendered from the claim it finds, and <b>no database move is planned</b>,
   * whatever that version's spec resolves its databases to. For a service a database move — or a
   * person moving one by hand — left stopped: the one lever that starts it on the data where the
   * claims say it is. Unlike scale and restart it IS a deployment, so the listing gains a row.
   *
   * <p>202 like the other levers: it queues behind whatever the deploy worker is doing. Refused with
   * a 409 while a deployment of the application is queued or starting, or a database move of it is
   * not settled — those decide where the data is.
   */
  @POST
  @Path("/{applicationId}/start")
  @Operation(operationId = "startApplication", summary = "Start an application on its current database claims — its newest ACTIVE version redeployed, no database move planned")
  @APIResponse(responseCode = "202", description = "Queued on the deploy worker; the ACTIVE deployment and the version it redeploys are named")
  @APIResponse(responseCode = "400", description = "Not an application id")
  @APIResponse(responseCode = "404", description = "Nothing has ever been deployed for this application, or its tier is gone")
  @APIResponse(responseCode = "409", description = "A deployment or a database move of it is in flight, it has no ACTIVE deployment to start, or it is this deployer itself")
  public Response start(
      @PathParam("applicationId") String applicationId, @Context SecurityContext security) {
    ApplicationScaling.StartAccepted queued = scaling.start(applicationId, actor(security));
    return Response.accepted()
        .entity(
            new StartResponse(
                queued.applicationId(),
                queued.applicationName(),
                queued.environmentId(),
                queued.deploymentId(),
                queued.version()))
        .build();
  }

  /**
   * Deploy one application in one tier again at the version it is serving — how a changed setting
   * reaches it without a new release (qits-3185).
   *
   * <p>An ordinary deployment of that application alone, never the rest of its release — a main
   * application without its variants, which the answer names; a variant by its own id, with the
   * settings it inherits from its main application: a new
   * deployment request and row, the settings rendered again, the health-gated cutover, and no
   * database move planned. Where {@code restart} replaces the tasks with the environment they
   * already carry, this renders the environment again; where {@code start} replays the whole
   * release as break-glass, this moves exactly the one application named.
   *
   * <p>202 like the other levers. Refused with a 409 while a deployment or a database move of it is
   * in flight, when nothing of it is {@code ACTIVE}, for a version no request is on record for, and
   * for this deployer itself.
   */
  @POST
  @Path("/{applicationId}/redeploy")
  @Operation(operationId = "redeployApplication", summary = "Deploy one application in one tier again at its serving version, with its current settings — no build, no new release")
  @APIResponse(responseCode = "202", description = "Queued on the deploy worker; the new deployment and the version it deploys again are named")
  @APIResponse(responseCode = "400", description = "Not an application id")
  @APIResponse(responseCode = "404", description = "Nothing has ever been deployed for this application, or its tier is gone")
  @APIResponse(responseCode = "409", description = "A deployment or a database move of it is in flight, nothing of it is ACTIVE, no request is on record for its version, or it is this deployer itself")
  public Response redeploy(
      @PathParam("applicationId") String applicationId, @Context SecurityContext security) {
    ApplicationScaling.RedeployAccepted queued = scaling.redeploy(applicationId, actor(security));
    return Response.accepted()
        .entity(
            new RedeployResponse(
                queued.applicationId(),
                queued.applicationName(),
                queued.environmentId(),
                queued.deploymentId(),
                queued.version(),
                queued.services(),
                queued.variantsNotRedeployed()))
        .build();
  }

  /**
   * Put one application in one tier back on an earlier version that already served there — the
   * delivery desk's rollback (qits-2779). No build, and no machine role.
   *
   * <p>The version must have served this place ({@code ACTIVE} or {@code DECOMMISSIONED} at it, the
   * pin rule) and must not be the one serving now; a newer version that served earlier is accepted
   * by the same rule, so rolling forward again is the same door. The repository, release and variant
   * come off that deployment's own request, never from the body. <b>Only that application moves</b>
   * — the main application without its variants, or exactly one variant — and only in this tier, on
   * its database claims as they are. Its {@code update_order} at that tag must be start-first, so
   * the serving deployment stays {@code ACTIVE} until the rolled-back one passes its health gate: a
   * rollback that fails, an image the registry no longer holds included, changes nothing.
   *
   * <p>202 like the other levers: it queues behind whatever the deploy worker is doing, and the new
   * deployment row is read from the listing. Refused with a 409 while a deployment or a database
   * move of it is in flight, when nothing of it is {@code ACTIVE}, for a version that never served
   * here (the answer names the ones that did), for a stop-first application or one whose tag carries
   * no file, for a version no request is on record for, and for this deployer itself.
   */
  @POST
  @Path("/{applicationId}/rollback")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(operationId = "rollbackApplication", summary = "Roll one application in one tier back to an earlier version that served there — no build, start-first only")
  @APIResponse(responseCode = "202", description = "Queued on the deploy worker; the versions it moves between and the ACTIVE deployment it replaces are named")
  @APIResponse(responseCode = "400", description = "Not an application id, no version or reason, or a reason over 500 characters")
  @APIResponse(responseCode = "404", description = "Nothing has ever been deployed for this application, or its tier is gone")
  @APIResponse(responseCode = "409", description = "A deployment or database move of it is in flight, nothing of it is ACTIVE, the version never served here or is serving now, it is stop-first or undeclared at that version, no request is on record for it, or it is this deployer itself")
  @APIResponse(responseCode = "502", description = "The git host could not be asked how the version is updated")
  public Response rollback(
      @PathParam("applicationId") String applicationId,
      RollbackRequest request,
      @Context SecurityContext security) {
    if (request == null) {
      throw new BadRequestException("the rollback body must be {\"version\":\"<version>\",\"reason\":\"<why>\"}");
    }
    ApplicationScaling.RollbackAccepted queued =
        scaling.rollback(applicationId, request.version(), request.reason(), actor(security));
    return Response.accepted()
        .entity(
            new RollbackResponse(
                queued.applicationId(),
                queued.applicationName(),
                queued.environmentId(),
                queued.fromVersion(),
                queued.toVersion(),
                queued.deploymentId()))
        .build();
  }

  /**
   * Retire an application: nothing deploys under this name any more, and its current row says so.
   *
   * <p>This is the door the {@code application:} key's own note said did not exist — "CHANGING the
   * value later is a decommission and a new application, and nothing here helps". A repository that
   * is renamed, or that starts overriding its deployed identity, leaves the old name behind with
   * whatever its last attempt wrote; three such names sat on this install with a {@code FAILED} row
   * apiece, from August, beside successors that were plainly serving.
   *
   * <p><b>200 rather than 202, alone on this class</b>, and the difference is real: the two levers
   * above issue a {@code docker service update} and must queue behind whatever the deploy worker is
   * cutting over. This one calls no orchestrator — there is nothing running to act on, which is the
   * precondition rather than an assumption — so the write has happened by the time the caller reads
   * the answer.
   *
   * <p><b>It deletes nothing.</b> The rows keep their shas, their timestamps and the failure text
   * that explains them; what changes is the word on the current one and a stamp above that text.
   * See {@link ApplicationRetirement}, which argues the whole shape, including why the catalogue row
   * is left to {@code DELETE /services/{name}}.
   *
   * <p><b>Then its published artifacts are purged</b> (qits-1941): one call to qits-artifacts with
   * the application name and the repositories it was published from — the body's, and every one
   * the release ledger accepted a {@code qits/<name>} release from. The answer names what went. A
   * purge that fails is a 502 with the relabel already committed; calling the door again retries.
   *
   * <p><b>A name that was never deployed</b> — a daemon's or a library's — is purged too when the
   * body names at least one repository (qits-3629): no row is relabelled, the run is recorded like
   * any other. With no repository named it stays a 404.
   */
  @POST
  @Path("/{applicationId}/decommission")
  @Operation(operationId = "decommissionApplication", summary = "Retire an application — its current row becomes DECOMMISSIONED and its published artifacts are purged")
  @APIResponse(responseCode = "200", description = "Retired; the rows it settled and the artifacts it purged are named. For a name never deployed, only the purge ran: no current deployment, no settled rows")
  @APIResponse(responseCode = "400", description = "Not an application id, or a repository that is not a repository name")
  @APIResponse(responseCode = "404", description = "Nothing has ever been deployed for this application, and the body names no repository")
  @APIResponse(responseCode = "409", description = "It is still deployed, or the deploy worker still has work for it, or it was never deployed here but has deployments or a request waiting for approval elsewhere")
  @APIResponse(responseCode = "502", description = "Retired, but qits-artifacts could not purge its artifacts; call again to retry")
  public RetirementResponse decommission(
      @PathParam("applicationId") String applicationId,
      @RequestBody(
              required = false,
              description = "Repositories to purge beside the ones the release ledger knows; may be omitted. Naming at least one lets a never-deployed application be purged",
              content =
                  @Content(
                      mediaType = MediaType.APPLICATION_JSON,
                      schema = @Schema(implementation = DecommissionRequest.class)))
          String body,
      @Context SecurityContext security) {
    ApplicationRetirement.Retired retired =
        retirement.decommission(applicationId, actor(security), repositoriesIn(body));
    return new RetirementResponse(
        retired.applicationId(),
        retired.applicationName(),
        retired.environmentId(),
        retired.currentDeploymentId(),
        retired.previousStatus(),
        retired.decommissionedIds(),
        retired.removedArtifacts());
  }

  /**
   * The decommission door's own history: every run of it for this application, oldest first, and
   * what each purge came to (qits-1956). A failed purge followed by its retry reads as two entries,
   * {@code FAILED} with its {@code failureDetail} and then {@code PURGED} with what went — the
   * {@code pd_decommission} rows exactly as written, one per run and never updated.
   *
   * <p><b>Filtered by the place the id names</b>, name and tier: a run of the same name on another
   * tier is that tier's history. <b>An id with no runs is 200 and an empty list</b>, even one nothing
   * was ever deployed under — the question is what is on record, and "nothing" answers it. A
   * malformed id is the same 400 the decommission door gives.
   *
   * <p>Read by the same callers as {@link #list()}, {@code qits:agent} included: it is history, and
   * an agent checking that a purge went is exactly who asks.
   */
  @GET
  @Path("/{applicationId}/decommissions")
  @Operation(operationId = "listDecommissions", summary = "Every decommission run of an application, oldest first, and what its artifact purge came to")
  @APIResponse(responseCode = "200", description = "The runs, oldest first; empty when none is on record")
  @APIResponse(responseCode = "400", description = "Not an application id")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:agent"})
  public ListDecommissionsResponse listDecommissions(@PathParam("applicationId") String applicationId) {
    return new ListDecommissionsResponse(
        reads.call(
            "The decommission history of " + applicationId,
            () -> retirement.decommissions(applicationId)));
  }

  /**
   * Retire an application that has no successor, completely: the fourth lever (qits-765).
   *
   * <p>Everything a rename cutover does to its predecessor, with nobody taking its place — the
   * newest row and every {@code SPEC_UNREADABLE} one become {@code DECOMMISSIONED} (stamped with who
   * asked), an empty {@code DeploymentActive} makes the edge withdraw its routes and navigation
   * entries, its swarm service is removed, its catalogue row and links, its settings and its idp
   * client (unless a setting still names it) are deleted. <b>Its databases are kept</b>: the
   * postgres claim rows stay, so the data stays claimed by the retired name and nothing drops it.
   *
   * <p><b>A separate door from {@code decommission}, deliberately.</b> That one's contract is "writes
   * a word, deletes nothing, calls no orchestrator, 200" and it refuses a deployed application; this
   * one removes a running service, so it is 202 and queues behind the deploy worker like scale and
   * restart. Every step is idempotent and a failed one is retried on the next observation, so
   * calling it again on an application already retired finishes whatever was left.
   */
  @POST
  @Path("/{applicationId}/retire")
  @Operation(operationId = "retireApplication", summary = "Retire an application with no successor — service, routes, catalogue row, settings and idp client removed, databases kept")
  @APIResponse(responseCode = "202", description = "Queued on the deploy worker; the rows it will settle and the service it will remove are named")
  @APIResponse(responseCode = "400", description = "Not an application id")
  @APIResponse(responseCode = "404", description = "Nothing has ever been deployed for this application, or its tier is gone")
  @APIResponse(responseCode = "409", description = "The deploy worker still has work for it, or it is this deployer's own service")
  public Response retire(
      @PathParam("applicationId") String applicationId, @Context SecurityContext security) {
    ApplicationRetirement.Queued queued = retirement.retire(applicationId, actor(security));
    return Response.accepted()
        .entity(
            new RetireResponse(
                queued.applicationId(),
                queued.applicationName(),
                queued.environmentId(),
                queued.serviceName(),
                queued.deploymentId(),
                queued.previousStatus()))
        .build();
  }

  /**
   * The optional body's repositories, or null for none. Read by hand from a {@code String} rather
   * than bound to {@link DecommissionRequest}, because a bound entity makes the door 415 a request
   * with no {@code Content-Type} — and the empty POST every existing caller sends is exactly that.
   */
  private List<String> repositoriesIn(String body) {
    if (body == null || body.isBlank()) {
      return null;
    }
    DecommissionRequest request;
    try {
      request = json.readValue(body, DecommissionRequest.class);
    } catch (JsonProcessingException wrong) {
      throw new BadRequestException(
          "the decommission body must be {\"repositories\":[\"<repository>\",…]} or absent: "
              + wrong.getOriginalMessage());
    }
    return request == null ? null : request.repositories();
  }

  private static Response accepted(ApplicationScaling.Accepted queued) {
    return Response.accepted()
        .entity(
            new OperationResponse(
                queued.applicationId(),
                queued.applicationName(),
                queued.environmentId(),
                queued.serviceName(),
                queued.deploymentId(),
                queued.replicas()))
        .build();
  }

  /**
   * Who asked, as the row's stamp records it — the forwarded identity and nothing derived. Null
   * outside an authenticated call, which reads as "an operator" and is the honest answer for a
   * posture where the edge asserts the role and not a name.
   */
  private static String actor(SecurityContext security) {
    return security == null || security.getUserPrincipal() == null
        ? null
        : security.getUserPrincipal().getName();
  }
}
