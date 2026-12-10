# qits-deployments-platform-service

The platform component that owns **what runs where**. Both halves of it: the *topology* — which
environments exist, which services are linked into each of them, what shape each service has — and
the *execution* — pulling an image, starting a container, health-gating it, cutting over, and
recording what happened.

It is the merge-back of `qits-cd` and `qits-serviceregistry`, re-partitioned. Both are superseded.

## Why one component

The split looked clean and was not. The executor held the docker socket and, on every green build,
fanned out over **every** environment whose branch matched — cross-environment behaviour, wearing an
environment citizen's label. The registry that owned the topology could act on none of it and was
the passive half. So the two most closely coupled operations on the platform — *register this
service where this build belongs* and *deploy it there* — became an HTTP round trip between two
databases, with a client, a bearer to mint, a stub server in the test suite, and a recorded-FAILED
posture for the case where one half could not reach the other.

None of that was buying isolation. It was paying for a boundary drawn in the wrong place.

One component, one database, one docker socket. Registration writes rows in the same transaction as
everything else; resolution is a repository query with an index behind it. The modules below are a
partition of the **code**, which is where the partition was always useful.

## The three modules

    environments/   the topology domain — environments, services, links, and the rules over them.
                    Owns the datasource and the single Flyway lineage. Knows nothing about
                    containers.
    deployments/    the execution domain — deployment rows, the deploy orchestration, the rollback
                    pins, the resource registry, the strict spec parser, and the three SEAMS it
                    cannot implement itself.
    service/        the adapters — JAX-RS for both domains, the swarm driver, the git-host spec
                    reader, the postgres provisioner, the build-succeeded intake, and the web
                    client.

`deployments` depends on `environments` and never the reverse: execution reads and writes the
topology, the topology knows nothing about execution. Neither domain module carries JAX-RS, an HTTP
client or a process shell-out.

## The model: tiers and derived rows

An **environment is a tier** — today just dev. It is created deliberately, over REST, with the
bundle network's convention filled in (`qits-env-<name>`). It has **no branch**: a tier listened to
`environment/<name>` while a green build was the deploy trigger, and a release names a tag, so
where a version lands is a property of the platform rather than of the thing being deployed.

**One tier is designated the platform environment** (`pd_environment.platform`, true on exactly one
row), and it decides one thing: it is where a release ENTERS the platform.

A **service** has one row for the whole platform, not one per tier, and says where it runs by
carrying a **link** to each environment. There is one kind of service: one instance per linked tier,
on that tier's networks, deployed into the tier the release entered at.

**There used to be a second, and deleting it is the change this model is shaped by.** A `platform`
service was one instance for the whole platform, on every environment's networks, reached under its
BARE name (`qits-ci`, not `dev-qits-ci`) from every tier — and it carried **no links at all**, which
was the mechanism rather than an omission: "present everywhere" was spelled as "linked nowhere in
particular", so an environment created tomorrow picked up qits-platform-idp with nobody editing a
row. It is gone: `deployment_target` is a retired spec key that is read and dropped, the enum and both
columns are deleted, and a service linked nowhere runs nowhere. The nine services that were the plane
are ordinary rows in the designated tier, linked into it by the migration that deleted the plane.

The one thing that cost something is the **address**: a swarm service's name IS its wire alias and
swarm cannot rename one, so the nine were renamed once, by being granted the qualified name as an
extra alias one release before the derivation flipped. Their bare-named predecessors are retired by
hand — `AGENTS.md`, *Retiring the plane's bare-named services*.

**Nothing declares a service.** Rows are **derived**: a green build sends this component to the
repository's `.config/qits/deployments.yml` at that sha, and the service row is created or brought
up to date from what it found there.

```yaml
application: qits-ci                 # optional; what this deploys AS, when it is not the repo's name
deployment_target: environment       # RETIRED; still parsed for old tags, acted on by nobody
available_on_env: false              # default; true = public node (bundle + hub joins)
deploy_branches: environment/prod    # RETIRED; still parsed for old tags, acted on by nobody
health_path: /q/health/ready         # default: <first route>/q/health/ready, else /<name without the qits- prefix>/q/health/ready
health_cmd: pg_isready -U postgres   # instead of health_path; runs inside the container
resources: postgresql:db             # a database of its own, injected as QITS_RESOURCE_DB_*
update_order: start-first            # default | stop-first for anything that cannot overlap itself
publish_mode: host                   # default | ingress for a port swarm's routing mesh holds
exposure: public                     # default | private (qits-private only) | isolated (no network); `both` is refused
cap_add: NET_ADMIN                   # extra capabilities, no CAP_ prefix; NET_ADMIN is the only one granted
sysctls: net.ipv4.ip_forward=0       # kernel parameters as <name>=<value>; only forwarding OFF can be set
image: qits-edge                     # the image pulled, qits/<image>:<version>; default: the application
variants: private                    # main file only: also deploy .config/qits/deployments.<name>.yml
stop_grace_period: 10m               # default 30s; SIGTERM-to-SIGKILL, e.g. 90s, 9m30s, at most 1h
replicas: 2                          # default 1, at most 5; refused beside publishes, publish_mode: host, stop-first
memory: 512m                         # default no limit; the service's --limit-memory, e.g. 96m, 1536m, 1g
image_defaults: QITS_EDGE_ACME_MODE=production   # env the image ships itself; settings rows equal to it retire
inherit_settings: QITS_EDGE_ACME_EMAIL   # variant file only: the main application's settings it gets
routes: /artifacts,/artifacts/api    # optional public path prefixes, ordered
upstream_port: 8080                  # default; target port behind every declared route
navigation: Artifacts:3              # optional label:positive-position for the first route
ingress: direct                      # default edge; direct = qits-dns answers its names with its own VIP; needs tls: wildcard
tls: wildcard                        # the service serves TLS itself: the certificate as swarm secrets
public_name: true                    # qits-public only: qits-dns writes its host as a public name
dns_resolver: true                   # the service IS a resolver (qits-dns): never handed --dns
takes_over_publishes_from: qits-edge-private   # that application gives up these ports first
takes_host_from: qits-artifacts      # direct only: may claim that application's host beside it
certificate_reload: restart          # needs tls: wildcard; memory: the service reloads it itself; absent: as restart
```

**The direct-access keys** (qits-3256 .. qits-3262). Each is absent in every file before them, and
then nothing changes.

- `ingress: edge|direct` travels as the label `qits.platform.deployments.ingress` and as
  `DeploymentActive.ingress`, both absent for `edge`. `direct` without `tls: wildcard` is refused.
- `tls: wildcard` hands the service the public certificate from qits-certificates (below) and
  labels it `qits.platform.deployments.tls=wildcard`. No volume is mounted (qits-3261). An update
  removes, by a rolling `--mount-rm`, the mount of `qits-edge-letsencrypt` at `/run/qits/tls` that
  earlier releases added, unless the repository states a mount there itself. **A service holds
  one generation:** a swarm secret never changes inside a running task, so on each
  `CertificateIssued` with a new serial every `tls: wildcard` service is redeployed (at most once
  per serial in 30 minutes), one with no certificate included.
- **The public certificate** (qits-3258). A `tls: wildcard` service is also handed the wildcard
  certificate from qits-certificates (`qits.deployments.certificates.url`, A1, with the deployer's
  `qits:system` bearer) **as two swarm secrets**, never as variables: `qits-tls-<serial>-crt|key`,
  created from stdin and labelled with the serial, mounted as `/run/secrets/qits-tls.crt|key` with
  `qits.deployments.tls.secret-options` (`uid=0,gid=0,mode=0440`). `QITS_TLS_CERT_FILE` and
  `QITS_TLS_KEY_FILE` then name those files. The service spec carries only the secret names,
  `QITS_RESOURCE_CERTIFICATE_SERIAL` and `QITS_SERVED_HOSTS`. An update swaps the secrets of an
  older serial (`--secret-rm`, `--secret-add`), and after each such deployment the secrets of other
  serials are removed; docker refuses one a service still uses, and it goes on a later pass. An
  update removes any `QITS_RESOURCE_CERTIFICATE_PEM|KEY` variable a service still carries.
  **No certificate fails the deployment** (qits-3261): the fetch runs before anything stops, and a
  failed fetch or secrets that cannot be made end the row FAILED while the running service keeps
  its certificate. Three cases go on instead:
  - **qits-certificates itself** (`qits.deployments.certificates.application`) keeps the
    certificate its live service holds (its `certificate-serial` label and the secrets of that
    serial), else gets none. So a stopped or broken qits-certificates can always be redeployed.
  - **A cold boot**: while no service carries a `certificate-serial` label, a service deploys with
    no certificate, no `QITS_TLS_*` variables and so no TLS. It is redeployed with the first
    certificate issued. If the services cannot be listed, this case does not apply.
  - **A restore** after a failed deployment keeps the certificate the service holds.
- `certificate_reload: restart` (needs `tls: wildcard`) is for a service that cannot reload the
  certificate itself. It is labelled `qits.platform.deployments.certificate-reload=restart`, with
  `certificate-serial` and `served-hosts`. On `CertificateIssued` (not staging) such a service is
  redeployed when the new certificate covers a name it serves that its own did not; on
  `CertificateExpiring` when it holds the expiring serial and a newer one exists. At most one
  redeploy per service and serial in 30 minutes. A `tls: wildcard` service that does not state the
  key holds one generation of the secrets, so it is redeployed on every new serial it does not
  hold. `certificate_reload: memory` (qits-3258) is labelled `certificate-reload=memory` and is
  never redeployed for a certificate: it swaps a new one itself. It is still handed the certificate
  secrets at each of its deployments, to boot from, and a failed fetch still fails the deployment.
- `public_name: true` is the label `qits.platform.deployments.public-name` and
  `DeploymentActive.publicName`.
- `dns_resolver: true`: the service gets no `--dns` and its VIP counts as a resolver, so a move of it
  re-applies the services that resolve through it. Resolver drift on a live service is applied by a
  rolling `--dns-rm`/`--dns-add` update; a recreate only when the order docker sorts the list into
  would not put the resolver first.
