package eu.wohlben.qits.deployments.deployments.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.deployments.deployments.dto.PublicClaimTableDto;
import eu.wohlben.qits.deployments.deployments.entity.PdDeployment;
import eu.wohlben.qits.deployments.deployments.entity.PdDeploymentStatus;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicClaimTable;
import eu.wohlben.qits.deployments.deployments.entity.PdPublicDeclaration;
import eu.wohlben.qits.deployments.deployments.persistence.PdDeploymentRepository;
import eu.wohlben.qits.deployments.environments.control.EnvironmentService;
import eu.wohlben.qits.deployments.environments.entity.PdEnvironment;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jboss.logging.Logger;

/**
 * <b>The public claim table in force</b> (qits-3262 C2): which application may claim which path
 * prefix on qits-public, answered by {@code GET /deployments/api/public-claims}. {@link
 * EgressGrantTables}' mechanism, with these rules:
 *
 * <ul>
 *   <li><b>ACTIVE plus deploying versions.</b> Each (application, environment) contributes the
 *       declaration of its ACTIVE version and of any version still QUEUED or STARTING, so a
 *       start-first task that claims a newly declared prefix is not refused.
 *   <li><b>No overlap across applications</b> within an environment: two prefixes overlap when they
 *       are equal or one is a segment-prefix of the other ({@link
 *       PublicDeclarationParser#overlaps}).
 *   <li><b>The holder already in the table wins.</b> A file holding a prefix in the stored table is
 *       placed first; then files go oldest deployment first. A newcomer that overlaps is refused as
 *       a WHOLE file, listed under {@code refused}, and its deployment goes on.
 *   <li>A refused or unreadable declaration grants nothing and is listed.
 * </ul>
 *
 * <p>The version moves only when the content does ({@link EdgeRouteTables#nextVersion}).
 */
@ApplicationScoped
public class PublicClaimTables {

  private static final Logger LOG = Logger.getLogger(PublicClaimTables.class);

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The statuses whose version contributes its declaration. */
  static final List<PdDeploymentStatus> CONTRIBUTING =
      List.of(PdDeploymentStatus.ACTIVE, PdDeploymentStatus.QUEUED, PdDeploymentStatus.STARTING);

  @Inject PdDeploymentRepository deployments;

  @Inject EnvironmentService environments;

  /** What the table holds, without its version: what the content hash is over. */
  public record Content(
      List<PublicClaimTableDto.Claim> claims, List<PublicClaimTableDto.Refused> refused) {}

  public PublicClaimTableDto current() {
    return current(Instant.now());
  }

