# Shared Data Models and Conventions

There is **no shared domain-model library**. Each service defines its own classes from the contracts. This page lists the *value conventions* all contracts share and the *enumerations* that appear in more than one contract, so duplicates cannot drift. If an enum here changes, it is a contract change ([policy](contract-change-policy.md)).

## 1. Primitive conventions

| Concept | Representation | Validation |
|---|---|---|
| Identifier | UUID string | RFC 4122 format |
| Derived identifier | UUIDv5 (namespace constant `6ba7b810-9dad-11d1-80b4-00c04fd430c8` plus name string) | used for `allocationId`/`requestId` (see [04 §2.3](../architecture/04-data-architecture.md)) |
| Timestamp | `2026-11-13T09:00:00Z` | UTC only; services reject offsets other than `Z` |
| Power | kW, number, >= 0 (`> 0` for grants), 3 decimals | `PowerKw` in common.yaml |
| Energy | kWh, number, >= 0 | `EnergyKwh` |
| State of charge | percent 0-100 | `SocPercent` |
| Duration | integer seconds, `...Sec` | >= 0 |
| Money | not used | - |
| Currency/units in names | always in the field name suffix (`Kw`, `Kwh`, `Percent`, `Sec`, `At`) | |

## 2. Shared enumerations

| Enum | Values | Used in |
|---|---|---|
| `ConnectorType` | `CCS2`, `TYPE2`, `CHADEMO` | Vehicle API, Station API, vehicle/station events |
| `PriorityClass` | `STANDARD`, `PRIORITY`, `EMERGENCY` | Vehicle API/events; Allocation maps to numeric reservation priority (STANDARD 30, PRIORITY 60, EMERGENCY 90, plus up to +10 urgency bonus) |
| `SessionStatus` | `REQUESTED, WAITING, RESERVED, CHARGING, PAUSED, COMPLETED, FAILED, CANCELLED` | Session API, `charging.failed/cancelled.previousStatus` (non-terminal subset) |
| `ReservationStatus` | `HELD, CONFIRMED, RELEASED` | Grid API |
| `ReservationReleaseReason` | `SESSION_ENDED, EXPIRED, REVOKED_CAPACITY, ALLOCATION_ABORTED, MANUAL_RECONCILIATION` | Grid API + `grid.reservation.released` |
| `ClaimStatus` | `HELD, CONFIRMED, RELEASED` | Station API |
| `StationStatus` / derived `ChargerStatus` | `ONLINE, OFFLINE` / `AVAILABLE, OCCUPIED, FAULTED, OFFLINE` | Station API |
| `AllocationRejectionReason` | `NO_CAPACITY, NO_CHARGER_AVAILABLE, VEHICLE_UNKNOWN, GRID_UNAVAILABLE, STATION_UNAVAILABLE, DEADLINE_INFEASIBLE, DEADLINE_PASSED` | `allocation.rejected` |
| `IncidentType` | `STATION_OUTAGE, CHARGER_FAULT, CAPACITY_REDUCTION, TELEMETRY_SILENT, SESSION_STUCK, CONSUMER_DLQ, RESERVATION_ORPHAN` | Incident API + events |
| `Severity` | `LOW, MEDIUM, HIGH, CRITICAL` | Incident |

## 3. Cross-service identifier map (who mints which id)

| Id | Minted by | Referenced (without FK) by |
|---|---|---|
| `vehicleId` | Vehicle | Session, Allocation (read model), Metering (events) |
| `stationId`, `chargerId` | Station | Allocation, Session, Metering, Incident |
| `feederId` | Grid | Station (`stations.feeder_id`), Allocation, Session, Metering |
| `reservationId`, `requestId` | Grid (reservationId) / Allocation (requestId, deterministic) | Allocation, Session |
| `allocationId` | Allocation (deterministic) | Allocation only (and `allocation.created`) |
| `sessionId` | Session | all |
| `incidentId` | Incident | Incident |

## 4. Fixed development seed identifiers
Used by docs, examples and the simulator's deterministic mode: feeder `00004001-...-000000004001`, station `00002001-...-000000002001`, charger `00002101-...-000000002101`, vehicle `00001001-...-000000001001`. Services generate real random UUIDs at runtime; these appear only in examples.
