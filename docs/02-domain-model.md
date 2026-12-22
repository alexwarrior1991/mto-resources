# 02 — Domain model

## People

A `Person` is a record: code (`PER-000001`, from a sequence), names, optional employee number,
optional `username` (their `preferred_username` in Keycloak, stored lowercase) and `keycloakUserId`,
`category`, `employer` (`OWN` or `SUBCONTRACTOR`, then with its `company`), phone and `active`. The
phone never leaves this service. **The user of a person is one that exists in Keycloak**: when a
`username` is set or changed it is looked up there (one exact read, before the transaction and without a
row locked), and what is kept of it (`keycloakUserId`, and `userEnabled`, whether it can sign in) is what
Keycloak says, never what the request says. A user that does not exist, or a `service-account-*` one, is
400 `PER-001` on `username`; Keycloak not answering is 503 `KCK-503` and nothing is written (a username
is never taken unverified); the same username is not looked up again, and emptying it empties the three.
Afterwards the three follow `mto-users` (`06-messaging.md`): the user deleted leaves the person without
user, disabled or enabled changes `userEnabled`. A username of before `V15` stays as it was, unverified
(`keycloakUserId` and `userEnabled` null), until it is set again or an event names it; the discrepancy
report lists what does not match. A person is never deleted: deactivating one who leads a unit is 409
`UNI-001` (give the unit another head first); a lineman leaves their team that day, unless the team
would drop below 2.

Category ranks: `WORKER` 1, `TEAM_LEADER` 2, `SUPERVISOR` 3, `CHIEF_SUPERVISOR` 4, `CHIEF_MAINTENANCE`
and `CHIEF_CONSTRUCTION` 5, `PROJECT_MANAGER` 6.

## Qualifications

What someone is qualified for, with its dates only (no diagnosis, no copy of any document): a driving
licence, the qualification to drive a rail auxiliary vehicle or to operate a road-rail machine, work near
live equipment, first aid, the medical fitness date. `QualificationType` is the catalogue: a code (upper
case, never changes: it is what travels in the events), a name, a kind (`DRIVING_LICENCE`,
`VEHICLE_OPERATION`, `SAFETY`, `OTHER`), the driving licence (`B`, `C`, `C_E`) if and only if it is a
`DRIVING_LICENCE`, and an optional default validity in months. Seeded: `LIC-B`, `LIC-C`, `LIC-CE`,
`RAIL-DRIVER` (rail auxiliary vehicle driver) and `RR-OPERATOR` (road-rail machine operator). A type is
retired, never deleted: what people already have stays, but no new one is given (409 `QUA-001`).

`PersonQualification` is one of a person, **one per type**: renewing it is changing its `expiresOn`. It
has a reference (the number of the licence or certificate), `issuedOn`, `expiresOn` (none: it does not
expire; never before `issuedOn`, 400 `VAL-001`) and notes. Without `expiresOn`, a new one takes
`issuedOn` plus the validity of its type, if the type has one. One given by mistake is deleted (Envers
keeps the deletion). An expiry date is the last day it is valid: it is **expired** from the next day
(`ExpiryRules`, «today» in the clock of the service, UTC).

Who decides that something expired does not enter a shift is `mto-maintenance`, with what the events
say: every person event carries all their qualifications, the expired ones too.

## Absences

`PersonAbsence` is when a person is not available: a kind (`VACATION`, `SICK_LEAVE`, `TRAINING`,
`PERSONAL`, `OTHER`), `startsOn` and `endsOn` (both included, never the end before the start, 400) and
notes. Two absences of the same person **do not overlap** (409 `ABS-001`; decided with the person row
locked, the same lock as their qualifications). One recorded by mistake or called off is deleted (Envers
keeps the deletion).

**The kind never leaves this service.** Every person event carries `unavailable: [{from, to}]`, the
periods of their absences that end today or later, and nothing else of them: a sick leave is nobody
else's business, and `mto-notification` copies the `values` of an event into its log. `mto-maintenance`
refuses a shift whose leader, supervisor or lineman is unavailable at its date. Every write of an absence
publishes `person.updated` with the whole list.

## The organization tree

`OrganizationUnit`: `PROJECT` (level 1) → `DEPARTMENT` (2) → `CHIEF_SUPERVISION` (3) → `SUPERVISION`
(4) → `TEAM` (5).

- A unit hangs from one of a **strictly higher** level (levels may be skipped); a project is the root.
- The **discipline** (`MAINTENANCE`, `CONSTRUCTION`) is said by the department and inherited below; a
  unit never moves to another discipline. A project has none.
