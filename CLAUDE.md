# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

MTO Resources: a Spring Boot 4.1 / Java 25 API for the **people, the organization and the fleet** of
the MTO domain (railway catenary), shared by `mto-maintenance` and by `mto-production` (the progress control of the construction works, which
keeps a snapshot of the `CONSTRUCTION` teams from the `team` events).
Every person has a record (with or without a Keycloak user; a user, when it has one, that exists in the realm) and a category (`WORKER`, `TEAM_LEADER`,
`SUPERVISOR`, `CHIEF_SUPERVISOR`, `CHIEF_MAINTENANCE`, `CHIEF_CONSTRUCTION`, `PROJECT_MANAGER`); the
organization is a tree (project → department → chief supervision → supervision → team) where **a team
works in vehicles of the fleet (at least one, one of them the main one) with one team leader, always, who has a user, and 2 to 6 linemen**; the fleet is rail-only,
road-rail and road-only vehicles of a model, with where each one is at every moment, and the calibrated
instruments. What expires (the qualifications of every person, the documents of every vehicle, the
calibration of every instrument) is kept here with its dates and warned about every day; whether
something expired enters a shift is decided by `mto-maintenance`. So is when someone or something is not
available (the absences of a person, the repairs that immobilise a vehicle), which travels as periods.

Read `docs/` in order: `00-project-overview.md` … `07-auditing.md`. Those documents plus this file are
the source of truth; `03-database.md` documents the schema and should be checked before changing
persistence code.

⚠️ `mto-maintenance`, `mto-configuration` and the rest are **independent sibling repositories**. EP,
track and station ids of `mto-configuration` are plain `bigint`s here, without a foreign key; of its
masters only the track access points are kept, as a snapshot fed by its master-data channel. What it
needs from `mto-maintenance` (where the vehicles of a shift went) arrives by RabbitMQ, and what
`mto-maintenance` needs from here (teams, crews, vehicles) leaves by RabbitMQ; what happens to a user in
`mto-users` (deleted, disabled, enabled) arrives by RabbitMQ too. **The only call it makes** is reading
Keycloak (`KeycloakDirectory`, the read-only service account `mto-resources-svc`), for the discrepancy
report and for the user of a person whose `username` is set: it never writes the realm.

⚠️ The local infrastructure (PostgreSQL, RabbitMQ, Keycloak, the trace collector) is brought up by
`mto-platform`. `compose.yaml` here holds **only the application**.

Documentation in English; comments in the code in Spanish; commits in Spanish.

## Commands

```bash
./mvnw compile
./mvnw test                                   # Docker for Testcontainers, or TEST_DATABASE_* pointing at a PostgreSQL
./mvnw test -Dtest=BusinessLayerTest
./mvnw spring-boot:run                        # dev profile: port 8089, Swagger open
MESSAGING_EXAMPLES_WRITE=true ./mvnw test -Dtest=MessagingContractExamplesTest   # regenerate the contract examples
```

Local environment: `cd ../mto-platform && docker compose --profile all up -d && ./keycloak/apply-partials.sh`.
Profiles `dev` (default), `test`, `prod`. Port **8089** (`dev`); the container listens on 8080. Behind
the gateway the prefix is `/api/resources`. Virtual threads are on (`SPRING_THREADS_VIRTUAL_ENABLED`); the
`@Scheduled` jobs run on a pool of 4 (`SchedulingConfiguration`, `SPRING_TASK_SCHEDULING_POOL_SIZE`),
virtual threads or not, because Boot's scheduler runs every `fixedDelay` on a single thread and an outbox
relay that waited for the broker stopped the heartbeat of the background operations; `outbox-dispatch`
stays one thread. Flyway on startup, Hibernate `ddl-auto: validate`: every
schema change is a new migration, and one that changes an audited table changes its `_aud` twin; a new
audited table adds its `idx_<table>_aud_id_rev` `(id, rev)` (`V14`: the history of a row filters by `id`).

## Architecture

Three layers under `com.alejandro.mtoresources`, the same split as `mto-maintenance`:

