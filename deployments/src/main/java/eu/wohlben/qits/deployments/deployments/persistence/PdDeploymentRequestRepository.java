package eu.wohlben.qits.deployments.deployments.persistence;

import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentRequest;
import eu.wohlben.qits.deployments.deployments.entity.PdQualityGate;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Panache DAO for {@link PdDeploymentRequest}.
 *
 * <p>Every listing orders by {@code seq desc} — V6's identity column — for {@link
 * PdDeploymentRepository}'s reason: {@code createdAt} is not unique and the requests of one release
 * land in one tick, so a {@code createdAt desc, id desc} order would swap them at random.
 */
@ApplicationScoped
public class PdDeploymentRequestRepository
    implements PanacheRepositoryBase<PdDeploymentRequest, String> {

  /** One application's requests, newest-first — its whole release history on this instance. */
  public List<PdDeploymentRequest> listByApplicationNewestFirst(String applicationName) {
    return list("applicationName = ?1 order by seq desc", applicationName);
  }

  /**
   * The tiers where a request of this application waits for its gate: held for approval, not yet
   * approved or declined. Such a request has no deployment row yet (qits-3629).
   */
  public List<String> environmentsWithUnsettledRequests(String applicationName) {
    return getEntityManager()
        .createQuery(
            "select distinct r.environmentId from PdDeploymentRequest r"
                + " where r.applicationName = :applicationName and r.gateSettledAt is null",
            String.class)
        .setParameter("applicationName", applicationName)
        .getResultList();
  }

  /**
   * The newest request of {@code applicationName} that names its repository by NAME (V30 on) and
   * whose deployment went live: the repository the application is bound to (qits-3259). A request
   * that never ran — refused, failed, held — binds nothing, so a refused squatter cannot take the
   * name over by being refused. A row written before V30 binds nothing either: its {@code repo_id}
   * alone cannot be trusted (pre-identity rows stored the repository NAME there), so each
   * application's binding starts with its first release after this version.
   */
  public Optional<PdDeploymentRequest> latestWithRepositoryOf(String applicationName) {
    return getEntityManager()
        .createQuery(
            "select r from PdDeploymentRequest r, PdDeployment d where d.id = r.deploymentId"
                + " and r.applicationName = :applicationName"
                + " and r.repoName is not null"
                + " and d.status in :live order by r.seq desc",
            PdDeploymentRequest.class)
        .setParameter("applicationName", applicationName)
        .setParameter(
            "live",
            List.of(
                PdDeploymentStatus.ACTIVE,
                PdDeploymentStatus.SUPERSEDED,
                PdDeploymentStatus.SCALED_TO_ZERO))
        .setMaxResults(1)
        .getResultList()
        .stream()
        .findFirst();
  }

  /**
   * The project the application was last released from (qits-2907): the {@code projectId} of its
   * newest request that names one, as its {@code SoftwareRelease} carried it. Empty for an
   * application no request ever named a project for — a hand-announced or bootstrapped one.
   */
  public Optional<String> latestProjectIdOf(String applicationName) {
    return getEntityManager()
        .createQuery(
            "select r.projectId from PdDeploymentRequest r"
                + " where r.applicationName = :applicationName and r.projectId is not null"
                + " order by r.seq desc",
            String.class)
        .setParameter("applicationName", applicationName)
        .setMaxResults(1)
        .getResultList()
        .stream()
        .findFirst();
  }

  /**
   * One tier's requests across every application asked for in it, newest-first — the read surface's
   * listing, and the platform plane's requests are in it for the reason its deployments are: a
   * platform service is deployed into the main environment and its request names that tier.
   *
   * <p>{@code environment_id} is nullable and the null is never matched here, exactly as on {@link
   * PdDeploymentRepository#listByEnvironmentNewestFirst}: a request written before V8 on an install
   * with no designated tier carries one, and {@code environment_id = null} matches nothing in SQL
   * anyway.
   */
  public List<PdDeploymentRequest> listByEnvironmentNewestFirst(String environmentId) {
    return list("environmentId = ?1 order by seq desc", environmentId);
  }

  /** The same listing narrowed to one application — "what has this service been asked for here". */
  public List<PdDeploymentRequest> listByEnvironmentAndApplicationNewestFirst(
      String environmentId, String applicationName) {
    return list(
        "environmentId = ?1 and applicationName = ?2 order by seq desc",
        environmentId,
        applicationName);
  }

  /**
   * One PROJECT's requests across every application and every tier, newest-first — the listing the
   * project-scoped screen reads.
   *
   * <p><b>{@code project_id} is a foreign identity and is not resolved here</b>, exactly like {@code
   * repo_id} beside it: this component holds no project rows and never asks qits-projects whether
   * one exists. So a project nothing was ever released for answers with an empty list, which is the
   * honest answer — "no release of this project reached this platform" — rather than a 404 about a
   * row this schema does not have.
   *
   * <p>It is unscoped by tier on purpose. A project's releases enter at whatever tier the platform
   * designates, and the designation moves; a listing narrowed to today's entry tier would silently
   * lose everything asked for before it moved.
   *
   * <p>It takes every form one project is named by — its UUID and its slug (qits-3081). A request is
   * stored under the UUID, but one written while qits-projects could not be read keeps the slug its
   * release carried, and must still list.
   */
  public List<PdDeploymentRequest> listByProjectNewestFirst(Collection<String> projectIds) {
    if (projectIds.isEmpty()) {
      return List.of();
    }
    return list("projectId in ?1 order by seq desc", projectIds);
  }

  /**
   * Every request written for one released version of one repository, newest-first — the join a
   * release page follows to ask "what did this release deploy".
   *
   * <p>The pair is {@code (repo_id, version)} rather than {@code (applicationName, version)} because
   * the caller is holding a release request over in qits-projects, which knows a repository and a
   * version and nothing about the name this platform deploys under — the application name may be the
   * repository's, or the spec's {@code application:} override, and only this table knows which.
   *
   * <p>More than one row is an ordinary answer rather than a surprise: one version is asked for once
   * per place, and a redeploy of the same version writes a second request. Newest first, so the
   * first result is the one a reader means.
   *
   * <p><b>The main application's rows only</b>: a release whose spec names {@code variants:} also
   * writes rows for each variant's application under the same pair, and those are not the release's
   * own deployment (qits-1976). They are found by their application name instead, or through
   * {@link #listByRepoAndVersionNewestFirst} by a reader that asked for them.
   */
  public List<PdDeploymentRequest> listMainByRepoAndVersionNewestFirst(
      String repoId, String version) {
    return list(
        "repoId = ?1 and version = ?2 and variant is null order by seq desc", repoId, version);
  }

  /**
   * {@link #listMainByRepoAndVersionNewestFirst}'s release, WITH its variants' rows (qits-2296) —
   * every request under the pair, main and variant alike, interleaved newest-first by {@code seq}.
   *
   * <p>It is the listing for a reader that waits on the whole release rather than reading its own
   * deployment off the newest row: the main application deploys before its variants are queued,
   * and its rows name the variants declared ({@link PdDeploymentRequest#declaredVariants}), so such
   * a reader waits until each named variant has a terminal row here. A reader that takes the newest
   * row as the release's verdict must keep using the main-only listing, for qits-1976's reason.
   */
  public List<PdDeploymentRequest> listByRepoAndVersionNewestFirst(String repoId, String version) {
    return list("repoId = ?1 and version = ?2 order by seq desc", repoId, version);
  }

  /**
   * Whether this exact version of this application has already been asked for anywhere.
   *
   * <p><b>The idempotence guard of the acceptance ledger's re-drive</b> ({@code OwedReleaseSweep}):
   * an obligation whose request row already exists was met by the process that died holding it, and
   * announcing it again would mint a second request and a second deployment of one version. It is
   * asked of the requests rather than of the deployments for {@link #requestedVersionsOf}'s reason — a
   * request is written the moment a release is accepted for a place, so it records "this was done
   * here" even for a deployment that then failed.
   *
   * <p>Environment-blind on purpose: the question is about the release, and a release accepted for
   * several places wrote a row per place. One is enough to know it was not lost.
   */
  public boolean existsFor(String applicationName, String version) {
    return count("applicationName = ?1 and version = ?2", applicationName, version) > 0;
  }

  /**
   * How many of this exact version's requests reached a DECISION — the half of {@link #existsFor}
   * that a restart can make wrong (qits-1803).
   *
   * <p>A request is written at the start of the worker's {@code deploy()}, so a process replaced
   * between that write and the cutover leaves a request whose deployment the next boot's sweep
   * settles {@code FAILED} with {@code interrupted} set: nothing ever decided it. {@link
   * #existsFor} alone reads that as "met", and the release is never deployed. So a request counts
   * here unless it points at a deployment carrying that flag:
   *
   * <ul>
   *   <li><b>a deployment that is not interrupted</b> — {@code ACTIVE}, {@code DECOMMISSIONED},
   *       {@code SUPERSEDED}, an ordinary {@code FAILED} — is an outcome somebody can read;
   *   <li><b>no deployment at all</b> ({@code deployment_id} null) is a refusal — the gate's, or a
   *       release that declares no spec — and a refusal is a decision too;
   *   <li><b>a deployment that has since gone</b> counts, conservatively: nothing says it was
   *       interrupted, and re-driving on an absence is how a version deploys twice;
   *   <li><b>an interrupted row that is no longer {@code FAILED}</b> counts too. The flag is set
   *       beside that word and nothing clears it, so a row something later moved — an operator's
   *       scale on the newest row of a place writes a status — answers by its status, which is
   *       the newer statement.
   * </ul>
   *
   * <p>Zero with {@link #existsFor} true is therefore exactly "asked for, and every attempt was cut
   * off by a restart" — the one shape the owed sweep may re-drive. Environment-blind for {@link
   * #existsFor}'s reason: the question is about the release.
   */
  public long countDecidedFor(String applicationName, String version) {
    return getEntityManager()
        .createQuery(
            "select count(r) from PdDeploymentRequest r"
                + " where r.applicationName = :applicationName and r.version = :version"
                + " and not exists (select d.id from PdDeployment d"
                + "   where d.id = r.deploymentId and d.interrupted = true and d.status = :failed)",
            Long.class)
        .setParameter("applicationName", applicationName)
        .setParameter("version", version)
        .setParameter("failed", PdDeploymentStatus.FAILED)
        .getSingleResult();
  }

  /**
   * Every version this application was ever asked for, whatever the gate said and whatever became
   * of it — {@code ReleaseTips} takes the NEWEST of them by {@code Versions}, the version order.
   *
   * <p><b>It is the cross-restart floor of the monotonic collapse</b> ({@code ReleaseTips}), and it
   * is asked of the REQUESTS rather than of the deployments on purpose: a request is written the
   * moment a release is accepted, before the spec read and before anything is queued, so it records
   * "this version was seen here" even for a release that then failed to deploy. A floor read off
   * deployment rows alone would let a stale catch-up replay a version whose newer sibling never got
   * as far as a container.
   *
   * <p><b>Every version, not the newest ROW (qits-2779).</b> This used to answer the version of the
   * request with the highest {@code seq}, which is the newest version only while every request is a
   * forward step. A rollback ({@code POST /applications/{id}/rollback}) writes a request at an OLDER
   * version, and the newest row would then have lowered the floor to it: after a restart, a stale
   * catch-up of the version rolled away from — or any release between the two — would have passed
   * the collapse and deployed the place forward again, undoing a person's rollback with nobody
   * asking. The floor is the highest version ever requested, which a rollback can never lower.
   */
  public List<String> requestedVersionsOf(String applicationName) {
    return getEntityManager()
        .createQuery(
            "select distinct r.version from PdDeploymentRequest r"
                + " where r.applicationName = :applicationName and r.version is not null",
            String.class)
        .setParameter("applicationName", applicationName)
        .getResultList();
  }

  /**
   * An APPROVED request for this exact (application, tier, version), if one exists — what the
   * quality gate asks before holding a release (qits-2268): a version a person already approved in
   * that place is not held again when it is re-announced. Newest first, so the answer names the
   * approval a reader would look for.
   */
  public Optional<PdDeploymentRequest> findApproved(
      String applicationName, String environmentId, String version) {
    return find(
            "applicationName = ?1 and environmentId = ?2 and version = ?3 and approvedAt is not null"
                + " order by seq desc",
            applicationName,
            environmentId,
            version)
        .firstResultOptional();
  }

  /**
   * Every request of one release request ({@code qits-ci-service-rr-12}), locked {@code
   * PESSIMISTIC_WRITE} in {@code seq} order — what a decline (qits-2271) settles together and checks
   * for an approval. Inside the caller's transaction; the fixed order is what keeps two declines of
   * the same release from locking each other's rows the other way round.
   */
  public List<PdDeploymentRequest> listByReleaseRequestLocked(String releaseRequestQualifiedId) {
    return find("releaseRequestQualifiedId = ?1 order by seq", releaseRequestQualifiedId)
        .withLock(LockModeType.PESSIMISTIC_WRITE)
        .list();
  }

  /**
   * Every request still held for a person (qits-2803): asked to hold, its gate unanswered, and no
   * issue filed for it yet — what {@code HoldIssues} files an issue for. Oldest first.
   */
  public List<PdDeploymentRequest> listHeldWithoutIssue() {
    return list(
        "deployHold = true and gateSettledAt is null and qualityGate <> ?1 and holdIssue is null"
            + " order by seq",
        PdQualityGate.MET);
  }

  /** Every request whose hold issue this component filed and has not resolved yet (qits-2803). */
  public List<PdDeploymentRequest> listWithOpenHoldIssue() {
    return list("holdIssue is not null and holdIssueResolvedAt is null order by seq");
  }

  /** Every storage id ({@code repoId}) recorded alongside this repository name, distinct. */
  public List<String> repoIdsOfRepositoryName(String repositoryName) {
    return getEntityManager()
        .createQuery(
            "select distinct r.repoId from PdDeploymentRequest r"
                + " where r.repoName = :repositoryName and r.repoId is not null",
            String.class)
        .setParameter("repositoryName", repositoryName)
        .getResultList();
  }

  /**
   * Every application name requested for this repository (by {@code repoName}, {@code repoId}, or
   * any resolved {@code repoId}), distinct and sorted (qits-3743). Covers both {@code application:}
   * overrides and declared variants.
   */
  public List<String> applicationNamesOfRepository(
      String repositoryName, Collection<String> repoIds) {
    if (repoIds.isEmpty()) {
      return getEntityManager()
          .createQuery(
              "select distinct r.applicationName from PdDeploymentRequest r"
                  + " where r.repoName = :repositoryName or r.repoId = :repositoryName"
                  + " order by r.applicationName",
              String.class)
          .setParameter("repositoryName", repositoryName)
          .getResultList();
    }
    return getEntityManager()
        .createQuery(
            "select distinct r.applicationName from PdDeploymentRequest r"
                + " where r.repoName = :repositoryName or r.repoId = :repositoryName"
                + " or r.repoId in :repoIds"
                + " order by r.applicationName",
            String.class)
        .setParameter("repositoryName", repositoryName)
        .setParameter("repoIds", repoIds)
        .getResultList();
  }

  /**
   * Every pending deployment request associated with this repository or its applications,
   * newest-first (qits-3743): either the gate has not settled ({@code gateSettledAt is null}) or
   * the deployment it produced is still in flight.
   */
  public List<PdDeploymentRequest> listPendingForRepository(
      String repositoryName,
      Collection<String> repoIds,
      Collection<String> applicationNames,
      Collection<PdDeploymentStatus> inFlightStatuses) {
    StringBuilder jpql =
        new StringBuilder(
            "select r from PdDeploymentRequest r"
                + " where (r.repoName = :repositoryName or r.repoId = :repositoryName");
    if (!repoIds.isEmpty()) {
      jpql.append(" or r.repoId in :repoIds");
    }
    if (!applicationNames.isEmpty()) {
      jpql.append(" or r.applicationName in :applicationNames");
    }
    jpql.append(") and (r.gateSettledAt is null");
    if (!inFlightStatuses.isEmpty()) {
      jpql.append(
          " or exists (select d.id from PdDeployment d"
              + " where d.id = r.deploymentId and d.status in :inFlight)");
    }
    jpql.append(") order by r.seq desc");
    var query =
        getEntityManager()
            .createQuery(jpql.toString(), PdDeploymentRequest.class)
            .setParameter("repositoryName", repositoryName);
    if (!repoIds.isEmpty()) {
      query.setParameter("repoIds", repoIds);
    }
    if (!applicationNames.isEmpty()) {
      query.setParameter("applicationNames", applicationNames);
    }
    if (!inFlightStatuses.isEmpty()) {
      query.setParameter("inFlight", inFlightStatuses);
    }
    return query.getResultList();
  }
}
