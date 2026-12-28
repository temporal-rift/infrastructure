# Temporal Rift Infrastructure

Local orchestration for the Temporal Rift microservices. This repository owns the shared Compose topology; each
service owns its own Dockerfile and application configuration.

From the workspace root, where this repository is a sibling of `game-service`, `timeline-service`, and `read-service`,
start the stack with:

```bash
export MAVEN_SETTINGS="$(cat ~/.m2/settings-github.xml)"
export GITHUB_TOKEN="<a token with read:packages>"
docker compose -f infrastructure/compose.yml up --build
```

`MAVEN_SETTINGS` is the Maven settings template (with the password as `${env.GITHUB_TOKEN}`, never a pasted
token), passed to the image build as a secret alongside `GITHUB_TOKEN` as a second secret: the image builds
resolve shared artifacts from GitHub Packages, which needs a `github` server entry holding a token with
`read:packages` even for public packages.

The stack starts the three services, PostgreSQL (one database per service), Kafka, Kafka UI, Zipkin, VictoriaLogs, a
Config Server, and the metrics/dashboards/alerting stack described below. It also creates `game.events`,
`timeline.events`, `game.commands`, and one source-specific
dead-letter topic for each of them, all with three
partitions before the services start. Each service waits for a healthy Zipkin server before starting, so its startup
spans are retained.

The stack also runs a local interactive OIDC test issuer at `http://localhost:9000/default` that accepts any username
and issues it as both the token subject and `preferred_username`, which the client uses as the default player name,
with the `simulation:read`, `simulation:write` and `simulation:observe` scopes so the simulation workbench designer can sign in with any username.
Recreate the container (`docker compose up -d identity-provider`) after pulling an issuer change. Every service accepts only tokens carrying that issuer and fetches its signing keys over the Compose network, so the
browser and the services agree on one issuer without hosts-file changes. The playtest overlay below excludes it.

To run the browser client against this stack, start `npm run dev` in the sibling `game-client` checkout; see its
README. Its dev server routes API paths to the owning service the same way the playtest edge does.

| Local UI | URL |
|---|---|
| VictoriaLogs centralized logs | http://localhost:9428/select/vmui |
| Zipkin distributed traces | http://localhost:9411/zipkin/ |
| Kafka UI | http://localhost:8083 |
| Config Server | http://localhost:8888 |
| VictoriaMetrics and dashboards | http://localhost:8428/vmui/#/dashboards |
| vmalert | http://localhost:8880 |
| Alertmanager | http://localhost:9093 |
| Local OIDC issuer | http://localhost:9000/default/.well-known/openid-configuration |

## Kafka topic security, retention, and data lifecycle

<!-- kafka-topology:start -->
| Topic | Channel class | Purpose |
|---|---|---|
| `game.events` | Domain events | Carries events produced by game-service for timeline-service and read-service. |
| `game.round-resolution` | Restricted domain events | Carries complete frozen rounds from game-service to timeline-service only. |
| `game.round-resolution.dlq` | Restricted dead-letter | Holds frozen round inputs that timeline-service could not process. |
| `game.actor-round-plans` | Restricted domain events | Carries actor-private plan receipts from game-service to read-service only. |
| `game.actor-round-plans.dlq` | Restricted dead-letter | Holds actor-private receipts that read-service could not process. |
| `timeline.events` | Domain events | Carries resolved timeline events for game-service and read-service. |
| `game.commands` | Commands | Carries commands for game-service. |
| `game.events.dlq` | Dead-letter | Holds game events that timeline-service or read-service could not process after retries. |
| `timeline.events.dlq` | Dead-letter | Holds timeline events that game-service or read-service could not process after retries. |
| `game.commands.dlq` | Dead-letter | Holds command records that game-service could not process after retries. |
<!-- kafka-topology:end -->

The Compose provisioner uses Kafka Admin and `kafka-topics.properties` to pin an explicit `retention.ms` on
every topic instead of leaving it at the broker default, matching its class: `game.events`, `game.round-resolution`, `game.actor-round-plans` and `timeline.events`
(domain replay window, 7 days), `game.commands` (transient commands, 1 day), and each source-specific dead-letter
topic (30 days — long enough to investigate a parked poison message). The provisioner reapplies retention on every run, so a
topic that already exists with a different value is reconciled rather than left as-is. CI validates this table against
the provisioner in both directions, so adding or removing a topic requires updating both declarations.

Every playable stack provisions the private round topics and their dead-letter topics. Compose generates
a separate identity per service and project. Only the broker and provisioner mount the administrative
credentials. Startup requires the complete broker ACL set to match the policy. Missing grants are added.
Unexpected permissions block startup until an administrator investigates and removes them.
All client, replication and controller connections use SASL_SSL with hostname verification.
The initializer creates a project CA in memory and signs the broker certificate for the advertised
hostnames. Only the broker volume retains the server key. Clients receive the public CA certificate
and their own credentials. Game, Timeline and Read import their password through a Spring Boot config tree
and trust the CA through an SSL bundle. Game also configures the independent Kafka binder explicitly.
SASL over TLS keeps authorization tied to service identities without distributing a private key to every
client. Mutual TLS would require issuing, rotating and revoking a certificate for every client.

Restart the entire Compose project between days 334 and 364 of the certificate lifetime. On startup from
day 334 the initializer replaces the CA and broker certificate together. Recreate all clients so they load
the new CA. Renewal does not run in the background.
Recover restricted events from the original source stream within its seven-day retention window. After that
window, the remaining 30-day dead-letter copy is for diagnosis only. Generic replay rejects both restricted
streams because a parked copy cannot prove that game-service produced it.