- `domain/model` — framework-free rules: `CrewComposition` (`MIN_LINEMEN = 2`, `MAX_LINEMEN = 6`;
  `mto-maintenance` keeps a copy for the crew of a shift), `OrganizationRules`, `FleetRules` (also the rules
  of a track access point, `accessPointViolation`), `ExpiryRules`
  (expired from the day after the expiry date, the warning window, the default expiry of a type),
  `RepairRules` (the transitions of a repair, and when it leaves the vehicle unavailable) and
  `UnavailablePeriod` (`{from, to}`, both included, `to` null without end). They return the reason instead
  of throwing: the caller decides 400 or 409.
- `application` — `dto` (one package per resource), `service` + `service/impl` (package-private impls;
  `OrganizationLookups` loads with its 404, walks the tree, locks teams in id order and republishes
  them; `FleetResponses` builds the fleet answers; `Unavailability` gives the `unavailable` periods every
  person and vehicle event carries; **`ResourcesEvents` is the event contract**),
  `mapper` (MapStruct, entity → response only; `OrganizationUnitResponse` and the fleet answers are
  built by hand because they carry what is computed), `exception`.
- `infrastructure` — `persistence` (entities, repositories, specifications, Envers), `web` (controllers,
  merge-patch, `PreferHeader`/`OperationResponses`, the exception handler, `actuator/RepublishEndpoint`),
  `messaging/rabbitmq` (`MaintenanceEventConsumer`, `FieldEventConsumer`, `MasterDataEventConsumer`),
  `messaging/outbox` (copy of `mto-configuration`'s), `keycloak` (`RestClientKeycloakDirectory`: the Admin
  API, paged up to `app.keycloak.admin.max-pages`, a missing role empty, anything else `KCK-503`).
- `configuration` — security (also `KeycloakHttpProperties`, `app.keycloak.http.*`, and `KeycloakHttpClients`:
  the token request and the JWK Set download with their timeouts), `rabbitmq`, `messaging` (signature), `outbox`, `async` (virtual threads,
  `OperationsProperties`, the scheduler of the background operations), `scheduling`
  (`SchedulingConfiguration`, the pool the `@Scheduled` jobs run in), `expiry` (`ExpiryWatchProperties`,
  `app.resources.expiry.*`: `enabled`, `cron` in UTC, `warning-days` 30; the daily scheduler of
  `ExpiryWatchService`, only with the broker on, off in `application-test.yml`), `telematics`
  (`TelematicsProperties`, `app.resources.telematics.min-interval`, 5 min), `keycloak`
  (`KeycloakAdminProperties`, `app.keycloak.admin.*`, and the `RestClient` with the token of
  `mto-resources-svc`, built here and not taken from the context, like the stock client of `mto-maintenance`;
  `report-deadline`, 12 s, and `max-pages`, 50; off in the tests), JPA auditing, OpenAPI, `Clock`.

### Rules that must not be broken

