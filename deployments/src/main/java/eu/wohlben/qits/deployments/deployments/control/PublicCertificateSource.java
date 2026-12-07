package eu.wohlben.qits.deployments.deployments.control;

import java.util.List;

/**
 * qits-certificates' public certificate WITH its key (qits-3258, contract A1): {@code GET
 * https://<env>-qits-certificates:8443/certificates/api/public-certificate} with this component's
 * own {@code qits:system} bearer. The one implementation is {@code HttpPublicCertificateSource};
 * the suite's is {@code FakePublicCertificateSource}.
 */
public interface PublicCertificateSource {

  /**
   * The certificate qits-certificates holds now.
   *
   * @throws PublicCertificateException when it cannot be fetched: no bearer, no answer, a 503 (none
   *     held yet), or any other refusal. The message never carries the key.
   */
  Held fetch();

  /**
   * One certificate.
   *
   * @param serial the canonical serial: lower-case hex, no leading zero digits
   * @param names the names it covers, wildcards included
   * @param chainPem the leaf and its intermediates
   * @param keyPem the private key, PKCS#8 PEM
   */
  record Held(String serial, List<String> names, String chainPem, String keyPem) {

    public Held {
      names = names == null ? List.of() : List.copyOf(names);
    }

    /** Never the key. */
    @Override
    public String toString() {
      return "Held[serial=" + serial + ", names=" + names + "]";
    }
  }

  /** Why a fetch failed. */
  class PublicCertificateException extends RuntimeException {
    public PublicCertificateException(String message) {
      super(message);
    }

    public PublicCertificateException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
