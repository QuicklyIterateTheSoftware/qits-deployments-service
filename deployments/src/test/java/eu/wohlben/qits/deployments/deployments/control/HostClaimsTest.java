package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The host rule (qits-3261, qits-3560) off the services' labels, without a boot. The rule applied
 * to a deployment is {@code PdHostClaimsTest}'s.
 */
class HostClaimsTest {

  private static final String DEV_ID = "env-dev-id";
  private static final Map<String, String> NAMES = Map.of(DEV_ID, "dev");

  static DeploymentDriver.LabelledService service(
      String name, String app, String exposure, String routes, String hosts, Map<String, String> more) {
    Map<String, String> labels = new HashMap<>();
    labels.put(DeploymentDriver.APP_NAME_LABEL, app);
    labels.put(DeploymentDriver.ENVIRONMENT_LABEL, DEV_ID);
    if (exposure != null) {
      labels.put(DeploymentDriver.EXPOSURE_LABEL, exposure);
    }
    if (routes != null) {
      labels.put(DeploymentDriver.ROUTES_LABEL, routes);
    }
    if (hosts != null) {
      labels.put(DeploymentDriver.HOSTS_LABEL, hosts);
    }
    labels.putAll(more);
    return new DeploymentDriver.LabelledService(name, labels);
  }

  @Test
  void aPublicNameHostWithoutRoutesIsAClaimToo() {
    // qits-public (qits-3523): isolated, a host, no routes. qits-dns answers its name, so another
    // application may not take it.
    var pub =
        service(
            "dev-qits-public",
            "qits-public",
            "isolated",
            null,
            "public",
            Map.of(DeploymentDriver.PUBLIC_NAME_LABEL, "true"));
    var thief = service("dev-qits-thief", "qits-thief", "private", "/thief", "public", Map.of());

    assertEquals(
        List.of(new HostClaims.HostClaim("dev", "qits-public", "public")),
        HostClaims.hostClaims(List.of(pub), NAMES));
    assertEquals(
        List.of("the dev host `public` is claimed by both qits-public and qits-thief"),
        HostClaims.problems(
            HostClaims.hostClaims(List.of(pub, thief), NAMES), NAMES.values(), "qits-thief"));
  }

  @Test
  void twoServicesOfOneApplicationAreOneClaim() {
    // A rename in flight or a seed-stack twin: one application, so no clash with itself.
    var alias = service("dev-qits-ci", "qits-ci", "public", "/ci", "ci", Map.of());
    var twin = service("qits-ci-seed", "qits-ci", "public", "/ci", "ci", Map.of());

    var claims = HostClaims.hostClaims(List.of(twin, alias), NAMES);

    assertEquals(List.of(new HostClaims.HostClaim("dev", "qits-ci", "ci")), claims);
    assertEquals(List.of(), HostClaims.problems(claims, NAMES.values(), "qits-ci"));
  }

  @Test
  void onlyAPrivateRoutedServiceWithoutDirectIngressHasRoutesNothingServes() {
    var routed = new DeploymentDriver.RouteLabels(List.of("x"), List.of("/x"), 0, null, null);
    var none = AccessShape.Ingress.UNSET;
    var priv = DeploymentDriver.Exposure.PRIVATE;

    assertTrue(DeployService.routedWithoutIngress(priv, none, routed));
    assertTrue(DeployService.routedWithoutIngress(priv, null, routed), "no ingress at all");
    assertFalse(DeployService.routedWithoutIngress(priv, AccessShape.Ingress.DIRECT, routed));
    assertFalse(DeployService.routedWithoutIngress(DeploymentDriver.Exposure.PUBLIC, none, routed));
    assertFalse(
        DeployService.routedWithoutIngress(priv, none, DeploymentDriver.RouteLabels.NONE),
        "no routes, nothing to serve");
  }

  // --- qits-3560: a direct-ingress host goes to the first claimant by application name ---------

  private static final Map<String, String> DIRECT = Map.of(DeploymentDriver.INGRESS_LABEL, "direct");

