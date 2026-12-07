package eu.wohlben.qits.deployments.ingress;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * Without the deployer's certificate (no {@code tls: wildcard}) nothing of direct ingress is on: no
 * TLS configuration, no gate, no CORS, no host check. The service behaves as it did behind the edge
 * before it took qits-ingress-core. Runs in the default test profile, so it costs no extra start.
 */
@QuarkusTest
class EdgeModeIngressTest {

  @Test
  void nothingOfDirectIngressIsOn() {
    Config config = ConfigProvider.getConfig();
    assertFalse(config.getValue("qits.ingress.auth.enabled", Boolean.class));
    assertFalse(config.getValue("qits.ingress.cors.enabled", Boolean.class));
    assertTrue(config.getOptionalValue("qits.ingress.hosts", String.class).isEmpty());
    assertTrue(
        config.getOptionalValue("quarkus.http.tls-configuration-name", String.class).isEmpty());
    // The opt-in part is declared, and acts only while the gate is on.
    assertTrue(config.getOptionalValue("qits.ingress.session-paths", String.class).isPresent());
  }
}
