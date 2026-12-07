package eu.wohlben.qits.deployments.deployments.entity;

import eu.wohlben.qits.eventstream.CausationStamp;
import eu.wohlben.qits.eventstream.CausedRow;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * One place asking for one released version: <b>this version of this application, here</b>. Written
 * by the release intake before anything is queued, and the row that decides whether a deployment
 * happens at all.
 *
 * <p><b>It is not a deployment and must not become one.</b> {@link PdDeployment} is an execution
 * record — a container, a health gate, a terminal word — and it belongs to the worker's state
 * machine from the moment it is written. This is the decision in front of it: a release announces a
 * version, the platform records that it was asked for, a gate answers, and only a {@link
 * PdQualityGate#MET} answer produces the deployment this row then points at. The gate answers yes
 * immediately unless the release asked to be held for a person's approval (qits-2268).
 *
 * <p><b>It points at the deployment, never the reverse</b> ({@link #deploymentId}, nullable). The
 * request is the cause and is written first, so it cannot hold a key to a row that does not exist
 * yet — and {@code pd_deployment} keeps the exact shape every existing reader of it has. A request
 * with a null {@code deploymentId} and a settled gate is a refusal, which is the whole record of a
 * release that did not ship.
 *
 * <p><b>Every foreign identity here is a plain string with no FK</b> — the application name, the
 * tier, the repository, the deployment — which is {@code pd_deployment}'s stance verbatim and V1's
 * rule for this schema. A request outlives the catalogue row and the tier that described it.
 *
 * <p><b>A {@link CausedRow}, and the cause is set EXPLICITLY.</b> The row is written on {@code
 * pd-deploy-worker}, behind the queue hop the intake made, and {@code CausationScope} is a
 * ThreadLocal that does not follow work across an executor — so {@link CausationStamp} would record
 * null on every one of these. The subscriber reads the frame's id on its own thread and it travels
 * as data, exactly as it does for {@link PdDeployment}.
 */
@Entity
@Table(name = "pd_deployment_request")
@EntityListeners(CausationStamp.class)
public class PdDeploymentRequest extends PanacheEntityBase implements CausedRow {

  @Id public String id;

  /** See the class javadoc; the platform's uniform column, never part of any constraint. */
  @Column(name = "causation_id")
  public UUID causationId;

  @Override
  public UUID causationId() {
    return causationId;
  }

  @Override
  public void causationId(UUID id) {
    this.causationId = id;
  }

  /** What was asked for, by the name this platform deploys it under. */
  @Column(name = "application_name", nullable = false, length = 64)
  public String applicationName;

  /**
   * The released coordinate — the CalVer stamp ({@code 2026.903.113443}) the release minted, which
   * is also the git tag it pushed and the tag the image carries. Never a commit sha: a request is
   * about a version, and the version is what makes two requests comparable.
   */
  @Column(nullable = false, length = 64)
  public String version;

  /** Where it was asked for, or null for the platform plane — {@code pd_deployment}'s null. */
  @Column(name = "environment_id")
  public String environmentId;

  /**
   * The package the release announced, verbatim and registry-unqualified ({@code qits/qits-ci}).
   * The application name was derived from it, and it is kept so a reader can see the derivation
   * rather than re-perform it. Null on a request made through the manual door, which names an
   * application directly.
   */
  @Column(name = "package_name", length = 255)
  public String packageName;

  /**
   * What the release request declared its priority to be, carried down from qits-projects through
   * qits-ci's release join — <b>recorded, and read by nothing that decides anything</b>. The deploy
   * worker is FIFO and stays FIFO; this is the column the queue-ordering feature will read the day
   * there is one, and until then it is what a person sees on the request.
   *
   * <p><b>A display-only String rather than an enum, and no check constraint</b>: the vocabulary
   * ({@code LOWEST … BLOCKING}) is qits-projects' and a copy here would be a second spelling of
   * somebody else's decision. A word this component has never heard of is stored verbatim, exactly
   * as {@link PdDeploymentStatus}'s column takes a status this build did not know about.
   *
   * <p><b>Nullable, never backfilled, and never validated in a way that could refuse a release.</b>
   * Null means "the release stated none" — every release cut before the field existed, every event
   * replayed from before it, and every announcement through the manual door that did not bother. An
   * advisory badge must not be able to fail a deployment, so an overlong value is dropped with a
   * WARN one layer up rather than throwing; see {@code ReleasePriorities}.
   */
  @Column(length = 32)
  public String priority;

  /**
   * Whether the release request asked to HOLD this deployment for a person's approval (qits-2268,
   * V22). A held request is {@code UNMET} with {@link #gateSettledAt} null until {@code POST
   * /deployment-requests/{id}/approve} answers it. False is every release that did not say — on the
   * wire the key is absent — and every row from before the column.
   */
  @Column(name = "deploy_hold", nullable = false)
  public boolean deployHold;

  /**
   * The release request this release came from ({@code qits-ci-service-rr-12}), as qits-ci
   * forwarded it; null when it named none. Recorded, resolved by nobody — a foreign identity like
   * {@link #repoId}.
   */
  @Column(name = "release_request_qualified_id", columnDefinition = "text")
  public String releaseRequestQualifiedId;

  /** Who approved a held request — the caller's principal name — or null: nobody did. */
  @Column(name = "approved_by", columnDefinition = "text")
  public String approvedBy;

  /** When a held request was approved, or null. Set together with {@link #approvedBy}. */
  @Column(name = "approved_at")
  public Instant approvedAt;

  /**
   * Who declined a held request — the caller's principal name — or null: nobody did (qits-2271,
   * V25). A decline settles the gate {@code UNMET} for good; it never writes {@link #approvedBy}.
   */
  @Column(name = "declined_by", columnDefinition = "text")
  public String declinedBy;

  /** When a held request was declined, or null. Set together with {@link #declinedBy}. */
  @Column(name = "declined_at")
  public Instant declinedAt;

  /**
   * The qualified id of the issue this component filed at qits-projects for a held request
   * (qits-2803, V28), or null: none filed (yet). See {@code HoldIssues}.
   */
  @Column(name = "hold_issue", columnDefinition = "text")
  public String holdIssue;

  /** When this component resolved {@link #holdIssue}, or null while it is open. */
  @Column(name = "hold_issue_resolved_at")
  public Instant holdIssueResolvedAt;

  /**
   * The variant this request deploys ({@code private} for {@code qits-edge-private}), or null for
   * the main application of the release (qits-1976). One release of a repository with {@code
   * variants:} writes rows for several applications under one {@code (repoId, version)}; this is
   * what tells the release's own deployment apart from its variants', so the by-release listing can
   * leave the variants out unless it is asked for them ({@code includeVariants}, qits-2296).
   */
  @Column(length = 64)
  public String variant;

  /**
   * The variants the release's main file declares under {@code variants:}, comma-separated in the
   * file's order (qits-2296, V26) — set on the MAIN application's rows only, and null on every
   * other row: a release with no variants, a variant's own row, a main file that could not be read,
   * and every row from before the column.
   *
   * <p>It exists for the reader waiting on a whole release. The main application deploys to {@code
   * ACTIVE} before its variants are queued, so a by-release listing read at that moment holds no
   * variant rows yet; this is what says rows for these names are still to come. A variant name is
   * an application-name suffix and holds no comma, so the split is exact.
   */
  @Column(name = "declared_variants", columnDefinition = "text")
  public String declaredVariants;

  /** The repository the release came from, in the git host's own storage key. Resolved by nobody. */
  @Column(name = "repo_id")
  public String repoId;

  /** The project that repository belongs to, when the release carried one. */
  @Column(name = "project_id")
  public String projectId;

  /** The repository's name, as the release stated it (V30, qits-3259); null before that. */
  @Column(name = "repo_name")
  public String repoName;

  /**
   * Whether this request may proceed. See {@link PdQualityGate}: {@code MET}, unless the release was
   * held ({@link #deployHold}) or declared no spec.
   */
  @Enumerated(EnumType.STRING)
  @Column(name = "quality_gate", nullable = false, length = 32)
  public PdQualityGate qualityGate;

  /** What the gate said, in words. Null on an ordinary release's silent yes. */
  @Column(name = "gate_detail", columnDefinition = "text")
  public String gateDetail;

  /** The deployment this request produced, or null: nothing was queued, and the gate says why. */
  @Column(name = "deployment_id")
  public String deploymentId;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;

  /** When the gate answered. Null while nothing has: a request held for approval (qits-2268). */
  @Column(name = "gate_settled_at")
  public Instant gateSettledAt;

  /**
   * When the {@code DeploymentFailed} of a release refused before it had a deployment was announced
   * (qits-3256). Null on every other row, and while that announcement has not gone out.
   */
  @Column(name = "refusal_announced_at")
  public Instant refusalAnnouncedAt;

  /**
   * The listing tiebreak, assigned by the database (V6's identity column) and never written here —
   * so it reads null on a freshly persisted instance. {@link PdDeployment#seq}'s reasoning, for the
   * same reason: the requests of one release are recorded in one tick.
   */
  @Column(name = "seq", insertable = false, updatable = false)
  public Long seq;
}
