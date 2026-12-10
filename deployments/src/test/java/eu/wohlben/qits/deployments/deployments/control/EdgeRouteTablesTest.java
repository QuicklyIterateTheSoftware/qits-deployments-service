package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.deployments.dto.EdgeRouteTableDto;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What goes into each edge's route table, off the services' labels (epic qits-2174), and the
 * version rule — without a boot. The storage half is {@code PdEdgeRouteTablesTest}'s.
 */
class EdgeRouteTablesTest {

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
  void aPublicServiceWithRoutesIsInThePublicTableWithEverythingItsLabelsSay() {
    var ci =
        service(
            "dev-qits-ci",
            "qits-ci",
            "public",
            "/ci,/ci-hooks",
            "ci",
            Map.of(
                DeploymentDriver.UPSTREAM_PORT_LABEL, "8081",
                DeploymentDriver.API_DOCS_LABEL, "/ci/q/openapi",
                DeploymentDriver.NAVIGATION_LABEL, "platform.CI:30,project.detail.Runs:2=runs"));

    var tables = EdgeRouteTables.contentsOf(List.of(ci), NAMES);

    assertEquals(
        List.of(
            new EdgeRouteTableDto.Application(
                "dev",
                "qits-ci",
                "public",
                "ci",
                "/ci/q/openapi",
                List.of(
                    new EdgeRouteTableDto.Endpoint("/ci", "dev-qits-ci", 8081),
                    new EdgeRouteTableDto.Endpoint("/ci-hooks", "dev-qits-ci", 8081)),
                List.of(
                    new EdgeRouteTableDto.Navigation("platform", "CI", 30, null),
                    new EdgeRouteTableDto.Navigation("project.detail", "Runs", 2, "runs")))),
        tables.get(EdgeRouteTables.PUBLIC).applications());
    assertEquals(List.of(), tables.get(EdgeRouteTables.PUBLIC).withdrawn());
    assertEquals(List.of(), tables.get(EdgeRouteTables.PRIVATE).applications());
  }

  @Test
  void aPrivateServiceIsInThePrivateTableAndWithdrawnFromThePublicOne() {
    var stt = service("dev-qits-stt", "qits-stt", "private", "/stt", "stt", Map.of());

    var tables = EdgeRouteTables.contentsOf(List.of(stt), NAMES);

    assertEquals(
        List.of(
            new EdgeRouteTableDto.Application(
                "dev",
                "qits-stt",
                "private",
                "stt",
                null,
                List.of(new EdgeRouteTableDto.Endpoint("/stt", "dev-qits-stt", 8080)),
                List.of())),
        tables.get(EdgeRouteTables.PRIVATE).applications());
    assertEquals(List.of(), tables.get(EdgeRouteTables.PRIVATE).withdrawn());
    assertEquals(List.of(), tables.get(EdgeRouteTables.PUBLIC).applications());
    assertEquals(
        List.of(new EdgeRouteTableDto.Withdrawn("dev", "qits-stt", "stt", "private")),
        tables.get(EdgeRouteTables.PUBLIC).withdrawn());
  }

  @Test
  void theEdgesRoutelessServicesAndUnplacedServicesAreInNoTable() {
    var services =
        List.of(
            service("dev-qits-edge", "qits-edge", "public", "/edge", "edge", Map.of()),
            service("dev-qits-edge-private", "qits-edge-private", "private", "/x", null, Map.of()),
            service("dev-qits-edge-overlay", "qits-edge-overlay", "private", "/y", null, Map.of()),
            service("dev-qits-oci-postgresql", "qits-oci-postgresql", "public", "", "", Map.of()),
            service("dev-qits-daemon", "qits-daemon", "private", null, null, Map.of()),
            service("dev-qits-unplaced", "qits-unplaced", null, "/unplaced", null, Map.of()));

    var tables = EdgeRouteTables.contentsOf(services, NAMES);

    assertEquals(List.of(), tables.get(EdgeRouteTables.PUBLIC).applications());
    assertEquals(List.of(), tables.get(EdgeRouteTables.PUBLIC).withdrawn());
    assertEquals(List.of(), tables.get(EdgeRouteTables.PRIVATE).applications());
  }

  @Test
  void theUpstreamIsTheWireAliasAndAnUnknownEnvironmentIdFallsBackToTheServiceName() {
    var orphan =
        new DeploymentDriver.LabelledService(
            "prod-qits-docs",
            Map.of(
                DeploymentDriver.APP_NAME_LABEL, "qits-docs",
                DeploymentDriver.ENVIRONMENT_LABEL, "an-id-nobody-knows",
                DeploymentDriver.EXPOSURE_LABEL, "public",
                DeploymentDriver.ROUTES_LABEL, "/docs"));

    var application =
        EdgeRouteTables.contentsOf(List.of(orphan), NAMES)
            .get(EdgeRouteTables.PUBLIC)
            .applications()
            .get(0);

    assertEquals("prod", application.environment());
    assertEquals("prod-qits-docs", application.endpoints().get(0).upstreamHost());
    assertNull(application.browserHost());
  }

