package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.entity.PdPublishOwner;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * Recorded port ownership after a {@code takes_over_publishes_from:} hand-over (qits-3259 T1.3).
 *
 * <p>The taker's ACTIVE deployment records each port it publishes as its own. From then on another
 * application's declared publish of that port is dropped from its deployments with a WARN: the
 * yielding application's next release may still declare the port, and it must neither take it back
 * nor fail on a port somebody else binds. Release order then cannot cause a conflict.
 */
@ApplicationScoped
public class PublishOwners {

  private static final Logger LOG = Logger.getLogger(PublishOwners.class);

  /** Records {@code application} as the holder of each port its {@code publishes} name. */
  public void record(
      String environmentId, String application, String yieldedBy, List<String> publishes) {
    if (environmentId == null || publishes.isEmpty()) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              for (String publish : publishes) {
                String key = portKey(publish);
                if (key == null) {
                  continue;
                }
                String id = PdPublishOwner.idOf(environmentId, key);
                PdPublishOwner row = PdPublishOwner.findById(id);
                boolean fresh = row == null;
                if (fresh) {
                  row = new PdPublishOwner();
                  row.id = id;
                  row.environmentId = environmentId;
                  row.portKey = key;
                }
                row.applicationName = application;
                row.yieldedBy = yieldedBy;
                row.recordedAt = Instant.now();
                if (fresh) {
                  row.persist();
                }
                LOG.infof("%s holds %s, taken over from %s", application, key, yieldedBy);
              }
            });
  }

  /**
   * The ports of {@code environmentId} another application than {@code application} holds. Never
   * throws: a read that fails yields nothing.
   */
  public java.util.Set<String> takenFrom(String environmentId, String application) {
    try {
      java.util.Set<String> taken = new java.util.TreeSet<>();
      ownersIn(environmentId)
          .forEach(
              (port, owner) -> {
                if (!owner.equals(application)) {
                  taken.add(port);
                }
              });
      return taken;
    } catch (RuntimeException e) {
      LOG.warnf("Could not read port ownership for %s: %s", application, e.getMessage());
      return java.util.Set.of();
    }
  }

  /**
   * Forgets the ports {@code application} holds in {@code environmentId}: it was decommissioned,
   * so another application may publish them again. Never throws.
   */
  public void release(String environmentId, String application) {
    if (environmentId == null || application == null) {
      return;
    }
    try {
      long removed =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      PdPublishOwner.delete(
                          "environmentId = ?1 and applicationName = ?2",
                          environmentId,
                          application));
      if (removed > 0) {
        LOG.infof("%s no longer holds its %d taken-over port(s)", application, removed);
      }
    } catch (RuntimeException e) {
      LOG.warnf("Could not forget the ports %s held: %s", application, e.getMessage());
    }
  }

  /** {@code port_key -> application} for one environment. */
  public Map<String, String> ownersIn(String environmentId) {
    if (environmentId == null) {
      return Map.of();
    }
    return QuarkusTransaction.joiningExisting()
        .call(
            () -> {
              Map<String, String> owners = new HashMap<>();
              PdPublishOwner.<PdPublishOwner>list("environmentId", environmentId)
                  .forEach(row -> owners.put(row.portKey, row.applicationName));
              return owners;
            });
  }

  /**
   * {@code shape} without the publishes another application holds in {@code environmentId}, each
   * dropped with a WARN. The shape itself when nothing is dropped. Never throws: an ownership read
   * that fails keeps the shape as declared.
   */
  public DeclaredShape withoutTakenPorts(
      String environmentId, String application, DeclaredShape shape) {
    if (shape == null || shape.publishes().isEmpty()) {
      return shape;
    }
    Map<String, String> owners;
    try {
      owners = ownersIn(environmentId);
    } catch (RuntimeException e) {
      LOG.warnf("Could not read port ownership for %s: %s", application, e.getMessage());
      return shape;
    }
    List<String> kept = new ArrayList<>();
    for (String publish : shape.publishes()) {
      String owner = owners.get(portKey(publish));
      if (owner != null && !owner.equals(application)) {
        LOG.warnf(
            "%s declares the publish %s, but %s took that port over; it is left out",
            application, publish, owner);
      } else {
        kept.add(publish);
      }
    }
    if (kept.size() == shape.publishes().size()) {
      return shape;
    }
    return new DeclaredShape(
        shape.binds(),
        List.copyOf(kept),
        shape.aliases(),
        shape.capAdd(),
        shape.sysctls(),
        shape.replicas(),
        shape.memory());
  }

  /**
   * {@code <published>/<protocol>} of a declared publish ({@code [ip:]host:target[/proto]}), or
   * null for one whose host port is not a number yet ({@code ${QITS_PORT}}) or does not parse.
   */
  public static String portKey(String publish) {
    if (publish == null || publish.contains("${")) {
      return null;
    }
    try {
      return ServiceExtras.publish("publishes", publish.strip()).portKey();
    } catch (RuntimeException e) {
      return null;
    }
  }
}
