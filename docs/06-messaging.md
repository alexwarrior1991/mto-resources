# 06 — Messaging

One broker, the one of `mto-platform`.

## Published events

Exchange `mto.resources.exchange` (topic, durable, declared here; **no queue here**: a queue belongs to
whoever consumes it). Routing key `mto.resources.<entity>.<event>`, event type
`RESOURCES_<ENTITY>_<EVENT>`, the `AsynchronousMessage` envelope of `mto-configuration` with `actor`
(`PERSON`/`SERVICE`/`SYSTEM`, from the token) and `correlationId` (`X-Correlation-Id` of the request),
signed with the shared secret.

**`DomainEventPublisher.publish` is the only door, and it is called inside the business transaction**:
the event goes to `outbox_message` with the change and the relay publishes it afterwards with
publisher confirms. With `app.rabbitmq.enabled=false` the publisher is the `NoOpDomainEventPublisher`.

| Event | `values` |
|---|---|
| `person.created`, `person.updated`, `person.deactivated` | `code`, `firstName`, `lastName`, `fullName`, `username`, `userId` (the id of their Keycloak user, the `sub` of their token; null without user or for a username of before `V15` not yet linked), `userEnabled` (whether that user can sign in; null when unknown), `employeeNumber`, `category`, `employer`, `company`, `active`, `version`, `republished`, `qualifications` (all of them, the expired ones too, by `code`: `{code, kind, drivingLicence, expiresOn}`, `expiresOn` null when it does not expire), `unavailable` (`[{from, to}]`, the periods of their absences that end today or later, both dates included; never their kind). Never the phone. |
| `team.created`, `team.updated`, `team.deactivated` | `code`, `name`, `discipline`, `active`, `parentId`, `departmentId`, `executionPackageIds`, `defaultVehicle {id, code}` (the main one), `vehicles` (`[{id, code, main}]`, all its vehicles by code, `V16`; empty for a team of before without any), `leader`, `supervisor` (head of the nearest supervision above), `chiefSupervisor`, `members` (each person as `{personId, code, fullName, username, userId, category}`; the same in the `leader` of an expiry warning), `linemen`, `version`, `republished` |
| `vehicle.created`, `vehicle.updated`, `vehicle.deactivated` | `code`, `name`, `type {id, code, name, mobility, category, selfPropelled, portable, seats, railGearType, transportModeAuthorised, capabilities, requiredDriverQualification}` (the code of the qualification its driver needs, or null), `registrationPlate`, `railVehicleNumber`, `operationalStatus`, `available`, `active`, `version`, `availabilityChanged`, `republished`, `documents` (all of them, the expired ones too, by `kind`: `{kind, reference, expiresOn}`), `unavailable` (`[{from, to}]`, the repairs that immobilise it, planned or open, that end today or later; `to` null without a known end) |

| `instrument.created`, `instrument.updated`, `instrument.deactivated` | `code`, `name`, `kind`, `serialNumber`, `calibratedOn`, `calibrationExpiresOn`, `active`, `version`, `republished`. `deactivated` once, when it is retired; a change to a retired one is `updated` |
| `qualification.expiring`, `qualification.expired` | The id is the one of the `person_qualification` row. `personId`, `personCode`, `fullName`, `username`, `qualificationCode`, `qualificationName`, `kind`, `expiresOn`, `daysLeft` (negative once expired), `teamCode` (the open team of the person, as a lineman or as its leader, or null), `leader` (`{personId, code, fullName, username, category}` of that team's leader, or null; never the person themselves) |
| `vehicle-document.expiring`, `vehicle-document.expired` | The id is the one of the document. `vehicleId`, `vehicleCode`, `vehicleName`, `kind`, `reference`, `expiresOn`, `daysLeft` |
| `calibration.expiring`, `calibration.expired` | The id is the one of the instrument. `instrumentId`, `code`, `name`, `kind`, `serialNumber`, `calibrationExpiresOn`, `daysLeft` |

The expiry warnings come from the daily `ExpiryWatchService` (`docs/02-domain-model.md`, *Expiries*), with
actor `SYSTEM` and no correlation, once per expiry date. `mto-notification` reads them (`mto.resources.#`)
to warn the person, their leader and whoever manages the staff or the fleet.

One example per event in `messaging/examples/`, built by `MessagingContractExamplesTest` with
`ResourcesEvents` and the real factory. **Keys are only added**; a new key or event changes its
example in the same commit (`MESSAGING_EXAMPLES_WRITE=true` regenerates them).

### What a consumer has to know

- **The watermark is the outbox `sequenceNumber` header, not `version`.** Changing the head of a
  supervision changes the event of every team under it without touching their version. Every
  transaction that publishes a `team.updated` first locks the rows of those teams in id order
  (`OrganizationLookups.lockTeams`), and the vehicles and people it republishes likewise, so the order
  of the sequence numbers is the order of the commits for each of them.
- **A random `operationId` per event**: two `team.updated` of the same request are two messages. The
  exception are the expiry warnings, whose `operationId` is derived from what they tell
  (`UUID.nameUUIDFromBytes("<entity>:<event>:<id>:<expiresOn>")`, `ResourcesEvents.expiryOperationId`):
  two passes that both published leave one in the inbox.
- **What republishes what**: a person's name, username, user id, category or code → their teams (also when
  it is `mto-users` that says the user was deleted); the vehicles of a team → that team; the head or the
  parent of a unit → every team under it; the linemen of a team → that team; a vehicle model → its
  vehicles; a qualification of a person (given, changed or removed) → that person, `person.updated` with
  the whole list (the person row is locked first, so the last event of a person carries every
  qualification); the kind or the licence of a qualification type → the people who hold it, locked in id
  order; a document of a vehicle → that vehicle (`availabilityChanged=false`, the vehicle row locked first);
  an absence of a person → that person; a repair of a vehicle → that vehicle (with `availabilityChanged` when
  opening or closing it moved its status), each row locked first.
