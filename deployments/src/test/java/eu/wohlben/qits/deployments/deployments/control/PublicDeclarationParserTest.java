package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PublicDeclarationParserTest {

  private static final String SOURCE = ".config/qits/public.yml of qits-onboarding@2026.1210.1";

  private static String refusal(String yaml) {
    SpecException thrown =
        assertThrows(SpecException.class, () -> PublicDeclarationParser.parse(yaml, SOURCE));
    assertTrue(thrown.getMessage().startsWith(SOURCE), thrown.getMessage());
    return thrown.getMessage();
  }

  @Test
  void theContractsShapeParses() {
    assertEquals(
        List.of(
            new PublicDeclarationParser.Claim("/onboarding/api/redeem", List.of()),
            new PublicDeclarationParser.Claim("/githost/public/ping", List.of())),
        PublicDeclarationParser.parse(
            "version: 1\nclaims:\n  - prefix: /onboarding/api/redeem   # a comment\n"
                + "  - prefix: \"/githost/public/ping\"\n",
            SOURCE));
    assertEquals(List.of(), PublicDeclarationParser.parse("version: 1\nclaims: []\n", SOURCE));
  }

  @Test
  void everyBreachRefusesTheWholeFile() {
    assertTrue(refusal("claims: []\n").contains("`version: 1` is required"));
    assertTrue(refusal("version: 2\nclaims: []\n").contains("only version 1"));
    assertTrue(refusal("version: 1\n").contains("`claims` is required"));
    assertTrue(refusal("version: 1\nclaims: []\nroutes: []\n").contains("unknown key `routes`"));
    assertTrue(refusal("version: 1\nversion: 1\nclaims: []\n").contains("duplicate key"));
    assertTrue(
        refusal("version: 1\nclaims:\n  - path: /a\n").contains("unknown claim key `path`"));
    assertTrue(refusal("version: 1\nclaims:\n  - prefix: /a/\n").contains("not a prefix"));
    assertTrue(refusal("version: 1\nclaims:\n  - prefix: /A\n").contains("not a prefix"));
    assertTrue(refusal("version: 1\nclaims:\n  - prefix: /\n").contains("not a prefix"));
    assertTrue(refusal("version: 1\nclaims:\n  - prefix: /q\n").contains("reserved"));
    assertTrue(refusal("version: 1\nclaims:\n  - prefix: /q/x\n").contains("reserved"));
    assertTrue(refusal("version: 1\nclaims:\n  - prefix: /.well-known/acme\n").contains("line 3"));
    assertTrue(
        refusal("version: 1\nclaims:\n  - prefix: /a\n  - prefix: /a\n").contains("claimed twice"));
  }

  @Test
  void prefixesOverlapOnSegmentBoundariesOnly() {
    assertTrue(PublicDeclarationParser.overlaps("/a", "/a"));
    assertTrue(PublicDeclarationParser.overlaps("/a", "/a/b"));
    assertTrue(PublicDeclarationParser.overlaps("/a/b", "/a"));
    assertFalse(PublicDeclarationParser.overlaps("/a", "/ab"));
    assertFalse(PublicDeclarationParser.overlaps("/a/b", "/a/c"));
  }

  // --- qits-public's reserved prefixes (qits-3523) ----------------------------------------------

  @Test
  void everyPrefixTheHostReservesIsRefusedWithItsName() {
    // The host's list, internal/routing of qits-public-service. `/.well-known` and `/` fail the
    // prefix grammar before this rule (see everyBreachRefusesTheWholeFile).
    for (String reserved :
        List.of(
            "/q", "/auth", "/idp", "/authorize", "/token", "/oauth", "/oauth2",
            "/oidc")) {
      for (String prefix : List.of(reserved, reserved + "/x", reserved + "/x/y")) {
        String message = refusal("version: 1\nclaims:\n  - prefix: " + prefix + "\n");
        assertTrue(message.contains("is reserved for qits-public: it is `" + reserved + "`"), message);
        assertTrue(message.contains("line 3"), message);
      }
    }
  }

  @Test
  void aPrefixThatOnlyStartsLikeAReservedOneIsFree() {
    for (String prefix : List.of("/tokens", "/authx", "/idps", "/oidc2", "/qq", "/a/auth", "/oauth3")) {
      assertEquals(
          List.of(new PublicDeclarationParser.Claim(prefix, List.of())),
          PublicDeclarationParser.parse("version: 1\nclaims:\n  - prefix: " + prefix + "\n", SOURCE));
    }
    assertEquals("/oauth2", PublicDeclarationParser.reservedPrefixOf("/oauth2/x"));
    assertEquals("/oauth", PublicDeclarationParser.reservedPrefixOf("/oauth/x"));
  }

  // --- cookies (qits-3523) ----------------------------------------------------------------------

  @Test
  void aClaimMayDeclareItsCookies() {
    assertEquals(
        List.of(
            new PublicDeclarationParser.Claim("/a", List.of("state", "S_1-x")),
            new PublicDeclarationParser.Claim("/b", List.of()),
            new PublicDeclarationParser.Claim("/c", List.of("n".repeat(32)))),
        PublicDeclarationParser.parse(
            "version: 1\nclaims:\n  - prefix: /a\n    cookies: [state, \"S_1-x\"]  # two\n"
                + "  - prefix: /b\n    cookies: []\n  - prefix: /c\n    cookies: ["
                + "n".repeat(32)
                + "]\n",
            SOURCE));
    // Names the host lets through although they look close to a platform cookie.
    assertEquals(
        List.of("qits-sessions", "my-qits-device"),
        PublicDeclarationParser.parse(
                "version: 1\nclaims:\n  - prefix: /a\n    cookies: [qits-sessions, my-qits-device]\n",
                SOURCE)
            .get(0)
            .cookies());
  }

  @Test
  void thePreparedPlatformNamesAreRefusedToo() {
    // qits-sid and __Host-qits-device are the login cookies' names after a prepared rename.
    assertTrue(PublicDeclarationParser.cookieNameProblem("Qits_Sid").contains("platform login"));
    assertTrue(PublicDeclarationParser.cookieNameProblem("__Host-qits-device") != null);
    assertTrue(PublicDeclarationParser.PLATFORM_COOKIES.contains("__Host-qits-device"));
    assertTrue(PublicDeclarationParser.PLATFORM_COOKIES.contains("qits-sid"));
  }

  @Test
  void aCookieNameTheHostRefusesRefusesTheFile() {
    for (String name :
        List.of(
            "__Host-x", "__Secure-x", "-a", "a b", "a=b", "a.b", "a!", "a~", "n".repeat(33), "\"\"")) {
      String message =
          refusal("version: 1\nclaims:\n  - prefix: /a\n    cookies: [" + name + "]\n");
      assertTrue(message.contains("is not a cookie name") || message.contains("line 4"), message);
      assertTrue(message.contains("line 4"), message);
    }
    for (String name :
        List.of("qits-session", "QITS_SESSION", "Qits_Device", "qits_device", "qits-sid", "QITS_SID")) {
      assertTrue(
          refusal("version: 1\nclaims:\n  - prefix: /a\n    cookies: [" + name + "]\n")
              .contains("is a platform login cookie's name"));
    }
    assertTrue(
        refusal("version: 1\nclaims:\n  - prefix: /a\n    cookies: [sid, sid]\n")
            .contains("cookie `sid` comes twice on `/a`"));
    assertTrue(
        refusal("version: 1\nclaims:\n  - prefix: /a\n    cookies: sid\n")
            .contains("`cookies` is a list"));
    assertTrue(
        refusal("version: 1\nclaims:\n  - prefix: /a\n    cookies: [a]\n    cookies: [b]\n")
            .contains("duplicate key `cookies`"));
    assertTrue(
        refusal("version: 1\nclaims:\n  - prefix: /a\n    path: /b\n")
            .contains("unknown claim key `path` — only prefix and cookies"));
  }
}