For other topics, request replay from the broker administrator after the destination consumer has recovered.
The administrator runs the command with the protected client properties and retains custody of those credentials.
The playable stack grants no standing operator access to dead-letter payloads or source-topic writes.
The replay starts a fresh source-topic
retention window and preserves the event's `occurredAt` header. The command confirms Kafka accepted the records.
Verify that the destination consumer processed them before the window elapses. If it did not, replay again once it
recovers, while the original records are still available in the dead-letter topic.

Only Game and Read may consume `timeline.events` in real games. The topic can contain private choices.
The controller and broker administrator are privileged infrastructure identities. Never share them with
application clients. The standalone security fixture uses synthetic records only, so it also grants one
observer read access within its isolated broker. Never reuse that grant on a real-game broker.

`compose.secure.yml` is a wholly separate, standalone Compose stack (own broker, own
ports, own project name `temporal-rift-secure`) that demonstrates the authenticated, least-privilege topology
used by the playable stacks. It combines SASL/PLAIN over TLS and a deny-by-default KRaft
`StandardAuthorizer`, with Kafka Admin granting each service identity only the topics and
consumer groups its own code actually uses — no wildcards. It never runs as part of the local dev stack; bring it
up on its own to inspect it:

```bash
docker compose -f compose.secure.yml up --build --wait
```

The `security-e2e` Maven profile (`mvn verify -Psecurity-e2e`, from this repository) boots that stack and proves
it automatically: an identity's authorized produce/consume succeeds, an identity's attempt outside its granted set
fails with `TopicAuthorizationException`, that denial is recorded in the broker's own `kafka-authorizer.log`
naming the principal and resource, and every topic's retention matches its documented class.
The fixture uses the same TLS provisioning as the application stacks. Generated test client
credentials and trust material stay outside version control and diagnostic uploads.

### Erasing one player's data

Pause dead-letter replay for every game whose parked records can contain the player's data. Keep replay paused for
those games until the affected dead-letter records have expired. If replay was in flight, stop it and account for
any copies it already published. Check every carrier of player-identifying data before completing erasure.

| Carrier | How the player's data is removed |
|---|---|
| `game.events`, `game.round-resolution`, `game.actor-round-plans`, `timeline.events`, `game.commands` | Allow the topic's retention window to elapse from the latest relevant write, including any replay, and confirm Kafka removed the affected segments. These topics have no per-player purge. |
| `game.events.dlq`, `timeline.events.dlq`, `game.commands.dlq`, `game.round-resolution.dlq`, `game.actor-round-plans.dlq` | Same as above, on their own 30-day window. |
| `game-service`'s database | Durable — does not expire on its own. Delete the player's rows from every table that references their player id (lobby membership, hand/selection state, action history, score records) via that service's own migrations/tooling; do not rely on retention. |
| `timeline-service`'s database | Durable. Its event-sourced store retains `FutureEvent` history; delete or redact rows referencing the player's id the same way. |
| `read-service`'s database | Durable. Delete the player's projection rows (game state, game history, player-game-state) the same way. |
| Centralized logs (VictoriaLogs) | Durable but not indexed by player id — a targeted deletion requires a manual LogsQL query against the player's known identifiers (game/player UUIDs) followed by VictoriaLogs' own deletion API; there is no automatic per-player purge. |

## Shared configuration with Spring Cloud Config Server

`config-server` is a small Spring Boot app (`config-server/`, built from this repo) serving configuration values
that are meant to be shared across independently-deployed services, rather than hand-duplicated in each one. It
runs with the Spring Cloud Config Server `native` profile, reading YAML files from `config-server/config-repo/`,
which Compose bind-mounts read-only into the container — editing a file there and restarting the container (no
image rebuild) is enough to serve an updated value, since the native backend re-reads the file on every request.

It serves the card-grade probability magnitude table and probability-band thresholds under one namespace,
`game.rules.probability.*` — `push-shift`, `suppress-shift`, and `swing-shift`, each a map keyed by card grade
(`I`/`II`/`III`), plus `amplify-multiplier`, the band thresholds, and the probability `floor` and `ceiling`. Both `game-service` and
`timeline-service` bind this same namespace directly; each service's own `@ConfigurationProperties` class
declares only the fields it needs (e.g. `game-service` has no use for `amplify-multiplier`, since `AMPLIFY`
never shifts its band preview) and Spring simply ignores the rest — there is exactly one served copy of these
values, not one per consuming service. A local profile document or environment variable can still override any
individual value.

Query it directly with Config Server's standard `/{application}/{profile}` convention, for example the shared
defaults everyone gets absent a more specific override:

```bash
curl http://localhost:8888/application/default
```

Alongside `application.yml`, the config repo also has one file per service —
`config-server/config-repo/game-service.yml`, `timeline-service.yml`, and `read-service.yml` — served only to the
Config Client whose `spring.application.name` matches the file's base name, layered on top of the shared
`application.yml` values. `read-service` is onboarded and reads `notification.websocket.*` from here; its own
`application.yml` no longer hard-codes those values. `game-service.yml` and `timeline-service.yml` still hold a
copy of app-level tunables (e.g. `game.rate-limit`, `game.timers`, `game.rules.*`) that each of those services'
own `application.yml` also still hard-codes today — actually switching either of them over to read its copy from
here instead of its local file is a separate, per-service migration.

### Onboarding a new service as a Config Client

