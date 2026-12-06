package eu.wohlben.qits.deployments.deployments.control;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.deployments.deployments.dto.PublicClaimTableDto;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicDeclaration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
}
