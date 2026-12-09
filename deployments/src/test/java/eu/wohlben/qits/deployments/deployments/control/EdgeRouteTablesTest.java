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
    var edge = AccessShape.Ingress.EDGE;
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

  // --- qits-3560: a direct-ingress host goes to the first claimant by application name ---

  private static final Map<String, String> DIRECT = Map.of(DeploymentDriver.INGRESS_LABEL, "direct");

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

  @Test
  void twoDirectClaimantsOfOneHostListItForTheFirstByApplicationNameInEitherOrder() {
    var expected = Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "-");

    assertEquals(expected, privateHosts(java("registry", DIRECT), go("registry", DIRECT)));
    assertEquals(expected, privateHosts(go("registry", DIRECT), java("registry", DIRECT)));

    // The later claimant stays in the table with its routes; only the host is left out.
    var later =
        EdgeRouteTables.contentsOf(List.of(java("registry", DIRECT), go("registry", DIRECT)), NAMES)
            .get(EdgeRouteTables.PRIVATE)
            .applications()
            .get(1);
    assertEquals("qits-artifacts-goservice", later.application());
    assertEquals(2, later.endpoints().size());
    assertEquals("dev-qits-artifacts-goservice", later.endpoints().get(0).upstreamHost());
  }

  @Test
  void aDirectAndANonDirectClaimantBothKeepTheHostSoTheEdgeStillRefusesTheTable() {
    var both = Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "registry");

    assertEquals(both, privateHosts(java("registry", DIRECT), go("registry", Map.of())));
    assertEquals(both, privateHosts(java("registry", Map.of()), go("registry", DIRECT)));
    assertEquals(both, privateHosts(java("registry", Map.of()), go("registry", Map.of())));
    // public_name: qits-dns sends such a host to the edge, so it is not a direct claimant.
    assertEquals(
        both,
        privateHosts(
            java("registry", DIRECT),
            go(
                "registry",
                Map.of(
                    DeploymentDriver.INGRESS_LABEL, "direct",
                    DeploymentDriver.PUBLIC_NAME_LABEL, "true"))));
    // One edge-served claimant among three keeps today's refusal for all of them.
    var third = service("dev-qits-x", "qits-x", "private", "/x", "registry", Map.of());
    assertEquals(
        Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "registry", "qits-x", "registry"),
        privateHosts(java("registry", DIRECT), go("registry", DIRECT), third));
  }

  @Test
  void whenTheFirstClaimantLetsGoTheSecondOwnsTheHostAndARollbackGivesItBack() {
    // Release 3: the first claimant's new labels name another host. The second's labels are
    // untouched, and the next build lists the host for it.
    assertEquals(
        Map.of("qits-artifacts", "registry-java", "qits-artifacts-goservice", "registry"),
        privateHosts(java("registry-java", DIRECT), go("registry", DIRECT)));

    // Rollback of the first claimant to a version that declares the host again: first by name wins.
    assertEquals(
        Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "-"),
        privateHosts(java("registry", DIRECT), go("registry", DIRECT)));
  }

  @Test
  void theHostRuleIsPerEnvironmentAndLeavesTheWithdrawnHostsAsDeclared() {
    var contents =
        EdgeRouteTables.contentsOf(List.of(java("registry", DIRECT), go("Registry", DIRECT)), NAMES);

    // Host labels compare without case, as the edge and qits-dns read them.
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
                DeploymentDriver.INGRESS_LABEL, "direct"));
    var applications =
        EdgeRouteTables.contentsOf(List.of(java("registry", DIRECT), staging), NAMES)
            .get(EdgeRouteTables.PRIVATE)
            .applications();
    assertEquals("registry", applications.get(0).browserHost());
    assertEquals("registry", applications.get(1).browserHost());
  }

  @Test
  void theCheckBeforeAnApplyReadsTheDeployingServicesIngressAsTheBuildDoes() {
    // The clash check reads the deploying service from these labels. Without the ingress label
    // the second claimant would look edge-served and be refused, though the table it leaves is legal.
    var direct =
        new EdgeRouteTables.Deploying(
            "dev-qits-artifacts-goservice",
            DEV_ID,
            "qits-artifacts-goservice",
            DeploymentDriver.Exposure.PRIVATE,
            new DeploymentDriver.RouteLabels(List.of("registry"), List.of("/artifacts"), 8080, null, null),
            new AccessShape(AccessShape.Ingress.DIRECT, true, false, false, null),
            null);

    var labelled = EdgeRouteTables.labelled(direct);
    assertEquals("direct", labelled.label(DeploymentDriver.INGRESS_LABEL));
    assertNull(labelled.label(DeploymentDriver.PUBLIC_NAME_LABEL));
    assertEquals(
        Map.of("qits-artifacts", "registry", "qits-artifacts-goservice", "-"),
        privateHosts(java("registry", DIRECT), labelled));

    var edgeServed =
        new EdgeRouteTables.Deploying(
            "dev-qits-x", DEV_ID, "qits-x", DeploymentDriver.Exposure.PRIVATE, direct.routing(), null, null);
    assertNull(EdgeRouteTables.labelled(edgeServed).label(DeploymentDriver.INGRESS_LABEL));
  }

  /** The clash check's problems for {@code application}, off these services' labels. */
  private static List<String> clashes(String application, DeploymentDriver.LabelledService... services) {
    return EdgeRouteTables.problems(
        EdgeRouteTables.hostClaims(List.of(services), NAMES), NAMES.values(), application);
  }

  @Test
  void theClashCheckLetsASecondDirectClaimantTakeAPlatformNameItWillOwnLater() {
    // Release 2 of the cutover: the Go service claims `registry` while the Java service holds it.
    assertEquals(
        List.of(), clashes("qits-artifacts-goservice", java("registry", DIRECT), go("registry", DIRECT)));
    // A rollback of the Java service to a version that claims it again.
    assertEquals(List.of(), clashes("qits-artifacts", java("registry", DIRECT), go("registry", DIRECT)));
    // Release 3: the Java service lets go and the Go service is the only claimant.
    assertEquals(
        List.of(), clashes("qits-artifacts-goservice", java("registry-java", DIRECT), go("registry", DIRECT)));
  }

  @Test
  void theClashCheckStillRefusesAnyEdgeServedClaimOfATakenHostOrAPlatformName() {
    assertEquals(
        List.of(
            "the host `registry` is qits-artifacts's platform name, and qits-artifacts-goservice claims it",
            "the dev host `registry` is claimed by both qits-artifacts and qits-artifacts-goservice"),
        clashes("qits-artifacts-goservice", java("registry", DIRECT), go("registry", Map.of())));
    assertEquals(
        List.of("the dev host `registry` is claimed by both qits-artifacts and qits-artifacts-goservice"),
        clashes("qits-artifacts-goservice", java("registry", Map.of()), go("registry", DIRECT)));
    assertEquals(
        List.of("the host `registry` is qits-artifacts's platform name, and qits-artifacts-goservice claims it"),
        clashes("qits-artifacts-goservice", go("registry", Map.of())));
    // A public_name service is sent to the edge by qits-dns, so it is not direct.
    var publicName =
        Map.of(DeploymentDriver.INGRESS_LABEL, "direct", DeploymentDriver.PUBLIC_NAME_LABEL, "true");
    assertEquals(
        List.of(
            "the host `registry` is qits-artifacts's platform name, and qits-artifacts-goservice claims it",
            "the dev host `registry` is claimed by both qits-artifacts and qits-artifacts-goservice"),
        clashes("qits-artifacts-goservice", java("registry", DIRECT), go("registry", publicName)));
    // A public service with an ingress label is not direct either.
    var publicDirect =
        service("dev-qits-x", "qits-x", "public", "/x", "registry", DIRECT);
    assertEquals(
        List.of(
            "the host `registry` is qits-artifacts's platform name, and qits-x claims it",
            "the dev host `registry` is claimed by both qits-artifacts and qits-x"),
        clashes("qits-x", java("registry", DIRECT), publicDirect));
  }
}
