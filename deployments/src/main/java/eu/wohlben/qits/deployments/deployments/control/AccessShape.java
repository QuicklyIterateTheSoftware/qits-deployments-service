package eu.wohlben.qits.deployments.deployments.control;

/**
 * How clients reach a service, and what it does for the platform's network — the {@code
 * deployments.yml} keys of the direct-access chain (qits-3256 .. qits-3262). {@link #NONE} is every
 * file without them, and it changes nothing.
 *
 * <ul>
 *   <li>{@code ingress} — {@link Ingress#EDGE} (default): the edges route its names. {@link
 *       Ingress#DIRECT}: qits-dns answers its names with the service's own VIP (qits-3260). It
 *       travels as the swarm label {@code qits.platform.deployments.ingress} and as {@code
 *       DeploymentActive.ingress}, both absent when {@code edge}.
 *   <li>{@code tlsWildcard} — {@code tls: wildcard}: the service serves TLS on 443 itself. The
 *       deployer mounts the platform certificate read-only at {@code /run/qits/tls} and sets {@code
 *       QITS_TLS_CERT_FILE} and {@code QITS_TLS_KEY_FILE}. {@code ingress: direct} needs it.
 *   <li>{@code publicName} — {@code public_name: true}: qits-dns writes this service's host as a
 *       public name (qits-public, qits-3262). Label {@code qits.platform.deployments.public-name}
 *       and {@code DeploymentActive.publicName}, both absent when false.
 *   <li>{@code dnsResolver} — {@code dns_resolver: true}: the service IS a resolver (qits-dns,
 *       qits-3256). It is never handed {@code --dns}, and a move of its VIP re-applies the services
 *       that resolve through it.
 *   <li>{@code takesOverPublishesFrom} — {@code takes_over_publishes_from: <application>}: before
 *       this service gets its published ports, that application gives them up (qits-3259).
 *   <li>{@code yieldedPorts} — not a key: the {@code <published>/<protocol>} ports another
 *       application took over from this one ({@code pd_publish_owner}). The deployer fills it in,
 *       and the driver leaves these out of the publishes deployment config states.
 * </ul>
 */
public record AccessShape(
    Ingress ingress,
    boolean tlsWildcard,
    boolean publicName,
    boolean dnsResolver,
    String takesOverPublishesFrom,
    java.util.Set<String> yieldedPorts) {

  /** A file that names none of the keys. */
  public static final AccessShape NONE = new AccessShape(Ingress.EDGE, false, false, false, null);

  /** The file's keys alone: no port yielded. */
  public AccessShape(
      Ingress ingress,
      boolean tlsWildcard,
      boolean publicName,
      boolean dnsResolver,
      String takesOverPublishesFrom) {
    this(ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, null);
  }

  public AccessShape {
    yieldedPorts = yieldedPorts == null ? java.util.Set.of() : java.util.Set.copyOf(yieldedPorts);
    ingress = ingress == null ? Ingress.EDGE : ingress;
    takesOverPublishesFrom =
        takesOverPublishesFrom == null || takesOverPublishesFrom.isBlank()
            ? null
            : takesOverPublishesFrom.strip();
  }

  /** {@code ingress} as {@code DeploymentActive} carries it: null for {@code edge}. */
  public String ingressWire() {
    return ingress == Ingress.EDGE ? null : ingress.wire();
  }

  /** {@code publicName} as {@code DeploymentActive} carries it: null for false. */
  public Boolean publicNameWire() {
    return publicName ? Boolean.TRUE : null;
  }

  public AccessShape withDnsResolver(boolean value) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, value, takesOverPublishesFrom, yieldedPorts);
  }

  public AccessShape withTakesOverPublishesFrom(String application) {
    return new AccessShape(ingress, tlsWildcard, publicName, dnsResolver, application, yieldedPorts);
  }

  public AccessShape withYieldedPorts(java.util.Set<String> ports) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, ports);
  }

  /** Who routes a service's names. */
  public enum Ingress {
    EDGE("edge"),
    DIRECT("direct");

    private final String wire;

    Ingress(String wire) {
      this.wire = wire;
    }

    public String wire() {
      return wire;
    }

    /** The value for a wire or label spelling; null and blank are {@link #EDGE}, unknown is null. */
    public static Ingress of(String value) {
      if (value == null || value.isBlank()) {
        return EDGE;
      }
      for (Ingress candidate : values()) {
        if (candidate.wire.equals(value.strip())) {
          return candidate;
        }
      }
      return null;
    }
  }
}
