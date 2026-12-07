package eu.wohlben.qits.deployments.certificateshost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.control.PublicCertificateSource;
import eu.wohlben.qits.deployments.githost.GitHostBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.trust.PlatformTrust;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * qits-certificates' public certificate with its key (qits-3258, contract A1), over the JDK {@link
 * HttpClient}: {@code GET qits.deployments.certificates.url} with this component's own {@code qits}
 * client bearer ({@link GitHostBearer}, a {@code qits:system} JWT whose principal is {@code
 * application:qits-deployments}). The TLS listener's server certificate is checked against the
 * platform anchors alone ({@link PlatformTrust#anchorsOnly()}), with the host name.
 *
 * <p>Nothing here logs or puts the key into an exception message.
 */
@ApplicationScoped
public class HttpPublicCertificateSource implements PublicCertificateSource {

  static final int DETAIL_MAX_CHARS = 200;

  private static final ObjectMapper JSON = new ObjectMapper();

  @ConfigProperty(name = "qits.deployments.certificates.url")
  String url;

  @ConfigProperty(name = "qits.deployments.certificates.timeout-seconds")
  long timeoutSeconds;

  @Inject QitsHttpClients clients;

  @Inject GitHostBearer bearer;

  @Inject PlatformTrust trust;

  private volatile HttpClient client;

  private HttpClient client() {
    HttpClient existing = client;
    if (existing == null) {
      synchronized (this) {
        existing = client;
        if (existing == null) {
          HttpClient.Builder builder =
              HttpClient.newBuilder()
                  .version(HttpClient.Version.HTTP_1_1)
                  .connectTimeout(Duration.ofSeconds(timeoutSeconds));
          // No trust outside CDI: the pact's mock server speaks plain HTTP.
          if (trust != null) {
            builder.sslContext(anchorsOnly());
          }
          existing = clients.wrap(builder.build());
          client = existing;
        }
      }
    }
    return existing;
  }

  private SSLContext anchorsOnly() {
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {trust.anchorsOnly()}, null);
      return context;
    } catch (Exception e) {
      throw new PublicCertificateException("no TLS context for qits-certificates: " + e, e);
    }
  }

  @Override
  public Held fetch() {
    if (url == null || url.isBlank()) {
      throw new PublicCertificateException("no address is configured for qits-certificates");
    }
    String target = url.strip();
    String token =
        bearer
            .token()
            .filter(value -> !value.isBlank())
            .orElseThrow(
                () ->
                    new PublicCertificateException(
                        "no machine bearer from the `qits` oidc client to GET " + target + " with"));
    HttpResponse<String> response;
    try {
      response =
          client()
              .send(
                  HttpRequest.newBuilder(URI.create(target))
                      .timeout(Duration.ofSeconds(timeoutSeconds))
                      .header("Authorization", "Bearer " + token)
                      .header("Accept", "application/json")
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PublicCertificateException("interrupted while calling GET " + target, e);
    } catch (Exception e) {
      throw new PublicCertificateException("could not GET " + target + ": " + e, e);
    }
    if (response.statusCode() != 200) {
      // An error body never carries the key; it is cut short all the same.
      throw new PublicCertificateException(
          "qits-certificates answered " + response.statusCode() + " to GET " + target
              + detailOf(response.body()));
    }
    return parse(response.body());
  }

  /** A1's body as a {@link Held}. Package-private for the test. */
  static Held parse(String body) {
    JsonNode node;
    try {
      node = JSON.readTree(body == null ? "" : body);
    } catch (Exception e) {
      // Not the body: it may hold the key.
      throw new PublicCertificateException("qits-certificates answered no JSON");
    }
    if (node == null || !node.isObject()) {
      throw new PublicCertificateException("qits-certificates answered no JSON object");
    }
    List<String> names = new ArrayList<>();
    node.path("names").forEach(name -> names.add(name.asText()));
    String chain = text(node, "chain");
    return new Held(
        text(node, "serial"), names, chain == null ? text(node, "certificate") : chain, text(node, "key"));
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static String detailOf(String body) {
    if (body == null || body.isBlank()) {
      return "";
    }
    String stripped = body.strip();
    return ": "
        + (stripped.length() > DETAIL_MAX_CHARS
            ? stripped.substring(0, DETAIL_MAX_CHARS) + "…"
            : stripped);
  }
}