1. Add `org.springframework.cloud:spring-cloud-config-server`'s client counterpart,
   `org.springframework.cloud:spring-cloud-starter-config`, as a dependency (version managed by
   `temporal-rift-bom`'s `spring-cloud-dependencies` import).
2. Point the service at this Config Server, e.g. in `application.yml`:
   ```yaml
   spring:
     config:
       import: "optional:configserver:${CONFIG_SERVER_URI:http://config-server:8888}"
   ```
   `optional:` means an unreachable Config Server doesn't itself fail startup — rely on the consuming
   `@ConfigurationProperties` class's own validation to catch a genuinely incomplete configuration instead.
3. Bind the served properties the same way any other `@ConfigurationProperties` class does — no custom client code
   is required. Prefer binding directly against an existing namespace like `game.rules.probability.*` (declaring
   only the fields the new service actually needs) over introducing a parallel namespace for the same
   underlying values — a second namespace means a second copy to keep in sync by hand, which is exactly what
   this Config Server exists to avoid. Add a genuinely new block to `config-server/config-repo/application.yml`
   only when the new service needs values no existing namespace already serves.

Normal decision limits allow time to read and plan: 300 seconds for hand selection, 180 seconds for every action
round, and 120 seconds for declarations and paradox reactions. The action and declaration settings remain keyed
by player count, with the same normal limits for three, four and five players. Phases advance when decisions finish;
their timers remain inactivity limits. E2E service profiles explicitly override these values with shorter limits.

## Centralized logs with VictoriaLogs

The three application containers emit Spring Boot's native Logstash JSON to stdout. Docker forwards each line through
its `syslog` logging driver, over TCP, directly to the `victorialogs` container's syslog listener on port `514` — no
separate collector container. No VictoriaLogs client or appender is installed in the service images.

Every event includes a stable `app_name` field (from Docker's `tag` log option) identifying its source:

- `app_name:="game-service"`
- `app_name:="timeline-service"`
- `app_name:="read-service"`

Query these with [LogsQL](https://docs.victoriametrics.com/victorialogs/logsql/) at the VictoriaLogs UI or via
`GET http://localhost:9428/select/logsql/query?query=<expression>`. The JSON log body isn't parsed into structured
fields automatically — pipe the query through `| unpack_json` first to reach fields like `level`, `logger_name`,
`traceId`, and `spanId`, for example:

```text
app_name:="game-service" | unpack_json | traceId:"0123456789abcdef0123456789abcdef"
```

Copy a matching trace ID into Zipkin to inspect the corresponding span tree. Startup and some background events
legitimately have no trace fields because no tracing context exists.

VictoriaLogs stores its data in the Compose-managed `victorialogs-data` volume, so normal container recreation keeps
the log history. The existing reset command removes both `postgres-data` and `victorialogs-data`:

```bash
docker compose -f infrastructure/compose.yml down -v
```

This topology is intentionally development/showcase only. VictoriaLogs starts without authentication. Do not expose
ports `9428` or `514` from a shared or production host without designing authentication, TLS, retention, and access
control. Docker's default dual-logging cache normally keeps `docker logs` usable; VictoriaLogs is the supported
cross-service log view for this stack.

## Metrics, dashboards, and alerts

The stack scrapes Kafka-broker-level metrics (via a `kafka-exporter` sidecar) and each service's application
metrics into VictoriaMetrics, renders them on dashboards in VictoriaMetrics' built-in UI (vmui), and evaluates
configuration-driven alert rules with vmalert. Config lives under `observability/` in this repository:

| Component | Config |
|---|---|
| VictoriaMetrics scrape targets | `observability/victoriametrics/scrape.yml` |
| vmui dashboards | `observability/victoriametrics/dashboards/` (loaded via `-vmui.customDashboardsPath`) |
| Alert rules and thresholds | `observability/vmalert/rules.yml` |
| Alertmanager routing | `observability/alertmanager/alertmanager.yml` |

**Broker metrics**, read by `kafka-exporter` directly from the broker's consumer-group and topic offsets:

- **Consumer lag**, by consumer group, topic, and partition (`kafka_consumergroup_lag`) — the "Consumer lag"
  dashboard, alerted by `KafkaConsumerGroupLagHigh` when a group's lag exceeds the threshold in `rules.yml`.
- **Dead-letter traffic**, on `game.events.dlq`, `timeline.events.dlq`, and `game.commands.dlq`
  (`kafka_topic_partition_current_offset`) — the "Dead-letter traffic" dashboard, alerted by
  `KafkaDeadLetterTrafficDetected` on any offset increase.

**Application metrics**, scraped from each service's `GET /actuator/prometheus` (jobs in `scrape.yml`):

- **Version skips** (`timeline_kafka_consumer_skips_total`, `read_kafka_consumer_skips_total`), by reason and
  consumer — the "Version skips" dashboard.

Change an alert threshold by editing `observability/vmalert/rules.yml` and restarting the `vmalert` container — it
is not a code constant. Validate a rule change without a running broker:

```bash
bash scripts/verify-alert-rules.sh
```

This topology is intentionally development/showcase only, matching the rest of this stack's posture: VictoriaMetrics, vmalert
and Alertmanager run without authentication, and no component here integrates real paging (email, Slack, PagerDuty). A
firing alert is observable through Alertmanager's own API (`GET http://localhost:9093/api/v2/alerts`), not
delivered anywhere external. Do not expose these ports from a shared or production host without designing
authentication and real notification routing first.

## End-to-end verification

The infrastructure repository also owns the black-box system test. It builds and starts all three services with
isolated PostgreSQL databases, Kafka topics, and a test-only OpenID Connect issuer, executes the fluent JUnit scenarios,
and removes the named Compose project and its volume afterward.

Prerequisites:

- Docker with Compose v2.24.4 or newer (the test override uses the Compose `!override` tag)
- Maven 4.0.0-rc-7 or newer
- JDK 26 selected through `JAVA_HOME` and first on `PATH`
- host ports `18080`, `18082`, `15341`, `22201`, `19092`, `19308`, and `19411` available, plus `18081` for lineups

Run from this repository:

```bash
mvn verify -Pe2e
```

The test project is named `temporal-rift-e2e` and uses host ports `18080` (game-service), `18082` (read-service),
`15341` (VictoriaLogs UI/query), `22201` (VictoriaLogs syslog listener), `19092` (Kafka, for test-only
fault-injection/probe clients), `19308` (kafka-exporter, for the dead-letter-traffic proof), and `19411` (Zipkin,
for the trace-continuity proof), so it can run beside the normal local stack. At the beginning of each run, only a stale `temporal-rift-e2e` project is reset. The after:integration-test
phase removes only that same project.

If Maven or the machine is interrupted before after:integration-test, recover with:

```bash
docker compose -p temporal-rift-e2e -f compose.yml -f src/test/resources/compose.e2e.yml down -v --remove-orphans
```

The OIDC private key under `src/test/resources/oidc/` is deliberately checked-in test material. It signs only the
short-lived tokens accepted by the isolated `e2e-auth` container and must never be used by a deployed environment.

### Verify faction lineups

Run `bash scripts/check-lineup.sh EPR` from the same workspace as the system tests, with the
same image build credentials and Python with PyYAML. Choose three to five distinct initials in
the order E (Erasers), P (Prophets), R (Revisionists), W (Weavers), A (Activists).
For example, `EPRWA` selects all five. Pass several lineups in one invocation to build the images
once and recreate the containers and volumes between cases. Run only one invocation at a time
because the host ports are fixed. The default runs independent objectives. Use
`LINEUP_TRACE=contested bash scripts/check-lineup.sh EPR` for the denial case.
The manual System E2E workflow runs both scripts for all 16 lineups on separate runners
when `lineup_rounds` is selected. Ordinary system and PR runs skip these fixtures.

The script creates a fresh Compose project and uses the isolated control API to pin the seats,
seed and resolved rules. Config Server serves the same generated files used to build the
manifest. A test catalog keeps the event identities, themes and successors.
The independent case uses 50/35/15 openings. The contested case uses 50/30/20 and targets
a rival with Annihilate or Stall. The deal includes Push, Swing and Stall. Players use their
issued hand sizes and submit plans through REST. During the first era, one idle seat waits
out each round. The operator advances the logical clock only after every submitted plan
has been checked from all seats, including the final submission. The checks compare private evaluations and
public marks after the first era. The run summary records expected and actual marks by seat
and the manifest digest. The EPR cases continue through all five eras and verify each seat's
ledger, the final scores and the winners. The independent game ends 3–3–1 and the contested
game ends 4–2–1.

Lineup tests also bind Timeline to loopback port `18081`. If interrupted, check that the run
has stopped and run `bash scripts/cleanup-lineup.sh` before retrying. It uses the project name
recorded under `target/lineups`. Failure diagnostics include the lineup, service status, exception
counts and test locations. Raw logs and private payloads stay out of the artifact.

### Continuous enforcement

`.github/workflows/system-e2e.yml` runs the same `mvn verify -Pe2e` command in CI.
It checks out `infrastructure`, `game-service`, `timeline-service` and `read-service` as sibling directories — the layout Compose's
`../<service>` build contexts require — so CI builds the services exactly as they are in version control.

End-to-end suites do not run on pull requests or pushes. A per-PR run can only test one change against the other
repositories' unchanged `main`, so a change spanning repositories fails until all of its parts merge. Instead,
`.github/workflows/epic-e2e.yml` runs `system-e2e`, `browser-e2e`, and `security-e2e` against every repository's
default branch when an issue labelled `epic` closes and comments the result on the epic. Label every epic `epic` when
creating it.

| Trigger | Sources used |
|---|---|
| An `epic`-labelled issue closes (`epic-e2e.yml`) | every repository at `main` |
| Manual `workflow_dispatch`, with `service` and `ref` | the named service at that ref, the other repositories at `main` — to check a branch on demand |
| Manual `workflow_dispatch` with `service` left as `all` | every repository at `main` |

On failure the run publishes a `system-e2e-diagnostics-*` artifact containing the Compose logs for all services,
the container state at failure, and the Failsafe/Surefire reports — enough to identify which service and which
asserted transition failed without reproducing locally. Nothing is uploaded on a green run.

The Compose logs and container state are captured by a Maven execution bound to the `e2e` profile's
`after:integration-test` phase, ordered before `stop-system-under-test`. That ordering matters: Failsafe records test
failures at the `integration-test` phase without failing the build, and only fails it later at `verify` — so the
stack is already torn down by the time a single `mvn verify -Pe2e` invocation returns control to a shell. Capturing
from the workflow after that point would find nothing; capturing inside the build, before teardown, is what makes the
artifact meaningful.

Teardown always runs, including on cancellation, and is scoped to the `temporal-rift-e2e` Compose project name, so it
removes exactly what the run created and cannot disturb any other stack on the runner.

### Scenario DSL

The scenarios bind actions to named actors and keep transport mechanics in `TemporalRiftScenario`. Commands return an
HTTP transition that is asserted immediately, while eventual Kafka/outbox/projection changes are awaited through typed,
immutable snapshots:

```java
var created = scenario.as(host).createLobby().assertStatus(201);
var lobbyId = UUID.fromString(created.body().path("lobbyId").asText());

scenario.as(guest).joinLobby(lobbyId).assertStatus(200);

var round = scenario.awaitRoundState(
        host, gameId, 1, 1, state -> "OPEN".equals(state.status()) && state.submittedCount() == 1);
assertThat(round.pendingPlayerIds()).containsExactlyInAnyOrder(playerTwo.playerId(), playerThree.playerId());
```

### Covered cross-component flows

| Flow | Explicit transitions asserted |
|---|---|
| Security and privacy | Missing token → 401; non-host start → 403; outsider state read → 404; own faction/hand visible; peer factions hidden |
| Lobby lifecycle | Create; join; duplicate join rejection; insufficient-player rejection; host transfer; last-host closure |
| Game and era start | Accepted start; distinct game/lobby IDs; seven-card deal, five-card hand selection, faction and three-event read projections |
| Action rounds | Dynamic, round-eligible card and faction-special selection; duplicate-submission and forged-event-target rejection; once-per-era special budget accepted once, rejected on same-era reuse, and accepted again next era; both round-close paths (all-submitted and timer) |
| Timeline and scoring | Action-round resolution; `game-service` and `read-service` scores agree after era completion |
| Era continuation | Era two projects three active events and a fresh five-card hand (not accumulated from era one), with a durable history record; cascaded events may legitimately carry over |
| Game end and faction reveal | Game reaches a terminal state (win, collapse, or stabilization) via public entry points only; `game-service` and `read-service` final scores and revealed factions agree; every player's faction is null until `FactionRevealed` and populated for all players afterward; game history is durable through the final era |
| Multi-target Scan intel | Grade II/III `SCAN` reaches only the scanning player, refreshes each round, including a round in which nobody acted at all, agrees with the real public band for the same state, and is suppressed by a same-round Nullify or a Stall on the covered event; reconnect preserves it without leaking to another player; era end and direct game end clear it; a delayed prior-era reveal and a replayed message never resurrect or duplicate it — the last two verified by publishing/observing real `timeline.events` traffic directly (`KafkaFaultInjector`/`KafkaEventProbe`), since Kafka is a declared service-to-service boundary for this test, not just REST |
| Centralized logs | All three services' `app_name` visible in VictoriaLogs; at least one event has non-blank `traceId` and `spanId` |
| Trace continuity | One Zipkin trace links spans from `game-service`, `timeline-service`, and `read-service` for a game-start flow that crosses all three |
| Dead-letter observability | A record published directly to `game.events.dlq` (`KafkaFaultInjector`) is reflected in `kafka-exporter`'s offset metric for that topic |

The system test intentionally complements, rather than duplicates, exhaustive aggregate and adapter tests in each
service. It concentrates on behavior that crosses process, database, or Kafka boundaries.

### Explicitly excluded incomplete flows

These documented surfaces do not yet have a complete production path and are not simulated as passing E2E behavior:

- paradox-resolution action REST and paradox-resolution saga interaction
- Weaver-chain REST endpoints
- read-service WebSocket notification/filtering (including `AdjustedBandsPublished` fan-out/filtering — the
  Scan-intel scenario observes the real band directly off `timeline.events` instead, see above)
- disconnect/reconnect initiation from the absent WebSocket notification path
- paradox cascade and Weaver-chain accumulation as complete player journeys (the game-end scenario lets paradoxes
  cascade opportunistically but does not force a chain or a specific collapse/stabilization outcome)

Their existing service-local tests remain authoritative for implemented internal slices until the missing public or
cross-service path is delivered.

## Isolated browser playtest deployment

`compose.playtest.yml` is an overlay over `compose.yml` that provides one reproducible, browser-reachable entry
point for ordinary authenticated human players (Compose project `temporal-rift-playtest`). A `playtest-edge`
gateway serves the prebuilt static browser client over HTTPS and routes same-origin API traffic to the owning
service; direct service ports and diagnostic interfaces are unpublished from the player entry point. There is no
new deployable domain service in this topology.

| Player route | Owner |
|---|---|
| `GET /` and the client's pages (`/lobby`, `/lobbies/{lobbyId}`, `/games/{gameId}`, `/auth/callback`) — static client, SPA fallback | `playtest-edge` |
| `GET /api/v1/games/{gameId}/state`, `/history` | read-service (single instance) |
| `GET /api/v1/games/{gameId}/chains` | timeline-service |
| All other `/api/` gameplay routes (lobbies, hand selection, actions, paradox resolution, scores) | game-service |
| `/ws/` live notifications | read-service (single instance; best-effort — authenticated polling is the authoritative recovery path) |

The client readiness request at `/actuator/health` receives a fixed status response only after an internal
game-service health check succeeds. Upstream health details are never returned. Other `/actuator/*` paths,
observability UIs, Kafka UI, and the Config Server return 404 through the player origin.

### Prerequisites

- The three services checked out as siblings (the layout Compose's `../<service>` build contexts require).
- A reachable OIDC issuer (all services honor `JWT_ISSUER_URI`; issuers without standard discovery additionally
  need their `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_JWK_SET_URI` wired per service).
- A client registered with that issuer for the browser client, with exactly one redirect URI,
  `https://<playtest-host>/auth/callback`, and one post-logout redirect URI, `https://<playtest-host>/`. The client
  returns players to the page they signed in from through the sign-in `state`, so no wildcard or per-page URI is
  needed. The local and browser-e2e mock issuers accept any redirect URI.
- A TLS certificate and key for the playtest host.
- The built static client: from the sibling browser-client checkout, configure `VITE_API_BASE_URL` to the
  playtest origin itself (same-origin routing), plus `VITE_OIDC_ISSUER_URL`/`VITE_OIDC_CLIENT_ID`/
  `VITE_OIDC_AUDIENCE`, then run its
  build so `../game-client/dist/` is fresh. The manifest records the client build digest alongside the backend
  pins — rebuild the client for every deployment.

### Deploy

```bash
export JWT_ISSUER_URI=https://<reachable-issuer>
export PLAYTEST_EXTERNAL_ORIGIN=https://<playtest-host>
export PLAYTEST_TLS_CERT=/path/to/cert.pem PLAYTEST_TLS_KEY=/path/to/key.pem
# PLAYTEST_TIMING_PRESET=test-override only when accelerated/forced timing is intended; default is normal.
bash scripts/write-playtest-manifest.sh
bash scripts/verify-playtest-deployment.sh
docker compose -p temporal-rift-playtest -f compose.yml -f compose.playtest.yml up --build -d --scale read-service=1
```

`verify-playtest-deployment.sh` fails clearly instead of starting a misleading stack: a missing or unreachable
issuer, a non-HTTPS origin, missing TLS inputs, an incompatible adopted contract set across the service POMs, a
stale or missing `playtest/manifest.json` (generated per deployment, never hand-edited or committed — the recorded issuer, timing preset, contract pins, and rules/content/client digests are all re-checked, so any drift since generation fails), an
unlabeled timing/content override, a non-single read-service replica, or any diagnostic route leaking through the
player origin. Its fixture tests run without Docker or an issuer:

```bash
bash scripts/test-verify-playtest-deployment.sh
```

Normal games use production timing and the committed `config-server/config-repo` values. Any accelerated or
forced timing/content override must be recorded with `PLAYTEST_TIMING_PRESET=test-override` before generating
the manifest; an unlabeled override fails validation rather than silently becoming the normal ruleset.

Initial limits are documented, not scaled past: player state synchronizes by authenticated polling against one
read-service instance. Do not claim multi-instance socket fan-out for this deployment.

Teardown removes only the task-owned project, reusing and protecting unrelated workloads:

```bash
docker compose -p temporal-rift-playtest -f compose.yml -f compose.playtest.yml down -v --remove-orphans
```

## Isolated simulation lanes

`compose.simulation.yml` is an overlay over `compose.yml` that provides one isolated,
reproducible execution lane that plays any number of cases in sequence, each in its own execution context
carrying its rules (`simulation-control-api` 2.1.0 opens and closes one per game, so the lane never restarts
between cases): game-service, timeline-service and read-service run with their
isolated execution mode enabled (`GAME_SIMULATION_ENABLED=true`), and a case is closed on all three before the next
one opens, so read-service never serves a closed case's game. Every resource is
scoped to the task-owned `temporal-rift-sim-<lane>` project with lane/experiment/case
labels, and only the lane's service ports are published on loopback. Bots use the normal
authenticated participant APIs with deterministic per-seat identities; only the
operator reaches the control operations, and a separate observer reads that lane's
event topics with independent credentials. Each project provisions an isolated broker.
Only the observation overlay publishes a loopback port for the test harness.
See `simulation/README.md` for the lane permissions.

Each lane deployment writes an immutable manifest (`simulation/lanes/<lane>/`) recording
service revisions, adopted contract versions, the canonical effective rules document and its
digests, content digests with retained bundle contents, the `LOGICAL` timing mode, and identity
attribution without secrets. `effectiveRulesDigest` identifies the rules meaning computed from
`properties`; `rulesArtifactDigest` identifies the retained `effective-rules.json` artifact.
`verify-simulation-deployment.sh` fails before startup on any missing or drifted input
(`MANIFEST_MISMATCH`) and on any lane service that does not pin `simulation-control-api` 2.1.0 or a later 2.x,
naming the service and its pin, and `check-simulation-readiness.sh` requires game-service and
timeline-service drained on the same bundle plus downstream watermark observation before gameplay;
read-service only consumes, so it has no outbox or timers to drain.
Teardown removes only the named lane project; durable workbench evidence lives outside
it. See `simulation/README.md` for the exact provision, readiness, cancellation, and
validation commands.

A lane starts only what a game needs: PostgreSQL, Kafka, topic creation, the config server and game-service,
timeline-service and read-service. kafka-ui, zipkin, kafka-exporter, victorialogs, victoriametrics, alertmanager and
vmalert belong to the Compose profile `observability`, which no lane command enables (the development stack, started
with `compose.yml` alone, is unchanged), and the lane services export no traces (sampling probability 0, no exporter
endpoint). Every lane serves the baseline configuration bundle; a rules variant is defined as overrides in the
workbench. `scripts/recycle-simulation-lane.sh` is recovery for a lane whose services are unhealthy or whose
execution context cannot be closed; playing a case never needs it.

### Lane memory limits

Every container a lane starts has a memory limit and every JVM a maximum heap. Each limit is the container's peak
memory measured on the light lane while the workbench E2E plays its cases, plus 25% headroom, rounded up to 32 MiB;
`scripts/check-simulation-memory-limits.sh <resource-samples-file>` recomputes that from the run's resource samples and
fails when a limit differs. `verify-simulation-deployment.sh` fails when a limit here differs from the overlay.

| Container | Limit | JVM max heap | Measured peak (MiB) |
|---|---|---|---|
| `postgres` | 512m | n/a | pending first measured run |
| `kafka` | 1024m | 512m | pending first measured run |
| `kafka-topics` | 256m | 128m | pending first measured run |
| `config-server` | 512m | 256m | pending first measured run |
| `game-service` | 1024m | 512m | pending first measured run |
| `timeline-service` | 768m | 512m | pending first measured run |
| `read-service` | 768m | 512m | pending first measured run |
| `kafka-observer` | 32m | n/a | pending first measured run |

```bash
export SIMULATION_LANE=<lane> SIMULATION_EXPERIMENT=<experiment> SIMULATION_CASE=<case>
export JWT_ISSUER_URI=https://<issuer-minting-lane-identities>
bash scripts/write-simulation-manifest.sh
bash scripts/verify-simulation-deployment.sh
docker compose -p temporal-rift-sim-$SIMULATION_LANE -f compose.yml -f compose.simulation.yml up --build -d
bash scripts/check-simulation-readiness.sh
docker compose -p temporal-rift-sim-$SIMULATION_LANE -f compose.yml -f compose.simulation.yml down -v --remove-orphans
```

## Browser end-to-end verification

The command-only system E2E harness above proves cross-service behavior through direct HTTP commands; it never
proves a human can actually complete a normal game through the real, deployed browser client with a genuinely
separate authenticated session per player. `docker-compose.e2e.yml` declares a complete, self-contained deployment
for this purpose — every backend service, the gateway, the identity provider, and the Playwright test runner itself
as one more Compose service — and drives it with real, isolated Playwright browser contexts, one per player, each
performing its own OIDC login, under accelerated, explicitly labeled test-override timing.

Unlike the command-only harness and the real playtest deployment above, this suite does not reuse `compose.yml`/
`compose.playtest.yml`: the browser (running inside the `e2e-tests` container) needs to reach every service by the
same DNS names a real browser session would use, and its own test-runner container needs matched Playwright/Chromium
OS dependencies that only the Playwright-vendor base image guarantees — `docker-compose.e2e.yml` is a self-contained
declaration of that topology, not an overlay on the dev/playtest Compose files.

Covered flows:

| Flow | What is proven |
|---|---|
| Full lifecycle | Three isolated browser contexts sign in, create/join/start a game, keep five of seven offered cards, submit action rounds and any triggered paradox resolution, and reach authoritative terminal results through the rendered board. Targets include event lists, paired outcomes, player lists, and a Decoy disguise. |
| Every faction's normal path | A five-player game (one seat per faction) exercises a server-accepted card action and an available faction special per owner. The Activist's accepted declaration before Round 1 counts as its special action. |
| Private-view isolation | Every context's captured network traffic is searched for every other player's own dealt hand, allowing earned Intercept intel. Each private intel entry must match the recipient's own accepted information-card action, game, era, round, and target; independently earned identical intel is allowed. Public roster, outcome, round-summary, progress, and chain payloads are checked for forbidden private detail throughout the captured session. |
| Explicit passes | A player passes through the rendered action controls, reloads, and sees the accepted decision without spending a card or submitting twice. An empty paradox-resolution offer can also pass. |
| Reload and round-timeout recovery | An accepted decision survives reload both with and without its HTTP acknowledgement; request counts catch duplicate submissions. A player who never responds still advances on the accelerated timeout. |
| CI timing provenance | The deployment's effective manifest is asserted to record this suite's accelerated timing as `test-override`, never as the normal-play ruleset. |

The test override sets hand selection, declaration, and paradox resolution to 15 seconds, and action rounds to
30 seconds. Each game's 12-minute bound allows all five eras to advance on those timers. Parallel scenarios retain
separate browser instances, while all calls and callbacks within one scenario stay on its Playwright owner thread.

Explicitly excluded: human-paced production timing, forced coverage of every random card or rare ending, and
WebSocket delivery/disconnect recovery. Authenticated polling supplies these browser journeys' state recovery.
Randomly triggered paradox phases are driven through the board; the suite does not claim they trigger in every game.

### Prerequisites

- `docker` (Compose v2.24.4+), plus sibling `game-client`, `game-service`, `timeline-service`, and `read-service`
  checkouts — each is built into its own image before the deployment starts (see Run below). No Node, Java, Maven,
  or browser install needed on the host: the test runner is itself a Compose service, built from the pinned
  official Playwright Java image, which already has matched Chromium OS dependencies.

### Run

Build each application image, tagged by that checkout's commit, then bring up the deployment and run the suite as a
one-off Compose service:

```bash
export GAME_SERVICE_TAG=$(git -C ../game-service rev-parse --short HEAD)
export TIMELINE_SERVICE_TAG=$(git -C ../timeline-service rev-parse --short HEAD)
export READ_SERVICE_TAG=$(git -C ../read-service rev-parse --short HEAD)
export WEB_CLIENT_TAG=$(git -C ../game-client rev-parse --short HEAD)

(cd .. && docker buildx bake --load -f infrastructure/browser-e2e/docker-bake.hcl)

docker compose -f docker-compose.e2e.yml up -d
docker compose -f docker-compose.e2e.yml --profile test run --rm e2e-tests
docker compose -f docker-compose.e2e.yml down -v
```

`browser-e2e/docker-bake.hcl` builds all six images in parallel: the four application images, tagged by commit, plus
the `config-server` and `e2e-tests` images Compose would otherwise build itself (`up -d --build` still works for
those two if you skip the bake). `.github/workflows/browser-e2e.yml` runs the identical sequence in CI, caching the
image layers across runs in the GitHub Actions cache, and uploads a `browser-e2e-diagnostics-*` artifact (Compose logs/state plus each scenario's Playwright trace,
via `scripts/capture-browser-e2e-diagnostics.sh`) on failure only — bearer tokens and JWTs are redacted from logs
and trace archives, then the bundle is checked for remaining credentials before it is written.

Like the other end-to-end suites, it runs when an epic closes (`epic-e2e.yml`) or via manual `workflow_dispatch`.

`cert-init` generates a self-signed HTTPS certificate for the gateway (`app.e2e.test`) and the identity provider
(`auth.e2e.test`), plus a Java truststore the three backend services trust it through — see
`docker-compose.e2e.yml`'s comments for the full init-service layout (`cert-init`, `kafka-topics`,
`identity-provider-ready`, `playtest-manifest-init`) and why each is kept single-purpose rather than combined.

### Focused harness checks

`mvn test` verifies polling thread ownership, rejects private fields in public payload fixtures, and checks private
intel entitlement and expiration without Docker or a browser. Page-object checks run in Chromium against deterministic
control fixtures, including delayed targets that must retry without passing, independently of the full
deployment's random deals. Install the pinned browser once, then run only those checks:

```bash
mvn exec:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.classpathScope=test -Dexec.args="install chromium"
mvn verify -Pbrowser-e2e -Dit.test=GameScreenIT
```

These checks cover list targets, paired outcomes, disguises, declarations, and passes. They validate harness
behavior; the deployed `BrowserGameplayIT` scenarios provide the separate proof that those journeys work through
the actual client and services. Keep `pom.xml`'s Playwright version equal to the pinned runner image version.

## Deployed simulation workbench verification

The workbench E2E proves the simulation workbench milestone against real deployments: the workbench and its
designer UI drive isolated game/timeline/read lanes through authenticated participant and control interfaces, and
gameplay is played by the real services. It runs locally only and has no CI workflow. It is independent of the
system, browser and security suites, which remain the gates for human gameplay.

| Suite | Runs | Proves |
|---|---|---|
| `core` | `WorkbenchMilestoneIT`, `AccessBoundariesIT`, `DesignerJourneyIT` | The seed-42 matrix (all 10 three-, 5 four- and 1 five-player faction sets, `CYCLIC` rotation, `random-v1` and `faction-greedy-v1`, two rules variants = 220 coordinates) is fully accounted for; report figures equal figures recomputed from the case results; a multi-seed fixture reports block counts, 95% block-bootstrap intervals and paired differences, and an induced lane fault shows its unmatched counterpart; a saved case reproduces (`MATCH`) after a workbench restart while other lanes are busy; tampered or missing inputs are refused (`MANIFEST_MISMATCH`); repeated HTTP operations and redelivered Kafka records add no samples; PLAYER replays share no hand cards and OBSERVER replays need `simulation:observe`; sequential cases of both variants on one lane each find only their own game on read-service; ordinary deployments, read-service included, answer control operations with 404, and bots receive 403; cleanup names only task-owned resources; and the designer UI journey (preview/freeze, launch, progress, report, comparison, player and observer inspection, reproduction) completes |
| `recovery` | `WorkbenchRecoveryIT` | A 1000-case run killed after 400 successes keeps those results unchanged on resume, never counts more than 1000 successes, and keeps them on cancellation |

One-seed fixtures validate workflow and coverage, not statistical balance, and bot results say nothing about balance for
human players. The application-level forged-observer-evidence check lives with the workbench's own tests; the deployed
suite instead shows decisions depend only on participant views by reproducing disturbed games exactly.

### Topology

`scripts/provision-workbench-e2e.sh` builds one deployment (see its header for the environment):

- an OIDC issuer (`ghcr.io/navikt/mock-oauth2-server`, `http://localhost:19000/default`) with interactive designer login
  (`designer` has read, write and observe scopes) and client-credentials tokens for the operator and the deterministic
  bot identities;
- N lanes (`temporal-rift-sim-wbe2e-<n>`, default 2), each `compose.yml` + `compose.simulation.yml` +
  `compose.simulation-observer.yml`, every one serving the `baseline` configuration bundle
  (`scripts/prepare-simulation-bundle.sh` copies it verbatim and the `candidate` variant changes
  `game.rules.probability.push-shift.II` from 20 to 25). Each lane manifest
  records its bundle's `effectiveRulesDigest`, `rulesArtifactDigest` and `effectiveContentDigest`, and retains the
  canonical `effective-rules.json` beside it;
- an ordinary deployment (`temporal-rift-wbe2e-ordinary`) of game-service, timeline-service and read-service without
  simulation mode;
- the workbench stack (`temporal-rift-workbench-e2e`): the workbench, its database and a lane recycler.

A lane plays any number of cases in sequence, each in its own execution context carrying its rules and closed on
game-service, timeline-service and read-service before the next one opens, so no case recycles it. The recycler's
`POST /lanes/{lane}/reset` and `scripts/recycle-simulation-lane.sh` (which removes only that lane's project and starts
it again) are recovery for a lane whose services are unhealthy or whose context cannot be
closed. The workbench
consumes per-lane broker addresses, served bundle digests, the lane's `rules-document`, and the reset hook as lane
configuration (`workbench.execution.lanes[]`), written to `target/workbench-e2e/lanes.yml` together with the lane
credentials, which never enter evidence. The lane manifest directory is mounted read-only at `/etc/workbench/lanes`,
and provisioning refuses a lane whose document is missing or whose canonical properties digest differs from
`rules-digest`.

### Run locally

Needs the `game-service`, `timeline-service`, `read-service` and `simulation-workbench` checkouts as siblings, Docker
Compose 2.24.4+, Maven 4 and a `MAVEN_SETTINGS` value holding your Maven settings. On Windows, run every command below
from Git Bash against Docker Desktop:

```bash
export MAVEN_SETTINGS="$(cat ~/.m2/settings.xml)"
bash scripts/provision-workbench-e2e.sh
mvn verify -Pworkbench-e2e -Dit.test=WorkbenchMilestoneIT,AccessBoundariesIT   # or WorkbenchRecoveryIT
bash scripts/cleanup-workbench-e2e.sh
docker rm -f wbe2e-protected-decoy   # the access suite leaves its lookalike for the cleanup to spare
```

`DesignerJourneyIT` also needs Chromium (`mvn exec:java -Dexec.mainClass=com.microsoft.playwright.CLI
-Dexec.classpathScope=test -Dexec.args="install chromium"`). Suite sizes are system properties
(`workbenchE2e.recovery.cases`, `workbenchE2e.recovery.interruptAfter`, `workbenchE2e.matrixTimeoutMinutes`, ...). A
full run is long: every case is a real game, so measure before relying on any size.

### Evidence and measurements

Each run uploads `workbench-e2e-evidence-<suite>-*`: per-suite JSON (`formatVersion` 1) with service image digests and
revisions, contract pins, lane bundle digests, policy bundles, analysis version and seed, `LOGICAL` timing, the case
table with semantic result digests, and measured runtime and throughput; the lane manifests; the deployment descriptor;
and resource samples. The job summary renders the measured runtime, throughput and peak container CPU/memory of that
run. They describe that run on that runner; no performance claim is made. A failing run also uploads container state and
logs of every project the deployment owns (`workbench-e2e-diagnostics-*`); the file holding lane credentials is never
captured.
