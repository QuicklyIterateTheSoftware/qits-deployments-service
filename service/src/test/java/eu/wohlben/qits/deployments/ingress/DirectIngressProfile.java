package eu.wohlben.qits.deployments.ingress;

import eu.wohlben.qits.certificates.client.FixedCertificatesAccess;
import io.quarkus.test.junit.QuarkusTestProfile;
import java.security.cert.TrustAnchor;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A deployment with {@code tls: wildcard} on the domain {@code example.test}, as production runs
 * it: the machine-token gate and the oidc tenant on ({@code %test} turns both off), and the tenant
 * and the ingress gate at one mock idp. The deployer's variables come from {@link
 * DirectIngressResource}, which Quarkus applies at run time only, so the build behind this profile
 * is the same build that runs behind the edge. The overrides here make the tests fast and turn the
 * tenant on; none of them turns direct ingress on.
 *
 * <p>qits-certificates-client (qits-3258) checks the deployer's files against the public roots, so
 * the profile selects the library's {@link FixedCertificatesAccess}: {@link TestCa} stands in for
 * the public root and for the server of the fake qits-certificates.
 */
public class DirectIngressProfile implements QuarkusTestProfile {

  public DirectIngressProfile() {
    FixedCertificatesAccess.use(
        FakeCertificates.BEARER, TestCa.trust(), Set.of(new TrustAnchor(TestCa.ROOT, null)), Set.of());
  }

  @Override
  public Set<Class<?>> getEnabledAlternatives() {
    return Set.of(FixedCertificatesAccess.class);
  }

  static final String DOMAIN = "example.test";

  static final String HOST = "deployments.qits." + DOMAIN;

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "qits.auth.machine.required", "true",
        "%test.qits.auth.machine.required", "true",
        "qits.ingress.tls.reload-period", "1s",
        "qits.ingress.idp.retry-window", "1s");
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(DirectIngressResource.class));
  }
}
