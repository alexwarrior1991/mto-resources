# 03 — Database

PostgreSQL 17 (16+ works), database `mto_resources`. Flyway runs `src/main/resources/db/migration` at
startup and Hibernate only validates (`ddl-auto: validate`), so every schema change is a new
migration. A change to an audited table changes its `_aud` twin in the same migration (nullable, no
constraints).

Conventions: UUID ids (`gen_random_uuid()`), `created_at`/`updated_at`/`created_by`/`updated_by` on
every edited table, `version` on every table edited through the API (optimistic lock, 409 `CON-001`),
PostgreSQL enums for every status and kind, `numeric(12,3)` for a kp, `numeric(9,6)` for latitude and
longitude, `timestamptz` for instants. Ids of `mto-configuration` (EP, station, track) are `bigint`
columns without a foreign key.

| Migration | What |
|---|---|
| `V1` | `inbox_message` (the shifts consumed from `mto-maintenance`), unique `(message_id, source_service)` |
| `V2` | `audit_revision_seq` and `audit_revision` (Envers, with `source` and `correlation_id`) |
| `V3` | `outbox_message` (the own events), the copy of `mto-configuration`'s outbox |
| `V4` | `background_operation` |
| `V5` | `person`, `organization_unit`, `organization_unit_execution_package`, `team_member` and their `_aud` |
| `V6` | `vehicle_type` (+ `vehicle_type_capability`), `parking_site`, `vehicle` (+ `_aud`), `vehicle_location_event`, `vehicle_position` |
| `V7` | The seed: project `MTO` and department `MNT`, with a `BASELINE` revision |
| `V8` | `qualification_type` (with its seeds), `person_qualification`, `vehicle_document`, `instrument` and their `_aud`; `vehicle_type.required_driver_qualification_type_id` with its backfill |
| `V9` | `track_access_point` (the snapshot of the track access points of `mto-configuration`); `vehicle_location_event.access_point_id` |
| `V10` | Empties the driver qualification `V8` (or the default of then) gave to a model that is not self-propelled: `RR-OPERATOR` on a road-rail one, the licence on a road one; another value chosen by hand stays |
| `V13` | `background_operation.abandoned_at`: when an operation was given up for abandoned, kept if its work ended afterwards |
| `V14` | `idx_<table>_aud_id_rev` `(id, rev)` on the nine `_aud` twins: the history of a row filters by `id`, and their primary key leads with `rev` |
| `V15` | `person.user_enabled` (and its `_aud`): whether the Keycloak user of a person can sign in. Null for a person without user and for the usernames of before, which nobody verified |
| `V16` | `team_vehicle` and its `_aud` (with its `idx_team_vehicle_aud_id_rev`): the vehicles of a team. Backfilled from `organization_unit.default_vehicle_id` (each as the main one, with a `BASELINE` revision); nothing existing is changed or removed |

## People and organization (`V5`)

| Table | Key columns | Constraints and indexes |
|---|---|---|
| `person` | `code` (`PER-%06d` from `person_code_seq`), `employee_number`, `first_name`, `last_name`, `username`, `keycloak_user_id`, `user_enabled` (`V15`), `category`, `employer`, `company`, `phone`, `active`, `version` | `code` unique; partial unique indexes on `employee_number`, `lower(username)` and `keycloak_user_id`; a subcontractor has a company |
| `organization_unit` | `code` (upper case, 16 chars), `name`, `kind`, `discipline`, `parent_id`, `head_person_id`, `default_vehicle_id`, `active`, `version` | `code` unique and upper; only a project has no parent and no discipline; a team has a head; only a team has a default vehicle; **one active team per head** (`uq_organization_unit_active_team_head`, partial) |
| `organization_unit_execution_package` | `unit_id`, `execution_package_id` | the EPs of a unit (an `@ElementCollection`, audited with its `_aud`) |
| `team_member` | `team_id`, `person_id`, `joined_on`, `left_on` | `left_on >= joined_on`; **one open team per person** (`uq_team_member_open_person`, partial on `left_on IS NULL`) |
| `team_vehicle` (`V16`) | `team_id`, `vehicle_id`, `main` | unique `(team_id, vehicle_id)`; **one main vehicle per team** (`uq_team_vehicle_main`, partial on `main`); `idx_team_vehicle_vehicle`. `organization_unit.default_vehicle_id` is kept equal to the main one by the service |

