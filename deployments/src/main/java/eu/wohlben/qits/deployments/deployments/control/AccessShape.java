package eu.wohlben.qits.deployments.deployments.control;

/**
 * How clients reach a service, and what it does for the platform's network — the {@code
 * deployments.yml} keys of the direct-access chain (qits-3256 .. qits-3262). {@link #NONE} is every
 * file without them, and it changes nothing.
 *
 * <ul>
 *   <li>{@code ingress} — {@link Ingress#DIRECT}: qits-dns answers its names with the service's
 *       own VIP (qits-3260). It travels as the swarm label {@code qits.platform.deployments.ingress}
 *       and as {@code DeploymentActive.ingress}. {@link Ingress#UNSET}: the key is absent, and both
 *       are absent too. {@code edge} is refused since the edges are retired (qits-3261).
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
 *   <li>{@code certificateReload} — {@code certificate_reload: memory|restart} (qits-3258), only
 *       beside {@code tls: wildcard}: how the service takes a new public certificate. {@code memory}:
 *       it fetches and swaps it itself, and the deployer never redeploys it for one. {@code restart},
 *       and the key absent ({@link CertificateReload#UNSET}): the deployer redeploys it with the new
 *       certificate.
 *   <li>{@code yieldedPorts} — not a key: the {@code <published>/<protocol>} ports another
 *       application took over from this one ({@code pd_publish_owner}). The deployer fills it in,
 *       and the driver leaves these out of the publishes deployment config states.
 *   <li>{@code heldPorts} — not a key: the {@code <published>/<protocol>} ports {@code
 *       pd_publish_owner} records this application as the holder of: taken over by it, or given
 *       back to it. An update adds such a port the service declares and lacks, and removes such a
 *       port it no longer declares (qits-3259): a plain update never touches published ports.
 *   <li>{@code servedHosts} — not a key: the full host names the service serves, which a {@code
 *       tls: wildcard} service is told as {@code QITS_SERVED_HOSTS} (qits-3258).
 *   <li>{@code publicClaimTable} — not a key: the public claim table of the service's environment,
 *       as JSON, for a {@code public_name} service (qits-3523). It is handed over as {@code
 *       QITS_PUBLIC_CLAIM_TABLE}. Null when there is none to hand: the service keeps the one it has.
 *   <li>{@code takesHostFrom} — {@code takes_host_from: <application>} (qits-3560): this {@code
 *       ingress: direct} service may claim the host that application claims, beside it. qits-dns
 *       answers the first of the two by application name. Label {@code
 *       qits.platform.deployments.takes-host-from}, absent when not stated.
 * </ul>
 */