  @Test
  void twoServicesOfOneApplicationAreOneEntryTheWireAliasFirst() {
    // A seed-stack twin or a rename in flight: the edge refuses a table naming an application twice.
    var twin = service("qits-seed_dev-qits-ci", "qits-ci", "public", "/ci-old", "ci", Map.of());
    var alias = service("dev-qits-ci", "qits-ci", "public", "/ci", "ci", Map.of());

    var applications =
        EdgeRouteTables.contentsOf(List.of(twin, alias), NAMES)
            .get(EdgeRouteTables.PUBLIC)
            .applications();

    assertEquals(1, applications.size());
    assertEquals("/ci", applications.get(0).endpoints().get(0).path());
  }

  @Test
  void theTablesAreSortedSoTheHashDoesNotDependOnTheRuntimesOrder() {
    var a = service("dev-qits-a", "qits-a", "public", "/a", null, Map.of());
    var b = service("dev-qits-b", "qits-b", "public", "/b", null, Map.of());

    var forwards = EdgeRouteTables.contentsOf(List.of(a, b), NAMES).get(EdgeRouteTables.PUBLIC);
    var backwards = EdgeRouteTables.contentsOf(List.of(b, a), NAMES).get(EdgeRouteTables.PUBLIC);

    assertEquals(forwards, backwards);
    assertEquals(EdgeRouteTables.hash(forwards), EdgeRouteTables.hash(backwards));
    assertNotEquals(
        EdgeRouteTables.hash(forwards),
        EdgeRouteTables.hash(
            EdgeRouteTables.contentsOf(List.of(a), NAMES).get(EdgeRouteTables.PUBLIC)));
  }

  @Test
  void aChangedTableGoesOneAboveTheStoredVersionAndNeverBelowTheEpochMillis() {
    Instant now = Instant.parse("2026-11-13T09:20:00Z");
    long millis = now.toEpochMilli();

    // Nothing stored: the millis of now.
    assertEquals(millis, EdgeRouteTables.nextVersion(null, now));
    // Stored below now: the floor wins — a deployer that lost its table still answers above it.
    assertEquals(millis, EdgeRouteTables.nextVersion(5L, now));
    // Stored at or above now (two changes in one millisecond, a clock that stepped back): +1.
    assertEquals(millis + 1, EdgeRouteTables.nextVersion(millis, now));
    assertEquals(millis + 8, EdgeRouteTables.nextVersion(millis + 7, now));
    assertTrue(EdgeRouteTables.nextVersion(null, Instant.EPOCH) >= 1, "a version is positive");
  }

  @Test
  void theEdgeAndItsVariantsAreEdges() {
    assertTrue(EdgeRouteTables.isEdgeApplication("qits-edge"));
    assertTrue(EdgeRouteTables.isEdgeApplication("qits-edge-private"));
    assertTrue(EdgeRouteTables.isEdgeApplication("qits-edge-overlay"));
    assertTrue(EdgeRouteTables.isEdgeApplication("qits-edge-next"), "any variant, by its name");
    assertFalse(EdgeRouteTables.isEdgeApplication("qits-edger"));
    assertFalse(EdgeRouteTables.isEdgeApplication("qits-ci"));
  }

  @Test
  void twoTablesAreStored() {
    assertEquals(List.of("public", "private"), EdgeRouteTables.TABLES);
  }

  // --- qits-3261: the host claims the clash check reads -------------------------------------------