Enums: `person_category` (`WORKER`, `TEAM_LEADER`, `SUPERVISOR`, `CHIEF_SUPERVISOR`,
`CHIEF_MAINTENANCE`, `CHIEF_CONSTRUCTION`, `PROJECT_MANAGER`), `person_employer`,
`organization_unit_kind`, `work_discipline`.

The crew limits (2 to 6 linemen) are counted by the service with the team row locked
(`SELECT ... FOR UPDATE`), not by a constraint: a team is allowed to be below 2 for the instant of a
`PUT /members` inside its transaction. That a vehicle works with one **active** team is decided by the
service too, with the vehicle rows locked: whether a team is active is on another table, and the rows of a
deactivated team stay, so no partial index can say it.

"A person leads one active team or is an open lineman of one, never both" is not a constraint either:
each role has its partial unique index, the two together have none, and the two teams are different rows.
The service checks it with the **person row locked** (`OrganizationLookups.lockPeople`) in every path that
gives a unit its head or a team its linemen. Lock order, the same everywhere: units first (the one being
changed, then teams in id order), people after, in id order.

## Fleet (`V6`)

| Table | Key columns | Constraints and indexes |
|---|---|---|
| `vehicle_type` | `code`, `name`, `manufacturer`, `model`, `mobility`, `category`, `self_propelled`, `portable`, dimensions and weights, `seats`, `power`, track figures, `transport_mode_authorised`, `rail_gear_type`, `on_tracking_minutes`, `needs_prepared_access`, `max_speed_road_kmh`, `required_licence`, capability figures, `active`, `version` | only `ROAD_RAIL` has rail gear; `ROAD_ONLY` has no gauge and never transport mode; `RAIL_ONLY` has no road figures |
| `vehicle_type_capability` | `type_id`, `capability` | primary key on both |
| `parking_site` | `code`, `name`, `kind`, `execution_package_id`, `station_id`, `track_id`, `kp`, `rail_access`, `road_access`, `address`, `latitude`, `longitude`, `active` | rail or road access or both; rail access has a track; coordinates travel together and are in range |
| `vehicle` | `code`, `name`, `type_id`, `registration_plate`, `rail_vehicle_number`, `serial_number`, `manufacture_year`, `owner`, `owner_company`, `operational_status`, `status_reason`, `odometer_km`, `engine_hours`, `active`, `version` | `code` unique; partial unique indexes on `upper(registration_plate)` and `upper(rail_vehicle_number)`; an owner other than `OWN` has a company |
| `vehicle_location_event` | `vehicle_id`, `kind`, `parking_site_id`, `execution_package_id`, `track_id`, `kp`, `latitude`, `longitude`, `access_point` (free text), `access_point_id` (`V9`), `description`, `carrier_vehicle_id`, `attachment`, `source`, `source_reference`, `observed_at`, `recorded_at`, `recorded_by` | `ON_TRACK` has a track; `PARKED` says where; `ATTACHED` if and only if carrier and attachment; never attached to itself; index `(vehicle_id, observed_at DESC)` and on `source_reference` |
| `vehicle_position` | `vehicle_id` (primary key), `location_event_id` and the columns the board filters on | indexes on EP, track and carrier |

Enums: `vehicle_mobility`, `vehicle_category` (19 values), `vehicle_power`, `rail_gear_type`,
`driving_licence`, `vehicle_capability`, `vehicle_owner`, `vehicle_operational_status`,
`parking_site_kind`, `vehicle_location_kind`, `vehicle_attachment`, `vehicle_location_source`.

`vehicle_position` is written only by `VehiclePositionRepository.moveTo`:
`INSERT ... SELECT ... FROM vehicle_location_event ... ON CONFLICT (vehicle_id) DO UPDATE ... WHERE
vehicle_position.observed_at < excluded.observed_at`. The watermark is inside the statement, never
read-then-write.

