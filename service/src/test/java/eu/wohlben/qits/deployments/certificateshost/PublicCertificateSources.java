package eu.wohlben.qits.deployments.certificateshost;

import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import java.util.Optional;

/** {@link HttpPublicCertificateSource} outside CDI, at one address — for the pact. */
public final class PublicCertificateSources {

  private PublicCertificateSources() {}

  /**
   * @param url the full address of A1, {@code …/certificates/api/public-certificate}
   * @param bearer the token presented, without its {@code Bearer } prefix
   */
  public static HttpPublicCertificateSource at(String url, String bearer) {
    HttpPublicCertificateSource source = new HttpPublicCertificateSource();
    source.url = url;
    source.timeoutSeconds = 5;
    source.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    source.bearer = () -> Optional.of(bearer);
    return source;
  }
}
