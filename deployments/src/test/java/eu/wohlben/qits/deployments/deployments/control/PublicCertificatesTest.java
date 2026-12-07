package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The served names and the wildcard rule of {@link PublicCertificates} (qits-3258). */
class PublicCertificatesTest {

  @Test
  void aPlatformServiceServesOneName() {
    assertEquals(
        List.of("registry.qits.wohlben.eu"),
        PublicCertificates.compose("registry", "dev", "qits", "wohlben.eu"));
    assertEquals(
        List.of("qits.wohlben.eu"), PublicCertificates.compose("landing", "dev", "qits", "wohlben.eu"));
  }

  @Test
  void anotherProjectAlsoServesTheEnvironmentForm() {
    assertEquals(
        List.of("ci.acme.wohlben.eu", "ci.dev.acme.wohlben.eu"),
        PublicCertificates.compose("ci", "dev", "acme", "wohlben.eu"));
    assertEquals(
        List.of("acme.wohlben.eu", "dev.acme.wohlben.eu"),
        PublicCertificates.compose("landing", "dev", "acme", "wohlben.eu"));
  }

  @Test
  void aWildcardCoversOneLabelOnly() {
    List<String> names = List.of("wohlben.eu", "*.wohlben.eu", "*.qits.wohlben.eu");
    assertTrue(PublicCertificates.covers(names, "registry.qits.wohlben.eu"));
    assertTrue(PublicCertificates.covers(names, "Qits.Wohlben.EU"));
    assertTrue(PublicCertificates.covers(names, "wohlben.eu"));
    assertFalse(PublicCertificates.covers(names, "ci.dev.acme.wohlben.eu"));
    assertFalse(PublicCertificates.covers(List.of("*.acme.wohlben.eu"), "acme.wohlben.eu"));
    assertFalse(PublicCertificates.covers(names, null));
  }
}
