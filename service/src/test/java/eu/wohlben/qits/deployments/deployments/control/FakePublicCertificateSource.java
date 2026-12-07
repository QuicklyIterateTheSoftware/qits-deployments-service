package eu.wohlben.qits.deployments.deployments.control;

import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The suite's stand-in for qits-certificates' A1 (qits-3258): {@code @Mock}, so no {@code
 * @QuarkusTest} dials anything. By default it holds no certificate (every fetch fails, as a
 * qits-certificates that answers 503 does), so a {@code tls: wildcard} deployment goes on without
 * one; {@link #hold} gives it one. Reset in {@code @BeforeEach}.
 */
@Mock
@ApplicationScoped
public class FakePublicCertificateSource implements PublicCertificateSource {

  private volatile Held held;
  private final AtomicInteger fetches = new AtomicInteger();

  public void reset() {
    held = null;
    fetches.set(0);
  }

  /** Every fetch answers {@code certificate}; null: none held. */
  public void hold(Held certificate) {
    held = certificate;
  }

  public int fetches() {
    return fetches.get();
  }

  @Override
  public Held fetch() {
    fetches.incrementAndGet();
    Held current = held;
    if (current == null) {
      throw new PublicCertificateException("qits-certificates answered 503 (the suite holds none)");
    }
    return current;
  }
}
