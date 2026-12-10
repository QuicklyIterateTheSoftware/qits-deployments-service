package eu.wohlben.qits.deployments.deployments.control;

import java.time.Instant;

/**
 * The version rule of the tables this component builds for other services (the egress grant table,
 * the public claim table): a changed table goes one above the stored version, and never below the
 * epoch millis of now. So a table row lost with the database still never answers below what a
 * reader holds.
 */
final class TableVersions {

  private TableVersions() {}

  /** The version a changed table gets. {@code stored} is null when no row exists. */
  static long next(Long stored, Instant now) {
    long floor = Math.max(1, now.toEpochMilli());
    return stored == null ? floor : Math.max(stored + 1, floor);
  }
}
