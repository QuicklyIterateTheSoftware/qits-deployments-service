package eu.wohlben.qits.deployments.deployments.control;

import java.util.OptionalLong;

/**
 * The seam to the three edges' route-table door (epic qits-2174): {@code PUT /edge-route-table} and
 * {@code GET /edge-route-table}, and the push's dry run {@code POST /edge-route-table/check}
 * (qits-3186), presented with this component's own {@code qits:system} bearer.
 * Its implementation is {@code edgehost/HttpEdgeRouteClient}; the suite installs {@code
 * FakeEdgeRouteClient}.
 *
 * <p>Every call throws {@link EdgeRouteException} when the edge could not be reached or answered
 * anything the door does not promise; {@link EdgeRoutePusher} turns that into one WARN per outage.
 */
public interface EdgeRouteClient {

  /** What the edge made of a pushed table. */
  sealed interface Pushed {}

  /** {@code 204}: stored, it is the edge's table now. */
  record Stored() implements Pushed {}

  /** {@code 200 {"held":v}}: the edge already holds {@code held}, which is not below the push. */
  record Held(long held) implements Pushed {}

  /**
   * {@code 422 {"error":…}}: the edge refused the table whole and kept the one it held — or, to a
   * {@link #check}, would refuse it.
   */
  record Refused(String reason) implements Pushed, Checked {}

  /** What the edge made of a checked table (qits-3186). */
  sealed interface Checked {}

  /** {@code 200}: the edge would accept the table. Nothing was stored. */
  record Accepted() implements Checked {}

  /**
   * Push one table.
   *
   * @param edge the push target, {@code public}, {@code private} or {@code overlay} ({@link
   *     EdgeRouteTables#TARGETS}) — {@code overlay} is sent the private table (qits-2304)
   * @param table the table's JSON, sent verbatim
   */
  Pushed push(String edge, String table);

  /**
   * Ask one target whether it would accept a table, without storing it (qits-3186): {@code POST
   * /edge-route-table/check}, the edge's own rules against its own config.
   *
   * @param edge the push target, as for {@link #push}
   * @param table the table's JSON, sent verbatim
   */
  Checked check(String edge, String table);

  /** The version the target holds, or empty when it holds none yet. */
  OptionalLong held(String edge);
}
