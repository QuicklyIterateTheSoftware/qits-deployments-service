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
        List.of("/onboarding/api/redeem", "/githost/public/ping"),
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
}
