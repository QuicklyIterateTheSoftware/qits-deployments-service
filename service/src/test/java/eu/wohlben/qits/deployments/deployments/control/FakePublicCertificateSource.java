package eu.wohlben.qits.deployments.deployments.control;

import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The suite's stand-in for qits-certificates' A1 (qits-3258): {@code @Mock}, so no {@code
 * @QuarkusTest} dials anything. By default it holds no certificate (every fetch fails, as a
 * qits-certificates that answers 503 does); {@link #hold} gives it one, {@link #holdFor} for a
 * number of fetches only. Reset in {@code @BeforeEach}.
 */
@Mock
@ApplicationScoped
public class FakePublicCertificateSource implements PublicCertificateSource {

  private volatile Held held;
  private final AtomicInteger fetches = new AtomicInteger();
  private final AtomicInteger answers = new AtomicInteger(-1);

  public void reset() {
    held = null;
    fetches.set(0);
    answers.set(-1);
  }

  /** Every fetch answers {@code certificate}; null: none held. */
  public void hold(Held certificate) {
    held = certificate;
    answers.set(-1);
  }

  /** The next {@code count} fetches answer {@code certificate}; every later one fails. */
  public void holdFor(Held certificate, int count) {
    held = certificate;
    answers.set(count);
  }

  public int fetches() {
    return fetches.get();
  }

  @Override
  public Held fetch() {
    fetches.incrementAndGet();
    Held current = held;
    int left = answers.get();
    if (current != null && left == 0) {
      current = null;
    } else if (left > 0) {
      answers.decrementAndGet();
    }
    if (current == null) {
      throw new PublicCertificateException("qits-certificates answered 503 (the suite holds none)");
    }
    return current;
  }
}
