package eu.wohlben.qits.deployments.deployments.entity;

import eu.wohlben.qits.eventstream.Uncaused;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.ColumnTransformer;

/** The public claim table in force (qits-3262), one row. See V31. */
@Uncaused
@Entity
@Table(name = "pd_public_claim_table")
public class PdPublicClaimTable extends PanacheEntityBase {

  public static final String ID = "public";

  @Id public String id;

  @Column(nullable = false)
  public long version;

  @Column(name = "content_hash", nullable = false, columnDefinition = "text")
  public String contentHash;

  @Column(nullable = false, columnDefinition = "jsonb")
  @ColumnTransformer(write = "?::jsonb")
  public String body;

  @Column(name = "built_at", nullable = false)
  public Instant builtAt;
}
