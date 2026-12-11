package eu.wohlben.qits.deployments.deployments.dto;

import java.util.List;

/**
 * {@code GET /deployments/api/repositories/{repositoryName}/active} (qits-3743): whether a
 * repository currently has any active (non-decommissioned) deployment or pending deployment
 * request, so callers such as qits-projects can refuse archiving a repository that is still
 * deployed.
 *
 * @param repository the repository name asked about
 * @param active {@code true} iff {@code applications} is non-empty or {@code pendingRequests} is
 *     non-empty
 * @param applications active or in-flight deployed applications associated with the repository;
 *     never null
 * @param pendingRequests unsettled or in-flight deployment requests associated with the repository;
 *     never null
 */
public record RepositoryActiveDeploymentsDto(
    String repository,
    boolean active,
    List<ActiveApplication> applications,
    List<PendingRequest> pendingRequests) {

  public RepositoryActiveDeploymentsDto {
    applications = applications == null ? List.of() : List.copyOf(applications);
    pendingRequests = pendingRequests == null ? List.of() : List.copyOf(pendingRequests);
  }

  /**
   * One deployed application place that is still live or in flight.
   *
   * @param applicationName the application name as deployed
   * @param environmentName the environment name, or the environment id if the tier row no longer
   *     exists, or null when the row carries no environment
   * @param status the deployment status ({@code ACTIVE}, {@code SCALED_TO_ZERO}, {@code QUEUED},
   *     {@code STARTING}, or {@code SPEC_UNREADABLE})
   */
  public record ActiveApplication(
      String applicationName, String environmentName, String status) {}

  /**
   * One unsettled or in-flight deployment request.
   *
   * @param id the deployment request id
   * @param applicationName the application name requested
   * @param environmentName the environment name, or the environment id if the tier row no longer
   *     exists, or null when the row carries no environment
   * @param status {@code HELD} or {@code PENDING} while the gate is unsettled, or the in-flight
   *     deployment status ({@code QUEUED}, {@code STARTING}, {@code SPEC_UNREADABLE})
   */
  public record PendingRequest(
      String id, String applicationName, String environmentName, String status) {}
}