  /** The Go service's labels: direct, and linked to the Java service by takes_host_from. */
  private static final Map<String, String> LINKED =
      Map.of(
          DeploymentDriver.INGRESS_LABEL, "direct",
          DeploymentDriver.TAKES_HOST_FROM_LABEL, "qits-artifacts");

  private static DeploymentDriver.LabelledService java(String host, Map<String, String> more) {
    return service("dev-qits-artifacts", "qits-artifacts", "private", "/artifacts,/v2", host, more);
  }

  private static DeploymentDriver.LabelledService go(String host, Map<String, String> more) {
    return service(
        "dev-qits-artifacts-goservice", "qits-artifacts-goservice", "private", "/artifacts,/v2", host, more);
  }

  /** The clash check's problems for {@code application}, off these services' labels. */
  private static List<String> clashes(String application, DeploymentDriver.LabelledService... services) {
    return HostClaims.problems(
        HostClaims.hostClaims(List.of(services), NAMES), NAMES.values(), application);
  }

  private static final String BOTH =
      "the dev host `registry` is claimed by both qits-artifacts and qits-artifacts-goservice";
  private static final String PLATFORM =
      "the host `registry` is qits-artifacts's platform name, and qits-artifacts-goservice claims it";

  @Test
  void theCheckBeforeAnApplyReadsTheDeployingServicesIngressAndLinkAsTheBuildDoes() {
    // The clash check reads the deploying service from these labels. Without the ingress and link
    // labels the second claimant would be refused, though the pair is legal.
    var direct =
        new HostClaims.Deploying(
            "dev-qits-artifacts-goservice",
            DEV_ID,
            "qits-artifacts-goservice",
            DeploymentDriver.Exposure.PRIVATE,
            new DeploymentDriver.RouteLabels(List.of("registry"), List.of("/artifacts"), 8080, null, null),
            new AccessShape(AccessShape.Ingress.DIRECT, true, false, false, null)
                .withTakesHostFrom("qits-artifacts"),
            null);

    var labelled = HostClaims.labelled(direct);
    assertEquals("direct", labelled.label(DeploymentDriver.INGRESS_LABEL));
    assertEquals("qits-artifacts", labelled.label(DeploymentDriver.TAKES_HOST_FROM_LABEL));
    assertNull(labelled.label(DeploymentDriver.PUBLIC_NAME_LABEL));
    assertEquals(List.of(), clashes("qits-artifacts-goservice", java("registry", DIRECT), labelled));

    var noIngress =
        new HostClaims.Deploying(
            "dev-qits-x", DEV_ID, "qits-x", DeploymentDriver.Exposure.PRIVATE, direct.routing(), null, null);
    assertNull(HostClaims.labelled(noIngress).label(DeploymentDriver.INGRESS_LABEL));
    assertNull(HostClaims.labelled(noIngress).label(DeploymentDriver.TAKES_HOST_FROM_LABEL));
  }

  @Test
  void theClashCheckAllowsALinkedDirectPairInEveryStepOfTheCutover() {
    // Release 1+2: the Go service claims `registry` while the Java service holds it.
    assertEquals(List.of(), clashes("qits-artifacts-goservice", java("registry", DIRECT), go("registry", LINKED)));
    // A redeploy or rollback of the Java service while the Go service claims it too.
    assertEquals(List.of(), clashes("qits-artifacts", java("registry", DIRECT), go("registry", LINKED)));
    // Release 3 is the Java service's own; after it the Go service is the only claimant. Its own
    // redeploys then find the platform-name note already there, which is a WARN, not a refusal.
    assertEquals(List.of(), clashes("qits-artifacts", java("registry-java", DIRECT), go("registry", LINKED)));
    assertEquals(
        List.of(PLATFORM), clashes("qits-artifacts-goservice", java("registry-java", DIRECT), go("registry", LINKED)));
  }

