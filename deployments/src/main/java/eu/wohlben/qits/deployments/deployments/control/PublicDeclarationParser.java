package eu.wohlben.qits.deployments.deployments.control;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The strict reader of {@code .config/qits/public.yml} (qits-3262 C1): the path prefixes an
 * application may claim on qits-public, at {@code https://public.qits.<domain>/<prefix>}.
 *
 * <pre>
 * version: 1
 * claims:
 *   - prefix: /onboarding/api/redeem   # /seg(/seg)*, segments [a-z0-9][a-z0-9._-]*, no trailing slash
 * </pre>
 *
 * <p>A line reader, like {@link EgressDeclarationParser} and for its reason. It reads the block form
 * above and {@code claims: []}. Every rule refuses the whole file: {@code version} must be {@code
 * 1}, unknown keys are refused at every level, a key twice is refused, a prefix twice is refused,
 * and the prefixes {@link #RESERVED} (qits-public's own) are refused. What a refusal costs is
 * {@link PublicDeclarations}' decision: the release still deploys, and that version claims nothing.
 */
public final class PublicDeclarationParser {

  static final String VERSION = "1";

  /** qits-public's own prefixes: an application may claim none of them, nor anything below. */
  public static final List<String> RESERVED = List.of("/", "/q", "/.well-known");

  private static final Pattern PREFIX = Pattern.compile("(/[a-z0-9][a-z0-9._-]*)+");

  private static final Set<String> TOP_KEYS = Set.of("version", "claims");

  private PublicDeclarationParser() {}

  /**
   * The prefixes in file order: empty for {@code claims: []}.
   *
   * @param source how the file is named back to a reader, in every refusal
   * @throws SpecException naming the file and, where there is one, the line
   */
  public static List<String> parse(String yaml, String source) {
    String version = null;
    boolean claimsSeen = false;
    boolean inClaims = false;
    Set<String> topSeen = new HashSet<>();
    List<String> prefixes = new ArrayList<>();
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
        throw error(source, lineNumber, "each claim is one `- prefix: /…` line");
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
      for (String reserved : RESERVED) {
        if (overlaps(prefix, reserved) && !reserved.equals("/")) {
          throw error(source, lineNumber, "`" + prefix + "` is reserved for qits-public");
        }
      }
      if (prefixes.contains(prefix)) {
        throw error(source, lineNumber, "`" + prefix + "` is claimed twice");
      }
      prefixes.add(prefix);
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
    return List.copyOf(prefixes);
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