- **The user of a person is looked up in Keycloak before the transaction, never inside it.**
  `PersonServiceImpl.create`/`update`/`patch` are not `@Transactional`: when the `username` is set or
  changes they read the user first (`KeycloakDirectory.findUserByUsername` through `KeycloakReads.within`,
  the report's deadline; no row locked, no connection held) and then write in a `TransactionTemplate`.
  No such user, or a `service-account-*`: 400 `PER-001` on `username`; Keycloak not answering: 503
  `KCK-503` and nothing written, never a username taken unverified. `keycloakUserId` and `userEnabled`
  (`V15`) are what Keycloak says (the request's `keycloakUserId` is ignored), emptied with the username,
  and kept up to date by `UserAccountEventHandler` from the `mto-users` events. The usernames of before
  stay unverified until set again; the report's `withoutActiveUser` lists what does not match. A user
  stored as disabled is read again whenever its person is saved (the `mto-users` events are best effort, and
  `mto-maintenance` refuses to assign a person whose user is disabled); that reread never stops the save.
- **Whoever is given a unit to lead from now on has a username** (`requireHead`, 409 `UNI-001`: creating
  a unit, a new head, a team that comes back); a lineman may have none, and whoever already led stays.
- **A team has its vehicles in `team_vehicle`** (`V16`), one of them the main one, mirrored in
  `default_vehicle_id` by `OrganizationUnitServiceImpl.writeVehicles`, the only writer. A team created
  from now on has at least one (400); the set is replaced, never emptied; the teams of before without
  any keep working. A vehicle exists, is active and **works with one active team at a time** (409
  `UNI-001`): no index can say it ("active" is on the team row, and a deactivated team keeps its rows),
  so it is decided with the vehicle rows locked in id order (`OrganizationLookups.lockVehicles`),
  **after the units and the people**. A vehicle of an active team is not retired (409 `VEH-001`).
- **A team is born complete and never leaves the crew rule**: created with its `headPersonId` and 2 to 6
  `memberPersonIds` (400 otherwise); its leader is replaced, never emptied; `POST /members` with 6 and
  `leave` with 2 are 409 `UNI-001`; several change at once through `PUT /members`. The counts are made
  with the team row locked. A lineman is a `WORKER` or a `TEAM_LEADER`, never the leader of the same
  team; a person is an open lineman of one team and leads one active team at most (partial unique
  indexes) and is never both. A deactivated team releases its linemen and comes back with new ones.
- **Whoever is given a team (as its leader or as a lineman) is locked first, after the units.** "Never
  both" is checked between two different teams and no index covers it, so every path that assigns a head
  or linemen (creating a unit, a new head, `POST`/`PUT /members`, reactivating a team) locks those person
  rows in id order (`OrganizationLookups.lockPeople`) before reading their other role. **The lock order is
  one for the whole service: units first (the one being changed, then teams in id order, `lockTeams`),
  people after, in id order** (`lockPeople`, or `findByIdForUpdate` for a single one, as `PersonService.patch`,
  the qualifications, the absences and `UserAccountEventHandler` do), **the vehicles of a team last, in id
  order** (`lockVehicles`). Never a unit with a person already locked.
- **Every transaction that publishes a `team.updated` locks those team rows in id order first**
  (`OrganizationLookups.lockTeams`), before building the view; the same for the vehicles of a model, for
  the people who hold a qualification type, for the person whose qualifications change and the vehicle
  whose documents change (`findByIdForUpdate`: their event carries the whole list) and for what
  `republish` publishes. The consumers' watermark is the outbox `sequenceNumber`, so its order
  must be the order of the commits. What republishes what is in `docs/06-messaging.md`.
- **`vehicle_position` moves only through `VehiclePositionRepository.moveTo`**, the native upsert with
  the `observed_at` watermark inside the statement; never read-then-write. `vehicle_location_event` is
  append-only.
- **`track_access_point` is a snapshot of `mto-configuration`, written only by `TrackAccessPointRepository`**
  (`V9`): a native upsert keyed by the id of `mto-configuration` with the `sequenceNumber` watermark inside its
  `WHERE` (a message without one applies and keeps the stored one), never read-then-write and never through
  the API (`GET /track-access-points` reads it; a write is denied). A `DELETED` disables it and advances the
  watermark, also for one never seen. Not audited, `@Immutable` for Hibernate; `kind`/`side` are `varchar`, not
  enums, because they are another service's values.
- **An expiry is warned about once per expiry date**: `ExpiryWatchService` writes the mark
  (`expiring_notified_for` / `expired_notified_for` of `person_qualification`, `vehicle_document` and
  `instrument`) with native SQL and the condition inside the statement (`is distinct from :expiresOn`), and
  publishes only when it changed one row, in the same transaction, with an `operationId` derived from what
  it tells (`ResourcesEvents.expiryOperationId`). Hibernate never writes the marks (`insertable = false,
  updatable = false`), they are `@NotAudited` and do not bump `version`. Expired is from the day after
  the expiry date (`ExpiryRules`).
- **Where a vehicle can be is decided by its mobility** (`FleetRules`): a rail-only vehicle is never on
  the road and is parked on a track; a road-only one is never on the track; an attached one is towed by
  one with `TOWING` on the same way or carried by a road vehicle (or anything, if portable), and is read
  where its carrier is. A location that says its `accessPointId` (never required) is checked by
  `FleetRules.accessPointViolation`, 409 `VEH-001`: the access point is enabled, on the location's track (if it
  says one), admits road-rail vehicles (if the vehicle is one), is a `PREPARED_ACCESS` if the model
  `needsPreparedAccess`, and takes the model's `maxGrossT`/`maxAxleLoadT` (when both figures are known); an
  unknown one is 404 `TAP-404`. The answer keeps `accessPoint` as the free text and adds `trackAccessPoint
  {id, name, kind}` (a new key: a published key never changes type).
- **When someone or something is not available travels as periods, never with its reason.** Every
  `person.*` and `vehicle.*` carries `unavailable [{from, to}]`, from `Unavailability`: the absences of the
  person (`person_absence`, `V11`) and the repairs that immobilise the vehicle, planned or open
  (`vehicle_repair`, `V12`), that end today or later. Every publisher of those events asks it; one without
  the list would tell the consumer there is nothing. Two absences of a person do not overlap (409
  `ABS-001`, decided with the person row locked).
- **The repair rules the status of the vehicle** (`VehicleRepairService`, the vehicle row locked): opening
  one that immobilises puts a vehicle that could work `UNDER_REPAIR`; closing or cancelling the last open
  one puts it back `OPERATIONAL` if it is still `UNDER_REPAIR`; putting it back to work by hand while one is
  open is 409 `VEH-001`. `PLANNED -> OPEN -> CLOSED`, or `CANCELLED` (`RepairRules`, 409 `REP-001`); nothing is
  deleted.
- **A GPS moves only what it can see**: `POST /telematics/positions` records `ON_ROAD` with `source =
  TELEMATICS` through `VehicleLocationService.record`, each position in its own transaction with the
  vehicle row locked, at most one every `min-interval` per device, and ignores (with the reason, never
  failing the batch) an unknown device, a retired, rail-only or attached vehicle, and one `ON_TRACK` in a
  shift (`SHIFT`/`FIELD`).
- **A model is coherent with its mobility** (`FleetRules.typeViolation`); a vehicle carries what its
  model needs (plate if it runs on the road, rail number if it may run on open track). A self-propelled
  model that does not say the qualification of its driver takes the one of its mobility
  (`FleetRules.defaultDriverQualification`); one that does not move by itself (a wagon, a trailer) has
  none by default, because it is towed or carried, not driven (`V10` emptied what `V8` had given them).
- **Permission ≠ position.** Keycloak profiles say what someone may do; the tree says whom they lead.
  This service never writes the realm. The position profiles (`mto-position-*`) live in
  `mto-platform/keycloak/mto-positions-cross-service.json`.
- **Background work holds no connection while it waits** (in one instance on a lock per scope,
  `OperationScopeLocks`; between replicas it looks again with a backoff) and is capped for the whole
  deployment in the database (`BudgetedOperations`); an API route that adopts it does so through
  `Prefer: respond-async` only, so the existing clients stay synchronous. **The outcome of the work wins
  over an abandon**, as in `mto-maintenance`: the row count of `markSucceeded`/`markFailed` is read, and an
  operation given up for abandoned (`OPS-410`, `abandoned_at`, `V13`) while it worked ends with what its
  work did (`markSucceededAfterAbandon`, `markFailedAfterAbandon`, a WARN; `abandonedAt` stays in the
  answer); a result that cannot be recorded is retried, never turned into a failure, and whoever waits
  receives the work's result or error all the same; the abandon check beats first for its own process.
- **Nothing waits for Keycloak or for a connection longer than the gateway (15 s)**
  (`docs/01-architecture.md`, *Calls to Keycloak and their deadlines*). A hand-built
  `AuthorizedClientServiceOAuth2AuthorizedClientManager` takes its provider from
  `KeycloakHttpClients.clientCredentialsProvider` (Spring Security's default token client has no timeout at
  all), and the `JwtDecoder` its `restOperations` from `KeycloakHttpClients.jwkSetRestOperations` (the default
  is 30 s + 30 s); a `RestClient` given to `setRestClient` keeps the form and token-response converters and the
  `OAuth2ErrorResponseErrorHandler` of the default one. The discrepancy report reads Keycloak on a virtual
  thread under one deadline (`app.keycloak.admin.report-deadline`, 12 s) and at most `max-pages` per profile;
  past either, `KCK-503`. A request waits 10 s for a pool connection (`DATABASE_POOL_CONNECTION_TIMEOUT`), then
  503 `APP-503` with `Retry-After`. No global `lock_timeout`: the lock waits here are on purpose.
- `@Transactional(noRollbackFor = BusinessException.class)` on `VehicleLocationService.record`: its rules
  are checked before writing anything, so a refusal does not doom the inbox transaction of the shift
  consumer, which records `UNKNOWN` with the reason instead.
- An enum literal in JPQL against a `NAMED_ENUM` column is cast to a type that does not exist: pass it
  as a parameter (see `OrganizationUnitRepository.findTeamIds`).

### Security

Resource server of the `mto` realm, audience `mto-resources-api`. Client roles `resources-read`,
`resources-write` (people and their qualifications and absences, units, linemen, parking sites, qualification types),
`resources-fleet-write` (vehicles and their documents and repairs, models, instruments), `resources-location-write` (only `POST /vehicles/{id}/locations`),
`resources-telematics-write` (only `POST /telematics/positions`, the service account `mto-telematics-svc`; no profile carries it), `resources-delete`
(`DELETE`, and `PUT`/`PATCH` with `active=false` through `@PreAuthorize`), `ops-metrics`, `ops-write`;
realm roles only as `ROLE_REALM_*`. No role implies another; anything undeclared under the API is
denied. A new role goes to `SecurityRoles` **and** `keycloak/mto-resources-partial-import.json`.

### Messaging

Publishes `person` (with all its `qualifications`, its `unavailable` periods, and `userId`/`userEnabled` of its
Keycloak user), `team` (with its `vehicles [{id, code, main}]` and the `userId` of every person it names), `vehicle` (with
all its `documents`, its `unavailable` periods and the qualification its model asks of the driver) and `instrument` (`created`/`updated`/`deactivated`), and the
daily expiry warnings `qualification`, `vehicle-document` and `calibration` (`expiring`/`expired`), on
`mto.resources.exchange` through the outbox, inside the business transaction (the relay renews the claim
of each message before publishing it and does not publish one that is no longer its own, counts the
attempt at the claim, so a poison message ends `FAILED` too, and drains what there is within
`app.outbox.pass-time-budget`; timeouts that contradict each other stop the startup; the relay never
writes the `sequenceNumber`; `docs/06-messaging.md`, `OutboxRelayDataJpaTest`); declares no queue (`mto-maintenance` and
`mto-notification` declare theirs). What `republish` publishes carries `republished: true`, and a vehicle
event says whether that change moved its availability (`availabilityChanged`): `mto-notification` notices
people of changes, not of republications nor of every note. Its four consumer queues and their DLQs
are `classic` by default and `quorum` with `app.rabbitmq.queues.type`, as on OpenShift, with
`x-delivery-limit` 5 (`ConsumerQueueProperties`, which declares them exactly as before when `classic`,
because a new argument on an existing queue is refused by the broker). Consumes
`mto.maintenance.shift.*` on its own queue `mto.resources.maintenance.queue` (DLX/DLQ) through the
idempotent inbox, and the positions of the field devices (`mto.field.position.*` on
`mto.field.telemetry.exchange`, queue `mto.resources.field.queue`, `FieldPositionHandler`): `ON_TRACK` with
`source = FIELD` and the reference of the shift, ignored once that shift left the track; and the track access
points of `mto-configuration` (`mto.master-data.track-access-point.*` only, on `mto.master-data.exchange`, queue
`mto.resources.master-data.queue`, `app.rabbitmq.master-data.*`, `MasterDataEventConsumer` →
`TrackAccessPointMasterDataHandler`): the master-data envelope says `data.operation`, which becomes the
`eventName` (`created`/`updated`/`deleted`) of the common inbox and dispatcher (`source_service = mto-configuration`).
And the accounts of `mto-users` (`mto.users.user.deleted|disabled|enabled` only, on `mto.users.exchange`,
queue `mto.resources.users.queue`, `app.rabbitmq.users.*`, `UsersEventConsumer` → `UserAccountEventHandler`,
`source_service = mto-users`): the person of that user (by `keycloakUserId`, else by a username not linked
to another id) loses its user or changes `userEnabled`, with the teams and the person locked in the
service's order, and publishes `person.updated` (and `team.updated` when the team's view of them changed).
Those writes leave a state, so they are idempotent without a watermark; `mto-users` has no outbox, so the
report is the safety net.
The master-data queue need not exist before `mto-configuration` publishes (other queues are bound to `mto.master-data.#`),
but what was published before it is loaded by republishing the access points there. The common inbox is purged once a day (`InboxPurgeService`,
`configuration/inbox`, `app.inbox.*`, the piece of `mto-maintenance`): `PROCESSED` rows after `retention`
(30 days, from `processed_at`), `FAILED` ones after `failed-retention` (90 days), in batches with `skip
locked`; off in the tests, which call it. A purged message is a forgotten one, and a late duplicate is
stopped by what each source carries in its write, not by the inbox (the sequence watermark of an access
point; a location recorded once per vehicle, reference and time, and a position that only moves forward;
`docs/06-messaging.md`, *The inbox forgets*): a new consumed source needs its own before its rows may be
forgotten. **Keys are only added**; a new key or event changes its example in
`docs/messaging/examples/` in the same commit. The other way round, the shift examples of
`mto-maintenance` (`contracts/mto-maintenance/`), the position of `mto-field` (`contracts/mto-field/`) the
access point of `mto-configuration` (`contracts/mto-configuration/`) and the three account events of `mto-users`
(`contracts/mto-users/`, written here in its envelope because it versions no example of them) are copied in `src/test/resources/contracts/`
and `BusinessLayerTest` runs them through the real handler: a change of those examples is copied here in the
same change.

