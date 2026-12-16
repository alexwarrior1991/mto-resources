# 01 — Architecture

Spring Boot 4 / Java 25, the three layers of `mto-maintenance` under `com.alejandro.mtoresources`:

- `domain/model` — framework-free rules: `CrewComposition` (1 leader + 2..6 linemen; the same rule is
  copied in `mto-maintenance` for the crew of a shift), `OrganizationRules` (parent of a strictly
  higher level, head of the category of the level, who can be a lineman), `FleetRules` (a model
  coherent with its mobility; where a vehicle can be; towing and carrying; the driver qualification of a
  model; where a road-rail vehicle may on-track: the rules of a track access point), `ExpiryRules` (when something expires and what to warn about), `DomainValidations`.
- `application` — `dto` (one package per resource), `service` + `service/impl` (package-private impls
  behind public interfaces; `OrganizationLookups` and `FleetResponses` are shared helpers;
  `ResourcesEvents` is the event contract), `mapper` (MapStruct, entity → response only), `exception`.
- `infrastructure` — `persistence` (entities, repositories with the native upserts of the position and of the
  track access points,
  specifications, Envers audit), `web` (controllers, `MergePatchArgumentResolver`, `PreferHeader`,
  the exception handler, the `republish` Actuator endpoint), `messaging/rabbitmq` (the consumers of the
  shifts of `mto-maintenance`, the positions of `mto-field` and the track access points of `mto-configuration`) and `messaging/outbox` (the copy of `mto-configuration`'s outbox).
- `configuration` — security (Keycloak resource server), `rabbitmq`, `messaging` (signature), `outbox`,
  `async` (virtual threads and the background operations), `expiry` (`ExpiryWatchProperties` and the
  daily scheduler of `ExpiryWatchService`, `app.resources.expiry.*`), JPA auditing, OpenAPI, the `Clock`.

## Virtual threads

`spring.threads.virtual.enabled` puts Tomcat, `@Scheduled` (the outbox relay, the heartbeat of the
background operations) and the RabbitMQ listeners on virtual threads. `AsyncConfiguration` gives the
background work its own `newVirtualThreadPerTaskExecutor`, decorated so that the new thread carries
the MDC (`correlationId`) and the `SecurityContext` of whoever asked: without them `created_by`, the
Envers revision and the `actor` of the events would be lost.

The `@Scheduled` jobs (the outbox relay, metrics and purge; the heartbeat, abandon check and purge of
the background operations; the daily expiry watch) run on a pool of `spring.task.scheduling.pool.size`
threads (`SPRING_TASK_SCHEDULING_POOL_SIZE`, 4), virtual or platform according to the flag
(`configuration/scheduling/SchedulingConfiguration`, the same as `mto-notification`'s). Boot's own
scheduler runs every `fixedDelay` job on one thread, with virtual threads too: a relay waiting for a
broker that did not answer stopped the heartbeat, and another replica gave up for abandoned the
operations this one was still running. A job still never overlaps itself. The immediate dispatch of the
outbox (`outbox-dispatch`) is not scheduled and stays one thread.

The scarce resource is not the thread but the **connection**: a virtual thread is cheap, but while it
works it holds a Hikari connection. So the pool size is explicit (`DATABASE_POOL_MAX_SIZE`, 10, as in
`mto-maintenance` and `mto-stock`: the pools of every service share the 100 `max_connections` of the
PostgreSQL of `mto-platform`) and everything that runs in the background has a cap for the whole
deployment (`app.operations.max-active`, 4), counted in the database, not in a semaphore that three
replicas would triple. A request waits at most `spring.datasource.hikari.connection-timeout`
(`DATABASE_POOL_CONNECTION_TIMEOUT`, 10000 ms, below the gateway's 15 s read timeout) for a connection:
past it, 503 `APP-503` with `Retry-After`, instead of waiting, and committing, after the gateway has
answered 504 for it (Hikari's default is 30 s).

The connection to the broker is opened with a deadline as well: `spring.rabbitmq.connection-timeout`
(`SPRING_RABBITMQ_CONNECTION_TIMEOUT`, 5 s) instead of the 60 s the RabbitMQ client waits by default for a
host that does not route (its AMQP handshake with a broker that accepts and does not answer is already cut
at 10 s). Who waits for it is the outbox relay and the listener containers when they reconnect, never a
request.

## Calls to Keycloak and their deadlines

Nothing that waits for Keycloak waits without a limit, and nothing waits longer than the gateway (15 s):

| Call | Limit | Property (variable) |
|---|---|---|
| The JWK Set the JWTs are validated with (lazy, cached by Spring Security) | connect 2 s, read 3 s (Spring Security's default is 30 s + 30 s) | `app.keycloak.http.jwk-set-connect-timeout`, `jwk-set-read-timeout` (`KEYCLOAK_JWK_SET_*`) |
| The token of `mto-resources-svc` (`client_credentials`) | connect 2 s, the whole answer 5 s (Spring Security's default client has **no** timeout) | `app.keycloak.http.token-connect-timeout`, `token-read-timeout` (`KEYCLOAK_TOKEN_*`) |
| Each page of the Admin API | connect 2 s, read 10 s | `spring.http.clients.*` (`APP_KEYCLOAK_ADMIN_CONNECT_TIMEOUT`, `APP_KEYCLOAK_ADMIN_READ_TIMEOUT`) |
| The whole discrepancy report (the token and every page of every profile) | 12 s, and 50 pages of 100 users per profile | `app.keycloak.admin.report-deadline`, `max-pages` (`APP_KEYCLOAK_ADMIN_REPORT_DEADLINE`, `APP_KEYCLOAK_ADMIN_MAX_PAGES`) |

`KeycloakHttpClients` builds the first two as Spring Security builds its defaults (the same message
converters and OAuth2 error handler for the token, the same `RestTemplate` for the JWK Set) with the
timeouts added. The report reads Keycloak on a virtual thread so that it can stop waiting: past its
deadline the reading is interrupted and the answer is 503 `KCK-503`. A JWK Set that cannot be downloaded
is a 401 for that request, as before, only sooner: Spring Security's `withJwkSetUri` builder does not
expose Nimbus's outage tolerance (serving the cached set while Keycloak is down), so there is none.

No global `lock_timeout`, on purpose. The waits on row locks here are part of the rules (units, then
people, a vehicle: locked in one fixed order for the length of one write, so that counts and the order of
the published events are right), a background operation holds its scope for as long as its work lasts
(`BudgetedOperations`, which waits for it without a connection), and the outbox and the inbox claim with
`skip locked`. A global timeout would turn a write that queued behind another into an error the client
has to repeat, and would cut the background work it exists to let finish. What bounds a request is the
connection timeout above and the gateway.

## Background operations (`BudgetedOperations`)

What may take long runs as an operation (`background_operation`): the work starts on a virtual thread
in its own transactions and the caller waits up to a **budget**. If it finishes in time, the answer is
the usual one; if not, `202 Accepted` with the operation, and `GET /api/v1/resources/operations/{id}`
gives its result (the same body the synchronous call would have given, or its error with its code).

- **Opt-in** (RFC 7240): only a request with `Prefer: respond-async` (and `wait=N`, bounded by
  `app.operations.max-wait`) gets a 202; without it a call is synchronous. Nothing that exists breaks.
- **Cap**: `app.operations.max-active` live operations (queued or running with a fresh heartbeat) in
  the whole deployment, checked under an advisory lock when the row is inserted; above it, 429
  `OPS-429` with `Retry-After`.
- **One at a time per scope** (`EP-14`, `republish`): the next one waits `QUEUED` and **holds no
  connection** while it waits. In one instance it waits on a fair lock per scope
  (`OperationScopeLocks`), without asking the database, and with that turn a short transaction starts
  it: the previous one of the instance has already finished and said so. Only when another replica has
  the scope (the turn in `background_operation` is what holds between replicas) does it let the lock go
  and look again with a growing backoff (200 ms → 2 s). A waiting virtual thread costs nothing.
- **Heartbeat and abandon**: every replica beats for its live operations; one whose heartbeat stops for
  `app.operations.stale-after` is failed (`OPS-410`) by any replica, with `abandoned_at`. The abandon check
  beats first for the operations of its own process, so a replica never abandons what it is running itself
  because its heartbeat was late. **The outcome of the work wins over an abandon**: the work commits in
  its own transactions, so when it ends on a replica that was only late, the operation says what the work
  did, `SUCCEEDED` with its result or `FAILED` with the work's own error (a 409 a retry does not fix,
  instead of an `OPS-410` that invites one), with a WARN in the log and `abandonedAt` kept in the row and
  in the answer; one abandoned in the queue, which never worked, stays `OPS-410`. A client that had read
  `OPS-410` and retried is the case that remains, and it is the one `abandonedAt` explains. Meanwhile
  another operation of the same scope may have started: the abandon freed the turn. **A result that
  cannot be recorded is never turned into a failure**: recording it is retried (3 attempts, with the
  poll backoff); if the database never answers, the row stays `RUNNING` without a heartbeat and ends
  `OPS-410` (said in the log), and the request that was waiting receives the result, or the error, of
  the work all the same.
  Finished ones are purged after `app.operations.retention`.
- **Context**: what the servlet request knew (correlation id, method, URI, client address, user agent)
  is copied into `BackgroundOperationContext`, which the Envers listener and the event factory read on
  the worker thread.

Today it serves `POST /actuator/republish`, always asynchronous. The consumer of shifts is
asynchronous by nature (it arrives by the broker).