- The **head** has the category of the level or above (a team, a team leader or above; a supervision,
  a supervisor or above...). A department is led by the chief of its discipline or the project manager.
  Every level but a team may be vacant. **Whoever is given a unit to lead from now on has a user** (a
  `username`; 409 `UNI-001` when creating a unit, replacing its head or bringing a team back): the head
  signs in, the linemen may not. Whoever already led stays, also if their user is deleted later.
- A unit has its EPs (`mto-configuration` ids). **A team works in vehicles of the fleet**
  (`team_vehicle`, `V16`): one or more, one of them the **main** one, which is its `defaultVehicle` as
  before. A team created from now on has at least one (400); the teams of before without any keep
  working and being edited. A vehicle of a team exists and is active (404 `VEH-404`, 409 `VEH-001`) and
  **works with one active team at a time** (409 `UNI-001`, naming the other team; decided with the
  vehicle rows locked in id order, after the units and the people, because "active" is on the team row
  and no index sees it). `vehicleIds` is the whole set: the main one is `defaultVehicleId` (one of
  them, 400 otherwise) or, unsaid, the one that already was if it stays, else the first by code. Only
  `defaultVehicleId`, as the clients of before send it, makes that vehicle the main one if it already
  is the team's and its only vehicle if not. The vehicles of a team are replaced, never emptied (400).
  A deactivated team keeps its rows, which do not count: another team may take its vehicle, and then it
  comes back only with others. No team has a fixed base: vehicles are parked wherever they can be.
- A unit with active units under it is not deactivated. Changing the head or the parent of a unit
  republishes every team under it (their event carries their supervisor and chief supervisor).

The project `MTO` and the department `MNT` are seeded (with a `BASELINE` revision); teams are not,
because a team cannot exist without its leader and linemen. When teams `A` and `B` are created here
with their EPs, `mto-maintenance` adopts its own teams by code.

### The crew rule (`CrewComposition`)

**One team leader, always, and 2 to 6 linemen** — 3 to 7 people in the vehicle.

| Operation | Rule |
|---|---|
| Create a team | `headPersonId` and 2 to 6 `memberPersonIds` in the same request; 400 otherwise |
| Change the leader | Replaced (`PATCH headPersonId`), never emptied (400) |
| `POST /units/{id}/members` | 409 `UNI-001` with 6 |
| `POST /units/{id}/members/{personId}/leave` | 409 `UNI-001` with 2 |
| `PUT /units/{id}/members` | The whole list, 2 to 6, in one go: how several change without crossing the limits |
| Deactivate a team | Its linemen leave that day; reactivating it needs its linemen again (`active=true` + `memberPersonIds`) |

A lineman is a `WORKER` or a `TEAM_LEADER` (a leader may go as lineman with another), never the leader
of the same team. A person is an open lineman of one team at most (partial unique index), leads one
active team at most (partial unique index), and is never both (checked with the person row locked: the
two teams are different rows and no index spans both roles). A membership is never deleted: it is
closed with its `leftOn`, and the history of a team is its rows.

## The fleet

Three families, each with its rules and its way of reaching the work site: **rail-only** (catenary tower cars / MTW, wiring trains, track maintenance cars, inspection
cars, locomotives, wagons and trolleys — EN 14033 / EN 13977), **road-rail** (MEWPs, trucks,
excavators and tractors with rail gear — EN 15746; they on-track at an access point and off-track
after the work) and **road-only** (vans, pick-ups, crew buses, crane trucks, low loaders).

`VehicleType` is the **model**: mobility (`RAIL_ONLY`, `ROAD_RAIL`, `ROAD_ONLY`) and a category of that
mobility; self-propelled or not, portable or not; dimensions and weights, seats, power; on track:
gauge, working and transport speeds, maximum gradient, minimum radius, working cant and whether it may
run on open track in transport mode; road-rail: rail gear type (`RAIL_WHEEL_DRIVE` 9A,
`FRICTION_DRIVE` 9B, `ROAD_WHEEL_DRIVE` 9C), on-tracking minutes and whether it needs a prepared
access; road: speed and driving licence (`B`, `C`, `C_E`); capabilities (`CRANE`,
`ELEVATING_PLATFORM`, `INSULATED_PLATFORM`, `ROTATING_PLATFORM`, `PANTOGRAPH`, `CONTACT_WIRE_HOLDER`,
`WIRE_DRUM`, `OCS_MEASURING`, `TRACK_MEASURING`, `EARTHING`, `TOWING`, `CREW_CABIN`, `WORKSHOP`) with
their figures. `FleetRules.typeViolation` keeps a model coherent (400 otherwise).

