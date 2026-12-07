package eu.wohlben.qits.deployments.ingress;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;

/**
 * What every caller test needs to talk to the service the way a caller does (qits-3260): a request
 * on the plain port (where the edge proxies) or on 443 (where a caller lands after the cutover),
 * with the Host the caller names, and the credentials the mock idp vouches for.
 */
abstract class IngressCallers {

  static final String HOST = DirectIngressProfile.HOST;

  static final String LANDING = "https://qits." + DirectIngressProfile.DOMAIN;

  static final String SESSION = "qits-session=session-0001";

  /** Both ports a caller reaches: false is 8080, true is 443. */
  static final boolean[] PORTS = {false, true};

  MockIdp idp;

  @Inject Vertx vertx;

  @TestHTTPResource("/")
  URL plain;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  record Answer(int status, byte[] body, MultiMap headers) {
    String text() {
      return new String(body, StandardCharsets.UTF_8);
    }
  }

  @BeforeEach
  void freshIdp() {
    idp.reset();
  }

  /** idp answers every {@code qits_tok_} introspection with a JWT holding {@code roles}. */
  void stubIntrospection(String... roles) {
    String jwt = idp.token().audience("qits-platform").groups(roles).mint();
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));
  }

  /** idp answers every client-credentials grant with a JWT holding {@code roles}. */
  void stubGrant(String... roles) {
    String jwt = idp.token().audience("qits-platform").groups(roles).mint();
    idp.service().stub("POST", "/idp/token", Map.of("access_token", jwt, "expires_in", 300));
  }

  /** idp knows the browser's session. */
  void stubSession() {
    idp.service()
        .stub(
            "POST",
            "/idp/api/sessions/introspect",
            Map.of(
                "userId",
                "0190b6a0-0000-7000-8000-000000000001",
                "expiresAt",
                Instant.now().plusSeconds(3600).toString()));
  }

  String jwt(String... roles) {
    return idp.token().audience("qits-platform").groups(roles).mint();
  }

  static Map<String, String> bearer(String token) {
    return headers("Authorization", "Bearer " + token);
  }

  static Map<String, String> basic(String pair) {
    return headers(
        "Authorization",
        "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
  }

  static Map<String, String> headers(String... pairs) {
    Map<String, String> headers = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      headers.put(pairs[i], pairs[i + 1]);
    }
    return headers;
  }

  static Map<String, String> with(Map<String, String> headers, String... pairs) {
    Map<String, String> all = new LinkedHashMap<>(headers);
    all.putAll(headers(pairs));
    return all;
  }

  static String port(boolean ssl) {
    return ssl ? "443" : "8080";
  }

  Answer send(boolean ssl, HttpMethod method, String path, Map<String, String> headers)
      throws Exception {
    return send(ssl, method, path, headers, null, HOST);
  }

  Answer send(boolean ssl, HttpMethod method, String path, Map<String, String> headers, byte[] body)
      throws Exception {
    return send(ssl, method, path, headers, body, HOST);
  }

  Answer send(
      boolean ssl,
      HttpMethod method,
      String path,
      Map<String, String> headers,
      byte[] body,
      String host)
      throws Exception {
    URL base = ssl ? tls : plain;
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setSsl(ssl)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setKeepAlive(false));
    try {
      RequestOptions options =
          new RequestOptions()
              .setMethod(method)
              .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
              .setHost(host)
              .setPort(base.getPort())
              .setURI(path);
      headers.forEach(options::putHeader);
      return client
          .request(options)
          .compose(
              request ->
                  (body == null ? request.send() : request.send(Buffer.buffer(body)))
                      .compose(
                          response ->
                              response
                                  .body()
                                  .map(
                                      bytes ->
                                          new Answer(
                                              response.statusCode(),
                                              bytes.getBytes(),
                                              response.headers()))))
          .toCompletionStage()
          .toCompletableFuture()
          .get(30, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }
}
