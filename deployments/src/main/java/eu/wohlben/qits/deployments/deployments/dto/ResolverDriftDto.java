package eu.wohlben.qits.deployments.deployments.dto;

import java.util.List;

/**
 * {@code GET /deployments/api/resolver-drift} (qits-3256): which private services resolve through
 * other servers than the ones a deployment would hand them now. Read-only: a container gets its
 * resolvers when it is created or updated, and this report changes nothing.
 *
 * @param checkedAt when the report was made, ISO-8601
 * @param resolverApplications {@code qits.deployments.swarm.private-edge.resolver-applications} as
 *     this process reads it, in order
 * @param wanted the {@code --dns} list a private service gets now (the first found resolver's VIP,
 *     then the upstreams); empty with {@code why} when none can be made
 * @param why why {@code wanted} is empty, else null
 * @param services every private service this component deployed that is not a resolver edge
 */
public record ResolverDriftDto(
    String checkedAt,
    List<String> resolverApplications,
    List<String> wanted,
    String why,
    List<DriftedService> services) {

  public ResolverDriftDto {
    resolverApplications =
        resolverApplications == null ? List.of() : List.copyOf(resolverApplications);
    wanted = wanted == null ? List.of() : List.copyOf(wanted);
    services = services == null ? List.of() : List.copyOf(services);
  }

  /**
   * One service.
   *
   * @param service the swarm service's name
   * @param application its application
   * @param live its {@code --dns} list now; empty when it has none or it could not be read
   * @param verdict {@code match}: nothing to do; {@code rolling}: its next deployment moves the
   *     resolvers by a rolling update; {@code recreate}: its next deployment recreates it, because
   *     docker would sort the list with an upstream first; {@code none}: it has no {@code --dns}
   *     (a resolver such as qits-dns, or a service created while no resolver was found); {@code
   *     unreadable}: the inspect failed; {@code unknown}: no wanted list to compare with
   */
  public record DriftedService(
      String service, String application, List<String> live, String verdict) {

    public DriftedService {
      live = live == null ? List.of() : List.copyOf(live);
    }
  }
}