- **A list travels whole**: `qualifications` and `unavailable` (people), `documents` and `unavailable`
  (vehicles) are all of them, and an event replaces the list the consumer had. `unavailable` only carries
  what ends today or later: what is past drops out with the next event, and a consumer compares it with the
  date of its shift anyway. An event without the key (an older `mto-resources`) says
  nothing about it.
- **`updated` is an upsert**: `republish` publishes `updated` (or `deactivated`) of things the consumer
  may never have seen. What it publishes carries `republished: true` (everything else, `false`): a
  snapshot applies it like any other, and whoever tells people about changes (`mto-notification`)
  ignores it, because nothing changed.
- **`availabilityChanged`** (vehicles): `true` only when that change took the vehicle from available to
  not available or back (out of service, back in service, retired while available). A model change, an
  arrival or a republication say `false`, so that a notice of «out of service» goes out once.
- **Only what someone listens to is published**: the outbox publishes with `mandatory=true`, and an
  event without a queue fails and blocks its aggregate. Locations are not published until someone
  consumes them (then as `vehicle-position`).
- **Deployment order**: first the consumers, which declare their queues — `mto-maintenance`
  (`mto.maintenance.resources.queue`, bound to `mto.resources.{person,team,vehicle,instrument}.*`),
  `mto-production` (`mto.production.resources.queue`, bound to `mto.resources.team.*`: it keeps only the
  `CONSTRUCTION` teams) and
  `mto-notification` (`mto.notification.resources.queue`, bound to `mto.resources.#`, which records
  every event in the activity log) — then this service; and `POST /actuator/republish` to load them
  (also after `V8`: the people, vehicles and instruments a consumer has do not carry qualifications,
  documents, the driver qualification of their model nor the instruments until they are republished).

### The relay: the claim, the attempts and the drain

The outbox is the copy of `mto-configuration`'s `core/outbox` (its `README_MESSAGING.md` §11.6 is the
reference), and its relay holds three things by construction, not by the arithmetic of the settings:

- **A message is published only by whoever holds its claim.** A batch is claimed at once, but a broker
  that stops confirming costs `confirm-timeout` per message (50 × 10 s against a visibility of 300 s), so
  the tail of a batch was claimed by another replica, or by the next pass, while the first relay was
  still publishing it: duplicates and, on one aggregate, disorder. `next_attempt_at` of an `IN_PROGRESS`
  row is the **token** of its claim (only what is already due is claimed, so every claim writes a
  strictly later instant). Before publishing **each** message the relay renews its claim with a
  conditional write (`where status = 'IN_PROGRESS' and next_attempt_at = <its token>`), and the row
  count is the answer: 0, the message is somebody else's or already closed and is not published
  (`outbox.claim.lost.total`); 1, it has a whole visibility for that one publication. Rescheduling
  (`PENDING`), exhausting (`FAILED`) and releasing carry the same condition; marking `PUBLISHED` does
  not, on purpose: what the broker confirmed is published whoever holds the claim.
