package eu.wohlben.qits.deployments.deployments.control;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The strict reader of {@code .config/qits/public.yml} (qits-3262 C1): the path prefixes an
 * application may claim on qits-public, at {@code https://public.qits.<domain>/<prefix>}, and the
 * cookie names it may set under each (qits-3523).
 *
 * <pre>
 * version: 1
 * claims:
 *   - prefix: /onboarding/api/redeem   # /seg(/seg)*, segments [a-z0-9][a-z0-9._-]*, no trailing slash
 *     cookies: [state, sid]            # optional; names qits-public lets the service set
 * </pre>
 *
 * <p>A line reader, like {@link EgressDeclarationParser} and for its reason. It reads the block form
 * above and {@code claims: []}. Every rule refuses the whole file: {@code version} must be {@code
 * 1}, unknown keys are refused at every level, a key twice is refused, a prefix twice is refused,
 * the prefixes {@link #RESERVED} (qits-public's own) are refused, and so is a cookie name qits-public
 * would refuse. What a refusal costs is {@link PublicDeclarations}' decision: the release still
 * deploys, and that version claims nothing. The cookie limits (per application and in all) are the
 * table's ({@link PublicClaimTables}), because they count over versions and applications.
 */
public final class PublicDeclarationParser {

  static final String VERSION = "1";

  /**
   * qits-public's own prefixes: an application may claim none of them, nor anything below. The
   * host's list ({@code internal/routing} of qits-public-service), in its order. A prefix is
   * reserved when it equals one or starts with one followed by {@code /}; so {@code /tokens} is
   * free and {@code /token/x} is not. The prefix grammar is lower case, so case never matters.
   */
  public static final List<String> RESERVED =
      List.of(
          "/",
          "/q",
          "/.well-known",
          "/auth",
          "/idp",
          "/authorize",
          "/token",
          "/oauth",
          "/oauth2",
          "/oidc");

  /** A cookie name qits-public accepts: 1 to 32 of {@code A-Z a-z 0-9 _ -}, not starting with _ or -. */
  private static final Pattern COOKIE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,31}");

  /**
   * The platform's login cookies, with the names of a prepared rename ({@code qits-sid}, {@code
   * __Host-qits-device}). No claim may name one, in any case and with {@code _} for {@code -}: the
   * client libraries drop them, and qits-public refuses a table that names one.
   */
  static final List<String> PLATFORM_COOKIES =
      List.of("qits-session", "qits-device", "qits-sid", "__Host-qits-device");

  /** One claimed prefix and the cookie names the service may set under it (none: empty). */
  public record Claim(String prefix, List<String> cookies) {
    public Claim {
      cookies = cookies == null ? List.of() : List.copyOf(cookies);
    }
  }

  private static final Pattern PREFIX = Pattern.compile("(/[a-z0-9][a-z0-9._-]*)+");

  private static final Set<String> TOP_KEYS = Set.of("version", "claims");

  private static final String COOKIES = "cookies";

  private PublicDeclarationParser() {}

  /**
   * The claims in file order: empty for {@code claims: []}.
   *
   * @param source how the file is named back to a reader, in every refusal
   * @throws SpecException naming the file and, where there is one, the line
   */
  public static List<Claim> parse(String yaml, String source) {
    String version = null;
    boolean claimsSeen = false;
    boolean inClaims = false;
    Set<String> topSeen = new HashSet<>();
    List<String> prefixes = new ArrayList<>();
    List<List<String>> cookies = new ArrayList<>();
    boolean cookiesSeen = false;
    String[] lines = yaml == null ? new String[0] : yaml.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      int lineNumber = i + 1;
      String raw = stripComment(lines[i]);
      if (raw.isBlank()) {
        continue;
      }
      if (raw.indexOf('\t') >= 0) {
        throw error(source, lineNumber, "tabs are not allowed");
      }
      boolean indented = raw.charAt(0) == ' ';
      String line = raw.strip();
      if (!indented) {
        inClaims = false;
        int colon = line.indexOf(':');
        if (colon < 1) {
          throw error(source, lineNumber, "expected `key: value`");
        }
        String key = line.substring(0, colon).strip();
        String value = unquote(line.substring(colon + 1).strip());
        if (!TOP_KEYS.contains(key)) {
          throw error(source, lineNumber, "unknown key `" + key + "` — only version and claims");
        }
        if (!topSeen.add(key)) {
          throw error(source, lineNumber, "duplicate key `" + key + "`");
        }
        if (key.equals("version")) {
          version = value;
        } else {
          claimsSeen = true;
          if (value.equals("[]")) {
            continue;
          }
          if (!value.isEmpty()) {
            throw error(source, lineNumber, "`claims` is a list of `- prefix: /…` lines, or []");
          }
          inClaims = true;
        }
        continue;
      }
      if (!inClaims) {
        throw error(source, lineNumber, "an indented line belongs under `claims:`");
      }
      if (!line.startsWith("- ")) {
        // A second key of the claim above it: only `cookies:`.
        int keyEnd = line.indexOf(':');
        String key = keyEnd < 1 ? line : line.substring(0, keyEnd).strip();
        if (prefixes.isEmpty() || keyEnd < 1) {
          throw error(source, lineNumber, "each claim starts with one `- prefix: /…` line");
        }
        if (!key.equals(COOKIES)) {
          throw error(source, lineNumber, "unknown claim key `" + key + "` — only prefix and cookies");
        }
        if (cookiesSeen) {
          throw error(source, lineNumber, "duplicate key `cookies`");
        }
        cookiesSeen = true;
        String prefix = prefixes.get(prefixes.size() - 1);
        cookies.set(
            cookies.size() - 1,
            cookieNames(line.substring(keyEnd + 1).strip(), prefix, source, lineNumber));
        continue;
      }
      String entry = line.substring(2).strip();
      int colon = entry.indexOf(':');
      if (colon < 1) {
        throw error(source, lineNumber, "each claim is one `- prefix: /…` line");
      }
      String key = entry.substring(0, colon).strip();
      if (!key.equals("prefix")) {
        throw error(source, lineNumber, "unknown claim key `" + key + "` — only prefix");
      }
      String prefix = unquote(entry.substring(colon + 1).strip());
      if (!PREFIX.matcher(prefix).matches()) {
        throw error(
            source,
            lineNumber,
            "`"
                + prefix
                + "` is not a prefix: /seg(/seg)*, each segment [a-z0-9][a-z0-9._-]*, no trailing"
                + " slash");
      }
      String reserved = reservedPrefixOf(prefix);
      if (reserved != null) {
        throw error(
            source,
            lineNumber,
            "`"
                + prefix
                + "` is reserved for qits-public: it is `"
                + reserved
                + "` or under it (reserved: "
                + String.join(", ", RESERVED)
                + ")");
      }
      if (prefixes.contains(prefix)) {
        throw error(source, lineNumber, "`" + prefix + "` is claimed twice");
      }
      prefixes.add(prefix);
      cookies.add(List.of());
      cookiesSeen = false;
    }
    if (version == null) {
      throw new SpecException(source + ": `version: 1` is required");
    }
    if (!VERSION.equals(version)) {
      throw new SpecException(source + ": `version: " + version + "` — only version 1 is known");
    }
    if (!claimsSeen) {
      throw new SpecException(source + ": `claims` is required (write `claims: []` for none)");
    }
    List<Claim> claims = new ArrayList<>();
    for (int i = 0; i < prefixes.size(); i++) {
      claims.add(new Claim(prefixes.get(i), cookies.get(i)));
    }
    return List.copyOf(claims);
  }

  /** The reserved prefix {@code prefix} is or lies under, or null: the host's rule. */
  public static String reservedPrefixOf(String prefix) {
    for (String reserved : RESERVED) {
      if (prefix.equals(reserved) || (!reserved.equals("/") && prefix.startsWith(reserved + "/"))) {
        return reserved;
      }
    }
    return null;
  }

  /**
   * Whether qits-public refuses {@code name} as a claim's cookie: the grammar, or a platform login
   * cookie's name after lower-casing and {@code _} to {@code -}. Null when it is fine, else why.
   */
  public static String cookieNameProblem(String name) {
    if (!COOKIE.matcher(name).matches()) {
      return "`"
          + name
          + "` is not a cookie name: 1 to 32 of A-Z a-z 0-9 _ -, starting with a letter or digit";
    }
    String normal = normalCookie(name);
    if (PLATFORM_COOKIES.stream().map(PublicDeclarationParser::normalCookie).anyMatch(normal::equals)) {
      return "`" + name + "` is a platform login cookie's name";
    }
    return null;
  }

  private static String normalCookie(String name) {
    return name.toLowerCase(Locale.ROOT).replace('_', '-');
  }

  /**
   * Why qits-public would refuse these claims, or null: every rule of {@link #parse} that is about
   * the claims themselves. {@link PublicClaimTables} asks it again of stored rows, which an older
   * parser may have accepted under fewer rules.
   */
  public static String claimsProblem(List<Claim> claims) {
    List<String> seen = new ArrayList<>();
    for (Claim claim : claims) {
      String prefix = claim.prefix();
      if (prefix == null || !PREFIX.matcher(prefix).matches()) {
        return "`" + prefix + "` is not a prefix";
      }
      String reserved = reservedPrefixOf(prefix);
      if (reserved != null) {
        return "`" + prefix + "` is reserved for qits-public: it is `" + reserved + "` or under it";
      }
      if (seen.contains(prefix)) {
        return "`" + prefix + "` is claimed twice";
      }
      seen.add(prefix);
      List<String> names = new ArrayList<>();
      for (String name : claim.cookies()) {
        String problem = cookieNameProblem(name);
        if (problem != null) {
          return problem;
        }
        if (names.contains(name)) {
          return "cookie `" + name + "` comes twice on `" + prefix + "`";
        }
        names.add(name);
      }
    }
    return null;
  }

  /** {@code [a, b]} or {@code []}: the cookie names of one claim. */
  private static List<String> cookieNames(String value, String prefix, String source, int line) {
    if (!value.startsWith("[") || !value.endsWith("]")) {
      throw error(source, line, "`cookies` is a list like `[state, sid]`");
    }
    String inner = value.substring(1, value.length() - 1).strip();
    List<String> names = new ArrayList<>();
    if (inner.isEmpty()) {
      return names;
    }
    for (String part : inner.split(",", -1)) {
      String name = unquote(part.strip());
      String problem = cookieNameProblem(name);
      if (problem != null) {
        throw error(source, line, problem);
      }
      if (names.contains(name)) {
        throw error(source, line, "cookie `" + name + "` comes twice on `" + prefix + "`");
      }
      names.add(name);
    }
    return names;
  }

  /**
   * Whether two prefixes overlap: equal, or one is a segment-prefix of the other ({@code /a} and
   * {@code /a/b}, never {@code /a} and {@code /ab}).
   */
  public static boolean overlaps(String a, String b) {
    return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
  }

  private static String stripComment(String line) {
    int hash = line.indexOf(" #");
    String kept = line.startsWith("#") ? "" : hash >= 0 ? line.substring(0, hash) : line;
    return kept.stripTrailing();
  }

  private static String unquote(String value) {
    if (value.length() >= 2
        && ((value.startsWith("\"") && value.endsWith("\""))
            || (value.startsWith("'") && value.endsWith("'")))) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }

  private static SpecException error(String source, int line, String message) {
    return new SpecException(source + " line " + line + ": " + message);
  }
}
