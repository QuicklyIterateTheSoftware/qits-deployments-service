package eu.wohlben.qits.deployments.deployments.entity;

import eu.wohlben.qits.eventstream.Uncaused;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.ColumnTransformer;

/**
 * What one released version's {@code .config/qits/public.yml} claimed (qits-3262). See V31.
 */
@Uncaused
@Entity
@Table(name = "pd_public_declaration")
public class PdPublicDeclaration extends PanacheEntityBase {

  @Id public String id;

  @Column(name = "application_name", nullable = false, length = 64)
  public String applicationName;

  @Column(nullable = false, length = 64)
  public String version;

  /** The prefixes as a JSON array; null exactly when the file was refused. */
  @Column(columnDefinition = "jsonb")
  @ColumnTransformer(write = "?::jsonb")
  public String claims;

  @Column(columnDefinition = "text")
  public String refused;

  @Column(name = "read_at", nullable = false)
  public Instant readAt;

  public static String idOf(String applicationName, String version) {
    return applicationName + "@" + version;
  }
}