public record AccessShape(
    Ingress ingress,
    boolean tlsWildcard,
    boolean publicName,
    boolean dnsResolver,
    String takesOverPublishesFrom,
    java.util.Set<String> yieldedPorts,
    CertificateReload certificateReload,
    java.util.Set<String> heldPorts,
    java.util.List<String> servedHosts,
    String publicClaimTable,
    String takesHostFrom) {

  /** A file that names none of the keys. */
  public static final AccessShape NONE = new AccessShape(Ingress.UNSET, false, false, false, null);

  /** The file's keys alone: no port yielded. */
  public AccessShape(
      Ingress ingress,
      boolean tlsWildcard,
      boolean publicName,
      boolean dnsResolver,
      String takesOverPublishesFrom) {
    this(ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, null);
  }

  /** The file's keys and the yielded ports; {@code certificate_reload} at its default. */
  public AccessShape(
      Ingress ingress,
      boolean tlsWildcard,
      boolean publicName,
      boolean dnsResolver,
      String takesOverPublishesFrom,
      java.util.Set<String> yieldedPorts) {
    this(
        ingress,
        tlsWildcard,
        publicName,
        dnsResolver,
        takesOverPublishesFrom,
        yieldedPorts,
        CertificateReload.UNSET,
        null,
        null,
        null,
        null);
  }

  public AccessShape {
    yieldedPorts = yieldedPorts == null ? java.util.Set.of() : java.util.Set.copyOf(yieldedPorts);
    heldPorts = heldPorts == null ? java.util.Set.of() : java.util.Set.copyOf(heldPorts);
    servedHosts = servedHosts == null ? java.util.List.of() : java.util.List.copyOf(servedHosts);
    ingress = ingress == null ? Ingress.UNSET : ingress;
    certificateReload = certificateReload == null ? CertificateReload.UNSET : certificateReload;
    takesOverPublishesFrom =
        takesOverPublishesFrom == null || takesOverPublishesFrom.isBlank()
            ? null
            : takesOverPublishesFrom.strip();
    takesHostFrom = takesHostFrom == null || takesHostFrom.isBlank() ? null : takesHostFrom.strip();
  }

  /** Whether the deployer redeploys this service for a new certificate (qits-3258). */
  public boolean restartsForCertificate() {
    return tlsWildcard && certificateReload == CertificateReload.RESTART;
  }

  /** Whether the service swaps a new certificate itself, so it is never redeployed for one. */
  public boolean reloadsInMemory() {
    return tlsWildcard && certificateReload == CertificateReload.MEMORY;
  }

  /** {@code ingress} as {@code DeploymentActive} carries it: null when unset. */
  public String ingressWire() {
    return ingress.wire();
  }

  /** {@code publicName} as {@code DeploymentActive} carries it: null for false. */
  public Boolean publicNameWire() {
    return publicName ? Boolean.TRUE : null;
  }

  public AccessShape withDnsResolver(boolean value) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, value, takesOverPublishesFrom, yieldedPorts,
        certificateReload, heldPorts, servedHosts, publicClaimTable, takesHostFrom);
  }

  public AccessShape withTakesOverPublishesFrom(String application) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, application, yieldedPorts,
        certificateReload, heldPorts, servedHosts, publicClaimTable, takesHostFrom);
  }

  public AccessShape withYieldedPorts(java.util.Set<String> ports) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, ports,
        certificateReload, heldPorts, servedHosts, publicClaimTable, takesHostFrom);
  }

  public AccessShape withCertificateReload(CertificateReload value) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, yieldedPorts,
        value, heldPorts, servedHosts, publicClaimTable, takesHostFrom);
  }

  public AccessShape withHeldPorts(java.util.Set<String> ports) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, yieldedPorts,
        certificateReload, ports, servedHosts, publicClaimTable, takesHostFrom);
  }

  public AccessShape withServedHosts(java.util.List<String> hosts) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, yieldedPorts,
        certificateReload, heldPorts, hosts, publicClaimTable, takesHostFrom);
  }

  public AccessShape withPublicClaimTable(String table) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, yieldedPorts,
        certificateReload, heldPorts, servedHosts, table, takesHostFrom);
  }

  public AccessShape withTakesHostFrom(String application) {
    return new AccessShape(
        ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom, yieldedPorts,
        certificateReload, heldPorts, servedHosts, publicClaimTable, application);
  }

  /** How a {@code tls: wildcard} service takes a new public certificate (qits-3258). */
  public enum CertificateReload {
    MEMORY("memory"),
    RESTART("restart"),
    /** The key is absent: redeployed for a new certificate, as {@code restart}. */
    UNSET(null);

    private final String wire;

    CertificateReload(String wire) {
      this.wire = wire;
    }

    public String wire() {
      return wire;
    }

    /** The value for a spelling, or null when it is none. */
    public static CertificateReload of(String value) {
      for (CertificateReload candidate : values()) {
        if (candidate == UNSET) {
          continue;
        }
        if (candidate.wire.equals(value == null ? null : value.strip())) {
          return candidate;
        }
      }
      return null;
    }
  }

  /** Who answers a service's names: qits-dns, with the service's own VIP, or nobody. */
  public enum Ingress {
    DIRECT("direct"),
    /** The key is absent: qits-dns answers no name with this service. */
    UNSET(null);

    private final String wire;

    Ingress(String wire) {
      this.wire = wire;
    }

    public String wire() {
      return wire;
    }

    /**
     * The value for a wire or label spelling; null and blank are {@link #UNSET}, anything else but
     * {@code direct} is null. {@code edge} too: the edges are retired (qits-3261).
     */
    public static Ingress of(String value) {
      if (value == null || value.isBlank()) {
        return UNSET;
      }
      return DIRECT.wire.equals(value.strip()) ? DIRECT : null;
    }
  }
}
