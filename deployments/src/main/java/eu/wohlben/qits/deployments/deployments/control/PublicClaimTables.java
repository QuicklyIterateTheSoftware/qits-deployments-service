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
import java.util.Optional;
import java.util.TreeMap;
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
 *   <li>A refused or unreadable declaration grants nothing and is listed. So does a stored one
 *       that breaks a rule of {@link PublicDeclarationParser#claimsProblem} added after it was read.
 *   <li><b>Cookie limits</b> (qits-3523), qits-public's: at most {@link
 *       #MAX_COOKIES_PER_APPLICATION} names per application over all its prefixes, and at most
 *       {@link #MAX_COOKIES} in an environment's table. A file that would pass either is refused as
 *       a whole, like an overlap, so a table qits-public would refuse is never built. Versions of
 *       one application on one prefix share it, with the union of their names.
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

  /** qits-public's {@code claims.MaxCookiesPerApplication}: names per application, all prefixes. */
  public static final int MAX_COOKIES_PER_APPLICATION = 4;

  /** qits-public's {@code claims.MaxCookies}: names in one table. */
  public static final int MAX_COOKIES = 31;

  /** How every refusal for a cookie limit starts. */
  static final String COOKIE_LIMIT = "public cookies over the limit: ";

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

  /**
   * Why deploying {@code version} of {@code application} into these environments would pass one of
   * qits-public's cookie limits, or empty (qits-3523). Asked before the deployment writes anything,
   * after its public.yml is recorded; {@link DeployService} then refuses the deployment. A version
   * that declares no cookie never passes a limit, so it is not asked about.
   */
  public Optional<String> cookieRefusal(
      String application, String version, List<String> environmentIds) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              PdPublicDeclaration own =
                  PdPublicDeclaration.findById(PdPublicDeclaration.idOf(application, version));
              if (own == null
                  || own.refused != null
                  || PublicDeclarations.claimsOf(own).stream()
                      .allMatch(claim -> claim.cookies().isEmpty())) {
                return Optional.empty();
              }
              List<PdDeployment> rows = new ArrayList<>();
              for (PdDeploymentStatus status : CONTRIBUTING) {
                rows.addAll(deployments.listByStatus(status));
              }
              List<PdDeployment> after = withOnly(rows, application, version, environmentIds);
              Map<String, PdPublicDeclaration> declarations = declarationsOf(rows);
              declarations.putAll(declarationsOf(after));
              PdPublicClaimTable stored = PdPublicClaimTable.findById(PdPublicClaimTable.ID);
              List<PublicClaimTableDto.Claim> held =
                  stored == null ? List.of() : PublicClaimTableDto.of(stored, JSON).claims();
              return cookieRefusal(
                  rows, after, declarations, environmentNames(), held, application, version);
            });
  }

  /**
   * The rows as they will be once {@code version} is the application's only version in each of
   * {@code environmentIds}: its other rows there gone, one row of the version added, newest.
   */
  static List<PdDeployment> withOnly(
      List<PdDeployment> rows, String application, String version, List<String> environmentIds) {
    List<PdDeployment> after = new ArrayList<>();
    for (PdDeployment row : rows) {
      if (!(application.equals(row.applicationName)
          && environmentIds.contains(row.environmentId))) {
        after.add(row);
      }
    }
    for (String environmentId : environmentIds) {
      PdDeployment added = new PdDeployment();
      added.applicationName = application;
      added.version = version;
      added.environmentId = environmentId;
      added.status = PdDeploymentStatus.QUEUED;
      after.add(added);
    }
    return after;
  }

  /**
   * A cookie-limit refusal the table built from {@code after} holds and the one from {@code rows}
   * does not: what this deployment would add. Static, so it is asserted without a boot.
   */
  static Optional<String> cookieRefusal(
      List<PdDeployment> rows,
      List<PdDeployment> after,
      Map<String, PdPublicDeclaration> declarations,
      Map<String, String> environmentNames,
      List<PublicClaimTableDto.Claim> held,
      String application,
      String version) {
    List<PublicClaimTableDto.Refused> before =
        contentOf(rows, declarations, environmentNames, held).refused();
    for (PublicClaimTableDto.Refused refused :
        contentOf(after, declarations, environmentNames, held).refused()) {
      if (refused.reason().startsWith(COOKIE_LIMIT) && !before.contains(refused)) {
        return Optional.of(
            refused.reason()
                + " (in "
                + refused.environment()
                + ", if "
                + application
                + "@"
                + version
                + " deploys)");
      }
    }
    return Optional.empty();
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
      String environment,
      String application,
      String version,
      long seq,
      List<PublicDeclarationParser.Claim> claims) {

    List<String> prefixes() {
      return claims.stream().map(PublicDeclarationParser.Claim::prefix).toList();
    }
  }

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
      List<PublicDeclarationParser.Claim> claimed = PublicDeclarations.claimsOf(declaration);
      // A row an older parser stored may break a rule added since (qits-3523): it claims nothing.
      String problem = PublicDeclarationParser.claimsProblem(claimed);
      if (problem != null) {
        refused.putIfAbsent(
            environment + "\n" + declaration.id,
            new PublicClaimTableDto.Refused(
                principal(row.applicationName),
                row.applicationName,
                environment,
                row.version,
                "stored public.yml no longer passes: " + problem));
        continue;
      }
      if (!claimed.isEmpty()) {
        candidates.add(
            new Candidate(environment, row.applicationName, row.version, seq(row), claimed));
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
      Map<String, List<String>> merged = mergedCookies(candidate, inEnvironment);
      if (conflict == null) {
        conflict = cookieLimit(principal, merged, inEnvironment);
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
        PublicClaimTableDto.Claim same = inEnvironment.get(prefix);
        inEnvironment.put(
            prefix,
            same == null
                ? new PublicClaimTableDto.Claim(
                    principal,
                    candidate.application(),
                    candidate.environment(),
                    candidate.version(),
                    prefix,
                    merged.get(prefix))
                : new PublicClaimTableDto.Claim(
                    same.principal(),
                    same.application(),
                    same.environment(),
                    same.deployedVersion(),
                    prefix,
                    merged.get(prefix)));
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

  /**
   * The cookie names each of the candidate's prefixes would carry: what the prefix holds already
   * (another version of the same application) and the candidate's own, each name once.
   */
  private static Map<String, List<String>> mergedCookies(
      Candidate candidate, Map<String, PublicClaimTableDto.Claim> inEnvironment) {
    Map<String, List<String>> merged = new LinkedHashMap<>();
    for (PublicDeclarationParser.Claim claim : candidate.claims()) {
      PublicClaimTableDto.Claim held = inEnvironment.get(claim.prefix());
      List<String> names = new ArrayList<>(held == null ? List.of() : held.cookies());
      for (String name : claim.cookies()) {
        if (!names.contains(name)) {
          names.add(name);
        }
      }
      merged.put(claim.prefix(), List.copyOf(names));
    }
    return merged;
  }

  /**
   * Why granting {@code merged} to {@code principal} would pass a cookie limit of qits-public, or
   * null. The message names the limit and the applications holding names.
   */
  private static String cookieLimit(
      String principal,
      Map<String, List<String>> merged,
      Map<String, PublicClaimTableDto.Claim> inEnvironment) {
    Map<String, Integer> byPrincipal = new TreeMap<>();
    for (PublicClaimTableDto.Claim claim : inEnvironment.values()) {
      if (!merged.containsKey(claim.prefix())) {
        byPrincipal.merge(claim.principal(), claim.cookies().size(), Integer::sum);
      }
    }
    merged.values().forEach(names -> byPrincipal.merge(principal, names.size(), Integer::sum));
    byPrincipal.values().removeIf(count -> count == 0);
    int own = byPrincipal.getOrDefault(principal, 0);
    int total = byPrincipal.values().stream().mapToInt(Integer::intValue).sum();
    if (own > MAX_COOKIES_PER_APPLICATION) {
      return COOKIE_LIMIT
          + principal
          + " would declare "
          + own
          + " cookie names, at most "
          + MAX_COOKIES_PER_APPLICATION
          + " per application";
    }
    if (total > MAX_COOKIES) {
      StringBuilder holders = new StringBuilder();
      byPrincipal.forEach(
          (holder, count) ->
              holders.append(holders.isEmpty() ? "" : ", ").append(holder).append(" (").append(count).append(")"));
      return COOKIE_LIMIT
          + "the table would declare "
          + total
          + " cookie names, at most "
          + MAX_COOKIES
          + " in all; names held by "
          + holders;
    }
    return null;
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
