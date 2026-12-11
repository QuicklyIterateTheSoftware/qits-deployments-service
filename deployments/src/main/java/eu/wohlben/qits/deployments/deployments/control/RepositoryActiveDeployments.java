package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.dto.RepositoryActiveDeploymentsDto;
import eu.wohlben.qits.deployments.deployments.dto.RepositoryActiveDeploymentsDto.ActiveApplication;
import eu.wohlben.qits.deployments.deployments.dto.RepositoryActiveDeploymentsDto.PendingRequest;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRequestRepository;
import eu.wohlben.qits.deployments.deployments.persistence.PdOwedReleaseRepository;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import eu.wohlben.qits.deployments.environments.error.BadRequestException;
import eu.wohlben.qits.deployments.environments.persistence.PdEnvironmentRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Determines whether a repository currently has any active (non-decommissioned) deployment or
 * pending deployment request (qits-3743), so peers such as qits-projects can refuse archiving a
 * repository that is still deployed.
 *
 * <p><b>How a repository maps to applications.</b> A repository may deploy under its own name,
 * under an {@code application:} override in {@code deployments.yml}, or with {@code variants:}, so
 * the set of associated application names is the union of:
 *
 * <ul>
 *   <li>{@code repositoryName} itself (direct match against {@code pd_deployment.application_name}
 *       and {@code pd_service.name}),
 *   <li>every {@code pd_owed_release.application_name} whose {@code repo_name} or {@code repo_id}
 *       matches {@code repositoryName}, and
 *   <li>every {@code pd_deployment_request.application_name} whose {@code repo_name}, {@code
 *       repo_id}, or resolved {@code repo_id} matches {@code repositoryName}.
 * </ul>
 *
 * <p><b>What counts as active.</b> Matches {@link ApplicationRetirement} and {@link
 * RequestLifecycle}:
 *
 * <ul>
 *   <li>For each {@code (applicationName, environmentId)} place, if the newest deployment is {@code
 *       DECOMMISSIONED}, the place is retired unless a {@code SPEC_UNREADABLE} row still retries.
 *   <li>Otherwise, if the newest deployment — or an earlier deployment still serving beneath a
 *       later {@code FAILED}/{@code ROLLED_BACK} attempt — is in {@link #ACTIVE_STATUSES} ({@code
 *       ACTIVE}, {@code SCALED_TO_ZERO}, {@code QUEUED}, {@code STARTING}, {@code
 *       SPEC_UNREADABLE}), the place is reported active.
 *   <li>Every deployment request for the repository or its applications that is still pending per
 *       {@link RequestLifecycle#isPending} (unsettled gate, or pointing to a {@code QUEUED}, {@code
 *       STARTING}, or {@code SPEC_UNREADABLE} deployment) is reported in {@code pendingRequests}.
 * </ul>
 */
@ApplicationScoped
public class RepositoryActiveDeployments {

  /**
   * The deployment statuses that mean an application is still deployed or in flight: {@link
   * ApplicationRetirement}'s serving ({@code ACTIVE}, {@code SCALED_TO_ZERO}) and in-flight ({@code
   * QUEUED}, {@code STARTING}) sets plus {@code SPEC_UNREADABLE}, which is re-attempted on the
   * observation cadence until superseded or decommissioned.
   */
  private static final Set<PdDeploymentStatus> ACTIVE_STATUSES =
      Set.of(
          PdDeploymentStatus.ACTIVE,
          PdDeploymentStatus.SCALED_TO_ZERO,
          PdDeploymentStatus.QUEUED,
          PdDeploymentStatus.STARTING,
          PdDeploymentStatus.SPEC_UNREADABLE);

  private static final Comparator<ActiveApplication> APPLICATION_ORDER =
      Comparator.comparing(ActiveApplication::applicationName)
          .thenComparing(
              ActiveApplication::environmentName,
              Comparator.nullsFirst(Comparator.naturalOrder()));

  @Inject PdOwedReleaseRepository owedReleases;
  @Inject PdDeploymentRequestRepository requests;
  @Inject PdDeploymentRepository deployments;
  @Inject PdEnvironmentRepository environments;

  private record Place(String applicationName, String environmentId) {}

  /**
   * Checks whether {@code repositoryName} currently has any active deployment or pending deployment
   * request. Bracketed with {@code joiningExisting} like every read in this component's control
   * layer.
   */
  public RepositoryActiveDeploymentsDto check(String repositoryName) {
    if (repositoryName == null || repositoryName.isBlank()) {
      throw new BadRequestException("repositoryName is required");
    }
    return QuarkusTransaction.joiningExisting().call(() -> inspect(repositoryName));
  }

