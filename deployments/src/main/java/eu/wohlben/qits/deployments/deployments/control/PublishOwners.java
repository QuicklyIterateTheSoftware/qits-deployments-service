package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdPublishOwner;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jboss.logging.Logger;

/**
 * Recorded port ownership after a {@code takes_over_publishes_from:} hand-over (qits-3259 T1.3).
 *
 * <p>The taker's ACTIVE deployment records each port it publishes as its own. From then on another
 * application's declared publish of that port is dropped from its deployments with a WARN: the
 * yielding application's next release may still declare the port, and it must neither take it back
 * nor fail on a port somebody else binds. Release order then cannot cause a conflict.
 *
 * <p><b>The way back</b> ({@link #settle}). Every ACTIVE deployment sets the application's rows to
 * what it publishes now. A port the taker no longer takes over — its file drops the key or the
 * port, or it is decommissioned — is GIVEN BACK: the row then names the application it was taken
 * from as holder and as {@code yielded_by} (a row whose two names are equal is a given-back port).
 * The driver removes such a port from the taker's live service on that same update ({@link
 * AccessShape#heldPorts}), and adds it to the original owner's live service on its next update,
 * which the deployer queues at once. The original owner's own ACTIVE deployment then deletes the
 * row: nothing is taken any more.
 *
 * <p><b>An owner that is gone gets nothing back</b> (qits-3261). When the application a port was
 * taken from has no standing deployment ({@link #STANDING}) — it was retired, or never deployed in
 * this environment — the port is not given back. If the taker still publishes it, the port stays
 * the taker's and the row stays, so an unwanted release of the retired owner still cannot take it.
 * If the taker no longer publishes it, the row is deleted. The check runs at each settle, so it
 * also repairs rows left by retirements before this rule.
 */
@ApplicationScoped
public class PublishOwners {

  private static final Logger LOG = Logger.getLogger(PublishOwners.class);

  /** The statuses that mean an application is still deployed in a place, or about to be. */
  static final Set<PdDeploymentStatus> STANDING =
      Set.of(
          PdDeploymentStatus.QUEUED,
          PdDeploymentStatus.STARTING,
          PdDeploymentStatus.ACTIVE,
          PdDeploymentStatus.SCALED_TO_ZERO,
          PdDeploymentStatus.GONE);

  @Inject PdDeploymentRepository deployments;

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
   * After an ACTIVE deployment of {@code application} in {@code environmentId}: its rows become
   * exactly what it takes over now.
   *
   * <ul>
   *   <li>A port given back to it is deleted: this deployment published it again.
   *   <li>A port it took over and still takes over ({@code takesOverFrom} set and the port in
   *       {@code publishes}) stays its own; new ones are recorded.
   *   <li>Any other port it took over is given back to the application it was taken from, if that
   *       application still stands. If not, the port stays its own while it publishes it, and the
   *       row is deleted when it does not.
   * </ul>
   *
   * @return the applications something was given back to, each with its ports; empty for nearly
   *     every deployment. Never throws: a failure is a WARN and the next deployment tries again.
   */
  public Map<String, List<String>> settle(
      String environmentId, String application, String takesOverFrom, List<String> publishes) {
    if (environmentId == null || application == null) {
      return Map.of();
    }
    try {
      Set<String> published = new TreeSet<>();
      if (publishes != null) {
        for (String publish : publishes) {
          String key = portKey(publish);
          if (key != null) {
            published.add(key);
          }
        }
      }
      Set<String> keys = takesOverFrom == null ? Set.of() : published;
      Map<String, List<String>> givenBack =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    Map<String, List<String>> back = new TreeMap<>();
                    List<PdPublishOwner> held =
                        PdPublishOwner.list(
                            "environmentId = ?1 and applicationName = ?2",
                            environmentId,
                            application);
                    for (PdPublishOwner row : held) {
                      if (returned(row)) {
                        row.delete();
                        LOG.infof("%s publishes %s again itself", application, row.portKey);
                      } else if (!keys.contains(row.portKey)
                          && !standing(environmentId, row.yieldedBy)) {
                        if (published.contains(row.portKey)) {
                          LOG.infof(
                              "%s keeps %s: %s, which it was taken from, is not deployed any more",
                              application, row.portKey, row.yieldedBy);
                        } else {
                          LOG.infof(
                              "%s no longer publishes %s, and %s, which it was taken from, is not"
                                  + " deployed any more: the record is deleted",
                              application, row.portKey, row.yieldedBy);
                          row.delete();
                        }
                      } else if (!keys.contains(row.portKey)) {
                        LOG.infof(
                            "%s no longer takes %s over: it goes back to %s",
                            application, row.portKey, row.yieldedBy);
                        back.computeIfAbsent(row.yieldedBy, ignored -> new ArrayList<>())
                            .add(row.portKey);
                        row.applicationName = row.yieldedBy;
                        row.recordedAt = Instant.now();
                      }
                    }
                    return back;
                  });
      if (takesOverFrom != null && publishes != null) {
        record(environmentId, application, takesOverFrom, publishes);
      }
      return givenBack;
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not settle the ports %s holds", application);
      return Map.of();
    }
  }

  /**
   * Whether {@code application} has a deployment in {@code environmentId} that still stands. A
   * retired application's rows all say {@code DECOMMISSIONED}; one never deployed has none.
   */
  private boolean standing(String environmentId, String application) {
    return deployments.listByApplication(application, environmentId).stream()
        .anyMatch(row -> STANDING.contains(row.status));
  }

  /** Whether {@code row} is a port given back to its original owner. */
  static boolean returned(PdPublishOwner row) {
    return row.applicationName != null && row.applicationName.equals(row.yieldedBy);
  }

  /**
   * The ports {@code application} holds in {@code environmentId}, taken over or given back
   * ({@link AccessShape#heldPorts}). Never throws: a read that fails yields nothing.
   */
  public Set<String> heldBy(String environmentId, String application) {
    if (environmentId == null || application == null) {
      return Set.of();
    }
    try {
      Set<String> held = new TreeSet<>();
      ownersIn(environmentId)
          .forEach(
              (port, owner) -> {
                if (owner.equals(application)) {
                  held.add(port);
                }
              });
      return held;
    } catch (RuntimeException e) {
      LOG.warnf("Could not read the ports %s holds: %s", application, e.getMessage());
      return Set.of();
    }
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
   * {@code application} was retired in {@code environmentId}: every port it took over goes back to
   * the application it was taken from ({@link #settle} with nothing taken over), and a port given
   * back to it is forgotten. The original owner gets the port on its next update; a row whose
   * original owner is not deployed any more is deleted. Ports other applications took from it stay
   * theirs. Never throws.
   */
  public void release(String environmentId, String application) {
    if (environmentId == null || application == null) {
      return;
    }
    Map<String, List<String>> back = settle(environmentId, application, null, List.of());
    if (!back.isEmpty()) {
      LOG.infof(
          "%s was decommissioned: its taken-over ports go back %s; each gets them on its next"
              + " deployment",
          application, back);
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