A model also says the qualification its driver needs (`requiredDriverQualification`, a
`QualificationType`, or none). A model created without saying it takes the one of its mobility
(`FleetRules.defaultDriverQualification`), only when it moves by itself: a rail-only one, `RAIL-DRIVER`; a
road-rail one, `RR-OPERATOR`; a road-only one, the licence it asks for (`LIC-B`, `LIC-C`, `LIC-CE`), or none.
One that is not self-propelled (a wagon, a road-rail or road trailer) is towed or carried, not driven, and
takes none. `V8` filled the existing models with the rule of then, which also gave `RR-OPERATOR` to a
road-rail trailer and the licence to a road one; `V10` empties exactly those values (another one chosen by
hand stays). It can be changed or emptied; a retired qualification type is
not asked for (409 `QUA-001`). Who checks that the crew of a shift has a distinct driver with it for
every self-propelled vehicle is `mto-maintenance`.

`Vehicle` is the **unit**: fleet code, model, registration plate (required if it runs on the road,
absent if rail-only), rail vehicle number (required if its model may run on open track, absent if
road-only), serial, year, owner, operational status (`OPERATIONAL`, `LIMITED`, `UNDER_REPAIR`,
`OUT_OF_SERVICE`, with a reason unless operational), odometer and engine hours. **Available** means
active and `OPERATIONAL` or `LIMITED`. A vehicle of an active team, the main one or not, is not retired (409 `VEH-001`).

A vehicle has its **documents** (`VehicleDocument`), **one per kind**: the road inspection, the rail
inspection, the insurance, the crane and the platform certificates, other. Each has a reference,
`issuedOn` and an `expiresOn` that is always there (a document always expires; never before the issue);
renewing it is changing that date, and one given by mistake is deleted. An expired document does not
change whether the vehicle is available: whether it enters a shift is for `mto-maintenance` to decide,
with the documents every vehicle event carries.

### The workshop

`VehicleRepair` is a visit of a vehicle to the workshop: code (`REP-000001`, from a sequence), kind
(`BREAKDOWN`, `SERVICE`, `INSPECTION`, `MODIFICATION`, `OTHER`), description, workshop, planned dates
(`plannedFrom`, `plannedTo`), `openedAt`, `closedAt`, odometer, engine hours, cost and notes, and whether
it **immobilises** the vehicle (by default yes). `PLANNED -> OPEN -> CLOSED`, or `CANCELLED` from either of
the first two (`RepairRules`; another transition is 409 `REP-001`); nothing is deleted. A planned one says
from when; the planned dates change while it is planned or open, and whether it immobilises only while
planned.

**The repair rules the status of the vehicle**, with the vehicle row locked:

- opening one that immobilises puts a vehicle that could work (`OPERATIONAL`, `LIMITED`) `UNDER_REPAIR`,
  with `Repair REP-…` as the reason;
- closing or cancelling the last open one that immobilised it puts it back `OPERATIONAL` if it is still
  `UNDER_REPAIR` (one put `OUT_OF_SERVICE` by hand is not touched);
- while one is open, putting the vehicle back to work by hand (`OPERATIONAL`, `LIMITED`) is 409 `VEH-001`:
  the repair is closed instead.

Every vehicle event carries `unavailable: [{from, to}]`: the repairs that immobilise it, planned (from
`plannedFrom` to `plannedTo`) or open (from the day it was opened to `plannedTo`, or without end when it
does not say one or it already passed), that end today or later. `mto-maintenance` refuses a shift with a
vehicle unavailable at its date, so a planned repair takes the vehicle out of the shifts of those days
before it enters the workshop. Every write of a repair publishes `vehicle.updated`, with
`availabilityChanged` when it moved the status.

## Instruments

`Instrument` is a calibrated instrument taken to the work site, a record of its own like a vehicle: an
earthing pole (`EARTHING_POLE`), a voltage detector (`VOLTAGE_DETECTOR`), a measuring device
(`MEASURING`) or `OTHER`. Code (upper case), name, serial number, `calibratedOn` and
`calibrationExpiresOn` (none: no calibration that expires; never before `calibratedOn`), notes, `active`.
It is retired, never deleted (the shifts name it); recalibrating it is changing its dates.
`mto-maintenance` keeps a snapshot of every instrument (`instrument.*`) to pick them in a shift, and it is
the one that refuses an inactive one or one whose calibration expired.

