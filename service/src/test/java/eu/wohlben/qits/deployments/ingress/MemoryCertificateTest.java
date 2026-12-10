package eu.wohlben.qits.deployments.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.math.BigInteger;
import java.net.URL;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.Test;

/**
 * The certificate in memory (qits-3258): the service starts from the deployer's files, ignores a
 * newer certificate that covers no served name the held one lacks, refuses an invalid pair while it
 * keeps serving the held one, and serves a valid one that adds a name from the next handshake on,
 * with no restart. The fake qits-certificates is polled every second.
 */
@QuarkusTest
@TestProfile(MemoryCertificateTest.Profile.class)
class MemoryCertificateTest {

  /** A served name the deployer's {@code *.qits.example.test} does not cover. */
  static final String OTHER = "other." + DirectIngressProfile.DOMAIN;

  public static class Profile extends DirectIngressProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> values = new HashMap<>(super.getConfigOverrides());
      values.put("qits.certificates.client.poll", "1s");
      return values;
    }

    @Override
    public List<TestResourceEntry> testResources() {
      return List.of(new TestResourceEntry(Resource.class));
    }
  }

  /** The deployer's files and variables, and qits-certificates holding a covered certificate. */
  public static class Resource extends DirectIngressResource {

    private FakeCertificates fake;

    @Override
    public Map<String, String> start() {
      Map<String, String> values = new HashMap<>(super.start());
      try {
        fake = FakeCertificates.start(TestCa.issue(2, 40, "*.qits." + DirectIngressProfile.DOMAIN));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      values.put("qits.certificates.client.url", fake.url());
      values.put("QITS_SERVED_HOSTS", DirectIngressProfile.HOST + "," + OTHER);
      return values;
    }

    @Override
    public void inject(QuarkusTestResourceLifecycleManager.TestInjector testInjector) {
      super.inject(testInjector);
      testInjector.injectIntoFields(
          fake, new QuarkusTestResourceLifecycleManager.TestInjector.MatchesType(FakeCertificates.class));
    }

    @Override
    public void stop() {
      super.stop();
      if (fake != null) {
        fake.close();
      }
    }
  }

  FakeCertificates fake;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @Test
  void aNewCertificateIsServedOnTheNextHandshakeAndABadOneIsNot() throws Exception {
    // A: the deployer's files. A newer certificate that adds no served name is handed out, then
    // the poll asks again (naming both serials, so 304), and it is never served.
    waitFor(
        "the covered certificate and a poll after it",
        () -> fake.answered.get() >= 1 && fake.asked.size() >= 2);
    assertEquals(BigInteger.ONE, servedSerial(), "a covered certificate was taken");

    // An invalid pair that would otherwise be taken (it adds other.example.test): the key is not the
    // leaf's. It is refused, named in the next ask, and A stays served.
    TestCa.Issued good = TestCa.issue(4, 50, "*.qits." + DirectIngressProfile.DOMAIN, OTHER);
    TestCa.Issued broken =
        new TestCa.Issued(
            good.serial(),
            good.certificate(),
            good.keys(),
            good.chainPem(),
            TestCa.issue(5, 50, OTHER).keyPem());
    fake.serve(broken);
    waitFor("the refusal", () -> askedWith(broken));
    assertEquals(BigInteger.ONE, servedSerial(), "an invalid pair was taken");

    // B: one that covers other.example.test is taken at the next poll, and the next handshake gets
    // it, with no restart.
    TestCa.Issued wider = TestCa.issue(6, 60, "*.qits." + DirectIngressProfile.DOMAIN, OTHER);
    fake.serve(wider);
    waitFor("the new certificate on a new handshake", () -> wider.serial().equals(servedSerial()));

    // The swap is acknowledged: the holder asks again with the new serial.
    waitFor("the acknowledgement", () -> askedWith(wider));
  }

  /** Whether an ask after an answer named this serial in If-None-Match. */
  private boolean askedWith(TestCa.Issued issued) {
    return fake.asked.stream().anyMatch(asked -> asked.contains("\"" + issued.serialHex() + "\""));
  }

  /** The serial the TLS listener presents on a new connection. */
  private BigInteger servedSerial() {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {new AnyServer()}, null);
      try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(tls.getHost(), tls.getPort())) {
        SSLParameters parameters = socket.getSSLParameters();
        parameters.setServerNames(List.of(new SNIHostName(DirectIngressProfile.HOST)));
        socket.setSSLParameters(parameters);
        socket.startHandshake();
        return ((X509Certificate) socket.getSession().getPeerCertificates()[0]).getSerialNumber();
      }
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static void waitFor(String what, BooleanSupplier done) throws InterruptedException {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
    while (!done.getAsBoolean()) {
      if (Instant.now().isAfter(deadline)) {
        fail("never: " + what);
      }
      Thread.sleep(100);
    }
    assertTrue(done.getAsBoolean());
  }

  /** The test reads the certificate the server presents; it does not judge it. */
  private static final class AnyServer implements X509TrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }
}