  @Test
  void aPublicNameHostWithoutRoutesIsAClaimToo() {
    // qits-public (qits-3523): isolated, a host, no routes. It is in no table, but qits-dns answers
    // its name, so another application may not take it.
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
        List.of(new EdgeRouteTables.HostClaim("dev", "qits-public", "public")),
        EdgeRouteTables.hostClaims(List.of(pub), NAMES));
    assertEquals(
        List.of("the dev host `public` is claimed by both qits-public and qits-thief"),
        EdgeRouteTables.problems(
            EdgeRouteTables.hostClaims(List.of(pub, thief), NAMES), NAMES.values(), "qits-thief"));
  }

  @Test
  void twoServicesOfOneApplicationAreOneClaim() {
    // A rename in flight or a seed-stack twin: one application, so no clash with itself.
    var alias = service("dev-qits-ci", "qits-ci", "public", "/ci", "ci", Map.of());
    var twin = service("qits-ci-seed", "qits-ci", "public", "/ci", "ci", Map.of());

    var claims = EdgeRouteTables.hostClaims(List.of(twin, alias), NAMES);

    assertEquals(List.of(new EdgeRouteTables.HostClaim("dev", "qits-ci", "ci")), claims);
    assertEquals(List.of(), EdgeRouteTables.problems(claims, NAMES.values(), "qits-ci"));
  }

  @Test
  void theEdgesClaimNoHost() {
    var edge = service("dev-qits-edge", "qits-edge", "public", "/", "node", Map.of());

    assertEquals(List.of(), EdgeRouteTables.hostClaims(List.of(edge), NAMES));
  }

  @Test
  void onlyAPrivateRoutedServiceOnTheEdgeDependsOnThePrivateEdge() {
    var routed = new DeploymentDriver.RouteLabels(List.of("x"), List.of("/x"), 0, null, null);
    var edge = AccessShape.Ingress.UNSET;
    var priv = DeploymentDriver.Exposure.PRIVATE;

    assertTrue(DeployService.servedOnlyByThePrivateEdge("qits-x", priv, edge, routed));
    assertTrue(DeployService.servedOnlyByThePrivateEdge("qits-x", priv, null, routed), "edge is the default");
    assertFalse(
        DeployService.servedOnlyByThePrivateEdge("qits-x", priv, AccessShape.Ingress.DIRECT, routed));
    assertFalse(
        DeployService.servedOnlyByThePrivateEdge(
            "qits-x", DeploymentDriver.Exposure.PUBLIC, edge, routed));
    assertFalse(
        DeployService.servedOnlyByThePrivateEdge(
            "qits-x", priv, edge, DeploymentDriver.RouteLabels.NONE),
        "no routes, nothing for an edge to serve");
    assertFalse(
        DeployService.servedOnlyByThePrivateEdge("qits-edge-private", priv, edge, routed),
        "an edge is no edge's upstream");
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

  /** Application name → the host the private table lists for it ({@code "-"} for none). */
  private static Map<String, String> privateHosts(DeploymentDriver.LabelledService... services) {
    Map<String, String> hosts = new HashMap<>();
    for (var application :
        EdgeRouteTables.contentsOf(List.of(services), NAMES).get(EdgeRouteTables.PRIVATE).applications()) {
      hosts.put(application.application(), application.browserHost() == null ? "-" : application.browserHost());
    }
    return hosts;
  }

  /** The clash check's problems for {@code application}, off these services' labels. */
  private static List<String> clashes(String application, DeploymentDriver.LabelledService... services) {
    return EdgeRouteTables.problems(
        EdgeRouteTables.hostClaims(List.of(services), NAMES), NAMES.values(), application);
  }

  private static final String BOTH =
      "the dev host `registry` is claimed by both qits-artifacts and qits-artifacts-goservice";
  private static final String PLATFORM =
      "the host `registry` is qits-artifacts's platform name, and qits-artifacts-goservice claims it";

  @Test
  void twoLinkedDirectClaimantsListTheHostForTheFirstByApplicationNameInEitherOrder() {
    var expected = Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "-");

    assertEquals(expected, privateHosts(java("registry", DIRECT), go("registry", LINKED)));
    assertEquals(expected, privateHosts(go("registry", LINKED), java("registry", DIRECT)));

    // The later claimant stays in the table with its routes; only the host is left out.
    var later =
        EdgeRouteTables.contentsOf(List.of(java("registry", DIRECT), go("registry", LINKED)), NAMES)
            .get(EdgeRouteTables.PRIVATE)
            .applications()
            .get(1);
    assertEquals("qits-artifacts-goservice", later.application());
    assertEquals(2, later.endpoints().size());
    assertEquals("dev-qits-artifacts-goservice", later.endpoints().get(0).upstreamHost());
  }

  @Test
  void claimantsThatAreNotAllDirectAndLinkedKeepTheirHostsInTheTable() {
    var both = Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "registry");

    // Direct but not linked.
    assertEquals(both, privateHosts(java("registry", DIRECT), go("registry", DIRECT)));
    // Linked but one is edge-served.
    assertEquals(both, privateHosts(java("registry", Map.of()), go("registry", LINKED)));
    // public_name: qits-dns sends such a host to the edge, so it is not a direct claimant.
    var publicName = new HashMap<>(LINKED);
    publicName.put(DeploymentDriver.PUBLIC_NAME_LABEL, "true");
    assertEquals(both, privateHosts(java("registry", DIRECT), go("registry", publicName)));
    // A third, unlinked direct claimant keeps the host for all three.
    var third = service("dev-qits-x", "qits-x", "private", "/x", "registry", DIRECT);
    assertEquals(
        Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "registry", "qits-x", "registry"),
        privateHosts(java("registry", DIRECT), go("registry", LINKED), third));
  }

  @Test
  void whenTheFirstClaimantLetsGoTheSecondOwnsTheHostAndARollbackGivesItBack() {
    // Release 3: the first claimant's new labels name another host.
    assertEquals(
        Map.of("qits-artifacts", "registry-java", "qits-artifacts-goservice", "registry"),
        privateHosts(java("registry-java", DIRECT), go("registry", LINKED)));

    // Rollback of the first claimant to a version that declares the host again: first by name wins.
    assertEquals(
        Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "-"),
        privateHosts(java("registry", DIRECT), go("registry", LINKED)));
  }

  @Test
  void theHostRuleIsPerEnvironmentAndLeavesTheWithdrawnHostsAsDeclared() {
    var contents =
        EdgeRouteTables.contentsOf(List.of(java("registry", DIRECT), go("Registry", LINKED)), NAMES);

    // Host labels compare without case, as qits-dns reads them.
    assertNull(contents.get(EdgeRouteTables.PRIVATE).applications().get(1).browserHost());
    // The public table's withdrawals still name the host for both: it is private whoever owns it.
    assertEquals(
        List.of("registry", "Registry"),
        contents.get(EdgeRouteTables.PUBLIC).withdrawn().stream()
            .map(EdgeRouteTableDto.Withdrawn::host)
            .toList());

    // The same host in another environment is another name.
    var staging =
        new DeploymentDriver.LabelledService(
            "staging-qits-artifacts-goservice",
            Map.of(
                DeploymentDriver.APP_NAME_LABEL, "qits-artifacts-goservice",
                DeploymentDriver.EXPOSURE_LABEL, "private",
                DeploymentDriver.ROUTES_LABEL, "/artifacts",
                DeploymentDriver.HOSTS_LABEL, "registry",
                DeploymentDriver.INGRESS_LABEL, "direct",
                DeploymentDriver.TAKES_HOST_FROM_LABEL, "qits-artifacts"));
    var applications =
        EdgeRouteTables.contentsOf(List.of(java("registry", DIRECT), staging), NAMES)
            .get(EdgeRouteTables.PRIVATE)
            .applications();
    assertEquals("registry", applications.get(0).browserHost());
    assertEquals("registry", applications.get(1).browserHost());
  }

  @Test
  void theCheckBeforeAnApplyReadsTheDeployingServicesIngressAndLinkAsTheBuildDoes() {
    // The clash check reads the deploying service from these labels. Without the ingress and link
    // labels the second claimant would be refused, though the table it leaves is legal.
    var direct =
        new EdgeRouteTables.Deploying(
            "dev-qits-artifacts-goservice",
            DEV_ID,
            "qits-artifacts-goservice",
            DeploymentDriver.Exposure.PRIVATE,
            new DeploymentDriver.RouteLabels(List.of("registry"), List.of("/artifacts"), 8080, null, null),
            new AccessShape(AccessShape.Ingress.DIRECT, true, false, false, null)
                .withTakesHostFrom("qits-artifacts"),
            null);

    var labelled = EdgeRouteTables.labelled(direct);
    assertEquals("direct", labelled.label(DeploymentDriver.INGRESS_LABEL));
    assertEquals("qits-artifacts", labelled.label(DeploymentDriver.TAKES_HOST_FROM_LABEL));
    assertNull(labelled.label(DeploymentDriver.PUBLIC_NAME_LABEL));
    assertEquals(
        Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "-"),
        privateHosts(java("registry", DIRECT), labelled));
    assertEquals(List.of(), clashes("qits-artifacts-goservice", java("registry", DIRECT), labelled));

    var edgeServed =
        new EdgeRouteTables.Deploying(
            "dev-qits-x", DEV_ID, "qits-x", DeploymentDriver.Exposure.PRIVATE, direct.routing(), null, null);
    assertNull(EdgeRouteTables.labelled(edgeServed).label(DeploymentDriver.INGRESS_LABEL));
    assertNull(EdgeRouteTables.labelled(edgeServed).label(DeploymentDriver.TAKES_HOST_FROM_LABEL));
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
  void theClashCheckStillRefusesAnyEdgeServedClaimEvenWhenLinked() {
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
    assertEquals(Map.of("qits-idp", "idp", "qits-idp-go", "idp"), privateHosts(idp, taker));
  }
}