  @Test
  void anUnlinkedDirectClaimantIsRefusedAnotherApplicationsHostAndAPlatformName() {
    // Direct, not linked: another application's host.
    var a = service("dev-qits-a", "qits-a", "private", "/a", "ci", DIRECT);
    var b = service("dev-qits-b", "qits-b", "private", "/b", "ci", DIRECT);
    assertEquals(List.of("the dev host `ci` is claimed by both qits-a and qits-b"), clashes("qits-b", a, b));
    // ...also when its name sorts first, so it would take the name.
    assertEquals(List.of("the dev host `ci` is claimed by both qits-a and qits-b"), clashes("qits-a", a, b));
    // Direct, not linked: a platform name, whether or not its owner claims it.
    assertEquals(List.of(PLATFORM, BOTH), clashes("qits-artifacts-goservice", java("registry", DIRECT), go("registry", DIRECT)));
    assertEquals(List.of(PLATFORM), clashes("qits-artifacts-goservice", go("registry", DIRECT)));
    // Linked, but the named application does not claim the host: the platform name is refused.
    assertEquals(List.of(PLATFORM), clashes("qits-artifacts-goservice", go("registry", LINKED)));
    // A link to an application that is not the incumbent is no link.
    var wrongLink = Map.of(DeploymentDriver.INGRESS_LABEL, "direct", DeploymentDriver.TAKES_HOST_FROM_LABEL, "qits-z");
    assertEquals(List.of("the dev host `ci` is claimed by both qits-a and qits-b"),
        clashes("qits-b", a, service("dev-qits-b", "qits-b", "private", "/b", "ci", wrongLink)));
  }

  @Test
  void theClashCheckRefusesAClaimWithoutDirectIngressEvenWhenLinked() {
    assertEquals(List.of(PLATFORM, BOTH), clashes("qits-artifacts-goservice", java("registry", DIRECT), go("registry", Map.of())));
    assertEquals(List.of(PLATFORM, BOTH), clashes("qits-artifacts-goservice", java("registry", Map.of()), go("registry", LINKED)));
    var publicName = new HashMap<>(LINKED);
    publicName.put(DeploymentDriver.PUBLIC_NAME_LABEL, "true");
    assertEquals(List.of(PLATFORM, BOTH), clashes("qits-artifacts-goservice", java("registry", DIRECT), go("registry", publicName)));
    // A public service with the labels is not direct either.
    var publicDirect = service("dev-qits-x", "qits-x", "public", "/x", "registry",
        Map.of(DeploymentDriver.INGRESS_LABEL, "direct", DeploymentDriver.TAKES_HOST_FROM_LABEL, "qits-artifacts"));
    assertEquals(
        List.of(
            "the host `registry` is qits-artifacts's platform name, and qits-x claims it",
            "the dev host `registry` is claimed by both qits-artifacts and qits-x"),
        clashes("qits-x", java("registry", DIRECT), publicDirect));
  }

  @Test
  void theIdentityProvidersHostIsNeverShared() {
    var idp = service("dev-qits-idp", "qits-idp", "private", "/idp", "idp", DIRECT);
    var taker = service("dev-qits-idp-go", "qits-idp-go", "private", "/idp", "idp",
        Map.of(DeploymentDriver.INGRESS_LABEL, "direct", DeploymentDriver.TAKES_HOST_FROM_LABEL, "qits-idp"));
    assertEquals(
        List.of(
            "the host `idp` is qits-idp's platform name, and qits-idp-go claims it",
            "the dev host `idp` is claimed by both qits-idp and qits-idp-go"),
        clashes("qits-idp-go", idp, taker));
  }

  @Test
  void qitsIdpGoserviceMayTakeIdpFromQitsIdpAndOwnItAfterCutover() {
    var idp = service("dev-qits-idp", "qits-idp", "private", "/idp", "idp", DIRECT);
    var goIdpLinked = service("dev-qits-idp-goservice", "qits-idp-goservice", "private", "/idp", "idp",
        Map.of(DeploymentDriver.INGRESS_LABEL, "direct", DeploymentDriver.TAKES_HOST_FROM_LABEL, "qits-idp"));
    assertEquals(List.of(), clashes("qits-idp-goservice", idp, goIdpLinked));

    var goIdpAlone = service("dev-qits-idp-goservice", "qits-idp-goservice", "private", "/idp", "idp", DIRECT);
    assertEquals(List.of(), clashes("qits-idp-goservice", goIdpAlone));
  }
}