## Expiries

A qualification, a document and the calibration of an instrument are valid until their expiry date
included, and **expired from the next day** (`ExpiryRules`, «today» in the clock of the service, UTC). Every
day `ExpiryWatchService` (`app.resources.expiry.*`: `enabled`, `cron`, `warning-days` 30) warns about them,
for active people, active vehicles and active instruments only:

| Event | When |
|---|---|
| `qualification.expiring`, `vehicle-document.expiring`, `calibration.expiring` | `warning-days` days or fewer to its expiry date, and still valid (the expiry date itself too, `daysLeft: 0`) |
| `qualification.expired`, `vehicle-document.expired`, `calibration.expired` | From the day after its expiry date (`daysLeft` negative) |

**Once per expiry date**: the warning is decided by a conditional mark on the row
(`expiring_notified_for`, `expired_notified_for`, written with the condition inside the statement, one row
→ publish, in the same transaction), so a second pass or a second instance says nothing, and a renewal
(another expiry date) warns again. Its `operationId` is derived from what it tells
(`UUID.nameUUIDFromBytes("<entity>:<event>:<id>:<expiresOn>")`), so even two passes that both published
would leave one in the consumer's inbox. The warning of a qualification says the open team of the person
(as a lineman or as its leader) and the leader of that team, never the person themselves.
Something that jumps straight past the window (an expired one given today) is only warned about as
expired. The watcher runs only with the broker on (otherwise the marks would be spent without telling
anybody); the tests call it by hand.

## Where each vehicle is

`vehicle_location_event` is the append-only history; `vehicle_position` is the current position, one
row per vehicle, moved by a native upsert whose watermark (`observed_at`) is inside the statement:
what is observed earlier stays in the history and does not move the position.

| Kind | Meaning | Rules |
|---|---|---|
| `PARKED` | Left somewhere: a `parking_site`, a track and kp, a description or coordinates | Rail-only: always on a track (a track, or a site with rail access). Road-only: off it (a site with road access, a description or coordinates). |
| `ON_TRACK` | On its track (and kp) | Never a road-only vehicle |
| `ON_ROAD` | On the road | Never a rail-only vehicle |
| `IN_WORKSHOP` | In a workshop | — |
| `ATTACHED` | Towed or carried by another (`carrier` + `TOWED`/`CARRIED`) | Towed by one with `TOWING` that runs on the same way; carried by a road vehicle, or anything if portable. The carrier is not attached itself; a carrier is not attached to a third one. It is read where its carrier is. |
| `UNKNOWN` | Not known | — |

Sources: `MANUAL`, `SHIFT` (derived from `mto-maintenance`), `FIELD` and `TELEMATICS` (later). A
retired vehicle does not move; `observedAt` is never in the future (one minute of clock skew).

### Track access points

A road-rail vehicle leaves the road and on-tracks at a **track access point**, and off-tracks at one. They
are master data of `mto-configuration` (its `V28`): a name, the track (always) and maybe a station, a kp
(in metres, as `mto-configuration` keeps it), a kind (`PREPARED_ACCESS`, `LEVEL_CROSSING`, `DEPOT`), a
side (`LEFT`, `RIGHT`, `BOTH`), whether it admits road-rail vehicles (`roadRailAccess`), the maximum axle
load and gross weight it takes (tonnes, optional), its coordinates and `enabled`. This service keeps a
snapshot of them (`track_access_point`, `V9`), fed by the master-data channel and never edited here
(`docs/06-messaging.md`); a deletion there disables it here.

A location may say where it on-tracked or off-tracked with `accessPointId` (one of the catalogue), besides
or instead of the free text `accessPoint`. It is never required, and only when it is given
`FleetRules.accessPointViolation` checks it, each refusal a 409 `VEH-001` with its reason (an unknown id is
404 `TAP-404`):

| Rule | Reason |
|---|---|
| The access point is enabled | `Access point <name> is disabled: no vehicle on-tracks or off-tracks there` |
| It is on the track of the location, when the location says one (an `ON_ROAD` after off-tracking says none) | `Access point <name> is on track <id>, not on track <id> of the location` |
| It admits road-rail vehicles, if the vehicle is one (it says nothing of a rail-only or road-only one) | `Access point <name> does not admit road-rail vehicles: Vehicle <code> cannot on-track or off-track there` |
| It is a `PREPARED_ACCESS`, if the model needs one (`needsPreparedAccess`) | `Vehicle <code> needs a prepared access, and access point <name> is a <kind>` |
| It takes the maximum gross weight of the model (`maxGrossT` against `maxGrossWeightT`), when both are known | `Vehicle <code> weighs up to <t> t, more than the <t> t that access point <name> takes` |
| It takes the maximum axle load of the model (`maxAxleLoadT` against `maxAxleLoadT`), when both are known | `Vehicle <code> has an axle load of up to <t> t, more than the <t> t that access point <name> takes` |