  /** The table in force, stored as a new version when its content changed. */
  public synchronized PublicClaimTableDto current(Instant now) {
    Instant builtAt = now.truncatedTo(ChronoUnit.MILLIS);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              List<PdDeployment> rows = new ArrayList<>();
              for (PdDeploymentStatus status : CONTRIBUTING) {
                rows.addAll(deployments.listByStatus(status));
              }
              PdPublicClaimTable stored = PdPublicClaimTable.findById(PdPublicClaimTable.ID);
              List<PublicClaimTableDto.Claim> held =
                  stored == null ? List.of() : PublicClaimTableDto.of(stored, JSON).claims();
              Content content =
                  contentOf(rows, declarationsOf(rows), environmentNames(), held);
              return store(stored, content, builtAt);
            });
  }

  private PublicClaimTableDto store(PdPublicClaimTable row, Content content, Instant builtAt) {
    String hash = hash(content);
    if (row != null && hash.equals(row.contentHash)) {
      return PublicClaimTableDto.of(row, JSON);
    }
    Long previous = row == null ? null : row.version;
    long version = EdgeRouteTables.nextVersion(previous, builtAt);
    PublicClaimTableDto table =
        new PublicClaimTableDto(version, content.claims(), content.refused());
    String body = json(table);
    if (row == null) {
      row = new PdPublicClaimTable();
      row.id = PdPublicClaimTable.ID;
      row.version = version;
      row.contentHash = hash;
      row.body = body;
      row.builtAt = builtAt;
      row.persist();
    } else {
      row.version = version;
      row.contentHash = hash;
      row.body = body;
      row.builtAt = builtAt;
    }
    LOG.infof(
        "public claim table %s -> %d (%d claims, %d refused)",
        previous == null ? "0" : previous.toString(),
        version,
        content.claims().size(),
        content.refused().size());
    return table;
  }

  private static Map<String, PdPublicDeclaration> declarationsOf(List<PdDeployment> rows) {
    List<String> ids =
        rows.stream()
            .filter(row -> row.version != null)
            .map(row -> PdPublicDeclaration.idOf(row.applicationName, row.version))
            .distinct()
            .toList();
    Map<String, PdPublicDeclaration> byId = new HashMap<>();
    if (!ids.isEmpty()) {
      for (PdPublicDeclaration declaration :
          PdPublicDeclaration.<PdPublicDeclaration>list("id in ?1", ids)) {
        byId.put(declaration.id, declaration);
      }
    }
    return byId;
  }

  private Map<String, String> environmentNames() {
    Map<String, String> names = new HashMap<>();
    for (PdEnvironment environment : environments.list()) {
      names.put(environment.id, environment.name);
    }
    return names;
  }

  /** One file to place: an (environment, application, version) and its prefixes. */
  private record Candidate(
      String environment, String application, String version, long seq, List<String> prefixes) {}

  /**
   * The table's content from the rows — static, so every rule is asserted without a boot.
   *
   * @param rows the ACTIVE, QUEUED and STARTING deployment rows
   * @param declarations by {@link PdPublicDeclaration#idOf}
   * @param environmentNames environment id → name
   * @param held the claims of the stored table, whose holders win
   */
  public static Content contentOf(
      List<PdDeployment> rows,
      Map<String, PdPublicDeclaration> declarations,
      Map<String, String> environmentNames,
      List<PublicClaimTableDto.Claim> held) {
    // One candidate per (environment, application, version), at its oldest row.
    Map<String, PdDeployment> oldest = new LinkedHashMap<>();
    for (PdDeployment row : rows) {
      if (row.version == null) {
        continue;
      }
      String key = row.environmentId + "\n" + row.applicationName + "\n" + row.version;
      PdDeployment seen = oldest.get(key);
      if (seen == null || seq(row) < seq(seen)) {
        oldest.put(key, row);
      }
    }
    Map<String, PublicClaimTableDto.Refused> refused = new LinkedHashMap<>();
    List<Candidate> candidates = new ArrayList<>();
    for (PdDeployment row : oldest.values()) {
      PdPublicDeclaration declaration =
          declarations.get(PdPublicDeclaration.idOf(row.applicationName, row.version));
      if (declaration == null) {
        continue;
      }
      String environment =
          row.environmentId == null ? null : environmentNames.get(row.environmentId);
      if (declaration.refused != null) {
        refused.putIfAbsent(
            environment + "\n" + declaration.id,
            new PublicClaimTableDto.Refused(
                principal(row.applicationName),
                row.applicationName,
                environment,
                row.version,
                declaration.refused));
        continue;
      }
      List<String> prefixes = PublicDeclarations.prefixesOf(declaration);
      if (!prefixes.isEmpty()) {
        candidates.add(
            new Candidate(environment, row.applicationName, row.version, seq(row), prefixes));
      }
    }
    candidates.sort(
        Comparator.comparing((Candidate c) -> holds(c, held) ? 0 : 1)
            .thenComparingLong(Candidate::seq)
            .thenComparing(Candidate::application)
            .thenComparing(Candidate::version));

    // environment -> prefix -> claim
    Map<String, Map<String, PublicClaimTableDto.Claim>> granted = new LinkedHashMap<>();
    for (Candidate candidate : candidates) {
      Map<String, PublicClaimTableDto.Claim> inEnvironment =
          granted.computeIfAbsent(String.valueOf(candidate.environment()), key -> new LinkedHashMap<>());
      String principal = principal(candidate.application());
      String conflict = null;
      for (String prefix : candidate.prefixes()) {
        for (PublicClaimTableDto.Claim claim : inEnvironment.values()) {
          if (!claim.principal().equals(principal)
              && PublicDeclarationParser.overlaps(prefix, claim.prefix())) {
            conflict =
                "`" + prefix + "` overlaps `" + claim.prefix() + "` held by " + claim.principal();
            break;
          }
        }
        if (conflict != null) {
          break;
        }
      }
      if (conflict != null) {
        refused.putIfAbsent(
            candidate.environment() + "\n" + candidate.application() + "@" + candidate.version(),
            new PublicClaimTableDto.Refused(
                principal,
                candidate.application(),
                candidate.environment(),
                candidate.version(),
                conflict));
        continue;
      }
      for (String prefix : candidate.prefixes()) {
        inEnvironment.putIfAbsent(
            prefix,
            new PublicClaimTableDto.Claim(
                principal,
                candidate.application(),
                candidate.environment(),
                candidate.version(),
                prefix));
      }
    }
    List<PublicClaimTableDto.Claim> claims = new ArrayList<>();
    granted.values().forEach(byPrefix -> claims.addAll(byPrefix.values()));
    Comparator<String> nullsFirst = Comparator.nullsFirst(Comparator.<String>naturalOrder());
    claims.sort(
        Comparator.comparing(PublicClaimTableDto.Claim::environment, nullsFirst)
            .thenComparing(PublicClaimTableDto.Claim::prefix));
    List<PublicClaimTableDto.Refused> refusals = new ArrayList<>(refused.values());
    refusals.sort(
        Comparator.comparing(PublicClaimTableDto.Refused::principal)
            .thenComparing(PublicClaimTableDto.Refused::environment, nullsFirst)
            .thenComparing(PublicClaimTableDto.Refused::deployedVersion, nullsFirst));
    return new Content(List.copyOf(claims), List.copyOf(refusals));
  }

  private static boolean holds(Candidate candidate, List<PublicClaimTableDto.Claim> held) {
    String principal = principal(candidate.application());
    for (PublicClaimTableDto.Claim claim : held) {
      if (claim.principal().equals(principal)
          && Objects.equals(claim.environment(), candidate.environment())
          && candidate.prefixes().contains(claim.prefix())) {
        return true;
      }
    }
    return false;
  }

  public static String principal(String application) {
    return "application:" + application;
  }

  private static long seq(PdDeployment row) {
    return Objects.requireNonNullElse(row.seq, Long.MAX_VALUE);
  }

  /**
   * The rows of one environment (qits-3523), under the table's version. qits-public serves one
   * environment, and it refuses an overlap between two applications even when they are in
   * different environments, so the other environments' rows are left out.
   */
  public static PublicClaimTableDto forEnvironment(PublicClaimTableDto table, String environment) {
    return new PublicClaimTableDto(
        table.version(),
        table.claims().stream().filter(c -> java.util.Objects.equals(c.environment(), environment)).toList(),
        table.refused().stream().filter(r -> java.util.Objects.equals(r.environment(), environment)).toList());
  }

  /** The table as the JSON body the API answers with. */
  public static String body(PublicClaimTableDto table) {
    return json(table);
  }

  /** The digest of a table's claims and refusals, without its version. */
  public static String digest(PublicClaimTableDto table) {
    return hash(new Content(table.claims(), table.refused()));
  }

  /** {@link #digest} of a body; null when the body cannot be read. */
  public static String digestOfBody(String body) {
    if (body == null || body.isBlank()) {
      return null;
    }
    try {
      return digest(JSON.readValue(body, PublicClaimTableDto.class));
    } catch (JsonProcessingException e) {
      return null;
    }
  }

  static String json(PublicClaimTableDto table) {
    try {
      return JSON.writeValueAsString(table);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("could not write the public claim table", e);
    }
  }

  static String hash(Content content) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(JSON.writeValueAsString(content).getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest);
    } catch (JsonProcessingException | NoSuchAlgorithmException e) {
      throw new IllegalStateException("could not hash the public claim table", e);
    }
  }
}