## Qualifications, documents and instruments (`V8`)

| Table | Key columns | Constraints and indexes |
|---|---|---|
| `qualification_type` | `code` (upper case, 32), `name`, `kind`, `driving_licence`, `validity_months`, `description`, `active`, `version` | `code` unique and upper; `driving_licence` if and only if `kind = 'DRIVING_LICENCE'`; `validity_months > 0`. Seeded with fixed ids: `LIC-B`, `LIC-C`, `LIC-CE`, `RAIL-DRIVER`, `RR-OPERATOR` |
| `person_qualification` | `person_id`, `qualification_type_id`, `reference` (60), `issued_on`, `expires_on` (null: does not expire), `notes` (500), `expiring_notified_for`, `expired_notified_for`, `version` | **one per type** (`uq_person_qualification (person_id, qualification_type_id)`); `expires_on >= issued_on`; index on `expires_on` |
| `vehicle_document` | `vehicle_id`, `kind`, `reference` (60), `issued_on`, `expires_on` (not null), `notes` (500), `expiring_notified_for`, `expired_notified_for`, `version` | **one per kind** (`uq_vehicle_document (vehicle_id, kind)`); `expires_on >= issued_on`; index on `expires_on` |
| `vehicle_type.required_driver_qualification_type_id` | the qualification its driver needs (null: none) | foreign key to `qualification_type`. `V8` fills it for the existing models: a self-propelled `RAIL_ONLY` one, `RAIL-DRIVER`; a `ROAD_RAIL` one, `RR-OPERATOR`; a `ROAD_ONLY` one with a `required_licence`, `LIC-B`/`LIC-C`/`LIC-CE` (and bumps their `version`). `V10` empties it again on the models that are not self-propelled (a road-rail or road trailer is not driven), only where it holds that value, and bumps their `version` |
| `instrument` | `code` (upper case, 32), `name`, `kind`, `serial_number` (60), `calibrated_on`, `calibration_expires_on` (null: no calibration), `notes` (500), `active`, `expiring_notified_for`, `expired_notified_for`, `version` | `code` unique and upper; `calibration_expires_on >= calibrated_on`; index on `calibration_expires_on` |

Enums: `qualification_kind` (`DRIVING_LICENCE`, `VEHICLE_OPERATION`, `SAFETY`, `OTHER`),
`vehicle_document_kind` (`ROAD_INSPECTION`, `RAIL_INSPECTION`, `INSURANCE`, `CRANE_CERTIFICATE`,
`PLATFORM_CERTIFICATE`, `OTHER`), `instrument_kind` (`EARTHING_POLE`, `VOLTAGE_DETECTOR`, `MEASURING`,
`OTHER`); `driving_licence` is the one of `V6`.

`expiring_notified_for` and `expired_notified_for` are the expiry date that was already warned about.
Only `ExpiryWatchService` writes them, with native SQL and the condition inside the statement (`update ...
set expiring_notified_for = :expiresOn where id = :id and expires_on = :expiresOn and
expiring_notified_for is distinct from :expiresOn`, one row → publish): one warning per expiry date
however many instances run, and another one after a renewal. Hibernate reads them and never writes
them (`insertable = false, updatable = false`), so saving the row never puts back a mark read before the
warning; they do not bump `version` (they are not something a user edits) and are not audited.

## Track access points (`V9`)

| Table | Key columns | Constraints and indexes |
|---|---|---|
| `track_access_point` | `id` (`bigint`, the id of `mto-configuration`, not one of its own), `name` (200), `track_id`, `execution_package_id` (of its track), `station_id`, `kp` (`numeric(12,3)`, in metres as `mto-configuration` publishes it), `kind` (`varchar(30)`), `side` (`varchar(10)`), `road_rail_access`, `max_axle_load_t` and `max_gross_weight_t` (`numeric(8,3)`), `latitude`, `longitude`, `enabled`, `source_sequence_number`, `created_at`, `updated_at` | coordinates travel together; indexes on `(track_id, kp)` and `execution_package_id`. Track, EP and station ids without a foreign key, like everywhere else |
| `vehicle_location_event.access_point_id` | where a road-rail vehicle on-tracked or off-tracked, from the catalogue (null: not said, or only as text in `access_point`) | foreign key to `track_access_point` (`ON DELETE RESTRICT`: a snapshot row is disabled, never deleted); partial index |

