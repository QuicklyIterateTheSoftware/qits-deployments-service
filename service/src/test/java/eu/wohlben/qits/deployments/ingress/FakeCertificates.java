package eu.wohlben.qits.deployments.ingress;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * qits-certificates' API A1 for the tests, over TLS from {@link TestCa}: the current certificate
 * with its key to the service's bearer, 304 when {@code If-None-Match} names it.
 */
public final class FakeCertificates implements AutoCloseable {

  /** The bearer the fake accepts; {@link DirectIngressProfile} has the client send it. */
  static final String BEARER = "test-system-bearer";

  private final HttpsServer server;

  private volatile TestCa.Issued current;

  private static final ObjectMapper JSON = new ObjectMapper();

  /** How many certificates it handed out (200). */
  final AtomicInteger answered = new AtomicInteger();

  /** Every {@code If-None-Match} asked with, "" for none, in order. */
  final List<String> asked = new CopyOnWriteArrayList<>();

  private FakeCertificates(TestCa.Issued current) throws Exception {
    this.current = current;
    server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(TestCa.server(TestCa.issue(100, 30, "localhost"))));
    server.createContext(
        "/certificates/api/public-certificate",
        this::answer);
    server.start();
  }

  private void answer(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException {
          String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
          asked.add(ifNoneMatch == null ? "" : ifNoneMatch);
          TestCa.Issued now = this.current;
          if (!("Bearer " + BEARER)
              .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.sendResponseHeaders(401, -1);
          } else if (ifNoneMatch != null && ifNoneMatch.contains("\"" + now.serialHex() + "\"")) {
            exchange.sendResponseHeaders(304, -1);
          } else {
            byte[] body =
                JSON.writeValueAsBytes(
                    Map.of(
                        "kind", "public",
                        "serial", now.serialHex(),
                        "certificate", now.chainPem(),
                        "chain", now.chainPem(),
                        "key", now.keyPem(),
                        "temporary", false,
                        "staging", false));
            answered.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
          exchange.close();
  }

  static FakeCertificates start(TestCa.Issued current) throws Exception {
    return new FakeCertificates(current);
  }

  String url() {
    return "https://"
        + InetAddress.getLoopbackAddress().getHostAddress()
        + ":"
        + server.getAddress().getPort()
        + "/certificates/api/public-certificate";
  }

  void serve(TestCa.Issued next) {
    current = next;
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
