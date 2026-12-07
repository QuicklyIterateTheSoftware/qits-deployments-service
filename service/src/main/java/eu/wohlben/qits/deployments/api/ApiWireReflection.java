package eu.wohlben.qits.deployments.api;

import eu.wohlben.qits.deployments.deployments.control.ArtifactPurge;
import eu.wohlben.qits.deployments.deployments.control.EdgeRouteTables;
import eu.wohlben.qits.deployments.deployments.control.EgressDeclarationParser;
import eu.wohlben.qits.deployments.deployments.control.EgressGrantTables;
import eu.wohlben.qits.deployments.deployments.control.PublicClaimTables;
import eu.wohlben.qits.deployments.deployments.dto.EdgeRouteStatusDto;
import eu.wohlben.qits.deployments.deployments.dto.EdgeRouteTableDto;
import eu.wohlben.qits.deployments.deployments.dto.EgressGrantTableDto;
import eu.wohlben.qits.deployments.deployments.dto.ResolverDriftDto;
import eu.wohlben.qits.deployments.deployments.dto.SplitCheckDto;
import eu.wohlben.qits.deployments.deployments.dto.PdDatabaseMoveDto;
import eu.wohlben.qits.deployments.deployments.dto.PdDecommissionDto;
import eu.wohlben.qits.deployments.deployments.dto.PdDeploymentDto;
import eu.wohlben.qits.deployments.deployments.dto.PdDeploymentRequestDto;
import eu.wohlben.qits.deployments.deployments.dto.PdIdpClientClaimDto;
import eu.wohlben.qits.deployments.deployments.dto.PdPinDto;
import eu.wohlben.qits.deployments.deployments.dto.PdSettingDto;
import eu.wohlben.qits.deployments.deployments.dto.PdSettingsPreviewDto;
import eu.wohlben.qits.deployments.deployments.dto.PublicClaimTableDto;
import eu.wohlben.qits.deployments.deployments.entity.PdQualityGate;
import eu.wohlben.qits.deployments.environments.dto.PdApplicationDto;
import eu.wohlben.qits.deployments.environments.dto.PdEnvironmentDto;
import eu.wohlben.qits.deployments.environments.dto.PdLinkedServiceDto;
import eu.wohlben.qits.deployments.environments.dto.PdServiceDto;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Native-image reflection registration for every type Jackson touches on this API. Several
 * controllers return {@code Response.entity(...)}, which hides the entity types from the build-time
 * analysis — so in the native binary, serialization fails at runtime with a 500 while every JVM
 * test stays green. Measured, not theoretical: qits-serviceregistry's first live {@code PUT
 * /services/{name}} answered 500 on exactly this. Some of these types happen to be reachable today
 * through other paths; they are all listed anyway, because which ones the analysis finds is an
 * implementation detail no test guards.
 */
@RegisterForReflection(
    targets = {
      PdEnvironmentController.CreateEnvironmentRequest.class,
      PdEnvironmentController.UpdateEnvironmentRequest.class,
      PdEnvironmentController.ApplicationSpec.class,
      PdEnvironmentController.EnvironmentResponse.class,
      PdEnvironmentController.ListEnvironmentsResponse.class,
      PdEnvironmentController.ListLinksResponse.class,
      PdServiceController.UpsertServiceRequest.class,
      PdServiceController.ServiceResponse.class,
      PdServiceController.ListServicesResponse.class,
      PdApplicationController.ListApplicationsResponse.class,
      PdApplicationController.ScaleRequest.class,
      PdApplicationController.OperationResponse.class,
      PdApplicationController.StartResponse.class,
      PdApplicationController.RedeployResponse.class,
      PdApplicationController.RollbackRequest.class,
      PdApplicationController.RollbackResponse.class,
      PdApplicationController.RetirementResponse.class,
      PdApplicationController.DecommissionRequest.class,
      ArtifactPurge.RemovedArtifact.class,
      PdApplicationController.RetireResponse.class,
      PdApplicationController.ListDecommissionsResponse.class,
      PdDatabaseMoveController.MoveRequest.class,
      PdDatabaseMoveController.MoveResponse.class,
      PdDatabaseMoveController.ListMovesResponse.class,
      PdDeploymentController.ListDeploymentsResponse.class,
      PdDeploymentRequestController.ListDeploymentRequestsResponse.class,
      PdDeploymentRequestController.DeploymentRequestResponse.class,
      PdDeploymentRequestController.DeclineRequest.class,
      PdPinController.ListPinsResponse.class,
      PdSettingController.PutSettingRequest.class,
      PdSettingController.ListSettingsResponse.class,
      PdIdpClientClaimController.ListIdpClientClaimsResponse.class,
      PdIdpClientClaimDto.class,
      PdEventController.SoftwareReleasedEvent.class,
      PdEnvironmentDto.class,
      PdApplicationDto.class,
      PdServiceDto.class,
      PdLinkedServiceDto.class,
      PdDeploymentDto.class,
      PdDecommissionDto.class,
      PdDatabaseMoveDto.class,
      PdDeploymentRequestDto.class,
      PdPinDto.class,
      PdSettingDto.class,
      PdSettingsPreviewDto.class,
      PdSettingsPreviewDto.PreviewEntry.class,
      PdSettingsPreviewDto.PreviewChange.class,
      PdQualityGate.class,
      EdgeRouteStatusDto.class,
      EdgeRouteStatusDto.EdgeTarget.class,
      EdgeRouteTableDto.class,
      EdgeRouteTableDto.Application.class,
      EdgeRouteTableDto.Endpoint.class,
      EdgeRouteTableDto.Navigation.class,
      EdgeRouteTableDto.Withdrawn.class,
      EdgeRouteTables.Content.class,
      EgressGrantTableDto.class,
      EgressGrantTableDto.Route.class,
      EgressGrantTableDto.Refused.class,
      EgressGrantTables.Content.class,
      EgressDeclarationParser.Route.class,
      PublicClaimTableDto.class,
      PublicClaimTableDto.Claim.class,
      PublicClaimTableDto.Refused.class,
      PublicClaimTables.Content.class,
      ResolverDriftDto.class,
      ResolverDriftDto.DriftedService.class,
      SplitCheckDto.class,
      SplitCheckDto.Bridged.class,
      SplitCheckDto.Misplaced.class,
      SplitCheckDto.PrivateApp.class
    })
final class ApiWireReflection {

  private ApiWireReflection() {}
}