`kind` and `side` are text and not PostgreSQL enums on purpose: they are another service's values, and a
new one there must not make the upsert fail here.

`track_access_point` is written only by `TrackAccessPointRepository`, with native SQL and the
`sequenceNumber` watermark of `mto-configuration` (global in its outbox) inside the statement, never
read-then-write: `upsertFromMasterData` is `INSERT ... ON CONFLICT (id) DO UPDATE ... WHERE
track_access_point.source_sequence_number IS NULL OR excluded.source_sequence_number IS NULL OR
excluded.source_sequence_number >= track_access_point.source_sequence_number`, keeping the stored
watermark when the message has none (`coalesce`). A `DELETED` goes through the same upsert with
`enabled = false` (so it advances the watermark, and one never seen before stays disabled instead of being
brought back by a late creation); one whose `values` do not say the track, name, kind and side only
disables a known row (`deactivateFromMasterData`). It has no `version` (nobody edits it through the API) and
no `_aud` twin (`docs/07-auditing.md`). `vehicle_location_event` is not audited either, so its new column has
no twin to change.

## Absences (`V11`)

| Table | Key columns | Constraints and indexes |
|---|---|---|
| `person_absence` | `person_id`, `kind` (`absence_kind`: `VACATION`, `SICK_LEAVE`, `TRAINING`, `PERSONAL`, `OTHER`), `starts_on`, `ends_on` (both included), `notes` (500), `version` | `ends_on >= starts_on`; index on `(person_id, starts_on)`. That two of a person do not overlap is decided by the service with the person row locked. Audited (`person_absence_aud`) |

## Workshop and GPS (`V12`)

| Table | Key columns | Constraints and indexes |
|---|---|---|
| `vehicle_repair` | `code` (`REP-000001`, from `vehicle_repair_code_seq`), `vehicle_id`, `kind` (`repair_kind`), `status` (`repair_status`: `PLANNED`, `OPEN`, `CLOSED`, `CANCELLED`), `immobilises`, `description` (500), `workshop` (150), `planned_from`, `planned_to`, `opened_at`, `closed_at`, `odometer_km`, `engine_hours` (`numeric(10,1)`), `cost` (`numeric(12,2)`), `notes`, `version` | `code` unique; `planned_to >= planned_from`; a `PLANNED` one has `planned_from`, an `OPEN` or `CLOSED` one `opened_at`, a `CLOSED` one `closed_at` (not before the opening); counters and cost not negative; index on `(vehicle_id, status)`. Audited (`vehicle_repair_aud`) |
| `vehicle.telematics_device_id` | its GPS device (64; null: none) | unique; its twin in `vehicle_aud` in the same migration |

## Background operations (`V4`, `V13`)

`background_operation`: `id`, `kind`, `scope`, `status` (`QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`),
`requested_by`, `correlation_id`, `request_method`, `request_uri`, `result_status`, `result` (`json`),
`error_status`, `error_code`, `error_message`, `created_at`, `started_at`, `finished_at`,
`heartbeat_at`, `abandoned_at` (`V13`: when it was given up for abandoned; it stays if its work ended
afterwards and the row took the outcome of the work, `SUCCEEDED` or `FAILED` with the work's own error
instead of `OPS-410`, see `01-architecture.md`; `abandonedAt` in the answer). Finished if and only if
`SUCCEEDED`/`FAILED`; a `FAILED` one has its error code.
Written only with native SQL (`BackgroundOperationRepository`): the insert counts the live ones in its
own `WHERE` under an advisory lock, and the start takes its turn by `(created_at, id)` within its scope.
Not audited: it is its own history, and the purge deletes the finished ones after
`app.operations.retention`.