- **A poison message ends.** The attempt is counted **when the message is claimed**, not when it fails:
  the message that kills the process, or whose failure can never be recorded, spends it too. One that
  arrives at a claim with its attempts exhausted is set `FAILED` in that transaction (`last_error`
  «Reclamado N veces sin que ningun relay llegara a cerrarlo»), shows in `outbox.messages.failed` and
  in `GET /actuator/outbox`, and comes back with the redrive. `attempts` is the number of the attempt
  in course. While it spins it holds its aggregate, like any `IN_PROGRESS`; once `FAILED` the next ones
  of the aggregate leave, as with any `FAILED`.
- **A pass drains what there is.** With the order per aggregate a batch carries one message per
  aggregate, and there was one batch per pass: N events of a team left one every
  `publisher-fixed-delay`. A pass keeps claiming batches until there is no work, `pass-time-budget`
  (30 s) is spent or a whole batch publishes nothing (the broker is not there: insisting would only
  burn attempts). At the deadline what was claimed and not started is released (`PENDING`, due now,
  without the attempt it was counted). The order does not change: the next message of an aggregate is
  only claimed once the previous one is `PUBLISHED`.

**The `sequenceNumber` is untouched by any of this**: the database assigns it when the event is inserted,
inside the business transaction (`outbox_message_sequence`), and the relay never writes it; a redrive
or a release keeps the original number.

The timeouts that contradict each other stop the startup, naming the property to fix
(`OutboxProperties.validate()`): `app.outbox.claim-visibility-timeout >= 2 × confirm-timeout` and
`pass-time-budget + confirm-timeout <= claim-visibility-timeout` (the defaults, 5 m, 10 s and 30 s,
pass), and `max-attempts`, `batch-size` and the three durations positive. One window no relay can
close alone remains: a publication that, after renewing, takes longer than the whole visibility. The
delivery is still at-least-once, and the consumers discard by `sequenceNumber`. A pass may last up to
`pass-time-budget + confirm-timeout`; it runs on the pool of `SchedulingConfiguration`, so it does not
stop the heartbeat of the background operations.

## The queues it consumes: classic or quorum

The four queues below (shifts, positions, track access points, user accounts) and their DLQs are of the type
`app.rabbitmq.queues.type` says (`ConsumerQueueProperties`): `classic` by default and locally (one broker
node), `quorum` where RabbitMQ runs as a cluster, as on OpenShift (`APP_RABBITMQ_QUEUES_TYPE=quorum`), so
that a queue survives the loss of a node. With `classic` they are declared exactly as before, without
`x-queue-type`: adding the argument to a queue that already exists would be another declaration and the
broker would refuse it. A quorum queue carries `x-delivery-limit` (`app.rabbitmq.queues.delivery-limit`,
5): nothing rejected is requeued here (the retries happen inside one delivery and then the message goes to
the DLQ), so the broker's count only grows when a message comes back unacknowledged because the consumer
died or lost its connection; five lets a couple of ordinary restarts through and stops the message that
kills the consumer every time. The DLQs are quorum too, without a limit. Changing the type of an existing
queue means deleting it first (stop the consumer, let it drain, delete, redeploy).

## The inbox forgets

The four consumers below share one idempotent inbox (`inbox_message`, unique `(message_id,
source_service)`), and without a purge it only grows: a row per consumed event with its JSON, one per
field position. `InboxPurgeService` (`configuration/inbox`, `app.inbox.*`; the piece of `mto-maintenance`
with the same names) deletes once a day (`app.inbox.purge.cron`, 03:43, on the pool of
`SchedulingConfiguration`) the `PROCESSED` rows applied more than `app.inbox.retention` ago (30 days,
from `processed_at`) and the `FAILED` ones whose last failure is older than `app.inbox.failed-retention`
(90 days), in batches of 500 with `skip locked`, each its own transaction, over the existing index
`(status, received_at)`; `inbox.messages.purged{status}` counts them. The tests switch it off
(`app.inbox.purge.enabled=false`) and call it.

**A purged message is a forgotten one**: if it came again (only something requeued by hand takes that
long) it would be applied as new, and `InboxMessageServiceImpl.process` inserts again when its claim
finds no row. What makes that harmless is not the inbox but what each source carries in its write:

| Source | What stops a late duplicate |
|---|---|
| `mto-configuration` (track access points) | the `sequenceNumber` watermark inside the upsert and the deactivation of `TrackAccessPointRepository`: an older change is not written. A message without a sequence applies, as before the purge |
| `mto-maintenance` (shifts) | `VehicleLocationService.record` records a location of a vehicle once per `(source_reference, observed_at)` (the shift and its `actualStart`/`actualEnd`), and `VehiclePositionRepository.moveTo` only moves a position to a later `observed_at`; a closing whose vehicle was moved by something else afterwards is skipped. A cancelled shift carries no `actualEnd`, so its repetition would record the same parking again with the time of the repetition, only while the vehicle is still where that shift left it |
| `mto-field` (positions) | the same `record` and `moveTo` with the position's `observedAt`, and a position of a shift that already left the track is ignored |
| `mto-users` (user accounts) | nothing is needed: each event leaves a state (`userEnabled` true or false, or no user), it does not add, so the same one applied twice changes nothing and publishes nothing. `mto-users` has no outbox and no sequence, so two different events that arrive in the other order leave the older state: the discrepancy report (`withoutActiveUser`) is what says so |

`vehicle_location_event` is not purged: it is the history of where every vehicle was.

## Consumed: the shifts of `mto-maintenance`

Queue `mto.resources.maintenance.queue` (declared here, with its DLX `...queue.dlx` and DLQ
`...queue.dlq`), bound to `mto.maintenance.exchange` with `mto.maintenance.shift.*`. The consumer
(`MaintenanceEventConsumer`) checks the signature and that the envelope comes from `mto-maintenance`
and has `data`, `entityName` and `eventName`; what has no remedy goes to the DLQ without retries. The
idempotent **inbox** (`inbox_message`, unique `(message_id, source_service)`, the envelope's
`operationId` as key) decides whether it runs, and `DispatchingIncomingEventHandler` routes by source
and entity to the `IncomingEventHandler`s; an unknown entity is logged and ignored.

`MaintenanceShiftEventHandler` reads from the shift's `values`: `code`, `trackIds`,
`executionPackageId`, `startKp`, `actualStart`, `actualEnd`, `parkingPlace`, `vehicleIds` and
`vehicles[{id, parking{siteId, trackId, kp, description}}]`. What it does with them is in
`02-domain-model.md` (*Derived from the shifts*). Every location it records carries
`source = SHIFT` and `sourceReference = mto-maintenance:shift:<id>`, and the same reference with the
same `observedAt` is never recorded twice, so a republication of a shift does not repeat anything. An
event without `vehicleIds` (an older `mto-maintenance`) moves nothing.

When the field device of the shift reported a position after the `actualEnd` written at closing, the
close is recorded one millisecond after the last `FIELD` position of that shift (`findLastObservedAt`):
the same `observedAt` every time, so a republication does not repeat it either.

The examples `mto-maintenance` versions for these three events (`docs/messaging/examples/shift-started.json`,
`shift-closed.json` and `shift-cancelled.json` there) are copied in
`src/test/resources/contracts/mto-maintenance/`, and `BusinessLayerTest` passes them through the real
handler with a vehicle of its own: a key renamed there fails here, not in a vehicle's position.

## Consumed: the positions of `mto-field`

Queue `mto.resources.field.queue` (declared here, with its DLX `...queue.dlx` and DLQ `...queue.dlq`),
bound to `mto.field.telemetry.exchange` with `mto.field.position.*` (`app.rabbitmq.field.*`). It is a
different exchange from the events of `mto-field` (`mto.field.exchange`), because `mto-notification`
records everything that reaches that one and a position per minute and vehicle is not activity. The
consumer (`FieldEventConsumer`, a copy of the one of the shifts) checks the signature and that the
envelope comes from `mto-field`; the same idempotent inbox (`source_service = mto-field`) decides whether
it runs, and `FieldPositionHandler` applies it (`02-domain-model.md`, *Derived from the field devices*).

`position.reported` carries in `values`: `code` (the possession), `shiftId`, `shiftCode`, `teamCode`,
`deviceId`, `vehicleId`, `trackId`, `kp`, `executionPackageId`, `observedAt` and `reportedBy`. Each position is an
aggregate of its own in the outbox of `mto-field` (nothing waits behind a failed one: the watermark,
not the order, decides). This queue must exist before `mto-field` publishes positions (`mandatory=true`
there): deploy this service first. The example `mto-field` versions
(`docs/messaging/examples/position-reported.json` there) is copied in
`src/test/resources/contracts/mto-field/` and `BusinessLayerTest` passes it through the real handler.

## Consumed: the track access points of `mto-configuration`

