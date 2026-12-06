-- THE PATH PREFIXES AN APPLICATION MAY CLAIM ON qits-public, AND THE TABLE THEY MAKE (qits-3262).
--
-- pd_public_declaration: one row per (application, released version) — what the repository's
-- `.config/qits/public.yml` (a variant: `public.<variant>.yml`) said at that version's tag, read
-- beside deployments.yml. V27's pd_egress_declaration, column for column:
--
--   claims   the parsed prefixes as a JSON array, `[]` for a file that claims none or no file at
--            all; NULL exactly when the file was refused
--   refused  why the file was refused; NULL when it parsed. A refusal never fails the deployment.
--   read_at  when it was read; a re-read of the same version replaces it
create table pd_public_declaration (
    id                text primary key,
    application_name  varchar(64) not null,
    version           varchar(64) not null,
    claims            jsonb,
    refused           text,
    read_at           timestamp(6) with time zone not null,
    constraint uq_pd_public_declaration unique (application_name, version)
);

-- pd_public_claim_table: the one claim table in force, one row (`id` = 'public'), V27's
-- pd_egress_grant_table shape. `version` only goes up; `body` is the table exactly as
-- GET /deployments/api/public-claims answers it.
create table pd_public_claim_table (
    id            text primary key,
    version       bigint not null,
    content_hash  text not null,
    body          jsonb not null,
    built_at      timestamp(6) with time zone not null
);
