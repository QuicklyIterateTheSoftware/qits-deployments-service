package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.deployments.deployments.dto.PublicClaimTableDto;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicDeclaration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** {@link PublicClaimTables#contentOf}: the qits-3262 conflict rules, without a boot. */
class PublicClaimTablesTest {

  private static final Map<String, String> ENVIRONMENTS = Map.of("env-1", "dev");

  private final Map<String, PdPublicDeclaration> declarations = new HashMap<>();

  private static PdDeployment row(String application, String version, long seq, PdDeploymentStatus status) {
    PdDeployment row = new PdDeployment();
    row.applicationName = application;
    row.version = version;
    row.environmentId = "env-1";
    row.status = status;
    row.seq = seq;
    return row;
  }

  private void declare(String application, String version, String claimsJson, String refused) {
    PdPublicDeclaration declaration = new PdPublicDeclaration();
    declaration.id = PdPublicDeclaration.idOf(application, version);
    declaration.applicationName = application;
    declaration.version = version;
    declaration.claims = claimsJson;
    declaration.refused = refused;
    declarations.put(declaration.id, declaration);
  }

  private static List<String> granted(PublicClaimTables.Content content) {
    return content.claims().stream().map(c -> c.principal() + " " + c.prefix()).toList();
  }

  @Test
  void anOverlappingNewcomerIsRefusedWholeAndTheOlderHolderKeepsItsPrefix() {
    declare("a", "1", "[\"/a\"]", null);
    declare("b", "1", "[\"/a/b\", \"/b\"]", null);
    PublicClaimTables.Content content =
        PublicClaimTables.contentOf(
            List.of(row("b", "1", 20, PdDeploymentStatus.ACTIVE), row("a", "1", 10, PdDeploymentStatus.ACTIVE)),
            declarations,
            ENVIRONMENTS,
            List.of());
    assertEquals(List.of("application:a /a"), granted(content));
    assertEquals(1, content.refused().size());
    assertEquals("`/a/b` overlaps `/a` held by application:a", content.refused().get(0).reason());
  }

  @Test
  void theHolderInTheStoredTableWinsOverAnOlderDeployment() {
    declare("a", "1", "[\"/x\"]", null);
    declare("b", "1", "[\"/x\"]", null);
    PublicClaimTables.Content content =
        PublicClaimTables.contentOf(
            List.of(row("a", "1", 10, PdDeploymentStatus.ACTIVE), row("b", "1", 20, PdDeploymentStatus.ACTIVE)),
            declarations,
            ENVIRONMENTS,
            List.of(new PublicClaimTableDto.Claim("application:b", "b", "dev", "1", "/x")));
    assertEquals(List.of("application:b /x"), granted(content));
    assertEquals("application:a", content.refused().get(0).principal());
  }

  @Test
  void aDeployingVersionAddsItsNewPrefixToTheActiveOnes() {
    declare("a", "1", "[\"/a\"]", null);
    declare("a", "2", "[\"/a\", \"/a2\"]", null);
    PublicClaimTables.Content content =
        PublicClaimTables.contentOf(
            List.of(row("a", "1", 10, PdDeploymentStatus.ACTIVE), row("a", "2", 11, PdDeploymentStatus.STARTING)),
            declarations,
            ENVIRONMENTS,
            List.of());
    assertEquals(List.of("application:a /a", "application:a /a2"), granted(content));
    assertEquals("1", content.claims().get(0).deployedVersion());
    assertEquals("dev", content.claims().get(0).environment());
    assertEquals(List.of(), content.refused());
  }

  @Test
  void aRefusedFileIsListedAndGrantsNothing() {
    declare("a", "1", null, "line 3: `/q` is reserved for qits-public");
    PublicClaimTables.Content content =
        PublicClaimTables.contentOf(
            List.of(row("a", "1", 10, PdDeploymentStatus.ACTIVE)), declarations, ENVIRONMENTS, List.of());
    assertEquals(List.of(), content.claims());
    assertEquals("line 3: `/q` is reserved for qits-public", content.refused().get(0).reason());
  }

  // --- cookies (qits-3523) ----------------------------------------------------------------------

  private void declareCookies(String application, String version, String prefix, String... names) {
    declare(
        application,
        version,
        PublicDeclarations.storedForm(
            List.of(new PublicDeclarationParser.Claim(prefix, List.of(names)))),
        null);
  }

  private PublicClaimTables.Content content(List<PdDeployment> rows) {
    return PublicClaimTables.contentOf(rows, declarations, ENVIRONMENTS, List.of());
  }

  @Test
  void theTableIsWrittenInTheFormQitsPublicParses() {
    // qits-public-service, internal/claims: a claim's "cookies" follows "prefix", and a claim
    // without cookies carries no "cookies" key at all (Go's omitempty).
    declare(
        "qits-onboarding-service",
        "2026.1210.101500",
        PublicDeclarations.storedForm(
            List.of(
                new PublicDeclarationParser.Claim("/onboarding/api/redeem", List.of("state", "sid")),
                new PublicDeclarationParser.Claim("/onboarding/api/ping", List.of()))),
        null);
    PublicClaimTables.Content content =
        content(List.of(row("qits-onboarding-service", "2026.1210.101500", 10, PdDeploymentStatus.ACTIVE)));
    PublicClaimTableDto table = new PublicClaimTableDto(12, content.claims(), content.refused());

    assertEquals(
        "{\"version\":12,\"claims\":["
            + "{\"principal\":\"application:qits-onboarding-service\","
            + "\"application\":\"qits-onboarding-service\",\"environment\":\"dev\","
            + "\"deployedVersion\":\"2026.1210.101500\",\"prefix\":\"/onboarding/api/ping\"},"
            + "{\"principal\":\"application:qits-onboarding-service\","
            + "\"application\":\"qits-onboarding-service\",\"environment\":\"dev\","
            + "\"deployedVersion\":\"2026.1210.101500\",\"prefix\":\"/onboarding/api/redeem\","
            + "\"cookies\":[\"state\",\"sid\"]}"
            + "],\"refused\":[]}",
        PublicClaimTables.body(PublicClaimTables.forEnvironment(table, "dev")));
  }

  @Test
  void aTableWithoutCookiesKeepsItsBytesAndDigest() {
    // Written before cookies existed: the same body and digest now, so no redeploy of qits-public.
    String before =
        "{\"version\":7,\"claims\":[{\"principal\":\"application:qits-docs\","
            + "\"application\":\"qits-docs\",\"environment\":\"dev\","
            + "\"deployedVersion\":\"2026.1208.1\",\"prefix\":\"/docs\"}],\"refused\":[]}";
    PublicClaimTableDto table =
        new PublicClaimTableDto(
            7,
            List.of(new PublicClaimTableDto.Claim("application:qits-docs", "qits-docs", "dev", "2026.1208.1", "/docs")),
            List.of());
    assertEquals(before, PublicClaimTables.body(table));
    assertEquals(PublicClaimTables.digestOfBody(before), PublicClaimTables.digest(table));
  }

  @Test
  void aStoredDeclarationFromBeforeCookiesStillReads() {
    declare("a", "1", "[\"/a\", \"/b\"]", null);
    assertEquals(
        List.of(
            new PublicDeclarationParser.Claim("/a", List.of()),
            new PublicDeclarationParser.Claim("/b", List.of())),
        PublicDeclarations.claimsOf(declarations.get("a@1")));
    assertEquals(
        "[\"/a\",{\"prefix\":\"/b\",\"cookies\":[\"x\"]}]",
        PublicDeclarations.storedForm(
            List.of(
                new PublicDeclarationParser.Claim("/a", List.of()),
                new PublicDeclarationParser.Claim("/b", List.of("x")))));
  }

  @Test
  void anApplicationMayDeclareFourCookieNamesOverAllItsPrefixesAndNoMore() {
    declare(
        "a",
        "1",
        PublicDeclarations.storedForm(
            List.of(
                new PublicDeclarationParser.Claim("/a", List.of("c1", "c2")),
                new PublicDeclarationParser.Claim("/a2", List.of("c3", "c4")))),
        null);
    assertEquals(List.of(), content(List.of(row("a", "1", 10, PdDeploymentStatus.ACTIVE))).refused());

    declare(
        "b",
        "1",
        PublicDeclarations.storedForm(
            List.of(
                new PublicDeclarationParser.Claim("/b", List.of("c1", "c2", "c3")),
                new PublicDeclarationParser.Claim("/b2", List.of("c4", "c5")))),
        null);
    PublicClaimTables.Content content = content(List.of(row("b", "1", 10, PdDeploymentStatus.ACTIVE)));
    assertEquals(List.of(), content.claims());
    assertEquals(
        "public cookies over the limit: application:b would declare 5 cookie names, at most 4 per"
            + " application",
        content.refused().get(0).reason());
  }

  @Test
  void theTableHoldsThirtyOneCookieNamesAndNoMore() {
    List<PdDeployment> rows = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      String app = "app" + i;
      declareCookies(app, "1", "/" + app, "c1", "c2", "c3", "c4");
      rows.add(row(app, "1", i, PdDeploymentStatus.ACTIVE));
    }
    declareCookies("z", "1", "/z", "c1", "c2", "c3"); // 7 * 4 + 3 = 31
    rows.add(row("z", "1", 20, PdDeploymentStatus.ACTIVE));
    PublicClaimTables.Content full = content(rows);
    assertEquals(List.of(), full.refused());
    assertEquals(31, full.claims().stream().mapToInt(c -> c.cookies().size()).sum());

    declareCookies("y", "1", "/y", "c1");
    rows.add(row("y", "1", 30, PdDeploymentStatus.ACTIVE));
    PublicClaimTables.Content over = content(rows);
    assertEquals(1, over.refused().size());
    assertEquals("application:y", over.refused().get(0).principal());
    String reason = over.refused().get(0).reason();
    assertTrue(reason.contains("the table would declare 32 cookie names, at most 31 in all"), reason);
    assertTrue(reason.contains("application:app0 (4)"), reason);
    assertTrue(reason.contains("application:y (1)"), reason);
    assertTrue(reason.contains("application:z (3)"), reason);
  }

  @Test
  void twoVersionsOnOnePrefixShareItWithTheUnionOfTheirNames() {
    declareCookies("a", "1", "/a", "old");
    declareCookies("a", "2", "/a", "old", "new");
    PublicClaimTables.Content content =
        content(List.of(row("a", "1", 10, PdDeploymentStatus.ACTIVE), row("a", "2", 11, PdDeploymentStatus.STARTING)));
    assertEquals(1, content.claims().size());
    assertEquals(List.of("old", "new"), content.claims().get(0).cookies());
    assertEquals("1", content.claims().get(0).deployedVersion());
  }

  @Test
  void aDeploymentIsRefusedOnlyForAPassedLimitItAdds() {
    declareCookies("a", "1", "/a", "c1", "c2");
    declareCookies("a", "2", "/a2", "c3", "c4", "c5", "c6");
    List<PdDeployment> rows = List.of(row("a", "1", 10, PdDeploymentStatus.ACTIVE));
    // Moving every name to a new prefix: 4 once version 1 is gone, so it deploys, although both
    // versions together hold 6 while it starts (the table then refuses version 2 until 1 is gone).
    List<PdDeployment> after = PublicClaimTables.withOnly(rows, "a", "2", List.of("env-1"));
    assertEquals(
        Optional.empty(),
        PublicClaimTables.cookieRefusal(rows, after, declarations, ENVIRONMENTS, List.of(), "a", "2"));

    declareCookies("a", "3", "/a3", "c1", "c2", "c3", "c4", "c5");
    after = PublicClaimTables.withOnly(rows, "a", "3", List.of("env-1"));
    Optional<String> refused =
        PublicClaimTables.cookieRefusal(rows, after, declarations, ENVIRONMENTS, List.of(), "a", "3");
    assertTrue(refused.orElseThrow().startsWith("public cookies over the limit: application:a would declare 5"), refused.get());
    assertTrue(refused.get().endsWith("(in dev, if a@3 deploys)"), refused.get());
  }

  // --- rows stored by an older parser (qits-3523, review 11) -------------------------------------

  @Test
  void aStoredRowWithAReservedPrefixIsRefusedWholeAndNeverReachesTheTable() {
    // Stored when only /, /q and /.well-known were reserved.
    declare("qits-x", "1", "[\"/auth/callback\", \"/x\"]", null);
    PublicClaimTables.Content content =
        content(List.of(row("qits-x", "1", 1, PdDeploymentStatus.ACTIVE)));
    assertEquals(List.of(), content.claims());
    assertEquals(1, content.refused().size());
    String reason = content.refused().get(0).reason();
    assertTrue(reason.contains("`/auth/callback` is reserved for qits-public: it is `/auth`"), reason);
  }

  @Test
  void aStoredRowWithACookieNameQitsPublicRefusesIsRefusedWhole() {
    for (String name : List.of("qits-sid", "QITS_SID", "__Host-x", "a.b")) {
      declarations.clear();
      declare(
          "a",
          "1",
          "[\"/b\", {\"prefix\":\"/a\",\"cookies\":[\"" + name + "\"]}]",
          null);
      PublicClaimTables.Content content = content(List.of(row("a", "1", 1, PdDeploymentStatus.ACTIVE)));
      assertEquals(List.of(), content.claims(), name);
      assertTrue(content.refused().get(0).reason().contains("`" + name + "`"), content.refused().toString());
    }
  }

  @Test
  void aStoredRowWithABrokenPrefixOrANameTwiceIsRefusedWhole() {
    declare("a", "1", "[\"/A\"]", null);
    declare("b", "1", "[{\"prefix\":\"/b\",\"cookies\":[\"s\",\"s\"]}]", null);
    PublicClaimTables.Content content =
        content(
            List.of(row("a", "1", 1, PdDeploymentStatus.ACTIVE), row("b", "1", 2, PdDeploymentStatus.ACTIVE)));
    assertEquals(List.of(), content.claims());
    assertEquals(2, content.refused().size());
  }
}