### Testing

One class per layer; add methods, not classes. `BusinessLayerTest` runs the **services against a real
PostgreSQL** with the whole context and a `@Primary` `RecordingEventPublisher` — on purpose, unlike
`mto-maintenance`: the rules here are rules of rows (locks, partial indexes, the position watermark),
which a mocked repository would accept without testing; every case creates its own data with random
codes because the database is shared (the expiry watcher, called by hand, sees everyone's rows: a case
looks only at the events about its own ids). `DomainModelTest`, `ApiAuthorizationRulesTest` (probe controllers
on the real routes, and the `@PreAuthorize` of every real `PUT`/`PATCH` whose body can say
`active=false`), `SecurityLayerTest`, `MessagingLayerTest` (the consumer), `MessagingContractExamplesTest`,
`JpaEntityModelTest`, `KeycloakClientTest` (the Admin API against a `MockRestServiceServer`: the pages and
their cap, a missing role, a user by its exact username, `KCK-503`; and the client as the configuration wires it against a local server: a
token endpoint that accepts and never answers, and the token client with timeouts still speaking OAuth2; in
`BusinessLayerTest` the report and the user of every person run on a `@Primary` `FakeKeycloakDirectory` (its `person()`
fixture registers the user, and every team fixture gets a vehicle of its own), and its deadline on a directory
that never answers). The JWK Set that never answers is a method of `SecurityLayerTest`, the 503 `APP-503` of
`ApiAuthorizationRulesTest` (the class with the real exception handler) and the pool's timeout of
`MtoResourcesApplicationTests`.
`MtoResourcesApplicationTests` (the whole context with Tomcat, that requests
and background work run on virtual threads, and that a blocked `@Scheduled` job does not stop the others,
with virtual threads and without) and the outbox's own tests under
`infrastructure/messaging/outbox`. `support/PostgreSQLTestContainer` starts `postgres:17-alpine`, or uses
`TEST_DATABASE_URL`/`TEST_DATABASE_USERNAME`/`TEST_DATABASE_PASSWORD`; without either the test is skipped.
