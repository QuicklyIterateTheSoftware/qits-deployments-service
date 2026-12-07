package eu.wohlben.qits.deployments.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpMethod;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * qits-deployments' callers through the gate (qits-3260), on 8080 (where the edge and the wire
 * alias land) and on 443 (where they land after the cutover), each in the credential form its code
 * sends:
 *
 * <ul>
 *   <li>qits-edge's route table follower ({@code GET /edge-routes/public|private}, wire alias): its
 *       client-credentials JWT ({@code qits:system}). Every edge's routes come from here.
 *   <li>qits-bootstrap ({@code PdApi}, wire alias): a {@code qits:system} JWT on the release event;
 *       its junk-bearer readiness probe still gets the 401 it waits for.
 *   <li>qits-artifacts' gc, qits-orchestrator and qits-maintenance ({@code GET /pins}): their
 *       {@code qits:system} JWT.
 *   <li>The landing app: a person's JWT with CORS.
 *   <li>The {@code qits} CLI and its MCP service: a person's JWT, or a {@code qits_tok_}.
 *   <li>A signed-in browser on swagger-ui ({@code api-docs}), with the {@code qits-session} cookie.
 *   <li>The deployer's probe: health, with no credential.
 * </ul>
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  private static final String API = "/deployments/api";

  @Test
  void theEdgesReadTheirRouteTables() throws Exception {
    Map<String, String> edge = bearer(jwt("qits:system"));
    for (boolean ssl : PORTS) {
      for (String table : new String[] {"public", "private"}) {
        Answer answer = send(ssl, HttpMethod.GET, API + "/edge-routes/" + table, edge);
        // The route's own answer: no table is built in this test, so it says 503 and why.
        assertEquals(503, answer.status(), port(ssl) + " " + table + ": " + answer.text());
        assertTrue(answer.text().contains("route table"), answer.text());
      }
    }
  }

  @Test
  void theBootstrapsReleaseEventReachesTheRoute() throws Exception {
    byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
    for (boolean ssl : PORTS) {
      Answer answer =
          send(
              ssl,
              HttpMethod.POST,
              API + "/events/software-released",
              with(bearer(jwt("qits:system")), "Content-Type", "application/json"),
              empty);
      // An empty event is refused by the route (400), never by the gate or the role check.
      assertNotEquals(401, answer.status(), port(ssl) + ": " + answer.text());
      assertNotEquals(403, answer.status(), port(ssl) + ": " + answer.text());
    }
  }

  @Test
  void theBootstrapsJunkBearerProbeStillGets401() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          401, send(ssl, HttpMethod.GET, API + "/pins", bearer("not-a-token")).status(), port(ssl));
    }
  }

  @Test
  void thePeersReadThePins() throws Exception {
    for (boolean ssl : PORTS) {
      Answer answer = send(ssl, HttpMethod.GET, API + "/pins", bearer(jwt("qits:system")));
      assertEquals(200, answer.status(), port(ssl) + ": " + answer.text());
    }
  }

  @Test
  void theLandingPageReadsWithAPersonsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              API + "/deployments",
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "GET",
                  "Access-Control-Request-Headers", "authorization"));
      assertEquals(204, preflight.status(), port(ssl));
      Answer read =
          send(
              ssl,
              HttpMethod.GET,
              API + "/environments",
              with(bearer(jwt("qits:admin")), "Origin", LANDING));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
      assertEquals(LANDING, read.headers().get("Access-Control-Allow-Origin"), port(ssl));
    }
  }

  @Test
  void theCliReadsWithACommissionedToken() throws Exception {
    stubIntrospection("qits:agent");
    for (boolean ssl : PORTS) {
      Answer read = send(ssl, HttpMethod.GET, API + "/environments", bearer("qits_tok_agent-0001"));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerWithItsCookie() throws Exception {
    stubSession();
    for (boolean ssl : PORTS) {
      Map<String, String> cookie = headers("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/deployments/q/openapi", cookie).status());
      assertEquals(200, send(ssl, HttpMethod.GET, "/deployments/q/swagger-ui/", cookie).status());
      assertEquals(
          401, send(ssl, HttpMethod.GET, API + "/environments", cookie).status(), port(ssl));
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200,
          send(ssl, HttpMethod.GET, "/deployments/q/health/ready", Map.of()).status(),
          port(ssl));
      assertEquals(
          401,
          send(ssl, HttpMethod.GET, API + "/edge-routes/public", Map.of()).status(),
          port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/pins", Map.of()).status(), port(ssl));
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(
                true,
                HttpMethod.GET,
                "/deployments/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
  }
}