A location that does not say its EP takes the one of the access point, so that the board finds it; its
track and kp are always the ones the location says.
The answer of a location says it as `trackAccessPoint` (`{id, name, kind}`, or null), a key of its own:
`accessPoint` is still the free text.

### Derived from the shifts

- `shift.started`: rail-only and road-rail vehicles go `ON_TRACK` on the first track of the shift at its
  `startKp` (on-tracking, for a road-rail one); road-only ones go `ON_ROAD` in its EP.
- `shift.closed`, and `shift.cancelled` of a shift that had started: `PARKED` where the shift says each
  was left (`vehicles[].parking`), else at its `parkingPlace` (and, if rail-only, on its first track),
  else `UNKNOWN`. Only vehicles whose position is still the one that shift left: one moved by hand
  since stays. Whatever is attached to them follows on its own.
- What a fleet rule refuses is recorded as `UNKNOWN` with the reason instead of failing the message;
  the fine detail (where it on-tracked, the low loader) is corrected by hand.
- If the field device of the shift reported after the `actualEnd` written at closing, the close is
  recorded one millisecond after its last position: otherwise the watermark would leave it on the track.

### Derived from the field devices

`mto.field.position.reported` (`mto-field`): the device of a shift says the kp of its vehicle. It goes
`ON_TRACK` on that track and kp with `source = FIELD` and the same reference as the shift
(`mto-maintenance:shift:<id>`), so that the close of the shift still parks it. A late one stays in the
history and moves nothing (the watermark). What cannot apply is logged and ignored, never sent to the DLQ:
a vehicle not in the fleet or retired, a position without a track or a shift, what `FleetRules` refuses
(a road vehicle is never on the track), and one of a shift that already left the track (its vehicle is
`PARKED` or `UNKNOWN` by that same shift): `mto-field` stops publishing at the clear-of-track, and what
arrives afterwards cannot put the vehicle back on the track.

### Sent by the GPS devices

A road or road-rail vehicle may have a GPS device (`telematicsDeviceId`, unique). The gateway of the
devices (the service account `mto-telematics-svc`, role `resources-telematics-write`) sends batches to
`POST /telematics/positions` (`{deviceId, observedAt, latitude, longitude}`, applied in order of
`observedAt`, each in its own transaction with the vehicle row locked): each becomes `ON_ROAD` at those
coordinates with `source = TELEMATICS` and the reference `telematics:<deviceId>`, through the same
`VehicleLocationService.record`. At most one every `app.resources.telematics.min-interval` (5 minutes) per
device: one sooner, or older than the last one, is ignored. Also ignored, with the reason in the answer
(a batch never fails because of one position): an unknown device, a retired vehicle, a rail-only one (it
is never on the road, and a GPS does not say on which track or kp), an attached one (it is where its
carrier is) and one `ON_TRACK` in a shift (`SHIFT` or `FIELD`: until the shift closes, the shift says where
it is).

## Position profile and category

Permission is not position, and the two can drift apart: a person whose category is `TEAM_LEADER` with the
profile of a worker, or with none. `GET /reports/position-discrepancies` reads from Keycloak who holds each
position profile directly (`mto-position-*`, the realm composites of `mto-platform`) and compares it with
the category of every active person with a username: a profile that is not the one of their category,
several, none, and users with
a position profile and no active record here; and, of every user of the realm, the active people whose
username is not there or is disabled there (`withoutActiveUser`: the safety net of the `mto-users` events,
which are best effort). It says, it does not fix: a stand-in may hold another
profile on purpose. Keycloak is the only thing this service calls, read-only, with the service account
`mto-resources-svc` (`view-users`, `query-users` and `view-realm` of `realm-management`); Keycloak down,
the account refused or `app.keycloak.admin.enabled=false` is 503 `KCK-503` (also when setting the
username of a person, which reads the user under the same deadline). So is a reading that does
not finish within `app.keycloak.admin.report-deadline` (12 s, the token and every page of every profile,
below the gateway's 15 s) or a profile with more than `app.keycloak.admin.max-pages` pages (50, of 100
users).