  private RepositoryActiveDeploymentsDto inspect(String repositoryName) {
    Map<String, String> environmentNames = new LinkedHashMap<>();
    for (PdEnvironment environment : environments.listNewestFirst()) {
      environmentNames.put(environment.id, environment.name);
    }

    Set<String> repoIds = new LinkedHashSet<>();
    repoIds.addAll(owedReleases.repoIdsOfRepositoryName(repositoryName));
    repoIds.addAll(requests.repoIdsOfRepositoryName(repositoryName));

    TreeSet<String> applicationNames = new TreeSet<>();
    applicationNames.add(repositoryName);
    applicationNames.addAll(owedReleases.applicationNamesOfRepository(repositoryName));
    applicationNames.addAll(requests.applicationNamesOfRepository(repositoryName, repoIds));

    List<ActiveApplication> activeApplications =
        findActiveApplications(applicationNames, environmentNames);
    List<PendingRequest> pendingRequests =
        findPendingRequests(repositoryName, repoIds, applicationNames, environmentNames);

    boolean active = !activeApplications.isEmpty() || !pendingRequests.isEmpty();
    return new RepositoryActiveDeploymentsDto(
        repositoryName, active, activeApplications, pendingRequests);
  }

  private List<ActiveApplication> findActiveApplications(
      Set<String> applicationNames, Map<String, String> environmentNames) {
    Map<Place, List<PdDeployment>> byPlace = new LinkedHashMap<>();
    for (PdDeployment row : deployments.listByApplicationsNewestFirst(applicationNames)) {
      Place place = new Place(row.applicationName, row.environmentId);
      byPlace.computeIfAbsent(place, ignored -> new ArrayList<>()).add(row);
    }

    List<ActiveApplication> active = new ArrayList<>();
    for (Map.Entry<Place, List<PdDeployment>> entry : byPlace.entrySet()) {
      Place place = entry.getKey();
      List<PdDeployment> rows = entry.getValue();
      PdDeploymentStatus activeStatus = activeStatusOf(rows);
      if (activeStatus != null) {
        active.add(
            new ActiveApplication(
                place.applicationName(),
                environmentNameOf(place.environmentId(), environmentNames),
                activeStatus.name()));
      }
    }
    active.sort(APPLICATION_ORDER);
    return List.copyOf(active);
  }

  private static PdDeploymentStatus activeStatusOf(List<PdDeployment> newestFirst) {
    if (newestFirst.isEmpty()) {
      return null;
    }
    PdDeployment newest = newestFirst.get(0);
    if (newest.status == PdDeploymentStatus.DECOMMISSIONED) {
      // Retired/decommissioned place: only an unsettled SPEC_UNREADABLE retry could still move.
      for (PdDeployment row : newestFirst) {
        if (row.status == PdDeploymentStatus.SPEC_UNREADABLE) {
          return PdDeploymentStatus.SPEC_UNREADABLE;
        }
      }
      return null;
    }
    if (ACTIVE_STATUSES.contains(newest.status)) {
      return newest.status;
    }
    // Newest attempt did not converge (e.g. FAILED / ROLLED_BACK / IMAGE_MISSING): an earlier row
    // in this place may still be ACTIVE or SCALED_TO_ZERO because cutover never decommissioned it.
    for (PdDeployment row : newestFirst) {
      if (ACTIVE_STATUSES.contains(row.status)) {
        return row.status;
      }
    }
    return null;
  }

  private List<PendingRequest> findPendingRequests(
      String repositoryName,
      Set<String> repoIds,
      Set<String> applicationNames,
      Map<String, String> environmentNames) {
    List<PdDeploymentRequest> candidates =
        requests.listPendingForRepository(
            repositoryName, repoIds, applicationNames, RequestLifecycle.IN_FLIGHT);
    if (candidates.isEmpty()) {
      return List.of();
    }

    Set<String> deploymentIds = new LinkedHashSet<>();
    for (PdDeploymentRequest request : candidates) {
      if (request.deploymentId != null) {
        deploymentIds.add(request.deploymentId);
      }
    }
    Map<String, PdDeployment> deploymentsById = new LinkedHashMap<>();
    for (PdDeployment deployment : deployments.listByIds(deploymentIds)) {
      deploymentsById.put(deployment.id, deployment);
    }

    List<PendingRequest> pending = new ArrayList<>();
    for (PdDeploymentRequest request : candidates) {
      PdDeployment deployment =
          request.deploymentId == null ? null : deploymentsById.get(request.deploymentId);
      if (!RequestLifecycle.isPending(request, deployment)) {
        continue;
      }
      String status =
          request.gateSettledAt == null
              ? (request.deployHold ? "HELD" : "PENDING")
              : deployment.status.name();
      pending.add(
          new PendingRequest(
              request.id,
              request.applicationName,
              environmentNameOf(request.environmentId, environmentNames),
              status));
    }
    return List.copyOf(pending);
  }

  private static String environmentNameOf(
      String environmentId, Map<String, String> environmentNames) {
    if (environmentId == null) {
      return null;
    }
    return environmentNames.getOrDefault(environmentId, environmentId);
  }
}
