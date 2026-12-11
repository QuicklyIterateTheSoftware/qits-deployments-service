package eu.wohlben.qits.deployments.deployments.control;

import eu.wohlben.qits.deployments.deployments.control.SpecSource.DeploymentSpec;
import eu.wohlben.qits.deployments.environments.control.PdIdentifiers;
import eu.wohlben.qits.deployments.events.NavigationEntry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The strict reader of {@code .config/qits/deployments.yml}. Thirty scalar keys, no nesting, no
 * YAML lists — so this is a line reader rather than a YAML library, and being one is what makes every
 * rejection a sentence naming the file and the line.
 *
 * <pre>
 * application: qits-ci                 # optional; the name this deploys as, when it is not the repo's
 * renamed_from: qits-platform-ci       # optional; the application name this one used to carry
 * deployment_target: environment       # RETIRED, accepted and ignored — see below
 * available_on_env: false              # default; true = public node (bundle + hub joins)
 * health_path: /q/health/ready         # default: &lt;first routes: entry&gt;/q/health/ready, else name-derived
 * health_cmd: pg_isready -U postgres   # instead of health_path: the probe runs in the container
 * resources: postgresql:db             # a database of its own, injected as QITS_RESOURCE_DB_*
 * volumes: private:data:/data          # a volume of its own, mounted at /data
 * binds: /var/run/docker.sock:/var/run/docker.sock   # host paths, &lt;host&gt;:&lt;target&gt;[:ro]
 * publishes: 8080:8080, 443:8443       # host ports, [&lt;ipv4&gt;:]&lt;host-port&gt;:&lt;port&gt;[/tcp|/udp]
 * aliases: registry.${QITS_ENVIRONMENT}.localhost   # extra names on the shared network
 * update_order: start-first            # default | stop-first for anything single-writer
 * publish_mode: host                   # default | ingress for a port the routing mesh holds
 * exposure: public                     # default | private (qits-private only); `both` is refused
 * cap_add: NET_ADMIN                   # extra Linux capabilities, no CAP_ prefix; NET_ADMIN only
 * sysctls: net.ipv4.ip_forward=0       # kernel parameters, &lt;name&gt;=&lt;value&gt;; forwarding OFF only
 * image: qits-edge                     # the image pulled, qits/<image>:<version>; default the app
 * variants: private                    # main file only: also deploy .config/qits/deployments.<v>.yml
 * stop_grace_period: 10m               # default 30s; SIGTERM to SIGKILL, for long transfers
 * replicas: 2                          # default 1, at most 5; never with publishes or stop-first
 * memory: 512m                         # default no limit; the service's --limit-memory
 * image_defaults: QITS_EDGE_ACME_MODE=production   # env the image ships; equal settings retire
 * inherit_settings: QITS_EDGE_ACME_EMAIL   # variant file only: the main application's settings it gets
 * routes: /artifacts,/v2               # optional public path prefixes, in navigation order
 * upstream_port: 8080                  # default; the service port behind every route
 * host: registry                       # optional DNS label this application is also served at
 * navigation-entries: system.Artifacts:3   # optional slot.Label:position[=subpath] list — see below
 * navigation: Artifacts:3              # the one-entry predecessor of the key above, kept forever
 * api-docs: /artifacts/q/swagger-ui    # optional; where the browsable API document lives
 * deploy_branches: environment/prod    # RETIRED, accepted and ignored — see below
 * ingress: direct                      # the only value: qits-dns answers the service's VIP
 * tls: wildcard                        # the service serves TLS on 443 with the platform certificate
 * public_name: true                    # default false; qits-dns writes the host as a public name
 * dns_resolver: true                   # default false; the service IS a resolver, never given --dns
 * takes_over_publishes_from: qits-edge-private   # that application gives up the ports first
 * takes_host_from: qits-artifacts      # may claim that application's host beside it (direct only)
 * certificate_reload: restart          # default memory; restart = redeployed for a new certificate
 * </pre>
 *
 * <p><b>{@code ingress}, {@code tls} and {@code public_name} are the direct-access keys</b>
 * (qits-3260, qits-3262), read into {@link AccessShape}. {@code ingress: direct} without {@code
 * tls: wildcard} is refused: a name that points at the service must find TLS there.
 *
 * <p><b>{@code application} is what this repository deploys AS, and it decouples the deployed
 * identity from the repository's name.</b> Absent — which is every file that exists today — the
 * application name is the repository's name and every derivation is byte-identical to what it
 * always was. Present, that string IS the application name everywhere the repository's would have
 * been: the swarm service and its wire alias, the container name, the image reference {@code
 * qits/<application>:<sha>}, the provisioned database ({@code qits_} plus the name without its
 * prefix), the derived {@code host} label, the catalogue key, the extras family {@code
 * qits.deployments.extras.<application>.*}, the {@code QITS_APPLICATION} the container
 * boots with, and the name every {@code Deployment*} event carries. The parser only reads and
 * validates it — the substitution happens in {@code DeployService.deploy}, which is the first place
 * that holds both the spec and the announcement it was read for.
 *
 * <p>It exists so a repository can be RENAMED without moving anything that is running: {@code
 * qits-ci} becomes the repository {@code qits-ci-service}, writes {@code application: qits-ci}, and
 * the platform does not notice. That is also why the image reference following it is a feature
 * rather than a leak — a renamed repository's pipeline keeps pushing {@code qits/qits-ci}, and the
 * deployer keeps pulling it.
 *
 * <p><b>It is validated as a stored name, not as free text</b> ({@link PdIdentifiers#requireName}):
 * lowercase letters, digits and inner dashes, at most 63 characters. Uppercase is refused outright,
 * so two spellings differing only in case cannot both exist; slashes, dots and spaces are refused
 * because this value becomes a docker service name, a DNS alias, an image path segment and half of
 * a postgres identifier.
 *
 * <p><b>Two repositories declaring one application name is LAST-WINS and this component cannot
 * refuse it.</b> {@code pd_service}, {@code pd_deployment} and {@code pd_resource} record an
 * application NAME and no repository identity at all — V1's header states that as the rule, not as
 * an omission — so there is nothing to compare a second claimant against. It is not a hazard this
 * key introduces either: two repositories in two projects may already carry one name, and they
 * already collapse the same way. What the key adds is that the claim is now written down, so every
 * deployment that takes an override logs which repository claimed which application. Refusing it
 * would take a repository identity on {@code pd_service} and a migration to hold it, which is a
 * decision about foreign identity in this schema rather than a detail of this key.
 *
 * <p><b>CHANGING an application name later is a decommission and a new application</b>, and that
 * half of the old rule is not softened by anything below: the old name keeps its service, its alias,
 * its rows and its routes, the new name gets fresh ones and deploys beside it, and editing this key
 * on a live application is that whether or not anybody meant it. A swarm service's name IS its
 * address and swarm cannot rename one, so there is no version of this where the running thing moves.
 *
 * <p><b>What the rule was wrong about is the word "nothing".</b> It used to end "and nothing here
 * helps with it", and for as long as an application's rename was a thing the runbook simply avoided,
 * that was an accurate description rather than a gap. It stopped being one the day six applications
 * had to drop a retired {@code qits-platform-} prefix: the successor deploys beside the predecessor,
 * declares the predecessor's database in {@code resources:} because losing the data is not on the
 * table, and is then refused by {@code ResourceProvisioning} — "the database `qits_platform_mirror`
 * is already provisioned for qits-platform-mirror". That refusal is <b>right</b>, and it stays: two
 * unrelated repositories sharing one store is exactly the silent takeover it was written to stop,
 * and the alternative it prevents is a container that boots green on an empty database. What was
 * missing was a way for a file to say <em>this application IS the one that used to be called X</em>,
 * so the check can tell a rename from a collision instead of having to guess which it is looking at.
 *
 * <p><b>{@code renamed_from} is that sentence, and the transfer it buys is ONE row.</b> Named, and
 * only when the conflicting {@code pd_resource} claim is that exact application's, the claim's
 * {@code application_name} is rewritten to this one — so the successor is provisioned against the
 * predecessor's database with the <b>stored</b> credential rather than a rotated one, which is the
 * half that keeps the predecessor's own connections working while both are running. Any other
 * mismatch throws exactly as it always did. Everything else about a rename is untouched — a fresh
 * service, a fresh alias, fresh deployment rows, and a predecessor an operator scales to zero when
 * they are ready — save one announcement: each successor cutover withdraws the predecessor's edge
 * routes, which nothing else would ever replace. See {@code ResourceProvisioning.ensureAll} for the
 * transfer's own argument.
 *
 * <p><b>It is a declaration and never an inference</b>, which is the whole reason it is a key. This
 * component could have guessed — a prefix rule, a similarity test, the previous holder of the
 * database — and every one of those guesses is "hand this application somebody else's store" with a
 * heuristic in front of it. A key is asked for in a commit, reviewed by a person and read at the
 * released tag, which is the same standard every other statement in this file is held to.
 *
 * <p><b>One value and not a list</b>, because a chain does not need one: A→B transfers the claim to
 * B, so when B→C deploys the claim it finds is B's, and C names B. A file that wants to name two
 * predecessors is a file describing a transfer that already happened. Stating the key twice is the
 * duplicate every key here is refused for.
 *
 * <p>It is validated as a stored name, exactly as {@code application} is, because it is compared
 * against one: a value outside that charset could match no row this schema ever wrote, so refusing
 * it at the line is cheaper than a deployment that fails at provisioning saying nothing useful.
 * Naming the same application both times is refused where this parser can see it — with {@code
 * application} present, the two keys then say "renamed from itself", which is a statement about
 * nothing. With {@code application} absent it cannot be seen here at all (the parser never knows
 * which repository it is reading for) and is inert downstream: the transfer arm is reached only for
 * a claim belonging to a <em>different</em> application.
 *
 * <p>And, like every key here: <b>it ships in this parser before any repository writes the line</b>
 * — a spec is read at the released tag, and an unknown key fails a deployment — and once it has
 * shipped it can never become unknown again, for the reason the paragraph on unknown keys below
 * gives. A rename is a one-off per application and the line will look inert a month later; leaving
 * it in the file is correct, and deleting the key from this parser is not.
 *
 * <p><b>{@code navigation-entries} is where an application asks to appear, and it is a list.</b>
 * One application shows up under several headings — a repository's Docs, CI and Workspaces are the
 * same three entries under all seven categories — so a single label could never have said it. An
 * entry is {@code <slot>.<Label>:<position>[=<subpath>]}, read from the RIGHT: the last colon
 * separates the tail, the tail's first {@code =} separates the position from the optional subpath,
 * the last dot of what remains separates the label, and everything before it is the slot. That
 * order is what lets a label contain a colon or an equals sign ({@code services.details.CI:v2:1})
 * while the slot vocabulary stays closed. A label may not contain a dot or a comma, which is what
 * makes both separators safe.
 *
 * <p><b>What one application may claim once is a {@code (slot, label)} pair, not a slot.</b> An
 * application contributes several ROWS to one heading — {@code project.detail.Workspaces:1,
 * project.detail.Editor:2=editor} is one application asking for two entries under the project node,
 * which is exactly what a list of placements is for. Keying the claim on the slot alone refused that
 * whole file with "claims the slot `project.detail` twice", and the deployment then failed as
 * "deployment spec unreadable" while the build that produced it stayed green. The same label twice
 * in one slot stays an error: it is one row asked for twice, and no consumer can draw two of it. A
 * repeated POSITION is not an error — a number is the repository's own and a tie is broken by
 * label, which is what the document already does between applications.
 *
 * <p><b>The subpath is the view the entry opens, and it is a client-side route segment.</b> The
 * shell composes every entry's address as origin + scope + subpath ({@code
 * /<project>/services/<repo>/api-docs}), so the subpath is relative, lowercase and slash-separated
 * — never a colon, dot or comma, which is what keeps every separator above safe by construction.
 * No published-route validation touches it: it names a view of the declaring application's SPA, not
 * an edge route.
 *
 * <p><b>{@code api-docs} is where this application's browsable API document lives</b> — the
 * swagger-ui a Quarkus service serves under its non-application root — and it must sit under one of
 * the published {@code routes}, because a document nobody can reach describes nothing. It is
 * application-level metadata rather than a navigation entry: the shell's Api Docs viewer looks the
 * path up by application name and frames it. Absent is a real answer — a service that documents no
 * HTTP surface.
 *
 * <p><b>{@code host} is one DNS label, and the platform derives it when the file says nothing.</b>
 * The default is the application name without its {@code qits-platform-} or {@code qits-} prefix
 * ({@code qits-ci} → {@code ci}), resolved where the name is known — {@code DeployService}, never
 * here. A file states the key only where the public name already differs from that derivation
 * (qits-artifacts is served at {@code registry}). A host is announced only for an application that
 * asked for one: {@code host:} explicitly, or {@code navigation-entries} at all. Both keys need a
 * {@code routes} entry, because a name that leads nowhere is not a topology.
 *
 * <p><b>{@code navigation} is the retired singular, and it is accepted forever.</b> It maps to one
 * {@code system.<Label>:<position>} entry and NO host — a file that has not been rewritten yet must
 * keep behaving exactly as it did. Naming both keys is an error: they are two answers to one
 * question. See the paragraph on unknown keys below for why the word can never be taken back.
 *
 * <p><b>{@code publish_mode} is the second key an orchestrator reads rather than this
 * component.</b> {@code publish_mode: host} is today's behaviour and the default: the task binds the
 * port on the node itself. {@code ingress} gives the port to swarm's routing mesh, which keeps holding it
 * while a replacement starts — the whole reason a front door can pull its own successor's image.
 * It reaches the orchestrator as {@code mode=} on the publish, and it means nothing at all to an
 * application that publishes no port. It does <b>not</b> touch {@code update_order}: the two are
 * independent statements and this component derives neither from the other.
 *
 * <p><b>{@code exposure} is which networks the service joins, and which edge routes it.</b> {@code
 * public} (the default, and every file today) joins the flat {@code qits-net} exactly as before;
 * {@code private} joins the encrypted {@code qits-private} overlay only, so only the private edge
 * over the tunnel can reach it. <b>A service sits on exactly one network</b> (qits-2174): {@code
 * both}, which joined the two and so made a bridge between them, is refused with a sentence of its
 * own rather than as a typo. The wire alias is set on the one network, and the class rides {@code
 * DeploymentActive.exposure}, which is what each edge filters its routes on. The values are
 * case-sensitive and anything else is refused, naming them. {@code isolated} (qits-3523) joins NO
 * overlay network: the service is reached only on its published port, and it takes no {@code
 * routes}, {@code aliases}, {@code resources}, {@code ingress: direct} or {@code dns_resolver}. A
 * change of class on a live service
 * is a {@code service rm} and a create — swarm restates no network on an update — so the deployer
 * recreates a service whose live networks lack its placement, once, and never its own.
 *
 * <p><b>{@code image}, {@code cap_add} and {@code variants} deploy one image as a second
 * application</b> (qits-1976). {@code image} names the image the deploy pulls — {@code
 * qits/<image>:<version>} — and defaults to the application name, so every file today pulls exactly
 * what it pulled; it takes the application's charset, one docker repository path segment. {@code
 * cap_add} grants Linux capabilities beyond docker's default set, spelled without the {@code CAP_}
 * prefix ({@code ^[A-Z][A-Z_]*$}) and drawn from a closed list that holds {@code NET_ADMIN} alone —
 * so the key cannot hand out {@code SYS_ADMIN} by accident; it reaches the create and the update
 * as {@code --cap-add}, and dropping one is logged rather than performed. {@code variants} is a
 * list of names ({@code ^[a-z][a-z0-9-]{0,30}$}): for each, the deployer also reads {@code
 * .config/qits/deployments.<name>.yml} at the same tag and deploys it as an application of its
 * own, from the same release. A variant file must declare an {@code application} distinct from the
 * main one, may declare neither {@code variants} nor {@code renamed_from}, and its {@code image}
 * defaults to the MAIN file's — see {@link #checkVariant}. The private edge is the first: qits-edge's
 * main file says {@code variants: private}, and {@code deployments.private.yml} declares {@code
 * application: qits-edge-private}, {@code image: qits-edge}, {@code exposure: private} and {@code
 * cap_add: NET_ADMIN}.
 *
 * <p><b>{@code inherit_settings} lets a variant read named settings of its main application</b>
 * (qits-2784). A variant has no settings of its own (owner ruling), so a value it needs that only
 * the install knows — the private edge's node address and ACME e-mail — has one home, the main
 * application's row, and the variant declares that it reads it: for each key, the variant's
 * container gets the main application's setting for the same environment. A main file may not say
 * it, and a key the main application holds no setting for refuses the variant's deployment. The
 * same release lets a variant of an {@link #OWNED_SHARED_VOLUMES owner} mount the owned volume
 * read-write; every main file, and every variant of another application, still mounts it {@code
 * :ro}.
 *
 * <p><b>{@code sysctls} sets kernel parameters in the container's network namespace</b>
 * (qits-1976), as comma-separated {@code <name>=<value>} pairs drawn from a closed list, {@link
 * #ALLOWED_SYSCTLS}: {@code net.ipv4.ip_forward=0}, {@code net.ipv4.conf.all.forwarding=0} and
 * {@code net.ipv6.conf.all.forwarding=0}. Only turning forwarding OFF can be declared. A docker
 * container reads {@code ip_forward=1} copied from the host and cannot change it ({@code /proc/sys}
 * is read-only), so a container holding a userspace WireGuard device would have the kernel forward
 * a tunnel peer's packets out to the platform overlays, around the edge; the private edge declares
 * all three. Each pair reaches the create as {@code --sysctl} and the update as {@code
 * --sysctl-add} (idempotent). A pair the file STOPS declaring is left on the live service — the
 * update neither removes it nor inspects for it — so turning one back on is a hand {@code
 * --sysctl-rm} or a recreate. Allowed in a variant file like any other key.
 *
 * <p><b>{@code update_order} is the one key an orchestrator reads rather than this component.</b>
 * {@code start-first} overlaps the successor with the predecessor, which is what makes a rollback
 * lossless; {@code stop-first} is the opt-out for an application that cannot be two processes at
 * once — one binder per published host port, one writer per store, one holder of a config volume.
 * It reaches the orchestrator as {@code --update-order}. A repository that says nothing gets
 * {@code start-first}, so an application that must not overlap has to say so.
 *
 * <p><b>{@code replicas} is how many tasks the service runs</b> (qits-2523): a whole number from 1
 * to {@value DeclaredShape#MAX_REPLICAS}, {@value DeclaredShape#DEFAULT_REPLICAS} when absent. It is
 * desired state, so the create declares it and every deployment restates it — an operator's scale
 * lasts until the next deployment, which puts the declared count back. More than one is REFUSED
 * beside the three statements that are exactly why the default is one: {@code publishes} (a host
 * port has one binder per node), {@code publish_mode: host} said explicitly (the same binder,
 * stated as a mode) and {@code update_order: stop-first} (an application that cannot run beside
 * itself cannot run twice either). A service of more than one task is updated one task at a time,
 * start-first ({@code --update-parallelism 1}), so the others keep serving.
 *
 * <p><b>{@code memory} is the service's memory limit</b> (qits-2986), and it reaches the
 * orchestrator as {@code --limit-memory} on the create and the update alike — restated like {@code
 * replicas}, so a changed value rolls out with the next deployment. The value is a whole number of
 * bytes with an optional unit, {@code b}, {@code k}, {@code m} or {@code g} in either case — {@code
 * 96m}, {@code 512m}, {@code 1536m}, {@code 1g} — kept as written; fractions, other units, zero and
 * anything below docker's own floor of {@value #MIN_MEMORY_BYTES} bytes (6m) are refused rather than
 * left for a task that never starts. It bounds more than the container: the native images size
 * their maximum heap from the cgroup limit they find (SubstrateVM takes 80% of it), so this one line
 * bounds heap and resident memory together, where without it a service has no limit and a heap
 * sized from the whole host. Absent means no limit, exactly as before. A limit the file STOPS declaring is
 * left on the live service — the update restates only what the file says, as with {@code sysctls} —
 * so lifting one is a hand {@code --limit-memory 0} or a recreate. Allowed in a variant file like
 * any other key, and a variant does not inherit its main file's: a variant is an application of its
 * own, sized in its own file.
 *
 * <p><b>{@code stop_grace_period} is the third key an orchestrator reads rather than this
 * component</b>, and it reaches it as {@code --stop-grace-period} on the create and the update
 * alike. It is how long a task that has been told to stop keeps the transfers it is in the middle
 * of: swarm takes the task out of the load balancer on SIGTERM, so nothing NEW arrives, but what is
 * already flowing is cut the moment the grace runs out. Thirty seconds covers a request; it does
 * not cover a multi-gigabyte download through qits-edge or qits-mirror, which is why it is the
 * repository's to raise (qits-1170). The value is a duration in docker's own spelling — {@code
 * 90s}, {@code 10m}, {@code 9m30s}, {@code 1h} — with whole numbers, units in descending order and
 * each at most once, and it must be more than zero and at most an hour. The ceiling is not
 * docker's: under {@code stop-first} the deployer waits out the predecessor's grace before the
 * successor can even start, on the one worker every deployment queues behind, so an unbounded
 * value would be an unbounded stall of the whole platform's deployments.
 *
 * <p><b>{@code image_defaults} says which environment variables the IMAGE already ships, and with
 * which value</b> (qits-2009). The settings store is the only source of a container's environment,
 * and a row stays until something deletes it — so a value that was stated as a setting before the
 * image carried it as its own default goes on restating it forever, and the owner ruled that an
 * admin must not delete such a row by hand. This key is the platform's way to retire it: comma-
 * separated {@code KEY=value} pairs, a key being a setting key ({@code [A-Z_][A-Z0-9_]*}, the very
 * check the settings door holds, {@code Settings.requireKey}), the value everything after the FIRST
 * {@code =}, trimmed. A blank entry, a missing {@code =}, an empty value, a malformed key and a key
 * named twice are each refused naming the entry, and so is a key the deployer writes itself ({@code
 * DeploymentDriver.keptByTheDeployer}: the identity and telemetry variables, anything under {@code
 * QITS_RESOURCE_}), which no update ever removes. The value cannot hold a comma — the entry
 * separator — nor a {@code #} after whitespace, which starts a comment; a default spelled with
 * either is one this key cannot state, and its row stays a row.
 *
 * <p>What it does is in two halves. The deployment declaring it stops STATING a settings variable
 * whose value equals the declared default EXACTLY ({@code String.equals}, a secret by its clear
 * value) — the driver drops it from what it renders — so that deployment's own update {@code
 * --env-rm}s it from the live service, whose image now supplies it. Then, after the deployment is
 * {@code ACTIVE} and never before, {@code DeployService} deletes those {@code pd_setting} rows and
 * records their keys on the deployment's row ({@code retiredSettings}). A row holding any other
 * value is a deliberate override: stated as ever, and never deleted. A deployment that fails or
 * rolls back deletes nothing — swarm restores the previous spec, variables included — and the next
 * deployment tries again. Only a converged deployment retires anything, because that is what makes
 * every later rollback target this version or a newer one, so the default travels with it. Which is
 * also the rule for WRITING the key: a repository declares a pair only in a release whose image
 * already ships that default, or a later one, because the declaration is a statement about the
 * image built from the same commit. Allowed in a variant file like any other key — a variant is an
 * application with rows of its own.
 *
 * <p><b>{@code health_cmd} and {@code health_path} are alternatives, and setting both is an
 * error.</b> They are not two settings on one gate: the path names a URL a {@code curl} inside the
 * container fetches, and the command replaces that whole mechanism. A deployable image with no
 * HTTP surface — postgres, the first of them — can pass no path-shaped gate, having neither curl
 * nor anything on 8080, so it says how it is ready in its own words instead.
 *
 * <p><b>{@code resources} is a flat comma-separated list, and it will never be anything else.</b>
 * The grammar is {@code postgresql:<name>[:<database>]} because this file has no YAML sequences and
 * no nesting to give it — the same reason {@code deploy_branches} is comma-separated. What a
 * repository names there is a database of its own on the platform's shared postgres, so the two
 * names are allowlisted (see {@link PdIdentifiers#requireResourceName} and {@link
 * PdIdentifiers#requireDatabaseName}), and the {@code qits_} prefix is what keeps the namespace it
 * can reach disjoint from the instance's own.
 *
 * <p><b>{@code volumes} is the same statement about storage that {@code resources} is about
 * databases.</b> A volume mount is a property of what an application IS — it needs a place to keep
 * its data, and it needs it in every environment it is ever deployed into — so it belongs beside
 * the rest of what the repository declares about itself, not in an indexed list in a config store
 * authored somewhere else. The grammar is {@code private:<name>:<target>[:ro]} and {@code
 * shared:<volume>:<target>[:ro]}, comma-separated for the reason {@code resources} is.
 *
 * <p><b>A private volume's NAME is derived, exactly as a resource's database is</b>: {@code
 * private:data} on qits-workspaces is the volume {@code qits-workspaces-data}, and the repository
 * cannot state the whole name. That is the point rather than a convenience — a derived name is what
 * makes it impossible for one application to mount another's storage by writing its name down.
 * {@code shared:} is the opposite case and names its volume in full, because a platform-owned
 * volume is not this application's to derive; the vocabulary is closed ({@link #SHARED_VOLUMES}).
 *
 * <p><b>{@code volumes} still carries no host path, and that line stays where it is</b>: a volume
 * name is derived or drawn from a closed vocabulary, so nothing written there can address storage
 * that is not the application's own. A host path is a different statement and it got a different
 * KEY rather than a third scope here — {@code binds}, below.
 *
 * <p><b>{@code binds}, {@code publishes} and {@code aliases} are the shape that used to live only in
 * deployment config</b> ({@code qits.deployments.extras.<app>.mounts[i] bind:…}, {@code
 * publishes[i]}, {@code aliases[i]} — see {@link ServiceExtras}), authored in another repository
 * and identical everywhere. They moved here because qits-configuration was retired as a
 * source of deployment shape (qits-765): what an application needs from the host — the docker
 * socket, a published port, a vhost name docker's DNS cannot synthesize — is reviewed in the
 * application's own commit and read at its released tag, like everything else in this file. The
 * price is stated rather than hidden: a repository that can write {@code binds} can mount any host
 * path, so the review of this file is the guard, exactly as it is for the image itself.
 *
 * <ul>
 *   <li>{@code binds: <abs-host-path>:<abs-target>[:ro], …} — a host bind mount. Both paths are
 *       absolute and take the mount-target charset; {@code :ro} is the one option. A repeated
 *       target is refused, and so is a target one of the file's own {@code volumes} already
 *       occupies. Binding {@code /var/run/docker.sock} also earns the container the socket's own
 *       group, read by the deployer off the socket it mounts itself — a gid is a fact about the
 *       host, so no file states it.
 *   <li>{@code publishes: [<ipv4>:]<host-port>:<port>[/tcp|/udp], …} — {@link ServiceExtras}'
 *       {@code publishes[n]} grammar, read by the same code. A repeated published port and protocol
 *       (an unnamed protocol is tcp) is refused. Where the port is held is still {@code
 *       publish_mode}.
 *   <li>{@code aliases: <dns-name>, …} — extra names on the shared network. {@code
 *       ${QITS_ENVIRONMENT}} inside one is replaced by the deployment's environment name at deploy
 *       time ({@code registry.${QITS_ENVIRONMENT}.localhost} is {@code registry.dev.localhost} in
 *       dev); no other {@code $} is allowed. No comma and no whitespace, checked here and again
 *       after the substitution. A repeated alias is refused.
 * </ul>
 *
 * <p>While deployment config still states the same things (until qits-1393), the driver takes the
 * union of both and the file wins: a mount by target, a publish by port and protocol, an alias by
 * name, a group by gid. Nothing reaches swarm twice. And none of the three is restated by an
 * update — a service keeps the mounts and ports it was created with, and a declared alias missing
 * from a live service forces a recreate exactly as a config-declared one does.
 *
 * <p><b>Once this key ships it can never become unknown again</b>, and that is worth writing down
 * in the commit that adds it rather than learning later. A spec is fetched at the BUILT sha, so a
 * rollback pin or a redeploy of an older commit presents whatever file that commit carried, and an
 * unknown key fails a deployment. {@code deploy_branches} below is the same lesson, learned the
 * expensive way; this is it applied in advance. Retiring the key later means keeping the tolerance
 * forever, exactly as that one did.
 *
 * <p><b>{@code deploy_branches} is RETIRED: accepted, validated, and acted on by nobody.</b> Where
 * a build deploys was always decided by the environment rows — a green build deploys wherever an
 * environment listens to its branch — so this component never read the key back. Its one reader was
 * qits-workspaces' release flow, which promoted a release onto every branch the list named; that is
 * a fan-out rather than a ladder, and with three tiers it would have shipped a release into all
 * three at once. A release now lands on one entry branch, from that component's own configuration,
 * and no repository states it.
 *
 * <p>It stays accepted for the reason every retired key here stays accepted, and the reason is
 * sharper for this one.
 * <b>A spec is fetched at the BUILT sha</b>, so a rollback pin, a redeploy of an older commit or a
 * repository nobody has edited yet still presents a file carrying the key — and this parser fails a
 * deployment on an unknown one. Making it unknown would turn every such deployment red. Do not
 * write it into a new file, and do not remove the tolerance.
 *
 * <p><b>Strict on purpose.</b> A typo in this file decides where a container runs and what can
 * reach it, and a lenient parser answers a typo with a default — silently deploying the wrong
 * topology and leaving nothing to read. So an unknown key, a repeated key, a value outside the enum
 * and a line that is not {@code key: value} are all errors, and the deployment fails on them. The
 * one thing that is <em>not</em> an error is the file's absence: no file means every default, which
 * is what every repository already behaves like.
 *
 * <p><b>{@code deployment_target} is RETIRED: accepted, ignored, and acted on by nobody.</b> There
 * is no platform-service concept left for it to choose between — every service is an ordinary
 * environment service in the one tier, and the enum it used to parse into no longer exists — so
 * there is no target for this file to state and nothing downstream that would read one. The key is
 * therefore not validated at all: {@code platform}, {@code environment}, {@code singleton} and any
 * word whatsoever are read and dropped, because a value nobody acts on is not a value worth refusing
 * a deployment over.
 *
 * <p>The tolerance is permanent, for the reason {@code deploy_branches} above records. <b>A spec is
 * fetched at the BUILT sha</b>, so a rollback pin, a redeploy of an older commit, or any of the
 * repositories that still carry the line presents a file containing the key — and this parser fails
 * a deployment on an unknown one. Making it unknown would turn every such deployment red
 * permanently, not merely for the length of a sweep. Do not write it into a new file, and do not
 * remove the tolerance.
 */
public final class DeploymentSpecParser {

  private static final String APPLICATION = "application";

  /**
   * The application name this one used to carry. Snake_case like twelve of the sixteen keys before
   * it: {@code navigation-entries} and {@code api-docs} are the file's two kebab-case outliers and
   * neither is defended anywhere, so the majority spelling is the one a new key joins.
   */
  private static final String RENAMED_FROM = "renamed_from";

  /** Retired, accepted and ignored. Any value at all parses. See the class javadoc. */
  private static final String RETIRED_TARGET = "deployment_target";
  private static final String AVAILABLE_ON_ENV = "available_on_env";
  private static final String DEPLOY_BRANCHES = "deploy_branches";
  private static final String HEALTH_PATH = "health_path";
  private static final String HEALTH_CMD = "health_cmd";
  private static final String RESOURCES = "resources";
  private static final String VOLUMES = "volumes";
  private static final String BINDS = "binds";
  private static final String PUBLISHES = "publishes";
  private static final String ALIASES = "aliases";
  private static final String UPDATE_ORDER = "update_order";
  private static final String PUBLISH_MODE = "publish_mode";
  private static final String STOP_GRACE_PERIOD = "stop_grace_period";
  private static final String REPLICAS = "replicas";
  private static final String MEMORY = "memory";
  private static final String EXPOSURE = "exposure";

  /** The retired third exposure (qits-2174), refused by name — see {@link #exposure}. */
  private static final String BOTH_EXPOSURE = "both";

  /** The refusal of {@code exposure: both}, word for word (qits-2174). */
  static final String BOTH_REFUSAL =
      "`both` would put one service on qits-net and qits-private at once; a service is public or"
          + " private (qits-2174)";
  private static final String CAP_ADD = "cap_add";
  private static final String SYSCTLS = "sysctls";
  private static final String IMAGE = "image";
  private static final String VARIANTS = "variants";

  /** The environment the image ships as its own defaults. See the class javadoc (qits-2009). */
  private static final String IMAGE_DEFAULTS = "image_defaults";

  /** A variant's settings read from its main application. See the class javadoc (qits-2784). */
  private static final String INHERIT_SETTINGS = "inherit_settings";

  /** Who routes the service's names (qits-3260). See {@link AccessShape}. */
  private static final String INGRESS = "ingress";

  /** The service serves TLS itself (qits-3260). The one value is {@link #TLS_WILDCARD}. */
  private static final String TLS = "tls";

  private static final String TLS_WILDCARD = "wildcard";

  /** qits-dns writes the service's host as a public name (qits-3262). */
  private static final String PUBLIC_NAME = "public_name";

  /** The service is a resolver others are pointed at (qits-3256): it is never handed --dns. */
  private static final String DNS_RESOLVER = "dns_resolver";

  /** The application whose published ports this one takes over (qits-3259). */
  private static final String TAKES_OVER_PUBLISHES_FROM = "takes_over_publishes_from";

  /** How a {@code tls: wildcard} service takes a new certificate (qits-3258). */
  private static final String CERTIFICATE_RELOAD = "certificate_reload";

  /**
   * The application whose host this one may claim beside it (qits-3560). A declaration, as {@code
   * renamed_from} is: the deployer allows two {@code ingress: direct} claims of one host, or a
   * direct claim of a platform label, only when one names the other here, and qits-dns answers the
   * first by application name. Never for {@code idp}.
   */
  private static final String TAKES_HOST_FROM = "takes_host_from";

  /**
   * The capabilities {@code cap_add} may grant. Closed, and one word long on purpose: every entry
   * is a privilege a repository's own review hands its container, and {@code NET_ADMIN} is the one
   * the platform has a reason for — wireguard-go in the private edge.
   */
  public static final Set<String> ALLOWED_CAPABILITIES = Set.of("NET_ADMIN");

  /**
   * The {@code <name>=<value>} pairs {@code sysctls} may set. Closed, and every entry turns
   * forwarding OFF: a sysctl that turned it on, or any other kernel knob, would be a privilege no
   * review here has granted.
   */
  public static final Set<String> ALLOWED_SYSCTLS =
      Set.of(
          "net.ipv4.ip_forward=0",
          "net.ipv4.conf.all.forwarding=0",
          "net.ipv6.conf.all.forwarding=0");

  /** A capability as {@code cap_add} spells it: docker's name without the {@code CAP_} prefix. */
  private static final Pattern CAPABILITY = Pattern.compile("[A-Z][A-Z_]*");

  /** A variant's name — the {@code <name>} of {@code deployments.<name>.yml}. */
  private static final Pattern VARIANT_NAME = Pattern.compile("[a-z][a-z0-9-]{0,30}");

  /**
   * One whole number per unit, units descending and each at most once — {@code 1h}, {@code 9m30s},
   * {@code 1500ms}. A strict subset of Go's {@code time.ParseDuration}, which is what docker reads
   * the flag with, so anything this accepts docker accepts too. Fractions and the sub-millisecond
   * units are left out because no grace period wants them, and a parser that accepts less is one
   * whose every acceptance can be read back.
   */
  private static final Pattern GRACE_DURATION =
      Pattern.compile("(?:(\\d+)h)?(?:(\\d+)m(?!s))?(?:(\\d+)s)?(?:(\\d+)ms)?");

  /**
   * The longest grace a repository may ask for. See the class javadoc: under {@code stop-first} the
   * deployer's single worker waits it out, so a ceiling is what keeps one repository's statement
   * from stalling every other deployment.
   */
  static final Duration MAX_STOP_GRACE_PERIOD = Duration.ofHours(1);

  /**
   * A memory size in the part of docker's spelling this file accepts: a whole number, no leading
   * zero, and one optional unit letter. Docker reads more ({@code 1.5g}, {@code 512mb}, {@code t});
   * a parser that accepts less is one whose every acceptance docker reads the same way.
   */
  private static final Pattern MEMORY_SIZE = Pattern.compile("([1-9][0-9]{0,15})([bkmgBKMG]?)");

  /** The smallest limit docker lets a container start under: 6 MiB. */
  public static final long MIN_MEMORY_BYTES = 6L * 1024 * 1024;

  private static final String ROUTES = "routes";
  private static final String UPSTREAM_PORT = "upstream_port";
  private static final String NAVIGATION = "navigation";
  private static final String NAVIGATION_ENTRIES = "navigation-entries";
  private static final String HOST = "host";
  private static final String API_DOCS = "api-docs";
  static final int DEFAULT_UPSTREAM_PORT = 8080;

  /**
   * The slot every navigation entry names. Closed, ordered, and quoted back at a typo.
   *
   * <p><b>The ORDER is the document's</b>, not an implementation detail: qits-edge's own {@code
   * EdgeRoutes.SLOTS} holds the same words and sorts the rendered navigation by index, so the two
   * lists have to stay identical. {@code apps.details} sits immediately before {@code
   * frontends.details} because an app is a standalone application — a sibling kind of a
   * microfrontend rather than a group of its own after it — which makes the archetype run
   * services, daemons, libs, apps, frontends, cli, images.
   */
  private static final Set<String> SLOTS =
      new LinkedHashSet<>(
          List.of(
              "services.details",
              "daemons.details",
              "libs.details",
              "apps.details",
              "frontends.details",
              "cli.details",
              "images.details",
              "project.detail",
              "platform",
              "system"));

  /** The slot the retired singular {@code navigation} key maps into. */
  private static final String LEGACY_SLOT = "system";

  /** One DNS label: no dots, no leading or trailing hyphen, 63 characters at the most. */
  private static final String HOST_LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";

  /** What a label may never contain: the two separators of the entry list, and a line break. */
  private static final int LABEL_MAX_CHARS = 64;

  /**
   * A navigation entry's subpath: relative, lowercase, slash-separated segments. The charset
   * excludes the colon, dot and comma by construction, which is what keeps the entry list's
   * separators and the right-to-left parse safe around it.
   */
  private static final String SUBPATH =
      "[a-z0-9]+(?:-[a-z0-9]+)*(?:/[a-z0-9]+(?:-[a-z0-9]+)*)*";

  private static final int SUBPATH_MAX_CHARS = 128;

  /** The api-docs path: an absolute lowercase path, never the bare root. */
  private static final String API_DOCS_PATH =
      "/(?:[a-z0-9]+(?:-[a-z0-9]+)*)(?:/[a-z0-9]+(?:-[a-z0-9]+)*)*";

  private static final int API_DOCS_MAX_CHARS = 255;

  /** The first resource type. It is spelled in the file so a second one can arrive. */
  private static final String POSTGRESQL = "postgresql";

  /**
   * The second resource type: {@code idp:client}, a qits-idp service client. Its resource NAME is
   * fixed to this same word rather than repository-chosen — there is one idp per platform, so there
   * is nothing to name — which is what makes it reserved against {@code postgresql:idp}.
   */
  private static final String IDP = "idp";

  /** The one word {@code idp:} may be followed by. */
  private static final String IDP_CLIENT = "client";

  /** The first volume scope: a volume of this application's own, whose name is DERIVED. */
  private static final String PRIVATE = "private";

  /** The second: a platform-owned volume, named in full because it is not this application's. */
  private static final String SHARED = "shared";

  /**
   * Every shared volume the platform has — {@code qits.containers.shared-volumes} in qits-containers,
   * spelled here because a repository naming one that does not exist would get a volume docker
   * creates empty, which is the silent-loss failure this whole family exists to refuse.
   *
   * <p>Closed and quoted back at a typo, like {@link #SLOTS}. A fourth shared volume is a line here
   * and a line there, in the same commit.
   */
  private static final Set<String> SHARED_VOLUMES =
      new LinkedHashSet<>(
          List.of(
              "qits_shared_dot_claude",
              "qits_shared_m2",
              "qits_shared_pnpm",
              "qits-edge-letsencrypt",
              "qits-edge-private-wireguard"));

  /**
   * Shared volumes another application OWNS — its own {@code private:} volume, named in full — by
   * their owner (qits-1976, qits-2784). Every other application may mount one only read-only, with
   * one exception: a VARIANT of the owner, in its own {@code deployments.<variant>.yml}, may mount
   * it read-write ({@link #checkVariant} holds the owner half, {@link #parse} refuses it in every
   * main file).
   *
   * <p>{@code qits-edge-letsencrypt} is the public edge's ACME account and certificates. The overlay
   * edge serves from it read-only. {@code qits-edge-private} writes it too (qits-2784), because once
   * qits-egress is private only the private edge can reach the Hetzner route. Two writers on one
   * account directory would be the duplicate-certificate limit spent twice, and two things keep it
   * from happening: each edge orders only while egress' alias resolves on its own network, and an
   * order is held under a lease file on the volume itself, so even an overlap orders once. A
   * read-write mount by any other application is refused, because none of it applies there.
   *
   * <p>{@code qits-edge-private-wireguard} is the private edge's WireGuard key and peer endpoints
   * (its own {@code private:wireguard} volume). qits-gateway reads it once, read-only, to take the
   * tunnel over with the same key (qits-3259), so every peer config stays valid.
   */
  private static final Map<String, String> OWNED_SHARED_VOLUMES =
      Map.of("qits-edge-letsencrypt", "qits-edge", "qits-edge-private-wireguard", "qits-edge");

  /**
   * Whether {@code source} is one of the platform's shared volumes and {@code application} does not
   * own it — so a mount of it is never that application's own data, and one nothing declares any
   * more can go by an update without the application losing anything (2026-12-07).
   */
  public static boolean isSharedVolumeNotOwnedBy(String source, String application) {
    if (source == null || !SHARED_VOLUMES.contains(source.strip())) {
      return false;
    }
    String owner = OWNED_SHARED_VOLUMES.get(source.strip());
    return owner == null || application == null || !application.startsWith(owner);
  }

  /**
   * Owned shared volumes that only NAMED applications may read (qits-3259). {@code
   * qits-edge-private-wireguard} holds the tunnel's private key: qits-gateway may mount it
   * read-only, a variant of its owner as {@link #OWNED_SHARED_VOLUMES} says, and every other
   * application is refused. A volume not listed here keeps the plain owned rule (any application
   * read-only).
   */
  private static final Map<String, Set<String>> SHARED_VOLUME_READERS =
      Map.of("qits-edge-private-wireguard", Set.of("qits-gateway"));

  /**
   * The repository each application named in {@link #OWNED_SHARED_VOLUMES} and {@link
   * #SHARED_VOLUME_READERS} must be released from (qits-3259): {@code <project slug>/<repository>}.
   * The application name in a file is the writer's choice; the releasing repository is not.
   */
  static final Map<String, String> VOLUME_APPLICATION_REPOSITORIES =
      Map.of("qits-edge", "qits/qits-edge-service", "qits-gateway", "qits/qits-gateway-service");

  /** The one option a mount may carry — {@link ServiceExtras.Mount}'s grammar, and no more. */
  private static final String READ_ONLY = "ro";

  private DeploymentSpecParser() {}

  /**
   * @param source how the file is named back to a reader — the whole point of the error messages
   * @throws SpecException on anything this schema does not describe
   */
  public static DeploymentSpec parse(String yaml, String source) {
    return parse(yaml, source, false);
  }

  /**
   * {@link #parse(String, String)} for a VARIANT file, {@code .config/qits/deployments.<v>.yml}: the
   * same grammar, plus the two statements only a variant may make (qits-2784) — {@code
   * inherit_settings:}, and a read-write mount of an {@link #OWNED_SHARED_VOLUMES owned} shared
   * volume. Whether the variant's main application owns that volume is {@link #checkVariant}'s,
   * since only the deployer knows whose variant this is.
   */
  public static DeploymentSpec parseVariant(String yaml, String source) {
    return parse(yaml, source, true);
  }

  private static DeploymentSpec parse(String yaml, String source, boolean variantFile) {
    String application = null;
    String renamedFrom = null;
    boolean availableOnEnv = false;
    List<String> deployBranches = List.of();
    String healthPath = null;
    String healthCmd = null;
    List<DeploymentSpec.ResourceSpec> resources = List.of();
    List<DeploymentSpec.VolumeSpec> volumes = List.of();
    List<ServiceExtras.Mount> binds = List.of();
    int bindsLine = 0;
    List<String> publishes = List.of();
    List<String> aliases = List.of();
    DeploymentDriver.UpdateOrder updateOrder = DeploymentDriver.UpdateOrder.START_FIRST;
    DeploymentDriver.PublishMode publishMode = DeploymentDriver.PublishMode.HOST;
    DeploymentDriver.Exposure exposure = DeploymentDriver.Exposure.PUBLIC;
    List<String> capAdd = List.of();
    List<String> sysctls = List.of();
    String image = null;
    List<String> variants = List.of();
    Map<String, String> imageDefaults = Map.of();
    List<String> inheritSettings = List.of();
    Duration stopGracePeriod = DeploymentDriver.DEFAULT_STOP_GRACE_PERIOD;
    int replicas = DeclaredShape.DEFAULT_REPLICAS;
    String memory = null;
    List<String> routes = List.of();
    int upstreamPort = DEFAULT_UPSTREAM_PORT;
    String host = null;
    List<NavigationEntry> navigationEntries = List.of();
    String apiDocs = null;
    AccessShape.Ingress ingress = AccessShape.Ingress.UNSET;
    boolean tlsWildcard = false;
    boolean publicName = false;
    boolean dnsResolver = false;
    String takesOverPublishesFrom = null;
    String takesHostFrom = null;
    AccessShape.CertificateReload certificateReload = AccessShape.CertificateReload.UNSET;
    int ingressLine = 0;
    int certificateReloadLine = 0;
    Set<String> seen = new HashSet<>();

    String[] lines = (yaml == null ? "" : yaml).split("\\R", -1);
    for (int i = 0; i < lines.length; i++) {
      String raw = lines[i];
      int lineNumber = i + 1;
      String line = stripComment(raw);
      if (line.isBlank() || line.strip().equals("---")) {
        continue;
      }
      if (Character.isWhitespace(line.charAt(0))) {
        throw error(source, lineNumber, "indented lines — this file has no nesting");
      }
      int colon = line.indexOf(':');
      if (colon < 1) {
        throw error(source, lineNumber, "expected `key: value`, got: " + line.strip());
      }
      String key = line.substring(0, colon).strip();
      String value = unquote(line.substring(colon + 1).strip());
      if (!seen.add(key)) {
        throw error(source, lineNumber, "duplicate key `" + key + "`");
      }
      switch (key) {
        case APPLICATION -> application = application(value, source, lineNumber);
        case RENAMED_FROM -> renamedFrom = renamedFrom(value, source, lineNumber);
        // Retired: read, dropped, never validated. Any value at all is legal, because a file at an
        // older sha carries whichever word its author wrote and nothing acts on any of them.
        case RETIRED_TARGET -> {}
        case AVAILABLE_ON_ENV -> availableOnEnv = bool(key, value, source, lineNumber);
        case DEPLOY_BRANCHES -> deployBranches = deployBranches(value, source, lineNumber);
        case HEALTH_PATH -> healthPath = healthPath(value, source, lineNumber);
        case HEALTH_CMD -> healthCmd = healthCmd(value, source, lineNumber);
        case RESOURCES -> resources = resources(value, source, lineNumber);
        case VOLUMES -> volumes = volumes(value, source, lineNumber, variantFile);
        case BINDS -> {
          binds = binds(value, source, lineNumber);
          bindsLine = lineNumber;
        }
        case PUBLISHES -> publishes = publishes(value, source, lineNumber);
        case ALIASES -> aliases = aliases(value, source, lineNumber);
        case UPDATE_ORDER -> updateOrder = updateOrder(value, source, lineNumber);
        case PUBLISH_MODE -> publishMode = publishMode(value, source, lineNumber);
        case EXPOSURE -> exposure = exposure(value, source, lineNumber);
        case CAP_ADD -> capAdd = capAdd(value, source, lineNumber);
        case SYSCTLS -> sysctls = sysctls(value, source, lineNumber);
        case IMAGE -> image = image(value, source, lineNumber);
        case VARIANTS -> variants = variants(value, source, lineNumber);
        case STOP_GRACE_PERIOD -> stopGracePeriod = stopGracePeriod(value, source, lineNumber);
        case REPLICAS -> replicas = replicas(value, source, lineNumber);
        case MEMORY -> memory = memory(value, source, lineNumber);
        case IMAGE_DEFAULTS -> imageDefaults = imageDefaults(value, source, lineNumber);
        case INHERIT_SETTINGS ->
            inheritSettings = inheritSettings(value, source, lineNumber, variantFile);
        case ROUTES -> routes = routes(value, source, lineNumber);
        case UPSTREAM_PORT -> upstreamPort = upstreamPort(value, source, lineNumber);
        case HOST -> host = host(value, source, lineNumber);
        case NAVIGATION_ENTRIES ->
            navigationEntries = navigationEntries(value, source, lineNumber);
        case NAVIGATION -> navigationEntries = List.of(navigation(value, source, lineNumber));
        case API_DOCS -> apiDocs = apiDocs(value, source, lineNumber);
        case INGRESS -> {
          ingress = ingress(value, source, lineNumber);
          ingressLine = lineNumber;
        }
        case TLS -> tlsWildcard = tls(value, source, lineNumber);
        case PUBLIC_NAME -> publicName = bool(key, value, source, lineNumber);
        case DNS_RESOLVER -> dnsResolver = bool(key, value, source, lineNumber);
        case CERTIFICATE_RELOAD -> {
          certificateReload = AccessShape.CertificateReload.of(value);
          if (certificateReload == null) {
            throw error(
                source,
                lineNumber,
                "`" + CERTIFICATE_RELOAD + "` must be `memory` or `restart`, got: " + value);
          }
          certificateReloadLine = lineNumber;
        }
        case TAKES_OVER_PUBLISHES_FROM -> {
          try {
            takesOverPublishesFrom = PdIdentifiers.requireName(value, TAKES_OVER_PUBLISHES_FROM);
          } catch (RuntimeException e) {
            throw error(source, lineNumber, e.getMessage());
          }
        }
        case TAKES_HOST_FROM -> {
          try {
            takesHostFrom = PdIdentifiers.requireName(value, TAKES_HOST_FROM);
          } catch (RuntimeException e) {
            throw error(source, lineNumber, e.getMessage());
          }
        }
        default ->
            throw error(
                source,
                lineNumber,
                "unknown key `"
                    + key
                    + "` — this file knows "
                    + APPLICATION
                    + ", "
                    + RENAMED_FROM
                    + ", "
                    + RETIRED_TARGET
                    + ", "
                    + AVAILABLE_ON_ENV
                    + ", "
                    + DEPLOY_BRANCHES
                    + ", "
                    + HEALTH_PATH
                    + ", "
                    + HEALTH_CMD
                    + ", "
                    + RESOURCES
                    + ", "
                    + VOLUMES
                    + ", "
                    + BINDS
                    + ", "
                    + PUBLISHES
                    + ", "
                    + ALIASES
                    + ", "
                    + UPDATE_ORDER
                    + ", "
                    + PUBLISH_MODE
                    + ", "
                    + EXPOSURE
                    + ", "
                    + CAP_ADD
                    + ", "
                    + IMAGE
                    + ", "
                    + VARIANTS
                    + ", "
                    + SYSCTLS
                    + ", "
                    + STOP_GRACE_PERIOD
                    + ", "
                    + REPLICAS
                    + ", "
                    + MEMORY
                    + ", "
                    + IMAGE_DEFAULTS
                    + ", "
                    + INHERIT_SETTINGS
                    + ", "
                    + ROUTES
                    + ", "
                    + UPSTREAM_PORT
                    + ", "
                    + HOST
                    + ", "
                    + NAVIGATION_ENTRIES
                    + ", "
                    + NAVIGATION
                    + ", "
                    + API_DOCS
                    + ", "
                    + INGRESS
                    + ", "
                    + TLS
                    + ", "
                    + PUBLIC_NAME
                    + ", "
                    + DNS_RESOLVER
                    + ", "
                    + TAKES_OVER_PUBLISHES_FROM
                    + ", "
                    + TAKES_HOST_FROM
                    + " and "
                    + CERTIFICATE_RELOAD);
      }
    }

    if (ingress == AccessShape.Ingress.DIRECT && !tlsWildcard) {
      throw error(
          source,
          ingressLine,
          "`"
              + INGRESS
              + ": direct` needs `"
              + TLS
              + ": "
              + TLS_WILDCARD
              + "` — clients then reach the service itself, and it must serve TLS (qits-3260)");
    }
    if (certificateReloadLine > 0 && !tlsWildcard) {
      throw error(
          source,
          certificateReloadLine,
          "`"
              + CERTIFICATE_RELOAD
              + "` needs `"
              + TLS
              + ": "
              + TLS_WILDCARD
              + "` — only such a service is handed the certificate (qits-3258)");
    }
    if (exposure == DeploymentDriver.Exposure.ISOLATED) {
      // On no overlay network (qits-3523): nothing in the platform reaches it and it reaches
      // nothing, so every key that is a statement about the networks is refused.
      String needsANetwork =
          !routes.isEmpty()
              ? ROUTES + "` (no edge reaches it)"
              : !aliases.isEmpty()
                  ? ALIASES + "` (it is on no network to be named on)"
                  : !resources.isEmpty()
                      ? RESOURCES + "` (it can reach no database and no idp)"
                      : ingress != AccessShape.Ingress.UNSET
                          ? INGRESS + "` (it has no address for qits-dns to answer)"
                          : dnsResolver ? DNS_RESOLVER + "` (no service can reach it)" : null;
      if (needsANetwork != null) {
        throw new SpecException(
            source
                + ": `"
                + EXPOSURE
                + ": "
                + DeploymentDriver.Exposure.ISOLATED.wire()
                + "` is attached to no network, so it takes no `"
                + needsANetwork
                + " (qits-3523)");
      }
    }
    if (takesOverPublishesFrom != null && publishes.isEmpty()) {
      throw new SpecException(
          source
              + ": `"
              + TAKES_OVER_PUBLISHES_FROM
              + "` needs `"
              + PUBLISHES
              + "` — there is no port to take over (qits-3259)");
    }
    if (takesHostFrom != null) {
      String why = null;
      if (takesHostFrom.equals(application)) {
        why = "names the application itself";
      } else if (host == null) {
        why = "needs `" + HOST + "`: there is no host to take";
      } else if (ingress != AccessShape.Ingress.DIRECT || publicName) {
        why = "needs `" + INGRESS + ": direct` and no `" + PUBLIC_NAME + "`: only qits-dns can hand a"
            + " name over, the edges cannot";
      } else if (("idp".equals(host) || "qits-idp".equals(takesHostFrom))
          && !("idp".equals(host)
              && "qits-idp".equals(takesHostFrom)
              && "qits-idp-goservice".equals(application))) {
        why = "is never allowed for the identity provider";
      }
      if (why != null) {
        throw new SpecException(source + ": `" + TAKES_HOST_FROM + "` " + why + " (qits-3560)");
      }
    }
    if (takesOverPublishesFrom != null && takesOverPublishesFrom.equals(application)) {
      throw new SpecException(
          source + ": `" + TAKES_OVER_PUBLISHES_FROM + "` names the application itself");
    }
    if (healthCmd != null && healthPath != null) {
      throw new SpecException(
          source
              + ": `"
              + HEALTH_CMD
              + "` and `"
              + HEALTH_PATH
              + "` are alternatives — the command replaces the HTTP probe rather than adjusting"
              + " it, so a file setting both says two things about one gate. Keep the one that"
              + " describes this image.");
    }
    for (ServiceExtras.Mount bind : binds) {
      for (DeploymentSpec.VolumeSpec volume : volumes) {
        if (volume.target().equals(bind.target())) {
          // Two statements about one directory, and swarm refuses the create outright. Neither
          // can win silently: the file contradicts itself, and only its author knows which half
          // was meant.
          throw error(
              source,
              bindsLine,
              "`"
                  + BINDS
                  + "` mounts `"
                  + bind.source()
                  + "` at `"
                  + bind.target()
                  + "`, which `"
                  + VOLUMES
                  + "` already mounts a volume at — one directory takes one mount");
        }
      }
    }
    if (replicas > 1) {
      String clash =
          !publishes.isEmpty()
              ? "`" + PUBLISHES + "`, and a host port has one binder"
              : seen.contains(PUBLISH_MODE) && publishMode == DeploymentDriver.PublishMode.HOST
                  ? "`" + PUBLISH_MODE + ": host`, and a host-mode port has one binder"
                  : updateOrder == DeploymentDriver.UpdateOrder.STOP_FIRST
                      ? "`"
                          + UPDATE_ORDER
                          + ": stop-first`, and an application that cannot run beside itself"
                          + " cannot run twice"
                      : null;
      if (clash != null) {
        throw new SpecException(
            source
                + ": `"
                + REPLICAS
                + ": "
                + replicas
                + "` asks for more than one task beside "
                + clash
                + " — drop one of the two (qits-2523)");
      }
    }
    if (application != null && !variantFile) {
      checkVolumeReaders(volumes, application, null, source);
    }
    if (renamedFrom != null && renamedFrom.equals(application)) {
      // Only visible when `application` is stated: with it absent the effective name is the
      // repository's, which this parser has never been told. The downstream arm is inert for that
      // case anyway — a claim is transferred only when it belongs to a DIFFERENT application — so
      // so this refusal is the half that CAN be seen here, answered where it can be seen.
      throw new SpecException(
          source
              + ": `"
              + RENAMED_FROM
              + "` names `"
              + renamedFrom
              + "`, which is what `"
              + APPLICATION
              + "` already says this deploys as — an application was not renamed from itself. Name"
              + " the application it USED to be called, or drop the key.");
    }
    if (seen.contains(NAVIGATION) && seen.contains(NAVIGATION_ENTRIES)) {
      throw new SpecException(
          source
              + ": `"
              + NAVIGATION
              + "` and `"
              + NAVIGATION_ENTRIES
              + "` are two answers to one question. `"
              + NAVIGATION_ENTRIES
              + "` is the one that can say more than one placement; keep it alone.");
    }
    if (!navigationEntries.isEmpty() && routes.isEmpty()) {
      throw new SpecException(
          source
              + ": `"
              + (seen.contains(NAVIGATION) ? NAVIGATION : NAVIGATION_ENTRIES)
              + "` needs at least one `"
              + ROUTES
              + "` entry — navigation has to lead to a published route");
    }
    // A public name needs no route (qits-3523): qits-dns writes it, and the service itself answers
    // on its published port.
    if (host != null && routes.isEmpty() && !publicName) {
      throw new SpecException(
          source
              + ": `"
              + HOST
              + "` needs at least one `"
              + ROUTES
              + "` entry — a host with nothing behind it serves nobody");
    }
    if (apiDocs != null && !underARoute(apiDocs, routes)) {
      throw new SpecException(
          source
              + ": `"
              + API_DOCS
              + "` must sit under one of the published `"
              + ROUTES
              + "` entries — a document nobody can reach describes nothing. Got `"
              + apiDocs
              + "` beside "
              + (routes.isEmpty() ? "no routes at all" : String.join(",", routes)));
    }
    return new DeploymentSpec(
        availableOnEnv,
        deployBranches,
        healthPath,
        healthCmd,
        resources,
        volumes,
        updateOrder,
        publishMode,
        routes,
        upstreamPort,
        host,
        // The retired singular asks for no host of its own: a file nobody has rewritten yet has to
        // keep behaving exactly as it did, and a host derived from it would put every application
        // on a vhost the release that ships this parser never promised.
        seen.contains(HOST) || seen.contains(NAVIGATION_ENTRIES),
        navigationEntries,
        apiDocs,
        application,
        renamedFrom,
        stopGracePeriod,
        new DeclaredShape(binds, publishes, aliases, capAdd, sysctls, replicas, memory),
        exposure,
        image,
        variants,
        imageDefaults,
        new DeploymentDriver.InheritedSettings(null, inheritSettings),
        new AccessShape(ingress, tlsWildcard, publicName, dnsResolver, takesOverPublishesFrom)
            .withCertificateReload(certificateReload)
            .withTakesHostFrom(takesHostFrom));
  }

  /**
   * The rules a VARIANT file is held to beyond the grammar, which only the caller can ask — this
   * parser never knows which file it is reading, nor which application the main file deploys as.
   *
   * <ul>
   *   <li>it must declare {@code application}, and not the main one's: a variant IS a second
   *       application, and one that named the main application would deploy over it;
   *   <li>it may not declare {@code variants} — a variant of a variant is a chain nothing reads;
   *   <li>it may not declare {@code renamed_from} — a rename cutover retires a predecessor, and a
   *       variant has none to retire.
   * </ul>
   *
   * @param variant the name in the main file's {@code variants:}
   * @param mainApplication the application the MAIN file deploys as
   * @throws SpecException naming the file and the rule
   */
  public static void checkVariant(
      DeploymentSpec spec, String variant, String mainApplication, String source) {
    if (spec.application() == null) {
      throw new SpecException(
          source
              + ": a variant file must declare `"
              + APPLICATION
              + "` — variant `"
              + variant
              + "` is an application of its own, beside "
              + mainApplication);
    }
    if (spec.application().equals(mainApplication)) {
      throw new SpecException(
          source
              + ": `"
              + APPLICATION
              + ": "
              + spec.application()
              + "` is the main file's own application — variant `"
              + variant
              + "` would deploy over it. Name a distinct one.");
    }
    if (!spec.variants().isEmpty()) {
      throw new SpecException(
          source + ": `" + VARIANTS + "` belongs in the main deployments.yml, never in a variant");
    }
    if (spec.renamedFrom() != null) {
      throw new SpecException(
          source
              + ": `"
              + RENAMED_FROM
              + "` is not allowed in a variant file — a variant has no predecessor to retire");
    }
    checkVolumeReaders(spec.volumes(), spec.application(), mainApplication, source);
    for (DeploymentSpec.VolumeSpec volume : spec.volumes()) {
      String owner =
          volume.scope() == DeploymentSpec.VolumeSpec.Scope.SHARED
              ? OWNED_SHARED_VOLUMES.get(volume.name())
              : null;
      if (owner != null && !volume.readOnly() && !owner.equals(mainApplication)) {
        throw new SpecException(
            source
                + ": `"
                + VOLUMES
                + "` may mount `"
                + volume.name()
                + "` read-write only in a variant of its owner "
                + owner
                + ", and this is a variant of "
                + mainApplication
                + " — write `"
                + SHARED
                + ":"
                + volume.name()
                + ":"
                + volume.target()
                + ":"
                + READ_ONLY
                + "`");
      }
    }
  }

  /**
   * Refuses a {@link #SHARED_VOLUME_READERS reader-bound} shared volume mounted by an application
   * that is neither one of its named readers nor a variant of its owner (qits-3259). Only the
   * deployer knows the effective application name of a file that does not state it, so {@code
   * DeployService} calls this too.
   *
   * @param application the application the file deploys as
   * @param mainApplication the main application when the file is a variant, else null
   */
  public static void checkVolumeReaders(
      List<DeploymentSpec.VolumeSpec> volumes,
      String application,
      String mainApplication,
      String source) {
    for (DeploymentSpec.VolumeSpec volume : volumes) {
      if (volume.scope() != DeploymentSpec.VolumeSpec.Scope.SHARED) {
        continue;
      }
      Set<String> readers = SHARED_VOLUME_READERS.get(volume.name());
      if (readers == null || readers.contains(application)) {
        continue;
      }
      String owner = OWNED_SHARED_VOLUMES.get(volume.name());
      if (mainApplication != null && mainApplication.equals(owner)) {
        continue;
      }
      throw new SpecException(
          source
              + ": `"
              + VOLUMES
              + "` names `"
              + volume.name()
              + "`, which only "
              + String.join(", ", new java.util.TreeSet<>(readers))
              + " and variants of "
              + owner
              + " may mount — it holds a secret of "
              + owner
              + ", and "
              + application
              + " is not one of them (qits-3259)");
    }
  }

  /**
   * Refuses a guarded shared volume mounted from the wrong repository (qits-3259): a read-write
   * mount of an {@link #OWNED_SHARED_VOLUMES owned} volume needs the owner's repository, and any
   * mount of a {@link #SHARED_VOLUME_READERS reader-bound} one needs the repository of the owner (for
   * the owner's variants) or of the named reader. The plain read-only mount of an owned volume that
   * binds no readers ({@code qits-edge-letsencrypt}) is not checked. A release that does not say
   * which repository it came from is refused a guarded mount.
   *
   * @param repository {@code <project slug>/<repository name>} of the release, or null when unknown
   */
  public static void checkVolumeRepository(
      List<DeploymentSpec.VolumeSpec> volumes,
      String application,
      String mainApplication,
      String repository,
      String source) {
    for (DeploymentSpec.VolumeSpec volume : volumes) {
      if (volume.scope() != DeploymentSpec.VolumeSpec.Scope.SHARED) {
        continue;
      }
      String owner = OWNED_SHARED_VOLUMES.get(volume.name());
      if (owner == null) {
        continue;
      }
      boolean readerBound = SHARED_VOLUME_READERS.containsKey(volume.name());
      if (volume.readOnly() && !readerBound) {
        continue;
      }
      String claimant =
          !volume.readOnly() || owner.equals(mainApplication) ? owner : application;
      String wanted = VOLUME_APPLICATION_REPOSITORIES.get(claimant);
      if (wanted != null && wanted.equals(repository)) {
        continue;
      }
      throw new SpecException(
          source
              + ": `"
              + VOLUMES
              + "` names `"
              + volume.name()
              + "` as "
              + claimant
              + ", which only the repository "
              + (wanted == null ? "(none)" : wanted)
              + " may release — this release came from "
              + (repository == null ? "a repository it did not name" : repository)
              + " (qits-3259)");
    }
  }

  /**
   * {@code cap_add}: capabilities by docker's name without the {@code CAP_} prefix, comma-separated,
   * each out of {@link #ALLOWED_CAPABILITIES}. A {@code CAP_}-prefixed spelling is refused with the
   * spelling to use, a repeated one as a duplicate, and anything outside the list by naming it.
   */
  private static List<String> capAdd(String value, String source, int line) {
    List<String> declared = new ArrayList<>();
    for (String candidate : value.split(",", -1)) {
      String capability = candidate.strip();
      if (capability.isBlank()) {
        throw error(source, line, "`" + CAP_ADD + "` has a blank entry");
      }
      if (capability.startsWith("CAP_")) {
        throw error(
            source,
            line,
            "`"
                + CAP_ADD
                + "` names a capability without its `CAP_` prefix — write `"
                + capability.substring(4)
                + "`, got: "
                + capability);
      }
      if (!CAPABILITY.matcher(capability).matches()) {
        throw error(
            source,
            line,
            "`" + CAP_ADD + "` entries are upper-case capability names like NET_ADMIN, got: "
                + capability);
      }
      if (!ALLOWED_CAPABILITIES.contains(capability)) {
        throw error(
            source,
            line,
            "`"
                + CAP_ADD
                + "` may grant "
                + String.join(", ", new java.util.TreeSet<>(ALLOWED_CAPABILITIES))
                + " and nothing else, got: "
                + capability);
      }
      if (declared.contains(capability)) {
        throw error(source, line, "`" + CAP_ADD + "` names `" + capability + "` twice");
      }
      declared.add(capability);
    }
    return List.copyOf(declared);
  }

  /**
   * {@code sysctls}: comma-separated {@code <name>=<value>} pairs, each out of {@link
   * #ALLOWED_SYSCTLS}, spaces around the {@code =} tolerated and dropped. A blank entry, one without
   * {@code =}, one outside the list, or one name twice is refused.
   */
  private static List<String> sysctls(String value, String source, int line) {
    List<String> declared = new ArrayList<>();
    Set<String> names = new HashSet<>();
    String allowed = String.join(", ", new java.util.TreeSet<>(ALLOWED_SYSCTLS));
    for (String candidate : value.split(",", -1)) {
      String entry = candidate.strip();
      if (entry.isBlank()) {
        throw error(source, line, "`" + SYSCTLS + "` has a blank entry");
      }
      int equals = entry.indexOf('=');
      if (equals < 1 || equals == entry.length() - 1) {
        throw error(
            source,
            line,
            "`" + SYSCTLS + "` entries are `<name>=<value>`, one of " + allowed + ", got: " + entry);
      }
      String name = entry.substring(0, equals).strip();
      String pair = name + "=" + entry.substring(equals + 1).strip();
      if (!ALLOWED_SYSCTLS.contains(pair)) {
        throw error(
            source,
            line,
            "`" + SYSCTLS + "` may set " + allowed + " and nothing else, got: " + entry);
      }
      if (!names.add(name)) {
        throw error(source, line, "`" + SYSCTLS + "` names `" + name + "` twice");
      }
      declared.add(pair);
    }
    return List.copyOf(declared);
  }

  /**
   * {@code image_defaults}: comma-separated {@code KEY=value} pairs, in the order written. The key
   * is held to the settings door's own rule ({@link Settings#requireKey}), because it is compared
   * against a stored setting key and one outside that rule could match no row; the value is what
   * follows the first {@code =}, stripped, and must not be empty — an empty default is a statement
   * this key does not make, and an empty row compared against it would retire on a typo.
   *
   * <p>A key of the deployer's own family ({@link DeploymentDriver#keptByTheDeployer} — the
   * identity and telemetry variables, anything under {@code QITS_RESOURCE_}) is refused too
   * (qits-2048): the driver writes those itself and its update never {@code --env-rm}s one, so a
   * declared default there could delete a row while the container went on carrying the variable — a
   * retirement nothing performs.
   */
  private static Map<String, String> imageDefaults(String value, String source, int line) {
    Map<String, String> declared = new LinkedHashMap<>();
    for (String candidate : value.split(",", -1)) {
      String entry = candidate.strip();
      if (entry.isBlank()) {
        throw error(source, line, "`" + IMAGE_DEFAULTS + "` has a blank entry");
      }
      int equals = entry.indexOf('=');
      if (equals < 0) {
        throw error(
            source,
            line,
            "`"
                + IMAGE_DEFAULTS
                + "` entries are `<KEY>=<value>`, the variable and the value the image ships as its"
                + " own default, got: "
                + entry);
      }
      String key = entry.substring(0, equals).strip();
      String defaultValue = entry.substring(equals + 1).strip();
      try {
        Settings.requireKey(key);
      } catch (RuntimeException e) {
        throw error(
            source,
            line,
            "`"
                + IMAGE_DEFAULTS
                + "` keys are setting keys — [A-Z_][A-Z0-9_]*, at most "
                + Settings.KEY_MAX_LENGTH
                + " characters — got: "
                + entry);
      }
      if (DeploymentDriver.keptByTheDeployer(key)) {
        throw error(
            source,
            line,
            "`"
                + IMAGE_DEFAULTS
                + "` names `"
                + key
                + "`, which the deployer writes itself and an update never removes — it is no"
                + " setting an image default can retire, got: "
                + entry);
      }
      if (defaultValue.isEmpty()) {
        throw error(
            source,
            line,
            "`"
                + IMAGE_DEFAULTS
                + "` names `"
                + key
                + "` with an empty value — state the value the image ships, got: "
                + entry);
      }
      if (declared.putIfAbsent(key, defaultValue) != null) {
        throw error(source, line, "`" + IMAGE_DEFAULTS + "` names `" + key + "` twice");
      }
    }
    return Collections.unmodifiableMap(declared);
  }

  /** {@code image}: one docker repository path segment, the application's own charset. */
  private static String image(String value, String source, int line) {
    try {
      return PdIdentifiers.requireName(value, IMAGE);
    } catch (RuntimeException e) {
      throw error(
          source,
          line,
          "`"
              + IMAGE
              + "` is one lowercase image name — letters, digits and inner dashes, at most 63"
              + " characters — because it is the path segment of qits/<image>:<version>. Got: "
              + value);
    }
  }

  /**
   * {@code inherit_settings}: setting keys, comma-separated, none twice — the main application's
   * settings this variant's container gets (qits-2784). Only a variant file may say it: a main file
   * has no main application to inherit from. A key the deployer writes itself is no setting at all,
   * so it cannot be inherited either.
   */
  private static List<String> inheritSettings(
      String value, String source, int line, boolean variantFile) {
    if (!variantFile) {
      throw error(
          source,
          line,
          "`"
              + INHERIT_SETTINGS
              + "` belongs in a variant file, deployments.<variant>.yml — a main application has no"
              + " main application to inherit settings from");
    }
    List<String> declared = new ArrayList<>();
    for (String candidate : value.split(",", -1)) {
      String key = candidate.strip();
      if (key.isBlank()) {
        throw error(source, line, "`" + INHERIT_SETTINGS + "` has a blank entry");
      }
      try {
        Settings.requireKey(key);
      } catch (RuntimeException e) {
        throw error(
            source,
            line,
            "`"
                + INHERIT_SETTINGS
                + "` names setting keys — [A-Z_][A-Z0-9_]*, at most "
                + Settings.KEY_MAX_LENGTH
                + " characters — got: "
                + key);
      }
      if (DeploymentDriver.keptByTheDeployer(key)) {
        throw error(
            source,
            line,
            "`"
                + INHERIT_SETTINGS
                + "` names `"
                + key
                + "`, which the deployer writes itself — it is no setting to inherit");
      }
      if (declared.contains(key)) {
        throw error(source, line, "`" + INHERIT_SETTINGS + "` names `" + key + "` twice");
      }
      declared.add(key);
    }
    return List.copyOf(declared);
  }

  /** {@code variants}: names, comma-separated, each {@link #VARIANT_NAME}, none twice. */
  private static List<String> variants(String value, String source, int line) {
    List<String> declared = new ArrayList<>();
    for (String candidate : value.split(",", -1)) {
      String variant = candidate.strip();
      if (variant.isBlank()) {
        throw error(source, line, "`" + VARIANTS + "` has a blank entry");
      }
      if (!VARIANT_NAME.matcher(variant).matches()) {
        throw error(
            source,
            line,
            "`"
                + VARIANTS
                + "` names are a lowercase letter, then lowercase letters, digits and dashes, at"
                + " most 31 characters — the <name> of deployments.<name>.yml — got: "
                + variant);
      }
      if (declared.contains(variant)) {
        throw error(source, line, "`" + VARIANTS + "` names `" + variant + "` twice");
      }
      declared.add(variant);
    }
    return List.copyOf(declared);
  }

  /**
   * The name this repository deploys as. Checked with {@link PdIdentifiers#requireName}, the rule
   * every STORED name of this platform already passes, because that is what this value becomes: a
   * catalogue row's unique name, a docker service name, a network alias, an image path segment and
   * the tail of a postgres identifier. Uppercase, dots, slashes and spaces are all outside that
   * charset, so two names differing only in case cannot both be written.
   */
  private static String application(String value, String source, int line) {
    try {
      return PdIdentifiers.requireName(value, APPLICATION);
    } catch (RuntimeException e) {
      throw error(
          source,
          line,
          "`"
              + APPLICATION
              + "` is one lowercase name — letters, digits and inner dashes, at most 63 characters"
              + " — because it becomes a service name, a network alias, an image path segment and"
              + " a database name. Got: "
              + value);
    }
  }

  /**
   * The application name this one used to carry — a <b>declared predecessor</b>, and the only thing
   * that turns "the database is already provisioned for somebody else" from a refusal into a
   * transfer. See the class javadoc for why it is a declaration rather than an inference.
   *
   * <p>Checked with {@link PdIdentifiers#requireName}, the same rule {@code application} takes, and
   * for a reason that is one step removed from that one: this value is never stored and never
   * becomes an argv — it is <b>compared</b> against a stored application name. A value the charset
   * refuses is therefore a value that could match no row this schema has ever written, so a file
   * carrying one is asking for a transfer that cannot happen. Saying so at the line beats a
   * deployment that fails at provisioning with the collision message and no hint that the key was
   * the problem.
   */
  private static String renamedFrom(String value, String source, int line) {
    try {
      return PdIdentifiers.requireName(value, RENAMED_FROM);
    } catch (RuntimeException e) {
      throw error(
          source,
          line,
          "`"
              + RENAMED_FROM
              + "` is one lowercase application name — letters, digits and inner dashes, at most 63"
              + " characters — because it is compared against the application name a resource claim"
              + " was recorded under. Got: "
              + value);
    }
  }

  /** Under a published route: the route itself, or a path below it. */
  private static boolean underARoute(String path, List<String> routes) {
    for (String route : routes) {
      if (path.equals(route) || path.startsWith(route.endsWith("/") ? route : route + "/")) {
        return true;
      }
    }
    return false;
  }

  /** Public path prefixes, one per comma-separated entry. Navigation belongs to the first route. */
  private static List<String> routes(String value, String source, int line) {
    List<String> declared = new ArrayList<>();
    Set<String> seenRoutes = new HashSet<>();
    for (String candidate : value.split(",", -1)) {
      String path = candidate.strip();
      if (!path.matches("/(?:[a-z0-9]+(?:-[a-z0-9]+)*)?(?:/[a-z0-9]+(?:-[a-z0-9]+)*)*")) {
        throw error(
            source,
            line,
            "`" + ROUTES + "` entries are absolute lowercase path prefixes, got: " + path);
      }
      if (!seenRoutes.add(path)) {
        throw error(source, line, "`" + ROUTES + "` names `" + path + "` twice");
      }
      declared.add(path);
    }
    return List.copyOf(declared);
  }

  /**
   * {@code memory:} — a size {@link #memoryBytes} can read, kept as written. Refused rather than
   * dropped, like every value here: a typo answered with "no limit" is the unbounded heap this key
   * exists to stop, with nothing to read about why.
   */
  private static String memory(String value, String source, int line) {
    if (memoryBytes(value) < 0) {
      throw error(
          source,
          line,
          "`"
              + MEMORY
              + "` must be a whole size of at least 6m in docker's spelling — a number with an"
              + " optional unit b, k, m or g, such as `512m` or `1g` — got: "
              + value);
    }
    return value;
  }

  /**
   * The bytes a {@code memory:} value names, or -1 when it is not one this file accepts: not in
   * {@link #MEMORY_SIZE}'s spelling, too large for a long, or below {@link #MIN_MEMORY_BYTES}.
   * Public so the driver re-checks the value at the argv, the capabilities' rule.
   */
  public static long memoryBytes(String value) {
    Matcher matcher = value == null ? null : MEMORY_SIZE.matcher(value);
    if (matcher == null || !matcher.matches()) {
      return -1;
    }
    long unit =
        switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
          case "k" -> 1024L;
          case "m" -> 1024L * 1024;
          case "g" -> 1024L * 1024 * 1024;
          default -> 1L;
        };
    try {
      long bytes = Math.multiplyExact(Long.parseLong(matcher.group(1)), unit);
      return bytes < MIN_MEMORY_BYTES ? -1 : bytes;
    } catch (ArithmeticException e) {
      return -1;
    }
  }

  /** {@code replicas:} — a whole number from 1 to {@link DeclaredShape#MAX_REPLICAS}. */
  private static int replicas(String value, String source, int line) {
    try {
      int replicas = Integer.parseInt(value);
      if (replicas < 1 || replicas > DeclaredShape.MAX_REPLICAS) {
        throw new NumberFormatException();
      }
      return replicas;
    } catch (NumberFormatException e) {
      throw error(
          source,
          line,
          "`"
              + REPLICAS
              + "` must be an integer from 1 to "
              + DeclaredShape.MAX_REPLICAS
              + ", got: "
              + value);
    }
  }

  private static int upstreamPort(String value, String source, int line) {
    try {
      int port = Integer.parseInt(value);
      if (port < 1 || port > 65535) {
        throw new NumberFormatException();
      }
      return port;
    } catch (NumberFormatException e) {
      throw error(
          source,
          line,
          "`" + UPSTREAM_PORT + "` must be an integer from 1 to 65535, got: " + value);
    }
  }

  /**
   * The retired singular, mapped onto the list that replaced it: one entry in the {@code system}
   * slot, which is where a flat menu's options always were. The final colon is the separator, so a
   * visible label may itself contain one.
   */
  private static NavigationEntry navigation(String value, String source, int line) {
    int separator = value.lastIndexOf(':');
    String label = separator < 1 ? "" : value.substring(0, separator).strip();
    String positionText = separator < 0 ? "" : value.substring(separator + 1).strip();
    if (label.isBlank() || label.length() > 120 || label.indexOf('\n') >= 0 || label.indexOf('\r') >= 0) {
      throw error(
          source,
          line,
          "`" + NAVIGATION + "` needs a non-blank label of at most 120 characters");
    }
    try {
      int position = Integer.parseInt(positionText);
      if (position < 1) {
        throw new NumberFormatException();
      }
      return new NavigationEntry(LEGACY_SLOT, label, position);
    } catch (NumberFormatException e) {
      throw error(
          source,
          line,
          "`" + NAVIGATION + "` ends with a positive position, got: " + value);
    }
  }

  /**
   * Where an application asks to appear: {@code <slot>.<Label>:<position>[=<subpath>]},
   * comma-separated, <b>read from the right</b> — the last colon separates the tail, the tail's
   * first {@code =} separates the position from the optional subpath, the last dot of what remains
   * separates the label. That order is the grammar's whole trick: a label may carry a colon or an
   * equals sign ({@code services.details.CI:v2:1}) because the tail was already taken off the end,
   * and the slot stays a closed word because the label was already taken off the front of nothing.
   * The subpath's own charset has no colon, dot or comma, which is what keeps every separator here
   * safe around it.
   *
   * <p>A blank entry, an unknown slot and a second entry for one {@code (slot, label)} pair are all
   * errors. The slot is quoted back with the whole vocabulary, because a typo here is an application
   * that silently appears nowhere.
   *
   * <p><b>The claim is the pair, not the slot.</b> One application legitimately contributes several
   * ROWS to one heading — qits-workspaces hangs Workspaces and Editor under the project node — and
   * the slot alone as the key refused that spec outright. What stays refused is the same label
   * twice in one slot, which is one row asked for twice and no shell can draw two of. Positions are
   * NOT part of the key: {@link NavigationEntry} says a repeated number is an ordinary tie the
   * consumer breaks by label, and it already breaks that tie between applications, so refusing it
   * within one would be a rule the document does not have.
   */
  private static List<NavigationEntry> navigationEntries(String value, String source, int line) {
    List<NavigationEntry> declared = new ArrayList<>();
    Set<String> claimed = new HashSet<>();
    for (String candidate : value.split(",", -1)) {
      String entry = candidate.strip();
      if (entry.isBlank()) {
        throw error(source, line, "`" + NAVIGATION_ENTRIES + "` has a blank entry");
      }
      int colon = entry.lastIndexOf(':');
      String tail = colon < 0 ? "" : entry.substring(colon + 1);
      int equals = tail.indexOf('=');
      String positionText = (equals < 0 ? tail : tail.substring(0, equals)).strip();
      String subpath = equals < 0 ? null : tail.substring(equals + 1).strip();
      int position;
      try {
        position = Integer.parseInt(positionText);
        if (colon < 1 || position < 1) {
          throw new NumberFormatException();
        }
      } catch (RuntimeException e) {
        throw error(
            source,
            line,
            "`"
                + NAVIGATION_ENTRIES
                + "` entries are `<slot>.<Label>:<position>[=<subpath>]` and the position is a"
                + " positive integer, got: "
                + entry);
      }
      if (subpath != null
          && (subpath.length() > SUBPATH_MAX_CHARS || !subpath.matches(SUBPATH))) {
        throw error(
            source,
            line,
            "`"
                + NAVIGATION_ENTRIES
                + "` subpaths are relative lowercase paths — segments of letters, digits and inner"
                + " dashes joined by `/`, no leading or trailing slash, at most "
                + SUBPATH_MAX_CHARS
                + " characters — got: "
                + entry);
      }
      String placement = entry.substring(0, colon).strip();
      int dot = placement.lastIndexOf('.');
      if (dot < 0) {
        // No dot at all: the entry named no slot, so the vocabulary is what it is missing.
        throw unknownSlot(entry, entry, source, line);
      }
      String label = placement.substring(dot + 1).strip();
      String slot = placement.substring(0, dot).strip();
      if (label.isBlank()
          || label.length() > LABEL_MAX_CHARS
          || label.indexOf('\n') >= 0
          || label.indexOf('\r') >= 0) {
        throw error(
            source,
            line,
            "`"
                + NAVIGATION_ENTRIES
                + "` needs a non-blank label of at most "
                + LABEL_MAX_CHARS
                + " characters after the slot, got: "
                + entry);
      }
      if (!SLOTS.contains(slot)) {
        throw unknownSlot(slot, entry, source, line);
      }
      if (!claimed.add(slot + "." + label)) {
        throw error(
            source,
            line,
            "`" + NAVIGATION_ENTRIES + "` claims `" + slot + "." + label + "` twice");
      }
      declared.add(new NavigationEntry(slot, label, position, subpath));
    }
    return List.copyOf(declared);
  }

  /** The vocabulary, quoted back at whatever was written instead of one of its words. */
  private static SpecException unknownSlot(String got, String entry, String source, int line) {
    return error(
        source,
        line,
        "`"
            + NAVIGATION_ENTRIES
            + "` knows the slots "
            + String.join(", ", SLOTS)
            + ", and an entry is `<slot>.<Label>:<position>[=<subpath>]`; got: "
            + (got.isBlank() ? entry : got));
  }

  /**
   * Where the browsable API document lives: an absolute lowercase path, never the bare root. That
   * it also sits under one of the published routes is a cross-key question, answered after the
   * whole file is read.
   */
  private static String apiDocs(String value, String source, int line) {
    if (value.length() > API_DOCS_MAX_CHARS || !value.matches(API_DOCS_PATH)) {
      throw error(
          source,
          line,
          "`"
              + API_DOCS
              + "` is an absolute lowercase path of at most "
              + API_DOCS_MAX_CHARS
              + " characters — segments of letters, digits and inner dashes, never `/` alone —"
              + " got: "
              + value);
    }
    return value;
  }

  /**
   * The one DNS label this application is served at. A label and never a name: the edge builds the
   * authority around it, so the same value describes the application on every environment and every
   * domain the platform has.
   */
  private static String host(String value, String source, int line) {
    if (!value.matches(HOST_LABEL)) {
      throw error(
          source,
          line,
          "`"
              + HOST
              + "` is one DNS label — lowercase letters, digits and inner dashes, at most 63"
              + " characters — got: "
              + value);
    }
    return value;
  }

  /**
   * The entries in the spelling a row stores them in, which is the file's own. One spelling for the
   * file, the column and psql means the snapshot a self-update announces from its successor's boot
   * cannot describe the deployment differently from the file it was read from.
   */
  public static String joinEntries(List<NavigationEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return null;
    }
    List<String> spelled = new ArrayList<>();
    for (NavigationEntry entry : entries) {
      spelled.add(
          entry.slot()
              + "."
              + entry.label()
              + ":"
              + entry.position()
              + (entry.subpath() == null ? "" : "=" + entry.subpath()));
    }
    return String.join(",", spelled);
  }

  /**
   * The stored spelling back into the list it was joined from, by the same rule the file is read
   * with. Blank is no entries — the answer most applications give.
   *
   * @throws SpecException on a value this parser did not write, which is a corrupted row rather
   *     than a repository's mistake
   */
  public static List<NavigationEntry> parseEntries(String stored) {
    if (stored == null || stored.isBlank()) {
      return List.of();
    }
    return navigationEntries(stored, "the stored navigation entries", 1);
  }

  /**
   * Where a published host port is held. Two values and no third, and the file spells them the way
   * docker does ({@code host}, {@code ingress}) so neither side has to translate.
   *
   * <p>Refused rather than defaulted, like every other value here. The difference between the two
   * is whether a replacement can start while its predecessor still serves, and a typo answered with
   * a silent default is exactly what this parser exists not to do.
   */
  private static DeploymentDriver.PublishMode publishMode(String value, String source, int line) {
    for (DeploymentDriver.PublishMode candidate : DeploymentDriver.PublishMode.values()) {
      if (candidate.spelling().equals(value)) {
        return candidate;
      }
    }
    throw error(
        source,
        line,
        "`"
            + PUBLISH_MODE
            + "` must be `"
            + DeploymentDriver.PublishMode.HOST.spelling()
            + "` or `"
            + DeploymentDriver.PublishMode.INGRESS.spelling()
            + "`, got: "
            + value);
  }

  /**
   * Which network the service joins and which edge routes it. Two values, case-sensitive, in the
   * spelling {@link DeploymentDriver.Exposure#wire()} puts on the event.
   *
   * <p><b>{@code both} is refused by name</b> (qits-2174): it was the third value, and it put one
   * service on qits-net and qits-private at once — a bridge between the two networks. Its own
   * sentence rather than the generic one, because a file that says it is no typo.
   *
   * <p>Refused rather than defaulted, like every other value here — and more sharply: a typo read
   * as {@code public} would put an application meant for the tunnel alone on the public edge.
   */
  private static DeploymentDriver.Exposure exposure(String value, String source, int line) {
    if (BOTH_EXPOSURE.equals(value)) {
      throw error(source, line, BOTH_REFUSAL);
    }
    for (DeploymentDriver.Exposure candidate : DeploymentDriver.Exposure.values()) {
      if (candidate.wire().equals(value)) {
        return candidate;
      }
    }
    throw error(
        source,
        line,
        "`"
            + EXPOSURE
            + "` must be `"
            + DeploymentDriver.Exposure.PUBLIC.wire()
            + "`, `"
            + DeploymentDriver.Exposure.PRIVATE.wire()
            + "` or `"
            + DeploymentDriver.Exposure.ISOLATED.wire()
            + "`, got: "
            + value);
  }

  /**
   * How long a stopped task keeps what it is serving: a duration in docker's spelling, more than
   * zero and at most {@link #MAX_STOP_GRACE_PERIOD}. See {@link #GRACE_DURATION} for the grammar.
   *
   * <p>Refused rather than defaulted, like every other value here: a typo answered with thirty
   * seconds is exactly the cut download this key exists to stop, with nothing to read about why.
   * Zero is refused as well, because it is not "no grace" to docker but an immediate SIGKILL.
   */
  private static Duration stopGracePeriod(String value, String source, int line) {
    Matcher matcher = GRACE_DURATION.matcher(value);
    Duration grace = null;
    if (!value.isEmpty() && matcher.matches()) {
      try {
        grace =
            Duration.ofHours(group(matcher, 1))
                .plusMinutes(group(matcher, 2))
                .plusSeconds(group(matcher, 3))
                .plusMillis(group(matcher, 4));
      } catch (ArithmeticException e) {
        grace = null;
      }
    }
    if (grace == null || grace.isZero() || grace.isNegative()) {
      throw error(
          source,
          line,
          "`"
              + STOP_GRACE_PERIOD
              + "` must be a duration above zero in docker's spelling — `90s`, `10m`, `9m30s`,"
              + " `1h` — got: "
              + value);
    }
    if (grace.compareTo(MAX_STOP_GRACE_PERIOD) > 0) {
      throw error(
          source,
          line,
          "`"
              + STOP_GRACE_PERIOD
              + "` may be at most 1h — under stop-first every other deployment waits it out —"
              + " got: "
              + value);
    }
    return grace;
  }

  /** One unit's count, or zero for a unit the value did not name. */
  private static long group(Matcher matcher, int group) {
    String digits = matcher.group(group);
    if (digits == null) {
      return 0;
    }
    if (digits.length() > 9) {
      // Far past the ceiling in any unit, and short of overflowing the arithmetic above.
      throw new ArithmeticException(digits);
    }
    return Long.parseLong(digits);
  }

  /**
   * How a replacement may overlap what it replaces. Two values and no third: the file is written by
   * a person in the orchestrator's own spelling ({@code start-first}, {@code stop-first}) and the
   * enum is read by a machine, so neither has to spell the other's convention.
   *
   * <p>An unrecognised value is refused rather than defaulted, like every other value here: the
   * difference between the two is whether an application is ever two processes at once, and
   * answering that with a silent default is exactly what this parser exists not to do.
   */
  private static DeploymentDriver.UpdateOrder updateOrder(String value, String source, int line) {
    for (DeploymentDriver.UpdateOrder candidate : DeploymentDriver.UpdateOrder.values()) {
      if (candidate.spelling().equals(value)) {
        return candidate;
      }
    }
    throw error(
        source,
        line,
        "`"
            + UPDATE_ORDER
            + "` must be `"
            + DeploymentDriver.UpdateOrder.START_FIRST.spelling()
            + "` or `"
            + DeploymentDriver.UpdateOrder.STOP_FIRST.spelling()
            + "`, got: "
            + value);
  }

  /**
   * The resources a repository asks to have provisioned before its container starts:
   * {@code postgresql:<name>[:<database>]} or {@code idp:client}, comma-separated. One line,
   * because this file has no YAML sequences — and neither a type, a name nor a database may
   * contain a comma or a colon, which is what makes both separators safe.
   *
   * <p>A missing third segment on a {@code postgresql} entry means "the convention", not "no
   * database": the default is {@code qits_} plus the application name without its {@code qits-}
   * prefix, and it is resolved by {@code DeployService.register}, which is the first caller that
   * knows the application's name. Null travels out of here as that statement.
   *
   * <p>{@code idp:client} names no resource of its own — there is one idp per platform, so there is
   * nothing to name — and its resource name is the fixed word {@code idp}, which is why {@code
   * postgresql:idp} is refused: a repository cannot shadow the reserved name with the other type.
   *
   * <p>Both duplicates are refused, and only one of the two postgres cases can be caught here. A
   * repeated <b>name</b> would make one env triple silently win over another (this also catches
   * {@code idp:client} written twice, since its name is always {@code idp}); a repeated
   * <b>literal database</b> would point two of a repository's own resources at one store. The
   * second form a defaulted database can also take — two resources whose names both default to the
   * same thing — is caught after resolution, where the defaults exist.
   */
  private static List<DeploymentSpec.ResourceSpec> resources(String value, String source, int line) {
    List<DeploymentSpec.ResourceSpec> declared = new ArrayList<>();
    Set<String> names = new HashSet<>();
    Set<String> databases = new HashSet<>();
    for (String candidate : value.split(",", -1)) {
      String entry = candidate.strip();
      if (entry.isBlank()) {
        // `resources:` with nothing after it, or a trailing comma: a writer who meant to say
        // something. A silent empty answer is exactly what this parser exists to refuse.
        throw error(source, line, "`" + RESOURCES + "` has a blank entry");
      }
      String[] parts = entry.split(":", -1);
      if (parts.length < 2 || parts.length > 3) {
        throw error(
            source,
            line,
            "`"
                + RESOURCES
                + "` entries are `"
                + POSTGRESQL
                + ":<name>[:<database>]` or `"
                + IDP
                + ":"
                + IDP_CLIENT
                + "`, got: "
                + entry);
      }
      if (IDP.equals(parts[0])) {
        if (parts.length != 2 || !IDP_CLIENT.equals(parts[1])) {
          throw error(
              source,
              line,
              "`" + RESOURCES + "` knows only `" + IDP + ":" + IDP_CLIENT + "` for the type `" + IDP
                  + "`, got: " + entry);
        }
        if (!names.add(IDP)) {
          throw error(source, line, "`" + RESOURCES + "` names `" + IDP + "` twice");
        }
        declared.add(
            new DeploymentSpec.ResourceSpec(IDP, null, DeploymentSpec.ResourceSpec.Type.IDP_CLIENT));
        continue;
      }
      if (!POSTGRESQL.equals(parts[0])) {
        throw error(
            source,
            line,
            "`"
                + RESOURCES
                + "` knows the types `"
                + POSTGRESQL
                + "` and `"
                + IDP
                + "` and no others, got: "
                + parts[0]);
      }
      String name;
      try {
        name = PdIdentifiers.requireResourceName(parts[1]);
      } catch (RuntimeException e) {
        throw error(
            source,
            line,
            "`"
                + RESOURCES
                + "` names are lowercase letters, digits and inner dashes (max 32), got: "
                + parts[1]);
      }
      if (IDP.equals(name)) {
        throw error(
            source,
            line,
            "`" + RESOURCES + "` name `" + IDP + "` is reserved for `" + IDP + ":" + IDP_CLIENT + "`");
      }
      String database = null;
      if (parts.length == 3) {
        try {
          database = PdIdentifiers.requireDatabaseName(parts[2]);
        } catch (RuntimeException e) {
          throw error(
              source,
              line,
              "`"
                  + RESOURCES
                  + "` databases are `qits_` followed by lowercase letters, digits and underscores"
                  + " (max 63), got: "
                  + parts[2]);
        }
      }
      if (!names.add(name)) {
        throw error(source, line, "`" + RESOURCES + "` names `" + name + "` twice");
      }
      if (database != null && !databases.add(database)) {
        throw error(source, line, "`" + RESOURCES + "` names the database `" + database + "` twice");
      }
      declared.add(new DeploymentSpec.ResourceSpec(name, database));
    }
    return List.copyOf(declared);
  }

  /**
   * The volumes a repository asks to have mounted into its container: {@code
   * private:<name>:<target>[:ro]} or {@code shared:<volume>:<target>[:ro]}, comma-separated. One
   * line, because this file has no YAML sequences — and neither a scope, a name nor a target may
   * contain a comma or a colon, which is what makes both separators safe.
   *
   * <p><b>A {@code private} volume's name is DERIVED and this parser deliberately cannot finish
   * it.</b> What travels out of here is the {@code <name>} segment alone; the volume is {@code
   * <application>-<name>}, resolved by {@code DeployService.register} — the first caller that knows
   * the application's name — exactly as a resource's defaulted database is. That derivation is the
   * isolation: a repository that could write a literal volume name could write a sibling's.
   *
   * <p><b>A {@code shared} volume is named in full, out of a closed vocabulary.</b> It is the
   * platform's rather than this application's, so there is nothing to derive it from — and an
   * unknown one is refused with the whole list quoted back, because docker answers an unknown
   * volume name by creating an empty one, and a container that boots with an empty volume passes
   * its health gate and has lost its data.
   *
   * <p><b>There is no {@code bind} word here.</b> A host path is a different statement from a
   * volume — its name is not derived and not drawn from a closed list — so it has a key of its own,
   * {@link #binds}, rather than a third scope here. See the class javadoc.
   *
   * <p>{@code :ro} is the only option, which is {@link ServiceExtras.Mount}'s grammar and not a
   * narrowing of it. Both duplicates are refused: a repeated <b>target</b> would be two volumes over
   * one directory, which no orchestrator can honour, and a repeated <b>name</b> would be one volume
   * asked for twice — the second mount point a person meant to write elsewhere.
   *
   * <p>An {@link #OWNED_SHARED_VOLUMES owned} shared volume must carry {@code :ro} in a main file;
   * in a variant file ({@code variantFile}) it may go without, and {@link #checkVariant} then holds
   * that the variant's main application is its owner.
   */
  private static List<DeploymentSpec.VolumeSpec> volumes(
      String value, String source, int line, boolean variantFile) {
    List<DeploymentSpec.VolumeSpec> declared = new ArrayList<>();
    Set<String> names = new HashSet<>();
    Set<String> targets = new HashSet<>();
    for (String candidate : value.split(",", -1)) {
      String entry = candidate.strip();
      if (entry.isBlank()) {
        // `volumes:` with nothing after it, or a trailing comma: a writer who meant to say
        // something. A silent empty answer is exactly what this parser exists to refuse.
        throw error(source, line, "`" + VOLUMES + "` has a blank entry");
      }
      String[] parts = entry.split(":", -1);
      if (parts.length < 3 || parts.length > 4) {
        throw error(source, line, "`" + VOLUMES + "` entries are " + grammar() + ", got: " + entry);
      }
      boolean shared;
      if (SHARED.equals(parts[0])) {
        shared = true;
      } else if (PRIVATE.equals(parts[0])) {
        shared = false;
      } else {
        throw error(
            source,
            line,
            "`"
                + VOLUMES
                + "` knows the types `"
                + PRIVATE
                + "` and `"
                + SHARED
                + "` and no others — a host path is a `"
                + BINDS
                + "` entry rather than a volume, got: "
                + parts[0]);
      }
      String name = shared ? sharedVolume(parts[1], entry, source, line)
          : privateVolume(parts[1], entry, source, line);
      String target;
      try {
        target = DeploymentIdentifiers.requireMountTarget(parts[2]);
      } catch (RuntimeException e) {
        throw error(
            source,
            line,
            "`"
                + VOLUMES
                + "` targets are absolute paths inside the container — segments of letters, digits,"
                + " dots, underscores and inner dashes, never `/` alone — got: "
                + parts[2]);
      }
      if (parts.length == 4 && !READ_ONLY.equals(parts[3])) {
        throw error(
            source,
            line,
            "`" + parts[3] + "` is not a `" + VOLUMES + "` option here — only `" + READ_ONLY
                + "` is");
      }
      if (shared && OWNED_SHARED_VOLUMES.containsKey(name) && parts.length != 4 && !variantFile) {
        throw error(
            source,
            line,
            "`"
                + VOLUMES
                + "` may mount `"
                + name
                + "` only read-only — it is "
                + OWNED_SHARED_VOLUMES.get(name)
                + "'s own volume, and only a variant file of "
                + OWNED_SHARED_VOLUMES.get(name)
                + " may mount it read-write — so write `"
                + SHARED
                + ":"
                + name
                + ":"
                + parts[2]
                + ":"
                + READ_ONLY
                + "`");
      }
      // The scope is part of the key: `private:m2` and `shared:qits_shared_m2` are two volumes and
      // not one, whatever the segment after the colon happens to spell.
      if (!names.add(parts[0] + ":" + name)) {
        throw error(source, line, "`" + VOLUMES + "` names `" + name + "` twice");
      }
      if (!targets.add(target)) {
        throw error(source, line, "`" + VOLUMES + "` names the target `" + target + "` twice");
      }
      declared.add(
          new DeploymentSpec.VolumeSpec(
              shared
                  ? DeploymentSpec.VolumeSpec.Scope.SHARED
                  : DeploymentSpec.VolumeSpec.Scope.PRIVATE,
              name,
              target,
              parts.length == 4));
    }
    return List.copyOf(declared);
  }

  /**
   * Host bind mounts: {@code <abs-host-path>:<abs-target>[:ro]}, comma-separated — deployment
   * config's {@code mounts[n] bind:…}, minus the word {@code bind}, because this key holds nothing
   * else.
   *
   * <p>Both paths take {@link DeploymentIdentifiers#requireMountTarget}'s charset, which is
   * stricter than deployment config's ever was: this value is repository-authored and spliced into
   * a comma-separated {@code --mount} argument, so a stray comma or space would forge a field. A
   * repeated TARGET is refused (two mounts on one directory is a create swarm refuses); a repeated
   * host path at two targets is allowed, because that is a thing a person can mean.
   */
  private static List<ServiceExtras.Mount> binds(String value, String source, int line) {
    List<ServiceExtras.Mount> declared = new ArrayList<>();
    Set<String> targets = new HashSet<>();
    for (String candidate : value.split(",", -1)) {
      String entry = candidate.strip();
      if (entry.isBlank()) {
        throw error(source, line, "`" + BINDS + "` has a blank entry");
      }
      String[] parts = entry.split(":", -1);
      if (parts.length < 2 || parts.length > 3) {
        throw error(
            source,
            line,
            "`"
                + BINDS
                + "` entries are `<abs-host-path>:<abs-target>[:"
                + READ_ONLY
                + "]`, got: "
                + entry);
      }
      String hostPath = mountPath(parts[0], "host paths", entry, source, line);
      String target = mountPath(parts[1], "targets", entry, source, line);
      if (parts.length == 3 && !READ_ONLY.equals(parts[2])) {
        throw error(
            source,
            line,
            "`" + parts[2] + "` is not a `" + BINDS + "` option here — only `" + READ_ONLY + "` is");
      }
      if (!targets.add(target)) {
        throw error(source, line, "`" + BINDS + "` names the target `" + target + "` twice");
      }
      declared.add(
          new ServiceExtras.Mount(ServiceExtras.MountKind.BIND, hostPath, target, parts.length == 3));
    }
    return List.copyOf(declared);
  }

  /** One absolute path of a bind, held to the mount-target charset. */
  private static String mountPath(
      String value, String what, String entry, String source, int line) {
    try {
      return DeploymentIdentifiers.requireMountTarget(value);
    } catch (RuntimeException e) {
      throw error(
          source,
          line,
          "`"
              + BINDS
              + "` "
              + what
              + " are absolute paths — segments of letters, digits, dots, underscores and inner"
              + " dashes, never `/` alone — got: "
              + (value.isBlank() ? entry : value));
    }
  }

  /**
   * Published host ports: {@code [<ipv4>:]<host-port>:<port>[/tcp|/udp]}, comma-separated — read by
   * {@link ServiceExtras#publish}, the one spelling of the grammar, so the file and deployment
   * config can never disagree about what a publish is. A port named with an ip that is not {@code
   * 0.0.0.0} parses here and is refused by the swarm driver, as config's is: swarm's publish has no
   * ip field. A repeated published port and protocol is refused — swarm would refuse the create.
   *
   * <p>Kept AS WRITTEN, {@link DeclaredShape#QITS_PORT_TOKEN} included — the aliases' arrangement:
   * the host HTTP port is an installation's choice this parser cannot know, so the substitution is
   * {@link DeclaredShape#publishesFor}'s, at deploy time, and the grammar is checked here with a
   * stand-in port and again after the real one. The token is accepted as the whole HOST port and
   * nowhere else (a container port is the image's own fact, not the installation's), and any other
   * {@code $} is refused: a placeholder nothing replaces is a publish swarm cannot parse.
   */
  private static List<String> publishes(String value, String source, int line) {
    List<String> declared = new ArrayList<>();
    Set<String> ports = new HashSet<>();
    for (String candidate : value.split(",", -1)) {
      String entry = candidate.strip();
      if (entry.isBlank()) {
        throw error(source, line, "`" + PUBLISHES + "` has a blank entry");
      }
      boolean placeholder = entry.contains(DeclaredShape.QITS_PORT_TOKEN);
      if (placeholder && !hostPortIsTheToken(entry)) {
        throw error(
            source,
            line,
            "`"
                + PUBLISHES
                + "` takes "
                + DeclaredShape.QITS_PORT_TOKEN
                + " as the whole host port and nowhere else, got: "
                + entry);
      }
      String substituted = entry.replace(DeclaredShape.QITS_PORT_TOKEN, "8080");
      if (substituted.indexOf('$') >= 0) {
        throw error(
            source,
            line,
            "`"
                + PUBLISHES
                + "` knows the one placeholder "
                + DeclaredShape.QITS_PORT_TOKEN
                + " and no other, got: "
                + entry);
      }
      ServiceExtras.Publish publish;
      try {
        publish = ServiceExtras.publish("`" + PUBLISHES + "`", substituted);
      } catch (ServiceExtras.Refused e) {
        throw error(source, line, e.getMessage());
      }
      // The placeholder is its own port here: two of it is one port twice whatever it resolves to,
      // and a clash with a literal port is the substitution's to find, against the real value.
      String protocol = publish.protocol() == null ? "tcp" : publish.protocol();
      String portKey =
          placeholder ? DeclaredShape.QITS_PORT_TOKEN + "/" + protocol : publish.portKey();
      if (!ports.add(portKey)) {
        throw error(source, line, "`" + PUBLISHES + "` publishes `" + portKey + "` twice");
      }
      declared.add(entry);
    }
    return List.copyOf(declared);
  }

  /** Whether {@code entry}'s host-port segment is exactly the token, and the token appears once. */
  private static boolean hostPortIsTheToken(String entry) {
    String token = DeclaredShape.QITS_PORT_TOKEN;
    if (entry.indexOf(token) != entry.lastIndexOf(token)) {
      return false;
    }
    int slash = entry.indexOf('/');
    String ports = slash >= 0 ? entry.substring(0, slash) : entry;
    String[] parts = ports.split(":", -1);
    return parts.length >= 2 && token.equals(parts[parts.length - 2]);
  }

  /**
   * Extra names on the shared network, comma-separated, kept AS WRITTEN — {@link
   * DeclaredShape#ENVIRONMENT_TOKEN} included, because this parser never knows which tier it reads
   * for. Each is checked here by {@link ServiceExtras}' alias rule with the token stood in for (no
   * comma, no whitespace), and again after the real substitution at deploy time. Any {@code $} that
   * is not part of the token is refused: a placeholder nothing replaces would be registered
   * literally, a name nothing dials.
   */
  private static List<String> aliases(String value, String source, int line) {
    List<String> declared = new ArrayList<>();
    Set<String> seenAliases = new HashSet<>();
    for (String candidate : value.split(",", -1)) {
      String alias = candidate.strip();
      if (alias.isBlank()) {
        throw error(source, line, "`" + ALIASES + "` has a blank entry");
      }
      String substituted = alias.replace(DeclaredShape.ENVIRONMENT_TOKEN, "env");
      if (substituted.indexOf('$') >= 0) {
        throw error(
            source,
            line,
            "`"
                + ALIASES
                + "` knows the one placeholder "
                + DeclaredShape.ENVIRONMENT_TOKEN
                + " and no other, got: "
                + alias);
      }
      try {
        ServiceExtras.alias("`" + ALIASES + "`", substituted);
      } catch (ServiceExtras.Refused e) {
        throw error(source, line, "`" + ALIASES + "`: '" + alias + "' is not one name");
      }
      if (!seenAliases.add(alias)) {
        throw error(source, line, "`" + ALIASES + "` names `" + alias + "` twice");
      }
      declared.add(alias);
    }
    return List.copyOf(declared);
  }

  /**
   * The {@code <name>} half of a private volume — the segment the application's own name is
   * prefixed to. An absolute path here is the mistake worth its own sentence: it is a repository
   * reaching for a host bind, which this grammar does not have.
   */
  private static String privateVolume(String value, String entry, String source, int line) {
    if (value.startsWith("/")) {
      throw error(
          source,
          line,
          "`"
              + VOLUMES
              + "` takes a volume name after `"
              + PRIVATE
              + ":`, not the path `"
              + value
              + "` — a host path is a `"
              + BINDS
              + "` entry, never a volume");
    }
    try {
      return DeploymentIdentifiers.requireVolumeName(value);
    } catch (RuntimeException e) {
      throw error(
          source,
          line,
          "`"
              + VOLUMES
              + "` names are lowercase letters, digits and inner dashes (max 32) — the volume is"
              + " `<application>-<name>` — got: "
              + value);
    }
  }

  /** One of the platform's own volumes, quoted back with the whole vocabulary at a typo. */
  private static String sharedVolume(String value, String entry, String source, int line) {
    if (!SHARED_VOLUMES.contains(value)) {
      throw error(
          source,
          line,
          "`"
              + VOLUMES
              + "` knows the shared volumes "
              + String.join(", ", SHARED_VOLUMES)
              + " and no others — a volume this platform does not have is one docker creates empty"
              + " — got: "
              + (value.isBlank() ? entry : value));
    }
    return value;
  }

  /** The two entry shapes, spelled once so every refusal quotes the same sentence back. */
  private static String grammar() {
    return "`"
        + PRIVATE
        + ":<name>:<target>[:"
        + READ_ONLY
        + "]` or `"
        + SHARED
        + ":<volume>:<target>[:"
        + READ_ONLY
        + "]`";
  }

  /** {@code ingress}: {@code edge} or {@code direct}. */
  private static AccessShape.Ingress ingress(String value, String source, int line) {
    if ("edge".equals(value)) {
      throw error(
          source,
          line,
          "`"
              + INGRESS
              + ": edge` is retired: no edge routes a name any more (qits-3261). Declare `"
              + INGRESS
              + ": direct` with `"
              + TLS
              + ": "
              + TLS_WILDCARD
              + "`, or drop the line");
    }
    AccessShape.Ingress parsed = value.isBlank() ? null : AccessShape.Ingress.of(value);
    if (parsed == null) {
      throw error(source, line, "`" + INGRESS + "` must be `direct`, got: " + value);
    }
    return parsed;
  }

  /** {@code tls}: {@code wildcard}, the one certificate the deployer hands out today. */
  private static boolean tls(String value, String source, int line) {
    if (!TLS_WILDCARD.equals(value)) {
      throw error(source, line, "`" + TLS + "` must be `" + TLS_WILDCARD + "`, got: " + value);
    }
    return true;
  }

  private static boolean bool(String key, String value, String source, int line) {
    if ("true".equals(value)) {
      return true;
    }
    if ("false".equals(value)) {
      return false;
    }
    throw error(source, line, "`" + key + "` must be `true` or `false`, got: " + value);
  }

  /**
   * The comma-separated ref list. A YAML sequence would need a parser this file deliberately does
   * not have, so the refs share one line — and a ref cannot contain a comma, which is what makes
   * the separator safe.
   *
   * <p>Every element is validated, and a blank one fails: {@code deploy_branches:} with nothing
   * after it, or a trailing comma, is a writer who meant to say something. A silent empty answer is
   * exactly the shape this parser exists to refuse.
   */
  private static List<String> deployBranches(String value, String source, int line) {
    List<String> refs = new ArrayList<>();
    for (String candidate : value.split(",", -1)) {
      String ref = candidate.strip();
      try {
        refs.add(PdIdentifiers.requireBranch(ref));
      } catch (RuntimeException e) {
        throw error(source, line, "`" + DEPLOY_BRANCHES + "` is not a plain ref name: " + ref);
      }
    }
    return List.copyOf(refs);
  }

  /**
   * The health gate's URL path inside the container, checked here with the same rule the API uses —
   * an absolute path and nothing a shell or an argv would read as punctuation, because this value
   * ends up in a {@code --health-cmd}.
   */
  private static String healthPath(String value, String source, int line) {
    try {
      return PdIdentifiers.requireHealthPath(value);
    } catch (RuntimeException e) {
      throw error(source, line, "`" + HEALTH_PATH + "` is not an absolute URL path: " + value);
    }
  }

  /**
   * The readiness probe an image declares for itself, passed to docker verbatim and run by a shell
   * inside the container. Unlike {@link #healthPath} it gets no charset — a probe worth writing is
   * a command ({@code pg_isready -U postgres || exit 1}), and an allowlist would refuse it. What
   * makes that safe is that the command grants the repository nothing it does not already have: it
   * runs in that repository's own container, and it is one argv element rather than a string this
   * component splits. See {@link DeploymentIdentifiers#requireHealthCmd}.
   */
  private static String healthCmd(String value, String source, int line) {
    try {
      return DeploymentIdentifiers.requireHealthCmd(value);
    } catch (RuntimeException e) {
      throw error(
          source,
          line,
          "`"
              + HEALTH_CMD
              + "` must be one non-blank line of at most "
              + DeploymentIdentifiers.HEALTH_CMD_MAX_CHARS
              + " characters, got: "
              + value);
    }
  }

  /**
   * Drops a {@code #} comment. A {@code #} only starts one at the beginning of the line or after
   * whitespace, which is YAML's own rule and the reason {@code deploy_branches: fix#123} keeps its
   * hash.
   */
  private static String stripComment(String line) {
    for (int i = 0; i < line.length(); i++) {
      if (line.charAt(i) == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
        return line.substring(0, i);
      }
    }
    return line;
  }

  private static String unquote(String value) {
    if (value.length() >= 2
        && (value.charAt(0) == '"' || value.charAt(0) == '\'')
        && value.charAt(value.length() - 1) == value.charAt(0)) {
      return value.substring(1, value.length() - 1);
    }
    return value;
  }

  private static SpecException error(String source, int line, String what) {
    return new SpecException(source + " line " + line + ": " + what);
  }
}