Queue `mto.resources.master-data.queue` (declared here, with its DLX `...queue.dlx` and DLQ
`...queue.dlq`), bound to `mto.master-data.exchange` **only** with `mto.master-data.track-access-point.*`
(`app.rabbitmq.master-data.*`): of the rest of the infrastructure this service keeps only ids, so it does
not listen to `mto.master-data.#`. The consumer (`MasterDataEventConsumer`) checks the signature, that the
envelope comes from `mto-configuration` and has `data`, `entityName` and `operation` (`CREATED`, `UPDATED`,
`DELETED`; an unknown one cannot be read and goes to the DLQ); what has no remedy goes to the DLQ without
retries. The envelope is the one of the master data (`data.operation` where the own events say
`data.eventName`): it is turned into the common one with the operation in lower case as the event name, and
goes through the same idempotent inbox (`source_service = mto-configuration`) and the same dispatcher to
`TrackAccessPointMasterDataHandler`.

`track-access-point` carries in `values`: `id`, `name`, `enabled`, `kp` (metres), `kind`, `side`,
`roadRailAccess`, `maxAxleLoadT`, `maxGrossWeightT`, `latitude`, `longitude` (the decimals as JSON
numbers), `station` (`{id, name}` or null) and `track` (`{id, name, executionPackageId}`, never null).
`created` and `updated` upsert the snapshot `track_access_point` as it comes; `deleted` (a logical deletion
there, with the same `values`) disables it. The watermark is the `sequenceNumber` header (global in the
outbox of `mto-configuration`), compared inside the writing statement: an older event changes nothing, one
without a sequence applies and keeps the stored one, and a deletion advances it too, so a late creation
does not bring it back (`docs/03-database.md`). A `created`/`updated` without its id, name, track, kind or
side cannot be applied: it fails, is retried and ends in the DLQ with the reason in the inbox.

The example `mto-configuration` versions (`docs/messaging/examples/master-data-track-access-point-updated.json`
there) is copied in `src/test/resources/contracts/mto-configuration/`: `MessagingLayerTest` reads it with the
converter of the channel and `BusinessLayerTest` passes it through the real handler. A change of that
example is copied here in the same change.

**Deployment order**: unlike the positions of `mto-field`, this service does not have to be deployed before
`mto-configuration` publishes access points: `mto.master-data.exchange` already has other queues bound to
`mto.master-data.#` (those of `mto-stock`, `mto-maintenance` and `mto-notification`), so the `mandatory` of
the publisher never fails because this queue is missing. But what is published before this queue exists
does not reach it: once this service has declared its queue, load the snapshot by republishing the access
points from `mto-configuration` (`POST /api/v1/configuration/master-data/republish?entity=track-access-point`,
optionally `&trackId=`; `entity=all` includes them). The republication arrives as `UPDATED` and is applied
like any other.

## Consumed: the user accounts of `mto-users`

Queue `mto.resources.users.queue` (declared here, with its DLX `...queue.dlx` and DLQ `...queue.dlq`),
bound to `mto.users.exchange` with `mto.users.user.deleted`, `mto.users.user.disabled` and
`mto.users.user.enabled` only (`app.rabbitmq.users.*`; the listener off with
`app.rabbitmq.users.listener-enabled=false`): what else `mto-users` tells (roles, profiles, passwords,
sessions) changes nothing here. `mto-users` publishes without `mandatory` and best effort, so the queue
need not exist before it does; what it lost, or published before this queue existed, shows in the
discrepancy report. The consumer (`UsersEventConsumer`) checks the signature, that the envelope comes from
`mto-users` and has `data`, `entityName` and `eventName`, and passes it through the common inbox
(`source_service = mto-users`, the `operationId` as its key; no sequence number) and dispatcher to
`UserAccountEventHandler`.

`values` carries `targetUserId` and `targetUsername`. The person is the one with that `keycloakUserId`
or, if none, the one with that username (case-insensitive) who is not linked to another user (a username
of before `V15`; `disabled`/`enabled` then link it). `deleted` empties `username`, `keycloakUserId` and
`userEnabled` (the record stays, and so does whoever leads a unit); `disabled` and `enabled` set
`userEnabled`. A user that is nobody's here is ignored. The write locks the teams that name the person
and then the person (the order of the service), leaves its Envers revision (`MESSAGING`) and publishes
`person.updated`, and `team.updated` of their active teams when what a team tells of them changed (the
user deleted). **The writes are idempotent by nature** (they leave a state), which is why forgetting the
inbox row is harmless.

`mto-users` versions no example of these three events (only `user-created` and `profile-assigned`): the
ones in `src/test/resources/contracts/mto-users/` were written here in its envelope, with the names of
`UsersEventNames` and the `values` of `AdminAuditLog` there. `MessagingLayerTest` reads them with the
channel's converter and `BusinessLayerTest` passes them through the real dispatcher and handler; when
`mto-users` versions them, they are copied over these.
