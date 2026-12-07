package eu.wohlben.qits.deployments.deployments.dto;

import java.util.List;

/**
 * Whether each edge holds the route table this component sent it (qits-3186): what {@code GET
 * /deployments/api/edge-routes} answers. See {@code EdgeRoutePusher}, which keeps it from every push
 * and every read of what an edge holds.
 *
 * @param healthy true when no target is {@code BEHIND} or {@code REFUSED}
 * @param targets one entry per push target, in push order: {@code private}, {@code overlay}; the
 *     public edge is sent no table (qits-3262)
 */
public record EdgeRouteStatusDto(boolean healthy, List<EdgeTarget> targets) {

  public EdgeRouteStatusDto {
    targets = targets == null ? List.of() : List.copyOf(targets);
  }

  /**
   * One push target.
   *
   * <p>{@code state} is one of these:
   *
   * <ul>
   *   <li>{@code HEALTHY}: the edge holds the stored version, or a newer one, or no table has been
   *       built for it yet.
   *   <li>{@code BEHIND}: the edge holds an older version than the stored one, or none at all.
   *   <li>{@code REFUSED}: the edge refused the stored version, and {@code reason} is its reason.
   *   <li>{@code UNREACHABLE}: the last push or read failed, so it is unknown what the edge holds.
   *   <li>{@code UNKNOWN}: not asked since this process started.
   * </ul>
   *
   * @param target the push target
   * @param table the table it carries: {@code private} for both
   * @param version the stored version of that table, or null when none has been built
   * @param held the version the edge last said it holds, or null when unknown or none
   * @param state the verdict, as listed above
   * @param healthy false only for {@code BEHIND} and {@code REFUSED}
   * @param reason the edge's refusal, or why it could not be reached; null otherwise
   * @param checkedAt when the edge last answered or failed to, ISO-8601; null when never
   */
  public record EdgeTarget(
      String target,
      String table,
      Long version,
      Long held,
      String state,
      boolean healthy,
      String reason,
      String checkedAt) {}
}