- `takes_host_from: <application>` (qits-3560; needs `host`, `ingress: direct`, no `public_name`;
  never for `idp`) is the label `qits.platform.deployments.takes-host-from` and the one way two
  applications of an environment may claim one host. The deployment is not refused when the named
  application claims the same host, also `ingress: direct`, and that holds for a platform label
  (`registry`) too. qits-dns answers the first of the two by application name, and the private route
  table lists the host for that one only. So a successor deploys beside its predecessor and takes
  the name when the predecessor stops declaring it; a rollback of the predecessor takes it back.
  Without the link, or with an edge-served claimant, the clash check refuses as before.
- `takes_over_publishes_from: <application>` (needs `publishes`): after the image is pulled, the
  named application's service drops each of these ports (`--publish-rm`, start-first, 2 s stop grace)
  and its old task is waited for (at most 5 minutes); only then does this service get the ports. Its
  ACTIVE deployment records them in `pd_publish_owner`, and another application's publish of such a
  port is left out of its deployments with a WARN.

  **A take-over that fails changes nothing** (2026-12-07). After the yield the deployer reads the
  yielding service's ports back. If it still publishes a port, or its old task outlives the 5
  minutes, the deployment is refused at once: the taker is not touched and the yielding service is
  put back on its own spec by `docker service rollback` (its ports, update order and stop grace
  with it; a stuck start-first task is ended, the running task stays). If the taker then fails its
  health gate, the take-over is undone the same way — a taker this deployment created is removed
  first, an updated one loses the taken ports — and the taker's last ACTIVE deployment is put back
  without them. So the ACTIVE row is what runs. Where a failed deployment still left its spec on a
  service, the rollback API's "serving now" refusal names the redeploy API, which puts the ACTIVE
  version's spec back.

  The redeploy API (`POST /deployments/api/applications/<tier id>:<application>/redeploy`) moves one
  application: a main application without its variants, a variant by its own id. Its answer names
  the service it deploys (`services`) and, for a main application, the variants it leaves
  (`variantsNotRedeployed`); the audit line says the same. A variant redeployed or rolled back
  alone reads its `inherit_settings:` from its main application, as a release deploy does.

  **The way back** (qits-3259). Every ACTIVE deployment of the taker makes its rows exactly the
  ports it takes over now. A port it no longer takes over — the key is gone, or the port is — is
  given back: the row names the original owner, and the deployer queues a redeploy of that owner at
  its live version. The owner's ACTIVE deployment then deletes the row. So the gateway's standby
  deploy frees 47812 and the edge gets it back with no step by hand. A decommission or retirement
  of the taker gives its ports back too, but queues no redeploy: the owner gets them at its next
  deployment.

  **An owner that is gone gets nothing back** (qits-3261). If the original owner has no deployment
  that stands (QUEUED, STARTING, ACTIVE, SCALED_TO_ZERO or GONE) in that tier — it was retired, or
  never deployed there — the port is not given back. While the taker still publishes it, it stays
  the taker's, with or without the key, and the row stays, so a stray release of the old owner
  cannot take it. When the taker stops publishing it, the row is deleted. The check runs at every
  deployment, so it also repairs rows left by earlier retirements: the gateway may drop
  `takes_over_publishes_from: qits-edge-private` and keep 47812.

- **Published ports follow the spec on every update** (2026-12-07). An update reads the live ports
  and makes them exactly what a create would publish: a live port nothing declares goes, a declared
  one the service lacks comes, a changed target or mode is both. Removals are spelled in docker's
  long form with the port's own mode (`mode=host,published=47812,target=47812,protocol=udp`):
  docker 29 answers 0 to the short `47812:47812/udp` and removes nothing from a host-mode port.
  Ports that cannot be read are left as they are.
- **An undeclared mount of a shared volume goes** (2026-12-07): an update `--mount-rm`s a live
  mount of a shared volume (`qits-edge-private-wireguard`, `qits-edge-letsencrypt`, the `qits_shared_*`
  caches) that the application does not own and nothing states any more. Any other undeclared mount
  stays: it may be the application's own data.

**A stop-first update deploys by digest** (qits-3259). After the warm-up pull, the image's local
registry digest is read and the service is deployed as `<repo>:<tag>@sha256:…`, so swarm starts the
new task from the local image instead of pulling the tag again after the old task is gone.

`application:` is what this repository **deploys as**, and it is the one key that changes an
identity rather than a behaviour. Absent — every file today — the application name is the
repository's name and nothing is different. Present, that string is the application name everywhere:
the swarm service and its wire alias, the container name, the image `qits/<application>:<sha>`, the
provisioned database, the derived host label, the catalogue key, the extras family and every
`Deployment*` event. It exists so a repository can be **renamed** without moving anything that runs —
`qits-ci` becomes the repository `qits-ci-service`, writes `application: qits-ci`, and the platform
does not notice. **An application is bound to the repository that released it** (qits-3259,
`ApplicationBindings`): the repository of its newest deployment request that went live. A main or
variant file from another repository that names it is refused, and its rows are recorded FAILED; a
refused release does not take the name over. A decommission frees the name. Changing the key on a
live application is a decommission and a new application, not a rename.

**Guarded shared volumes check the repository too.** `qits-edge-private-wireguard` (the tunnel key)
may be mounted, read-only, only by `qits-gateway` released from `qits/qits-gateway-service`, and by
variants of `qits-edge` released from `qits/qits-edge-service`. A read-write mount of
`qits-edge-letsencrypt` needs a variant of `qits-edge` from `qits/qits-edge-service`. Its read-only
mount stays open to any application.

`replicas:` is how many tasks the service runs (qits-2523): a whole number from 1 to 5, and 1 when
the file says nothing, so every file today deploys exactly as before. The create declares it and every
deployment restates it, so the operator's scale door (`POST …/scale`, still `0|1`) holds only until
the next deployment, which puts the declared count back. More than one task is **refused** beside
`publishes:` and an explicit `publish_mode: host` (a host port has one binder per node) and beside
`update_order: stop-first` (an application that cannot run beside itself cannot run twice) — the
three reasons the default is one. A service of more than one task is rolled one task at a time,
start-first (`--update-parallelism 1`), so the others keep serving; a one-task service carries no
parallelism flag and its argv is unchanged. A first deployment, and an update of a service a move
had stopped, converge once that many tasks run, not one.

`memory:` is the service's memory limit (qits-2986): `--limit-memory` on the create and on every
update, so a changed value rolls out with the next deployment. A whole number with an optional unit
`b`, `k`, `m` or `g` in either case (`96m`, `512m`, `1536m`, `1g`), at least docker's floor of 6m;
fractions and other units are refused. The native images size their maximum heap from the cgroup
limit they find (SubstrateVM: 80% of it), so this one line bounds heap and resident memory together.
Absent is no limit, exactly as before. A limit the file stops declaring stays on the live service
until a hand `docker service update --limit-memory 0` or a recreate. A variant file sizes its own
application and does not inherit the main file's value.

`exposure:` is which networks the service joins and which edge routes it (qits-1976). `public` —
the default, and every file today — joins `qits-net` exactly as before; `private` joins only the
encrypted `qits-private` overlay (`network create -d overlay --attachable --opt encrypted --subnet
10.231.0.0/20 --label qits.platform.deployments.network=private qits-private`, made by the deployer
the first time a service needs it), which only the private edge over the tunnel reaches. `both`,
which joined the two, is refused by the parser (qits-2174; qits-2819 re-admitted it while
qits-2737 moved the public services private, and qits-2837 refused it again) — see *Placement*. The wire alias is set
on the one network. `DeploymentActive.exposure` carries the class, and a frame without it reads as
`public`. A live service whose networks lack its placement is removed and created again, once —
never the deployer itself — and with no `exposure` declared a service on `qits-net` compares equal
and is updated in place as always.

`exposure: isolated` (qits-3523) joins **no** overlay network: the service is reached only on its
published port and reaches nothing in the platform. It takes no `routes`, `aliases`, `resources`,
`ingress: direct` or `dns_resolver`, and it gets no `--dns`, no placement label and no idp client
or database. A `tls: wildcard` certificate still arrives as swarm secrets, which need no network.
`host:` without `routes:` is allowed with `public_name: true`: qits-dns writes the public name, and
`DeploymentActive` carries the host, `publicName: true`, `exposure: isolated` and no endpoints. A
live service that moves to `isolated` is not recreated: its update, under its own update order,
removes every network it is on with `--network-rm` and its placement label with `--label-rm`.
The split check reports an isolated service attached to any network as misplaced under `none`.
`publish_mode: ingress` stays open to any service, as before: qits-edge, a public service, uses it.

The `public_name` service (qits-public) can fetch nothing, so the deployer hands it what it needs
(qits-3523). `QITS_PUBLIC_CLAIM_TABLE` is the `GET /deployments/api/public-claims` body with only
the service's own environment's rows: qits-public refuses an overlap between two applications even
across environments. It is one of the deployer's own variables, so a deployment that cannot build
the table keeps the one the service holds. The labels `qits.platform.deployments.public-claims`
(digest of the claims and refusals) and `qits.platform.deployments.trust-anchors` (digest of the
bundle) say what it was handed. Every `qits.deployments.public-name-rollout.interval` (default
`PT1M`), `PublicNameRollout` compares them with the table in force and the bundle held, and queues
a redeploy of the live version when either differs, at most once per change in 30 minutes.

