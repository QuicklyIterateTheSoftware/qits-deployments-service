-- WHO HOLDS A HOST PORT AFTER A TAKE-OVER (qits-3259 T1.3).
--
-- pd_publish_owner: one row per (environment, published port and protocol) that an application
-- took from another with `takes_over_publishes_from:` — written when the taker's deployment went
-- ACTIVE. While a row names a port, any OTHER application's declared publish of it is dropped from
-- its deployments with a WARN, so a later release of the yielding application that still declares
-- the port cannot take it back or fail on it. No row is the normal case: nobody took anything.
--
--   port_key          `<published>/<protocol>`, e.g. `47812/udp`
--   application_name  the application that holds it now
--   yielded_by        the application it was taken from
create table pd_publish_owner (
    id                text primary key,
    environment_id    text not null,
    port_key          varchar(16) not null,
    application_name  varchar(64) not null,
    yielded_by        varchar(64) not null,
    recorded_at       timestamp(6) with time zone not null,
    constraint uq_pd_publish_owner unique (environment_id, port_key)
);
