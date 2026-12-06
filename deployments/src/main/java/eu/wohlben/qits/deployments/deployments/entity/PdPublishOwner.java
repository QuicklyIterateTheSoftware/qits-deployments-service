package eu.wohlben.qits.deployments.deployments.entity;

import eu.wohlben.qits.db.exposure.Technical;
import eu.wohlben.qits.eventstream.Uncaused;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * Which application holds a published host port it took over from another (qits-3259 T1.3). See
 * V29 for the rule it drives.
 */
@Uncaused
@Technical(reason = "deployer bookkeeping: it only filters the publishes of later deployments")
@Entity
@Table(name = "pd_publish_owner")
public class PdPublishOwner extends PanacheEntityBase {

  @Id public String id;

  @Column(name = "environment_id", nullable = false)
  public String environmentId;

  @Column(name = "port_key", nullable = false, length = 16)
  public String portKey;

  @Column(name = "application_name", nullable = false, length = 64)
  public String applicationName;

  @Column(name = "yielded_by", nullable = false, length = 64)
  public String yieldedBy;

  @Column(name = "recorded_at", nullable = false)
  public Instant recordedAt;

  public static String idOf(String environmentId, String portKey) {
    return environmentId + "|" + portKey;
  }
}