`image:`, `cap_add:` and `variants:` deploy **one image as a second application** (qits-1976).
`image:` names the image pulled (`qits/<image>:<version>`) and defaults to the application name, so
every file today pulls what it always pulled. `cap_add:` grants Linux capabilities without the `CAP_`
prefix, out of a closed list that is `NET_ADMIN` alone; it reaches `--cap-add` on the create and the
update (idempotent), and a cap no longer declared is logged, never dropped. qits-public uses it
(qits-3523) to lock its own egress at start. The deployer never sets `--user`: every service runs
as its image's `USER`. `sysctls:` sets kernel parameters in the container's network namespace, comma-separated
`<name>=<value>` pairs out of a closed list that only turns forwarding off —
`net.ipv4.ip_forward=0`, `net.ipv4.conf.all.forwarding=0`, `net.ipv6.conf.all.forwarding=0` — because
a container reads the host's `ip_forward=1` with `/proc/sys` read-only, and a userspace WireGuard
device in it would otherwise have the kernel route tunnel peers around the edge. It reaches
`--sysctl` on the create and `--sysctl-add` on the update (idempotent); a pair no longer declared is
left on the live service, neither removed nor inspected for (`--sysctl-rm` by hand, or a recreate).
`variants:` — in the main
`deployments.yml` only — names further files at the same tag, `.config/qits/deployments.<name>.yml`
(`^[a-z][a-z0-9-]{0,30}$`), each deployed as an application of its own from the same release, version,
commit and cause, into the same places as the main application (a new variant is registered beside
it exactly as a first release registers an application). A variant file must declare an
`application:` distinct from the main one, may declare neither `variants:` nor `renamed_from:`, and
its `image:` defaults to the MAIN file's. A broken or missing variant file records its own failure
and never stops the main deployment. `DeploymentActive.variant` and `DeploymentFailed.variant` are
null for the main deployment and the variant's name otherwise. qits-edge's private edge is the first:

```yaml
# .config/qits/deployments.yml of qits-edge, beside its existing keys
variants: private

# .config/qits/deployments.private.yml
application: qits-edge-private
image: qits-edge
exposure: private
cap_add: NET_ADMIN
sysctls: net.ipv4.ip_forward=0, net.ipv4.conf.all.forwarding=0, net.ipv6.conf.all.forwarding=0
publish_mode: host
publishes: 51820:51820/udp
volumes: private:wireguard:/work/.wireguard, shared:qits-edge-letsencrypt:/work/.letsencrypt:ro
health_cmd: curl -fsS http://localhost:80/q/health/ready || exit 1
resources: postgresql:edge:qits_edge_private, postgresql:eventstream:qits_edge_private_eventstream, idp:client
```

`shared:qits-edge-letsencrypt` is the public edge's own certificate volume, in the shared vocabulary
and **owned by `qits-edge`**: every other holder mounts it `:ro`, and only a variant file of its
owner may mount it read-write (qits-2784). The private edge does, because once qits-egress is
private only it can reach the Hetzner route to renew; each edge orders only while egress' alias
resolves on its own network, and the order is held under a lease file on the volume itself. A main
file — qits-edge's included — and a variant of any other application are refused a read-write
mount.

`inherit_settings:` (qits-2784, variant files only) names settings of the **main application** the
variant's container gets, for the same environment: `inherit_settings: QITS_EDGE_DNS_NODE_ADDRESS,
QITS_EDGE_ACME_EMAIL`. A variant has no settings of its own (owner ruling), so the value keeps one
home and the variant declares that it reads it. Keys are setting keys, none twice, none the deployer
writes itself; a main file is refused the key, and a named key the main application holds no setting
for refuses the variant's deployment, naming it. Retiring a variant is removing it from `variants:` and retiring its application through
`POST /applications/{id}/retire`; nothing infers it from the file's absence.

`image_defaults:` says which environment variables the **image already ships as its own defaults**
(qits-2009), so the settings rows that merely restate them can be retired by the platform rather than
deleted by hand (an admin must not, by owner ruling of 2026-11-10). It is comma-separated
`KEY=value` pairs: the key is a setting key (`[A-Z_][A-Z0-9_]*`, the settings door's own check), the
value is everything after the first `=`, trimmed, and an empty value, a missing `=`, a repeated key, a
malformed key or a key the deployer writes itself (`QITS_ENVIRONMENT`, `QITS_APPLICATION`,
`QITS_VARIANT`, `QITS_DOMAIN`, the four telemetry variables, anything under `QITS_RESOURCE_`) fails
the deployment like any other bad line. A value cannot contain a comma, nor a `#` after whitespace (a
comment). **The rule is exact**: a setting whose stored value **equals** the declared value
(`String.equals`; a secret row by its clear value) is no longer stated by that deployment, so its own
update `--env-rm`s the variable from the running service, which gets the same value from the image.
Once the deployment is `ACTIVE`, those `pd_setting` rows are deleted and their keys recorded on the
deployment (`retiredSettings` in `GET /deployments`). A row holding any other value —
`QITS_EDGE_ACME_MODE=staging` — is an override: stated as ever, and kept. A `FAILED`, `ROLLED_BACK` or
unconverged deployment retires nothing — swarm restores the previous spec, variables included — and
the next deployment tries again. Nothing is redeployed for it. **Declare a
pair only in a release whose image already ships that default, or a later one** — the retirement is
what makes every later rollback target in the tier this version or newer, and so an image carrying
the default. A variant file may declare it too, against its own application's rows.

`deploy_branches` is **retired**: parsed, validated and acted on by nobody. Where a release lands is
the environment rows' answer — the designated platform environment — and never the file's. The
tolerance stays because a spec is fetched at the RELEASED tag, so a redeploy of an older version
still presents a file carrying the key, and an unknown key fails a deployment.

`routes:` is the service-owned public surface: comma-separated, unique absolute lowercase path
prefixes. `upstream_port:` is shared by those prefixes and defaults to `8080`. `navigation:` is
optional, splits on its final colon into a visible label and a positive position, and belongs to
the first declared route. After cutover, `DeploymentActive` publishes the complete resolved list:
each route carries its path, the deployment's runtime wire alias, port, and (for the first route)
navigation metadata. Consumers replace their projection from that snapshot; an empty list removes
the application's previous routes and navigation entry. A declaration without `routes:` remains
valid and publishes an empty list, which is the compatibility posture for every existing service.

`health_cmd` and `health_path` are **alternatives, and a file setting both fails**. The path names a
URL a `curl` inside the container fetches; the command replaces that mechanism whole. It is for the
deployable images — a plain postgres, the first of them — which have neither curl nor anything on
8080 and so can pass no path-shaped gate. The value reaches `--health-cmd` verbatim, one argv
element, run by the container's own `/bin/sh -c`: spaces and `||` need no quoting. It gets no
charset allowlist, because it grants the repository nothing it does not already have over its own
container — only a length cap and one line.

`resources:` is what a repository asks to have **provisioned before its container starts**. The
grammar is flat, because this file has no YAML sequences: `postgresql:<name>[:<database>]` for a
role and database of the repository's own, or the reserved `idp:client` for a qits-idp service
client — comma-separated, one or more of either. Omit a postgres database and it defaults to
`qits_` plus the application name without its `qits-` prefix. Before the cutover, this component
idempotently creates the login role and the database on its tier's postgres and then starts the
container with

```
QITS_RESOURCE_<NAME>_URL       jdbc:postgresql://<tier>-qits-oci-postgresql:5432/<database>
QITS_RESOURCE_<NAME>_USERNAME  <database>        # the role IS the database, one login per database
QITS_RESOURCE_<NAME>_PASSWORD  generated here, stored in pd_resource, never in a file
```

`idp:client` asks qits-idp for a service client instead — created or rotated, never handed a
caller-supplied secret, under the fixed resource name `idp` (reserved: a repository cannot use it
for a postgres resource of its own, since there is one idp per platform and nothing to name). It
starts the container with the same generic shape, three variables instead:

```
QITS_RESOURCE_IDP_URL            http://<env>-qits-idp:8080/idp             # derived, like the postgres host
QITS_RESOURCE_IDP_CLIENT_ID      this deployment's own wire alias (PdNetworks.alias)
QITS_RESOURCE_IDP_CLIENT_SECRET  issued by qits-idp, stored in pd_resource, never in a file
```

The contract is **generic on purpose**: an application maps those variables in its own shipped
config defaults, so this component names no framework and no datasource key for either resource
type. Both are idempotent because they run on every deployment — a redeployment changes nothing, a
reset postgres volume brings the role back with the recorded password, a reset registry rotates a
password or a secret nothing knew any more, and an idp client nobody remembers is recreated rather
than left broken. **Never a `DROP`, and never a rotate of qits-deployments' own idp client** — this
component is adopter #1 of the postgres resource (its own store is a database provisioned this
way), and it deliberately does not adopt `idp:client` for itself yet (rotating itself mid-deployment
would wedge the platform with nobody left to redeploy it).

A repository with **no file** gets every default and behaves exactly as it did before the file
existed. A file that cannot be read or parsed **fails the deployment** with the cause on the row —
never a guess, because a guessed topology is a container on the wrong networks under the wrong name.

