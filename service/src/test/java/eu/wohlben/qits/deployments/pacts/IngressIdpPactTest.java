package eu.wohlben.qits.deployments.pacts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import eu.wohlben.qits.ingress.IdpCalls;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The gate's idp rows of {@link Contracts}, made by qits-ingress-core's own {@link IdpCalls}
 * against the pact mock server, so the pact holds what the library really sends.
 * qits-mirror-service's test of the same name, with the two session rows added.
 */
@QuarkusTest
@TestProfile(IngressIdpPactTest.MockIdp.class)
class IngressIdpPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  static final String PORT_PROPERTY = "eu.wohlben.qits.deployments.ingress-idp-mock-port";

  /** The library pointed at the mock server, with the service client the introspect states name. */
  public static class MockIdp implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      String[] pair = decode(params(Contracts.GATE_INTROSPECT).get("authorization"));
      return Map.of(
          "qits.ingress.idp.url",
          "http://127.0.0.1:" + port() + "/idp",
          "qits.ingress.idp.issuer",
          "http://127.0.0.1:" + port(),
          "qits.ingress.idp.client-id",
          pair[0],
          "qits.ingress.idp.client-secret",
          pair[1],
          "qits.ingress.idp.retry-window",
          "0s");
    }
  }

  @Inject IdpCalls calls;

  @Test
  void aBasicClientIdAndSecretIsSpentAsItCame() {
    String authorization = params(Contracts.GATE_GRANT).get("authorization");
    String minted = answer(Contracts.GATE_GRANT).getString("access_token");
    verify(
        Contracts.GATE_GRANT,
        () -> {
          IdpCalls.Answer answer = await(calls.grant(authorization));
          assertEquals(200, answer.status());
          assertEquals(minted, new JsonObject(answer.body()).getString("access_token"));
        });
  }

  @Test
  void aCommissionedTokenIsIntrospectedWithTheServicesOwnClient() {
    String token = params(Contracts.GATE_INTROSPECT).get("token");
    JsonObject expected = answer(Contracts.GATE_INTROSPECT);
    verify(
        Contracts.GATE_INTROSPECT,
        () -> {
          IdpCalls.Answer answer = await(calls.introspectToken(token));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.getString("accessToken"), body.getString("accessToken"));
          assertEquals(expected.getValue("expiresIn"), body.getValue("expiresIn"));
        });
  }

  @Test
  void aDeletedTokenIsRefused() {
    String token = params(Contracts.GATE_INTROSPECT_REFUSED).get("token");
    verify(
        Contracts.GATE_INTROSPECT_REFUSED,
        () -> assertEquals(404, await(calls.introspectToken(token)).status()));
  }

  @Test
  void aSessionCookieIsIntrospectedWithTheServicesOwnClient() {
    String cookie = params(Contracts.GATE_SESSION).get("sessionToken");
    JsonObject expected = answer(Contracts.GATE_SESSION);
    verify(
        Contracts.GATE_SESSION,
        () -> {
          IdpCalls.Answer answer = await(calls.introspectSession(cookie));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.getString("userId"), body.getString("userId"));
          assertEquals(expected.getString("expiresAt"), body.getString("expiresAt"));
        });
  }

  @Test
  void anUnknownSessionIsRefused() {
    String cookie = params(Contracts.GATE_SESSION_REFUSED).get("sessionToken");
    verify(
        Contracts.GATE_SESSION_REFUSED,
        () -> assertEquals(404, await(calls.introspectSession(cookie)).status()));
  }

  private interface Body {
    void run() throws Exception;
  }

  private static void verify(GoldenInteraction row, Body body) {
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            Contracts.IDP.pact().pact(List.of(row)),
            MockProviderConfig.Companion.httpConfig("127.0.0.1", port(), PactSpecVersion.V4),
            (mockServer, context) -> {
              body.run();
              return null;
            });
    assertInstanceOf(PactVerificationResult.Ok.class, result, String.valueOf(result));
  }

  private static <T> T await(io.vertx.core.Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
  }

  private static Map<String, String> params(GoldenInteraction row) {
    return Contracts.IDP_MASTERS.params(row.state());
  }

  private static JsonObject answer(GoldenInteraction row) {
    return new JsonObject(Contracts.IDP_MASTERS.json(row.state(), row.operationId()).toString());
  }

  private static String[] decode(String basic) {
    return new String(
            Base64.getDecoder().decode(basic.substring("Basic ".length())), StandardCharsets.UTF_8)
        .split(":", 2);
  }

  /** The port the pact mock server listens on: chosen free once per JVM, whichever loader asks. */
  static synchronized int port() {
    String parked = System.getProperty(PORT_PROPERTY);
    if (parked != null) {
      return Integer.parseInt(parked);
    }
    try (ServerSocket socket = new ServerSocket(0)) {
      int port = socket.getLocalPort();
      System.setProperty(PORT_PROPERTY, String.valueOf(port));
      return port;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
