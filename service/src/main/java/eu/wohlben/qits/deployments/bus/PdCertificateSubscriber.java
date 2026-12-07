package eu.wohlben.qits.deployments.bus;

import eu.wohlben.qits.deployments.deployments.control.CertificateRollout;
import eu.wohlben.qits.eventstream.QitsDurableEventListener;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * The third bus door (qits-3258): qits-certificates' {@code CertificateIssued} and {@code
 * CertificateExpiring}, consumed durably and handed to {@link CertificateRollout}, which redeploys
 * the {@code certificate_reload: restart} services they concern.
 *
 * <p><b>It does not replay the log</b> ({@link #replayFromEpoch()} false): an old certificate
 * event would redeploy services for a certificate that is long replaced. A fresh consumer starts at
 * the head; the next daily {@code CertificateExpiring} covers what it missed.
 *
 * <p>The rollout reads and queues on the deployments datasource, so it runs with the claim
 * transaction (on the eventstream datasource) suspended. A payload that does not read is a WARN and
 * a settled event; the rollout itself never throws.
 */
@ApplicationScoped
public class PdCertificateSubscriber implements QitsDurableEventListener {

  private static final Logger LOG = Logger.getLogger(PdCertificateSubscriber.class);

  static final String ISSUED = "CertificateIssued";

  static final String EXPIRING = "CertificateExpiring";

  /** This consumer's storage key. Never change it: a new value is a new consumer. */
  static final String CONSUMER_ID = "pd-certificate-rollout";

  /** E1, as qits-certificates publishes it; unknown fields are ignored. */
  public record CertificateIssuedPayload(
      String kind,
      String serial,
      String previousSerial,
      List<String> names,
      List<String> addedNames,
      List<String> removedNames,
      String notBefore,
      String notAfter,
      Boolean staging,
      String source) {}

  /** E2, as qits-certificates publishes it. */
  public record CertificateExpiringPayload(
      String kind, String holder, String serial, String notAfter, String currentSerial) {}

  @Inject CertificateRollout rollout;

  @Override
  public String consumerId() {
    return CONSUMER_ID;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(ISSUED, EXPIRING);
  }

  @Override
  public boolean replayFromEpoch() {
    return false;
  }

  @Override
  public void onFrame(EventFrame frame) {
    try {
      if (ISSUED.equals(frame.name())) {
        CertificateIssuedPayload issued =
            CanonicalJson.payloadTo(frame.payload(), CertificateIssuedPayload.class);
        if (!isPublic(issued.kind())) {
          return;
        }
        CertificateRollout.Issued event =
            new CertificateRollout.Issued(
                issued.serial(),
                issued.previousSerial(),
                issued.names(),
                issued.addedNames(),
                issued.removedNames(),
                issued.staging());
        QuarkusTransaction.suspendingExisting().run(() -> rollout.issued(event));
      } else if (EXPIRING.equals(frame.name())) {
        CertificateExpiringPayload expiring =
            CanonicalJson.payloadTo(frame.payload(), CertificateExpiringPayload.class);
        if (!isPublic(expiring.kind())) {
          return;
        }
        CertificateRollout.Expiring event =
            new CertificateRollout.Expiring(
                expiring.holder(), expiring.serial(), expiring.currentSerial());
        QuarkusTransaction.suspendingExisting().run(() -> rollout.expiring(event));
      }
    } catch (RuntimeException e) {
      LOG.warnf("%s %s could not be handled and is skipped: %s", frame.name(), frame.id(), e.getMessage());
    }
  }

  /** Only the public certificate; a missing kind reads as public. */
  private static boolean isPublic(String kind) {
    return kind == null || "public".equals(kind);
  }
}