## The deployment flow

    green build ──┬─▶ BuildSuccessful on qits-events ─▶ the durable subscriber (the ordinary door)
                  └─▶ POST /deployments/api/events/build-succeeded (manual / bootstrap)
                        (runId, repoId, [projectId, repoName], branch, commitSha)
                          │
                          ▼   the application name is settled here: repoName, or repoId when the
                          │   announcement carried none (which is what the id was before the
                          │   githost's key became an opaque UUID)
                          │
                          ▼   one single-threaded worker; the intake returns 202 immediately
                    read the spec at that sha  ─────────────▶  git host (the ONE outbound call)
                          │                                    /git/<projectId>/<repoName>/blob/…
                          │                                    or /git/<repoId>/blob/… with no pair
                          │
                    register: upsert the service row, link it into the designated entry tier
                          │
                          ▼   one recorded deployment per place it addresses
                    pull ▶ stop the predecessor ▶ run ▶ join networks ▶ health gate ▶ cut over
                          │
                          ▼   back onto qits-events, at each of the four points
                    DeploymentQueued ▶ DeploymentStarted ▶ DeploymentActive | DeploymentFailed

**It announces as well as listens.** Each of the four points publishes an event naming the
deployment, the application, the tier, the commit and the run — and carrying, as its parent, the
`BuildSuccessful` that caused it. So a push, the build it triggered and the container it ended up
in are one walk through the event log rather than three lookups. The vocabulary is the
`qits-platform-deployments-events` jar; a consumer takes that and needs no part of this component.
Nothing is announced twice: an outcome the observer corrects later stays a row.

**Two doors, one flow.** Both announcements meet at the same seam, and nothing below it can tell
them apart. The bus is the ordinary one — the publisher retries it, qits-events' log replays it
after a cutover, and the eventstream library delivers it exactly once whichever channel it came on;
the POST is the manual one, and the only one that works before qits-events exists. Because a
replayed event can be *older* than one already deployed, the subscriber deploys only if the build is
still the newest for its `(repoId, branch)` and logs the skip otherwise. The POST is deliberately
not guarded that way: posting a commit is choosing it.

**A release can wait for a person (qits-2268).** A release request flagged "hold deploy" reaches
both doors as `deployHold: true` beside `releaseRequestQualifiedId`; its deployment request is then
held at the quality gate — `UNMET`, `held for manual approval on <id>`, `gateSettledAt` null, no
deployment — until `POST /deployments/api/deployment-requests/{id}/approve` (the operators' roles and
`qits:agent`) queues it. An absent key is "not held", forever, and a version already approved in a
tier is not held there again.

**A held deploy is on the board (qits-2803).** For each held request that is still the newest release of
its application, qits-deployments files an OPEN issue at qits-projects as `qits:system`. The issue names
the application, version, tier, release request, who held it, why (the hold's `--reason`, quoted, or
"no reason was given"; qits-2806) and the approve command, and is related to the request's work item. The issue resolves with a one-line reason once the request is approved,
declined or superseded by a newer release.

**The application is named after the repository's NAME.** The git host's repository key is an opaque
storage UUID; the public identity is `(projectId, repoName)`, and the name is what the image tag
`qits/<name>:<sha>`, the wire alias, the container name, the provisioned database and the rollback
pins are all derived from — because every pipeline pushes that literal tag. An announcement with no
name pair falls back to the repository id, which is exactly what the id was before the split.

**The cutover invariant.** A replace is an update of the service the predecessor already is, so
there is no second copy to arbitrate between and no predecessor to hunt for: the name IS the
address. A successor that never goes healthy is reverted by the orchestrator itself
(`--update-failure-action rollback`), which leaves the previous deployment `ACTIVE` and serving —
and under `start-first` it never stopped serving at all. `update_order: stop-first` is the opt-out
for an application that cannot be two processes at once: one binder per published port, one process
per single-writer store. The pull happens first, so replacing the OCI registry's own application
does not depend on it being up mid-cutover.

**A pull that fails with an error is tried again** (qits-3261). A daemon's transient error — a
containerd snapshot race, a registry that is being redeployed — used to fail a deployment within
seconds. Now a pull that answers `ERROR` is tried again after each wait in
`qits.deployments.pull-retry-delays` (`QITS_PLATFORM_DEPLOYMENTS_PULL_RETRY_DELAYS`, default
`5s,15s,40s`: four attempts in about a minute), with one WARN per retry naming the error. A missing
image and a refused credential are answers and are not retried. Nothing has stopped yet when this
happens. A deployment that still fails is `FAILED`, and its detail starts with the error line
`docker pull` printed, not its first progress line; the whole output follows.

**A version whose deployment failed runs again through its release request**: `qits release-request
rerun <request> DEPLOY` (qits-projects, while the request is `RELEASED`) posts the same version to
`POST /deployments/api/events/software-released`, which queues it again with no newest-only guard.
Approve (only for a held request) and rollback (only to a version that served) do not apply.

`publish_mode: ingress` is how a published port stops being a reason to say `stop-first`: the port
is held by swarm's routing mesh rather than by the task, so the successor can bind nothing and
still be reachable while the predecessor serves. The default is `host`, which is the per-node bind
every publishing service has today. The two keys stay independent — this component never derives
one from the other — and the mode is part of a service's shape, so changing it takes a `service rm`
and a redeploy rather than a deployment.

A failed deployment — image missing, the daemon refused, the update never converged — leaves the
world as it was and says why on the row.

**A status is written by the deployment that earned it, and then observed.** Every thirty seconds
(`qits.deployments.observe-interval-seconds`, `0` to switch it off) the **latest** row of
each (application, tier) is read back against the container it names, on the same worker the
deployments run on. A row that says `FAILED` about a container that is running and healthy becomes
`ACTIVE` — with the original failure text kept under the recovery stamp — and a row that says
`ACTIVE` about a container that is absent or terminally exited on **two consecutive** passes becomes
`FAILED`. Restarting and running-but-unhealthy are neither: they are the health gate's own patience,
and a container coming back from the postgres-alias boot race must not be declared dead on the way.
Rows that are not the latest for their place are history and stay untouched, as do `QUEUED`,
`STARTING` and `DECOMMISSIONED`. **The observation writes rows only** — it starts, stops and removes
nothing.

It exists because a status used to be final: one deployment cut its own postgres over, went healthy,
lost every connection it held mid-bookkeeping, and left a row saying `FAILED` beside a container that
served for hours. The connections are retried now; the row needed reading back too.

## Networks are hub and spoke, and docker is the bookkeeping

- an environment application runs on `qits-env-<env>-<app>` — only its own containers are there;
- a **public node** (`available_on_env: true`, today just qits-gateway) additionally joins its
  environment's bundle network and *every* per-application network of that environment. That is the
  hub: cross-application traffic is meant to flow app → gateway → target app;
- there is no **platform** service any more: the plane, and the `qits-platform` overlay its
  services ran on, are gone — the deployer removes a leftover `qits-platform` once nothing is attached
  to it (see *Placement*);
- `qits.deployments.legacy-network` (default `qits-net`) is the transition membership
  every container also joins, while the platform still holds direct cross-application URLs. **Emptying it is the
  enforcement flip** — a later phase, after the last direct URL has moved to a gateway route.

**The wire alias — the address peers dial — is `<env>-<app>`, for every application there is.** The
qualifier is what lets two tiers hold one application's address on the legacy network, which they all
share, without either resolving as the other. It had a second spelling, the bare `<app>` of a platform
service, and that went with the plane. Container names follow the same shape:
`qits-pd-<env>-<app>-<id8>`.

**Under swarm that model collapses to ONE overlay**, and deliberately: every `--network-add`
recreates the task, so a membership joined after the fact would turn one deployment into a restart
storm. A service declares its whole membership when it is created — the flat attachable overlay —
and the per-application networks the state machine still computes are dropped, out loud.
`qits-platform` was a second overlay and went with the plane's services that ran on it. **No
membership is ever stored in the database.** It is written as labels under one namespace —
`qits.platform.deployments.` + `environment`, `application`, `deployment`, `available-on-env`,
`app-name`; networks carry `qits.platform.deployments.network=bundle|application` — and read back with
`--filter label=`. One record of the truth, and it is the runtime's. Containers carrying an earlier
spelling (`qits.cd.*`, `qits.pd.*`) count as unlabelled: adoptable, never protected.

## Placement

**A service sits on exactly one network** (qits-2174): `qits-net` when it is `public`, `qits-private`
when it is `private` (`qits.deployments.swarm.flat-network` / `private-network`). A service on both
would be a bridge between them, so:

- the parser refuses `exposure: both` — `` `both` would put one service on qits-net and qits-private
  at once; a service is public or private (qits-2174) ``;
- the driver refuses, before any create or update, an argv that would attach both networks — the
  deployment is `REFUSED` with `<svc> would sit on qits-net and qits-private at once; refused
  (qits-2174)`;
- drift reads **every** network a live service is attached to except swarm's `ingress`. A missing
  placement network is the remove-and-create it always was; the placement network present with
  others besides is a rolling `service update --network-rm <extra>` under the service's own
  `update_order` (WARN `<svc> leaves <extra>: a service sits on <placement> alone`), so a start-first
  service leaves with no outage. A live service on both networks is drift, never adopted as an
  exposure;
- the leftover `qits-platform` overlay is removed (`docker network rm qits-platform`, INFO `removed
  the leftover qits-platform overlay`) at startup and on each observation pass once `docker network
  inspect qits-platform --format '{{len .Containers}}'` answers 0. No other network is ever removed
  this way.

**Every container joins exactly one network, except a database move's transient container, which
joins both postgres networks for the duration of the move** (qits-2808, the owner's ruling of
2026-11-28). An `exposure:` change moves the application's postgres claim between `qits-oci-postgresql`
and `qits-oci-postgresql-private` (qits-2175). That move is STREAMED by default: one short-lived
container (`qits-dbmove-stream-<hex>`, created on the source's network, connected to the target's,
then started, removed when it ends) runs `pg_dump -Fc | pg_restore`, with no volume and no dump on
disk, so the space check counts one copy — `space-factor` × size in the target's data directory,
plus `space-reserve`. Per-table counts are still compared before the switch, and a failed dump, a
failed restore or a broken pipe aborts the move: the target dropped, the source re-opened, the
service scaled back up. `qits.deployments.database-move.stream=false`
(`QITS_PLATFORM_DEPLOYMENTS_DATABASE_MOVE_STREAM`) falls back to the older volume copy: two
containers, one per network, sharing the volume `qits-dbmove-<id>`, and two copies counted. Two
names on the same server stay a rename in place. No service, and no other container, ever joins
both networks.

**The placement is written on the service as labels**, beside the bookkeeping ones and on the
SERVICE only (`--label` on create, `--label-add` on update, never `--container-label`), so writing
one never restarts a task. They are the one source the route tables and the network check read:

| label | value |
|---|---|
| `qits.platform.deployments.exposure` | `public` or `private` |
| `qits.platform.deployments.placement` | the one network: `qits-net` or `qits-private` |
| `qits.platform.deployments.hosts` | the browser host labels, comma-joined; empty when routeless |
| `qits.platform.deployments.routes` | the path prefixes, comma-joined, primary first |
| `qits.platform.deployments.upstream-port` | `upstream_port` (default 8080) |
| `qits.platform.deployments.api-docs` | the `api-docs` path, or absent |
| `qits.platform.deployments.navigation` | `navigation-entries` verbatim, or absent |

An update `--label-rm`s an optional label the spec no longer states. At startup the deployer
backfills every service carrying `qits.platform.deployments.app-name` and no exposure label with one
label-only `service update --label-add …` — routing values from the service's newest `ACTIVE` row,
exposure and placement from the network it is on — and logs `labelled <svc>: exposure=<x>
placement=<net>`; a service with no such row (postgres, an adopted one) gets exposure and placement
only, and one on both networks is left for its next deployment. The deployer labels itself in its
self-update the same way, and keeps qits-2119's network move: one update carrying `--network-add
qits-private` and `--network-rm qits-net`, never two with a bridged state between them.

## Split check

**The split is checked continuously, as the runtime shows it** (qits-2174, task
qits-2215; `deployments/control/SplitCheck`). On the observation pass at most every
`qits.deployments.split-check.every` (`10m`), and once after each deploy of `qits-edge` or one of
its variants reaches healthy:

- **Networks** (`NetworkCheck`): every labelled service's attached networks (all but `ingress`,
  read like the drift check), off the same `service ls` the route tables were just built from.
  `bridged` is a service on both `qits-net` and `qits-private`; `misplaced` is one whose attached
  networks are not exactly its `qits.platform.deployments.placement` label. Nothing is exempt. One
  ERROR per finding: `network bridge: <svc> on [<nets>]`, `network misplaced: <svc> labelled <net>
  but on [<nets>]`.
- **No public-edge probe** (qits-3262 T8). The check used to ask the public edge at
  `node.<domain>` for every private application. The public edge is stripped, so that probe is
  gone and a missing public edge is never a fault. `privateApps` stays in the answer, always empty.

**`GET /deployments/api/split-check`** answers the last result and never runs a check — `503` before
the first one; roles `qits:admin`, `qits:admin-agent`, `qits:desk-admin`, `qits:desk`, `qits:agent`:

```json
{"checkedAt":"…","ok":true,"bridged":[],"misplaced":[],
 "privateApps":[{"application":"qits-stt","host":"stt","status":404,"error":null}]}
```

`ok` is true when nothing is bridged or misplaced and every private app answered 404 or 421. A pass
whose label read failed checks nothing and keeps the last result.

**A failing resolver release is rolled back.** A resolver (`qits-dns`) that does not start would
leave every private service with a dead first resolver, so it must not stay:

- **Update path** — swarm reverts it (`--update-failure-action rollback`, as for every service); for
  every application in `qits.deployments.swarm.private-edge.resolver-applications` `--update-monitor`
  is never below its `--health-start-period`, so the verdict lands inside the monitor. The row is
  `ROLLED_BACK`.
- **Recreate path** — drift in networks, resolvers or exposure removes the service and creates it,
  leaving swarm nothing to revert to. When that recreate does not converge healthy within the
  convergence timeout, the deployer re-applies the place's last `ACTIVE` deployment over it — the
  qits-2249 restore (`restoreLastActive`): that row's image under the failed spec's shape — marks the
  new deployment `FAILED` and logs ERROR `qits-dns <new> failed its health check; rolled back to
  <prev>`. The previous row stays `ACTIVE`. Every other application, the edge variants included
  since qits-3261, keeps the plain `FAILED`.

## Route tables and the resolver preference

**Two tables are built and stored, and nothing is pushed** (`EdgeRouteTables`, qits-3261). A table
is a `pd_edge_route_table` row (`public`, `private`), rebuilt from the services' labels after every
apply, retirement, teardown and restore and on each observation pass, and answered by `GET
/deployments/api/edge-routes/{edge}`. The private edge reads its table there at its own start. The
deployer no longer pushes a table to `qits-edge-private` or `qits-edge-overlay`, no longer asks them
about a table before an apply, and no longer reports what they hold (`GET
/deployments/api/edge-routes` is gone). While the variants still run, their table is the one they
read at their last start. `qits-edge` and every `qits-edge-<variant>` are edges by name: never handed
resolvers, never in a table, and a deploy of one runs the split check.

**A private service still on `ingress: edge` deploys, and says so.** A `private` service with
routes and no `ingress: direct` goes `ACTIVE` as before, and its routes land in the stored private
table. No edge is told: the private edge serves them only after its next start, and once it is
retired nothing serves them, while qits-dns still points the name at the edge (target `edge`). Each
such deployment logs one WARN naming the service, `ingress: edge` and qits-3261. The fix is
`ingress: direct` with `tls: wildcard` in the repository's own file.

**A deployment that claims another application's host fails before its apply** (qits-3261, the
check qits-edge made for qits-3186, now decided here). After the pull and before any move stops
anything, `EdgeRouteTables.clash` reads every host claim from a fresh label read with this
service's labels substituted (a renamed predecessor left out) and refuses when this deployment adds
one of:

- an `(environment, host)` claimed by two applications, across both tables, since qits-dns serves
  every host (`[the <env> host `<h>` is claimed by both <a> and <b>; nothing was changed]`);
- a host equal to an environment name, which would hide that environment's door;
- a platform name (`registry`, `idp`) claimed by anything but its own application.

A host claim is one per `(environment, application)`, routed or not: a `public_name` host with no
routes (qits-public, qits-3523) is in no table, but qits-dns answers it, so it counts. A variant is
an application of its own name and is held to the same rule. A path is unique within
its application only (qits-3133), which the spec parser checks. A problem already there without
this deployment is a WARN, not a refusal; the edges are never refused; and a runtime whose labels
cannot be read is not checked.

**Whose VIP a private service asks first is a preference list** (qits-2117, qits-2304). A
`private` service is created with `--dns <vip> --dns <upstream>...`: the VIP on `qits-private` of the
first application in `qits.deployments.swarm.private-edge.resolver-applications`
(`qits-dns` alone since qits-3261) that has exactly one swarm service with one, then this
process's own upstreams — or, when its resolv.conf names none besides the VIP, the upstreams
derived from a running resolver edge's own `/etc/resolv.conf` (read with `docker cp`; no edge is
handed `--dns`, so it holds what the daemon gives a container), cached for a minute per VIP. All or
nothing, as before — except that a VIP with no upstream from either now REFUSES a private create or
recreate, leaving the live service untouched (qits-2586).

The deployer's own resolvers change by `service update`, never by a recreate, and docker's CLI
applies `--dns-add`, then `--dns-rm` (a removal wins), then sorts the list. So its self-update
states only the difference: `--dns-rm` for a live server that is not wanted, `--dns-add` for a
wanted one that is not live, nothing when the sets match. Naming a shared upstream on both sides is
what once left it with the VIP alone (qits-2586). The edge's task is found by
`com.docker.swarm.service.name`, because `service ls -q` prints a truncated id while the task label
holds the full one. When no upstream can be found, one WARN names each resolver edge with the
reason it gave nothing: `gets no private-edge resolver: …; resolver edges: [<edge>: <why>, …]`.

- **No fallback.** An application with *no* swarm service is skipped. **Any other failure stops the
  walk with no VIP** — an inspect that does not answer, two services, no VIP on the network — rather
  than falling through. No VIP means no drift and a create with no `--dns` and one WARN, the
  qits-2117 fail-safe.
- **The move.** Before applying a resolver the deployer notes the resolver VIP (none counts), and
  when that resolver converges with a different one it re-applies every service this process
  deployed since it started. The deployer itself is never recreated: its self-update `--dns-rm`s
  only the live servers not wanted and `--dns-add`s only the wanted ones not live (docker applies
  the additions, then the removals, then sorts), and WARNs when the VIP is not first afterwards.
- **Every application in the list is a resolver:** never handed these resolvers, its VIP move
  re-applies the services behind it, its `--update-monitor` is floored at its start period, and its
  failed recreate is rolled back.
- **A changed list moves nothing at once.** The setting is read when the deployer starts, so a
  change takes effect with the deployer's own next deployment, and the deployer's own `--dns` with
  the self-update after that. A running service keeps the `--dns` it has until its own next
  deployment: a rolling `--dns-rm`/`--dns-add` when docker's sort keeps the VIP first, else a
  recreate. A resolver's own deployment that moves the resolver VIP re-applies the services this
  process deployed since it started, and then aligns every other one (below).
- **qits-dns first (qits-3270).** qits-dns declares `dns_resolver: true`, so it is never handed
  `--dns`, and it is the shipped list. A service created before qits-dns exists (a cold boot) gets
  no `--dns` and one WARN; qits-dns' first deployment then re-applies the services this process
  deployed, and `POST /deployments/api/resolver-drift/align` moves the rest. A VIP is not fixed: it stays across `service
  update` and changes only when the service is removed and created. That move is repaired, not
  prevented — swarm cannot pin a service VIP, and `--dns` takes an address, not a name.
- **`POST /deployments/api/resolver-drift/align`** (qits:admin, the desk, qits:system) moves every
  service the report marks `rolling` by a `--dns-rm`/`--dns-add` update and nothing else, so its VIP
  stays. Queued on the deploy worker, so it never races a deployment; 202 with the report before the
  move. `recreate`, `none`, `unreadable` and the deployer itself are left to their next deployment.
  The same alignment runs on its own after a resolver's deployment moved the resolver VIP, so a
  deployer that restarted (and forgot what it deployed) still moves every private service.
- **`GET /deployments/api/resolver-drift`** (read-only; agents and the desk may read it) lists every
  private service that is not an edge, its live `--dns`, the list a deployment would hand it now,
  and the verdict for its next deployment: `match`, `rolling`, `recreate`, `none` (no `--dns` at
  all), `unreadable`, or `unknown` (no wanted list; `why` says why).
- **The other two readers must agree.** qits-containers' `PrivateEdgeResolver` (workspace
  containers) and the runner's `PrivateEdge` (CI leases) look up the same VIP the same way, and must
  walk the same preference with the same skip-only-when-absent rule.

## Self-update takes an orchestrator

This component deploys itself, and it cannot stop its own container and then finish the cutover:
the instance that would arbitrate is the one being replaced. That takes a third party, and **swarm
is it** — the manager lives in the daemon, so it stops this task, starts the successor and reverts
the spec if the successor never goes healthy. This instance issues the update on its own service
and dies.

What no orchestrator does is the **row**. The deployment stays `STARTING` until an instance boots
that can settle it, and the startup sweep does that from what is running: the service's image
carrying the row's sha is this deployment serving, another sha is a rollback or a later deployment,
nothing at all is a deployment a restart interrupted.

**A self-update needs an arbiter outside both instances**, and the swarm manager is one: it lives in
the daemon rather than in a container this process owns. The by-hand docker path had no such thing —
it launched a detached referee container, then refused the deployment outright once the referee was
retired — and it is deleted. `qits.deployments.orchestrator` must say `swarm` or the boot
fails.

### Renaming this component is one deploy and one hand step, in both directions

A service name IS its address under swarm and **swarm cannot rename a service**, so a change to the
derivation moves this component's own name — and the self-update path matches on that name, which
means the deploy that moves it is not a self-update at all. It creates the new service beside the old
one, health-gates it, records the row `ACTIVE`, and stops there: `reap` removes nothing under swarm,
because a replace is normally in place.

It has happened twice. Moving ONTO the plane took `<env>-qits-deployments` to bare
`qits-deployments`; deleting the plane takes it back, to `dev-qits-deployments`. Either way two
deployers are then running on one registry and one config volume, and the predecessor goes by hand
once the successor is healthy. `AGENTS.md`'s *Retiring the plane's bare-named services* has the exact
commands for the second move — it is more than a `service rm`, because this time the deployer must not
be allowed to create the successor itself.

Two more things such a move does once, neither of them an error:

- **Both resource passwords rotate.** The registry rows are keyed by `(application, environment,
  resource)`, so a move that changes the key finds no row, takes the reconcile arm and hands fresh
  credentials to the successor — which records them at its first boot. The databases do not move.
- **The old rows stay.** They are leftovers an operator may delete; they collide with nothing.

## What it answers

| Route | Who asks |
| --- | --- |
| `POST/GET/PATCH/DELETE /environments` | the bootstrap, a person through the client |
| `GET /environments/{id}/links` | a reconciliation: this tier's services |
| `PUT/GET/DELETE /services/{name}` | derived registration (in-process); an operator, for the deliberate acts |
| `GET /applications` | the client — one entry per (service, tier), flat |
| `POST /applications/{id}/scale` · `restart` · `start` · `decommission` · `retire` · `rollback` | a person, an admin agent or the delivery desk — the operator's levers (AGENTS.md) |
| `GET /deployments?environmentId=` | the client — one tier's history, newest first |
| `GET /pins` | qits-platform-artifacts' OCI garbage collector, fail-closed |
| `POST /events/build-succeeded` | qits-ci, fire-and-forget; the manual and bootstrap door |
| `GET /split-check` | a person or an agent: the last split check (see *Split check*) |
| `GET /egress-grants` | a person, an agent or a machine client (`qits:system`): the egress grant table, which is pushed to qits-egress (see *Egress grants*) |

All under `/deployments/api`. The client is served at `/` — this service has a host of its own,
`deployments.<env>.<domain>`, and the segment is the wire surface alone. Health is at
`/deployments/q/health/ready` — which is also, and now exactly, what this component's own
health-path convention derives from its application name.

**The segment was `/platform-deployments` until 2026-09-26, and the old prefix now answers 404.** It
was rewritten onto the live one for exactly one release by `api/LegacyPrefixReroute`, which WARNed
once per request naming the path and the caller, while `routes:` declared both prefixes so the edge
kept routing the old one here. That WARN was the inventory: the last caller on it was this service's
old SPA, the frontend was released with the new path as `2026.926.151155`, and the reroute, the
second `routes:` entry and the `health_path:` override in the spec went together.

**There is no UI here.** The UI is qits-landing-app; this service's host root answers 404, and so
does any path under the retired prefix. The live segment is spelled in **three** places, all of them
in this repository: `quarkus.rest.path`, `quarkus.http.non-application-root-path` and `routes:` in
the spec. The health path is derived, not declared — the file's own
`routes: /deployments` and the convention run on the application name `qits-deployments` both give
`/deployments/q/health/ready`, which is the path served.

**The pins are read off deployment rows alone.** qits-platform-artifacts deletes an image tag only
when no pin names it, and deletes nothing when it cannot get an answer, so the keep-set must not
depend on anything the topology says today. Per application name, across every tier: the sha it is
serving, and the sha a rollback would put back.

## Egress grants

A repository may carry **`.config/qits/egress.yml`** beside `deployments.yml` (epic qits-2523): the
routes its application sends through qits-egress, each one a grant `(application, route, methods)`.
The secret's VALUE never appears in the file — `secret:` names the setting the gateway injects.

```yaml
version: 1
routes:
  - name: hetzner                       # [a-z][a-z0-9-]{0,62}; the first path segment at the gateway
    target: https://api.hetzner.cloud   # https://<host>[:port][/base path], or platform:<host label>
    secret: HETZNER_DNS                 # [A-Z][A-Z0-9_]{0,63}; omitted for a platform target
    inject: bearer                      # bearer | header:<Header-Name> | cookie:<name>; omitted for a platform target
    methods: [GET, POST, PUT, DELETE]   # GET HEAD POST PUT PATCH DELETE OPTIONS CONNECT
```

`inject: cookie:<name>` (qits-2659) sends `Cookie: <name>=<secret>`; the name is an RFC 6265 token,
`[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}`. An application's `secret:` may not start with `PROJECT_` — that
namespace is the projects' (below), and is refused in the parser.

It is read at the released tag, beside the spec, for the release's MAIN application, and for each
variant from **its own `.config/qits/egress.<variant>.yml`** (qits-2784): a variant's principal is
`application:<variant application>`, and it is granted nothing from the main file. It is parsed strictly by `EgressDeclarationParser`: `version` must be `1`, unknown
keys and a key twice are refused, `name` is unique in the file (route names are per application),
`target` is `https://…` (plain `http://` refused, no user info, query or fragment) or
`platform:<label>`, a `platform:` route takes no `secret`/`inject` (it gets the token-exchange
bearer) and an `https://` route needs both, `methods` is a non-empty list of upper-case methods,
none twice. **Nothing about the file can fail a deployment**: no file (the git host's 404) is no
routes, and a refused or unreadable file deploys anyway — that version carries no routes and is
listed under `refused` with the reason. What a version declared is kept per (application, version)
in `pd_egress_declaration` (V27).

`GET /deployments/api/egress-grants` (`qits:system`, `qits:admin`, `qits:agent`) answers the table
in force — the routes of each application's `ACTIVE` deployment:

```json
{ "version": 1764051234000,
  "routes": [ { "principal": "project:8273c743-…", "application": null, "environment": null,
                "deployedVersion": "0f1e2d3c4b5a", "name": "github", "target": "https://api.github.com",
                "secret": "PROJECT_QITS_GITHUB_READ", "inject": "bearer", "methods": ["CONNECT","GET","HEAD"] },
              { "principal": "application:qits-edge", "application": "qits-edge", "environment": "dev",
                "deployedVersion": "2026.1201.101010", "name": "hetzner", "target": "https://api.hetzner.cloud",
                "secret": "HETZNER_DNS", "inject": "bearer", "methods": ["DELETE","GET","POST","PUT"] } ],
  "refused": [ { "principal": "application:…", "application": "…", "deployedVersion": "…", "reason": "…" } ] }
```

Every route and refusal names its **`principal`** (qits-2659): `application:<app>` for an
application's route, `project:<projectId>` for a project's. `application` stays for application
routes and is null for project routes, so qits-2523's readers keep working. Routes sort by
environment (none first), principal and name.

### Project grants

A project declares routes for its agents in its **wrapper repository**, in the same file format:
`.config/qits/egress.yml` at `refs/heads/main` of the wrapper (qits-qits for project qits). The
wrapper's `main` moves only at FINALIZED, after its release request passed the `.config/qits`
approval, so that file is the reviewed one. `ProjectEgressGrants` reads it on the reconcile tick, at
most every `qits.deployments.egress.project-poll` (`QITS_PLATFORM_DEPLOYMENTS_EGRESS_PROJECT_POLL`,
60s):

1. the projects, `GET <projects.url>/projects` — `qits.deployments.projects.url`
   (`QITS_PLATFORM_DEPLOYMENTS_PROJECTS_URL`, default `https://projects.qits.${QITS_DOMAIN}/projects/api`),
   then each one's wrapper from the githost (qits-3387),
   `GET <git-host>/githost/api/projects/{id}/repositories` (`wrapper.repositoryId`, its name off the
   entry of that id, or `GET <git-host>/githost/api/repository-records/{id}`) — the git host address
   the spec is read from, `qits.deployments.git-host-url`; each with this service's own `qits` client
   bearer;
2. the blob, through the git host client the spec is read by:
   `GET <git-host>/git/<projectId>/<wrapperName>/blob/refs%2Fheads%2Fmain/.config/qits/egress.yml`.

A 404 (or no wrapper) is no routes. A project route joins the table as `principal:
"project:<projectId>"`, `application: null`, `environment: null`, `deployedVersion`: the wrapper's
`main` commit, 12 characters. A file the parser refuses is listed under `refused` with its principal
and keeps only that project's routes out. A project file takes no `platform:` target. A read that does
not answer keeps what the project granted at the last read — an outage never revokes a grant — and
until the project listing has answered once in a process, the table is not pushed. The grants are
held in memory: they are re-read every poll, and nothing about them is history.

**Secret namespace.** A project route's `secret: <NAME>` is answered RESOLVED, as
`PROJECT_<SLUG>_<NAME>` (the slug upper-cased, `-` → `_`), so qits-egress reads the setting
`QITS_EGRESS_SECRET_PROJECT_<SLUG>_<NAME>` and needs no slug: project `qits` and `GITHUB_READ` is
`QITS_EGRESS_SECRET_PROJECT_QITS_GITHUB_READ`. Because an application may not name `PROJECT_*`, no
wrapper change can grant agents an application's credential, and no application's file a project's.
The values are `pd_setting` rows (`secret: true`) of application `qits-egress`.

The version follows the edge route tables' rule — it moves only when the content does, to
`max(stored + 1, epoch millis now)` — and is kept in `pd_egress_grant_table`.

**The table is PUSHED to qits-egress, never pulled by it.** qits-egress is a public service (on
qits-net, beside its first caller, qits-edge) and this one is private, and a public service cannot
reach a private one. So this service carries the table across, the way it carries the route tables
to the edges: `PUT https://egress.qits.<domain>/egress/api/grant-table` with exactly the body above,
presenting its own `qits` client bearer — the one caller that door admits — and `GET` of the same
path for the version qits-egress holds (`404` when it holds none). The address is
`qits.deployments.egress.url` (`QITS_PLATFORM_DEPLOYMENTS_EGRESS_URL`, default
`https://egress.qits.${QITS_DOMAIN}/egress/api`; timeout `QITS_PLATFORM_DEPLOYMENTS_EGRESS_TIMEOUT_SECONDS`,
5).

It is reconciled at boot, on every observation pass and right after a deployment reaches `ACTIVE`
(a cutover or a rollback's restore): build the table in force, read the version held, push when they
differ. A `409` means qits-egress holds a newer version — nothing to do. Any failure (unreachable, a
`5xx`, a `401`/`403`) is one WARN per outage naming the status, and the next pass retries. A push
never fails a deployment. `GET /deployments/api/egress-grants` stays the source of truth and the
CLI's door.

### The secret hand-over

A credential an application held as its own setting moves to qits-egress once a route injecting it
is in force, so the gateway holds the secret and the application no longer does. The moves are
declared, one entry each, in `EgressSecretHandOvers.DECLARED` — a later move is another entry, not
new code. There is one:

| from (application, setting) | to (application, setting) | triggered by a route of | whose `secret` is |
| --- | --- | --- | --- |
| `qits-edge`, `QITS_EDGE_ACME_HETZNER_TOKEN` | `qits-egress`, `QITS_EGRESS_SECRET_HETZNER_DNS` | `qits-edge` | `HETZNER_DNS` |

It runs with every reconcile above, on the deploy worker, after the table is built. For each entry
and each tier whose table in force holds the trigger route, while the source `pd_setting` row
exists:

1. **one transaction** — the target row is inserted with the same value, `secret=true`,
   `updated_by` `egress hand-over from <application>`, unless it already exists (an existing target
   wins and is not overwritten); the source row is deleted;
2. **after the commit** — both applications' live versions are redeployed
   (`DatabaseMoves.queueRedeployOfLive`, `DeployService.redeploy`, the manual door's semantics):
   `toApplication` so its next argv is rebuilt from the settings store and carries the moved secret
   — a restart replaces the tasks on the unchanged swarm service spec and never rebuilds the argv,
   so it would never carry it — and `fromApplication` so its update `--env-rm`s the moved key.

One INFO line names the applications, the tier and the keys, never the value. Nothing moves while a
deployment of either application in that tier is `QUEUED` or `STARTING`; the next pass tries again.
Once the source row is gone the trigger never fires again. A failure is a WARN and the next pass
retries (a redeploy that could not be queued after the commit is owed in memory); it never fails a
deployment.

### A changed egress secret redeploys qits-egress

qits-egress reads every `QITS_EGRESS_SECRET_*` once, at boot, and a setting reaches a container only
through a deployment that rebuilds its argv. So when a setting of application `qits-egress` whose key
starts with `QITS_EGRESS_SECRET_` is created, changed or deleted through `/deployments/api/settings`
(`PUT`/`DELETE`), its **live version in that tier is redeployed** (qits-2666,
`EgressSecretRedeploys`) — `DatabaseMoves.queueRedeployOfLive`, as the hand-over does, never a
restart, which would keep the old swarm spec and never carry the new value. qits-egress runs two
replicas, start-first, one at a time, so the redeploy drops no call.

- **Debounced**: it runs on the reconcile tick once
  `qits.deployments.egress.secret-redeploy-debounce` (`QITS_PLATFORM_DEPLOYMENTS_EGRESS_SECRET_REDEPLOY_DEBOUNCE`,
  `10s`) has passed since the tier's last such write, so writes within it give one redeploy.
- **Absorbed**: a deployment of qits-egress in that tier created after the last write (`QUEUED`,
  `STARTING` or `ACTIVE`) already reads the new rows, so nothing more is queued; one in flight that
  started before it is waited for, and one more redeploy follows it.
- **Owed**: a redeploy that cannot be queued is kept in memory and retried on the next tick. A tier
  qits-egress was never deployed in owes nothing — its first deployment reads the rows.
- **Not triggered** by other applications' settings, by qits-egress keys outside the prefix, by a
  `PUT` that restates the stored value and flag, or by the hand-over's own move, which redeploys
  qits-egress itself and absorbs any write pending in that tier.

One INFO line, `egress secret <KEY> changed in <tier>; redeploying qits-egress <live version>`
(several keys comma-separated), never the value.

## Public claims

A repository may carry **`.config/qits/public.yml`** (a variant: `public.<variant>.yml`) beside
`deployments.yml` (qits-3262): the path prefixes its application may claim on qits-public, at
`https://public.qits.<domain>/<prefix>`. It is read at the release tag the egress.yml way
(`PublicDeclarationParser`, `PublicDeclarations`, `pd_public_declaration`). A refused or unreadable
file claims nothing and never fails the deployment.

```yaml
version: 1
claims:
  - prefix: /onboarding/api/redeem   # /seg(/seg)*, segments [a-z0-9][a-z0-9._-]*, no trailing slash
    cookies: [state, sid]            # optional: cookie names the service may set under the prefix
```

qits-public keeps these prefixes, and anything under them, for itself: `/`, `/q`, `/.well-known`,
`/auth`, `/idp`, `/authorize`, `/token`, `/oauth`, `/oauth2`, `/oidc` (its own list). A file that
claims one is refused, and the message names it. `/tokens` is free; `/token/x` is not.

`cookies:` (qits-3523) lists the cookie names qits-public lets the service set; it drops every
other name. A name is 1 to 32 of `A-Z a-z 0-9 _ -`, starts with a letter or digit, comes once per
prefix, and is not a platform login cookie's (`qits-session`, `qits-device`, `qits-sid`,
`__Host-qits-device`; in any case, `_` read as `-`). A file that breaks this is refused. The table
checks stored files again, so a file an older release accepted is refused too, and claims nothing. qits-public also allows at most 4 names per application over all its
prefixes and 31 in a table. A release that would pass either limit fails before it is registered,
with a message that names the limit and the applications that hold names; the table keeps the
version before. While two versions of an application run, a prefix they share carries the names of
both.

**`GET /deployments/api/public-claims`** (`getPublicClaims`; `qits:system`, `qits:admin`,
`qits:agent`) answers the table (`PublicClaimTables`): `{version, claims[{principal, application,
environment, deployedVersion, prefix, cookies}], refused[{principal, application, environment,
deployedVersion, reason}]}` (`cookies` only when there are some, as qits-public reads it), with the version as the `ETag` and `304` for a matching `If-None-Match`. It is built
from the ACTIVE versions plus those still QUEUED or STARTING, so a start-first task's new prefix is
granted. Prefixes may not overlap across applications in an environment (equal, or one a
segment-prefix of the other); the holder in the stored table wins, then the older deployment, and
an overlapping newcomer is refused as a whole file and listed under `refused`.

## Addressing: every peer through the edge, one exception

**A peer is `https://<label>.qits.<domain>`** (epic qits-428), where `<label>` is the peer's
published host (its `host:` in `.config/qits/deployments.yml`, else its application name without
`qits-`) and `<domain>` is `QITS_DOMAIN` — the value this component also hands every container. The
platform project `qits` carries no environment label, so the tier never enters an address. The
defaults are expressions over `QITS_DOMAIN`, never configured values; without it a production boot
refuses (`%dev`/`%test` keep local wire aliases):

| call | address |
| --- | --- |
| the spec read (`qits.deployments.git-host-url`) | `https://githost.qits.<domain>` |
| idp provisioning (`HttpIdpClientProvisioner`) | `https://idp.qits.<domain>/idp/api/service-clients` |
| its own bearer (`quarkus.oidc-client.qits`) and its JWKS (`quarkus.oidc.auth-server-url`) | `https://idp.qits.<domain>/idp` |
| the images it deploys | `registry.qits.<domain>/qits/<app>:<version>` |

What stays on qits-net: the platform's postgres (JDBC) and the event stream (`qits.events.url`, the
qits-eventstream library's default), which move in later steps.

**Telemetry has already moved** (epic qits-428): spans, logs and metrics go to qits-observability
through the edge now, exported by
[`qits-telemetry-core`](https://github.com/QuicklyIterateTheSoftware/qits-integrations-quarkus-javalib)'s
CDI beans, which attach the `qits` oidc client's bearer on every export — `qits.observability.url`
is gone.

**What every container is told about the idp** is `QITS_RESOURCE_IDP_URL=https://idp.qits.<domain>/idp`
— with ONE exception: **qits-edge** is told the internal `http://<env>-qits-idp:8080/idp`. The edge
is what every public address goes through, so its own idp dials stay on qits-net, and it reads that
variable for its own oidc client. A deployment that would need the public address on a platform with
no dotted domain is refused, naming `QITS_DOMAIN`.

**No call can fall back to an internal address.** The deployer is `private` (qits-1980, qits-2119:
it moves itself between the two networks on its own self-update, logged `qits-deployments moves
itself from [...] to [...]`), and the internal `http://<env>-qits-<app>:8080` addresses resolve on
`qits-net` only, so every peer is reached through the edge or not at all. qits-http-core rides out an
edge switchover (up to 30 s of retries on a connection that never opened, or — for an idempotent
call — a 502/503/504 with `Retry-After`); a private edge that does not come back is rolled back (see
*Split check*).

**Image pulls with no edge.** Since qits-757 every deployment pulls
`registry.qits.<domain>/qits/<app>:<version>` — through the edge. Redeploying the edge itself works
because qits-edge updates `start-first` (the deployer's default; its `deployments.yml` sets
`publish_mode: ingress` precisely so the overlap is possible): the old edge keeps serving while the
node pulls the new edge's image through it. When **no** edge serves at all — a cold boot, or an edge
whose image is gone — nothing can be pulled through it, so the image must already be on the host:
the bootstrap seeds it, or a person loads it onto the node by hand.

## Trust boundaries

- **The docker socket is the boundary.** Mounting it hands this container control of the host's
  daemon, which is root-equivalent. It is an explicit deployment act, never baked into the image,
  and the containers this component *starts* never get it.
- **It executes nothing.** The docker vocabulary is container lifecycle — `pull`, `run`, `inspect`,
  `logs`, `rm`, `ps`, `network` create/inspect/rm. `exec` is not in it and must not enter it. What a
  deployed container runs is its image's own entrypoint, untouched.
- **Provisioning speaks SQL, not shell.** A `resources:` line is answered with `CREATE ROLE`,
  `CREATE DATABASE`, `REVOKE` and `ALTER … OWNER` over plain JDBC — no `psql`, no `docker exec`, no
  process at all. The postgres superuser credential comes from **deployment config**, the same trust
  domain that already holds the docker socket, and is never written into a row and never put in an
  argv. There is no `DROP` in the vocabulary and none is coming.
- **Argv contributions come from the repository's `deployments.yml`, the settings store and this
  component itself.** `binds:`/`publishes:`/`aliases:`/`volumes:` are how an application gets its
  host mounts, published ports and extra DNS names; its extra env is the settings store
  (`/deployments/api/settings`, one row per application, tier and variable), rendered as the
  `qits.deployments.extras.<app>.env.*` family each driver reads in its own orchestrator's words
  (`ServiceExtras`); the `QITS_RESOURCE_<NAME>_*` triple is generated here and
  injected here. **Nothing PUSHED over HTTP contributes a credential to a `docker run`** — which is
  the same sentence as before, now that a credential is a thing this component holds: what a
  repository can NAME is a database of its own, and the VALUES injected for it are ones this
  component generated. A setting is written by an operator or a machine through the settings doors
  and reaches a container on that place's next deployment — and the one row the platform deletes by
  itself is one a converged deployment's `image_defaults:` says its image already ships, value for
  value; the deployer's own config volume file and
  qits-configuration, the two earlier sources, are gone (qits-1393).
- **Untrusted strings are validated at the boundary.** Names become network names, aliases and image
  path segments (dns-label charset); shas become image tags (hex only); the health path is
  interpolated into a string the *container's* shell runs, so it gets the strictest allowlist and is
  re-checked at the last line before the argv. A `health_cmd` is the one deliberate exception — it
  *is* the shell string, chosen by the repository for its own container — and is bounded to one
  non-blank line rather than a charset.
- **`resources:` gets the health-path treatment, and one checkpoint more.** Both halves are
  repository-authored: the resource name becomes an environment-variable key in a `docker run`, and
  the database name lands in **DDL against a postgres instance the whole platform shares** — where
  there is no bind variable to fall back on. So both are allowlists (`[a-z][a-z0-9-]{0,31}` and a
  mandatory `qits_` prefix, which structurally excludes `postgres`, `template0/1` and every `pg_*`),
  checked at the parser, again immediately before the SQL is assembled, and again at the argv.
- **The `platformdeployments` database is credential-bearing now.** `pd_resource.password` is the
  single authority for every provisioned application's credential — no file carries it, the
  bootstrap does not record it. Treat that database with the sensitivity of the
  `qits-deployments-config` volume, which already holds the push token and the idp secrets. No
  statement containing a password is ever logged, and no failure message names one.
- **Every endpoint carries a role, and the role says who the caller is meant to be.** The reads
  need `qits:admin`, which reaches this service only as a forwarded header — an admin
  session through the edge, or the bootstrap's own hop. `qits:admin-agent` (an ADMIN workspace's
  coding agent) is admitted too, wherever `qits:admin` is (qits-628 follow-up). `qits:desk-admin`
  (the delivery desk's admin grant) is admitted wherever `qits:admin-agent` is (qits-1621). The pins, the deployment-request listing,
  the topology writes and the build-succeeded intake need `qits:system`, which qits-platform-idp
  puts in a machine token's `groups` claim — the open calling model's "a service calling a service"
  role. The two sets — `qits:system` and `qits:admin` — do not overlap: no token holds both, so a
  browser session cannot write the surface and a machine bearer reaches only the two reads granted
  to it by name. Those two are the pins, which qits-platform-artifacts' collector plans a sweep
  from, and `GET /deployment-requests`, which qits-projects draws a release's deploy phase from;
  everything else a read answers is a person's. Two writes admit `qits:agent` beside the operators:
  the database move and the approval of a held deployment request — never `qits:system`. The writes and the intake additionally call `MachineAuth.require()`
  (audience `qits-platform`, the platform's one), behind a gate that ships **on** in prod since
  qits-765 (it used to arrive as `QITS_AUTH_MACHINE_REQUIRED=true` from qits-configuration) and
  **off** in `%dev`/`%test`.

## Direct ingress (qits-3260)

`deployments.qits.<domain>` is served by the private edge today. With `qits-ingress-core` the service
takes its callers itself, so the edge can leave. Two switches, one release each:

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | Plain HTTP on 8080 behind the edge, no gate. |
| `tls: wildcard` (now; needs a live deployer with qits-3485) | The deployer hands over the platform certificate. At run time the library turns on TLS on 443 (`certificate_reload: restart`), the gate on 8080 and 443, CORS, 421 for a TLS request to another name, and a 5 s shutdown delay. The edge still owns the name and proxies to 8080 with a bearer, which the gate accepts. |
| `tls: wildcard` and `ingress: direct` | The cutover: qits-dns points the name at the service. Nothing changes inside it. |

**The gate** accepts a `qits-platform` JWT, a `qits_tok_` (as a bearer or a Basic password,
introspected at idp with this service's own idp client), `Basic oauth2:<JWT>` and a Basic client id
and secret. The routes always see `Authorization: Bearer <JWT>`, so `@RolesAllowed` judges as
before. Without a credential only `/deployments/q/health/*` answers, and the paths below; anything else is
401. If idp cannot be reached, the answer is 503. Inbound `X-Qits-*` headers are dropped unless the
caller holds a `qits:system` JWT.

**No anonymous path; session paths for swagger-ui.** `/deployments/q/swagger-ui` and
`/deployments/q/openapi` open with the `qits-session` cookie alone, as the edge let them.

**Blast radius, and why this one is released alone.** Every deploy, every edge's route table, every
setting and every rollback goes through this service. A rollback is a call to this service itself,
so a gate that wrongly answers 401 here cannot be rolled back through the platform. The way back is
`QITS_INGRESS_AUTH_ENABLED=false` or `QITS_INGRESS_TLS_ENABLED=false` on the swarm service by
hand (`docker service update --env-add`), or `docker service rollback` on the host. Probe the
native image before the deploy.

**What the native image resolves.** A native image reads `application.properties` (and
`META-INF/microprofile-config.properties`) at ordinal 0; the JVM build at 250. A line there for one
of the library's keys could hold in every test and not ship. `NativeConfigResolutionTest` resolves
the configuration the way the native image does and fails on such a line.

**Every caller, proven on 8080 and 443** (`ingress/IngressCallersTest`), in the credential form its
code sends:

| Caller | Credential | What the test does |
| --- | --- | --- |
| qits-edge's route table follower (`GET /edge-routes/public|private`, wire alias) | its client-credentials JWT (`qits:system`) | both tables answer 200 |
| qits-bootstrap (`PdApi`, wire alias) | `qits:system` JWT on the release event; a junk bearer as its readiness probe | the event reaches the route; the junk bearer still gets its 401 |
| qits-artifacts' gc, qits-orchestrator, qits-maintenance (`GET /pins`) | `qits:system` JWT | 200 |
| The landing app | a person's JWT, from the landing origin | CORS preflight and the environment list |
| The `qits` CLI and its MCP service | a person's JWT; a `qits_tok_` | the environment list |
| A signed-in browser (`api-docs`) | `qits-session` cookie | swagger-ui and the API document; the API stays refused |
| The deployer's probe | none | `/deployments/q/health/ready`; everything else is 401 |

The gate's idp calls are in the idp pact, made by the library's own `IdpCalls` in
`IngressIdpPactTest`.

**Revert:** delete `tls: wildcard`, or set `QITS_INGRESS_TLS_ENABLED=false` with `qits deployments
settings set` and deploy again.

## Building it

    git clone … && cd qits-deployments-platform-service
    ./mvnw clean verify

A clone of this repo alone builds and tests green — no monorepo, no docker, no credentials. The two
seams that reach outside the process are faked in the suite. No node is needed.

`AGENTS.md` carries the working conventions.

One test is opt-in and needs a local docker whose swarm is active on a manager:
`SwarmDeploymentDriverDockerTest` drives the real swarm driver and the real `docker` CLI through a
take-over, its undo and a stuck update. CI never runs it. Run it with

    ./mvnw -pl service test -Dtest=SwarmDeploymentDriverDockerTest -Dqits.docker-it=true \
        -Dsurefire.failIfNoSpecifiedTests=false

It builds `qitsit-sleeper:1` from the local `alpine:3` (no pull), names everything `qitsit-`, and
removes what it made, also on failure. It takes about 12 minutes.
