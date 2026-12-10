// Shapes of the REAL API responses (verified against the running services; contracts in docs/contracts/openapi).

export interface Page<T> {
  items: T[]
  page: number
  size: number
  totalItems: number
  totalPages: number
}

export interface Vehicle {
  vehicleId: string
  registrationNumber: string
  batteryCapacityKwh: number
  maxChargePowerKw: number
  connectorType: string
  priorityClass: string
  version: number
  createdAt: string
}

export type StationStatus = 'ONLINE' | 'OFFLINE'
export type ChargerStatus = 'AVAILABLE' | 'OCCUPIED' | 'FAULTED' | 'OFFLINE'

export interface Charger {
  chargerId: string
  stationId: string
  maxPowerKw: number
  connectorType: string
  status: ChargerStatus
}

export interface Station {
  stationId: string
  name: string
  feederId: string
  status: StationStatus
  chargers: Charger[]
  createdAt: string
}

export interface Claim {
  claimId?: string
  chargerId: string
  sessionId: string
  status: 'HELD' | 'CONFIRMED' | 'RELEASED'
}

export interface Feeder {
  feederId: string
  name: string
  capacityKw: number
  committedKw: number
  availableKw: number
  version: number
  updatedAt: string
}

export interface Reservation {
  reservationId: string
  sessionId: string
  feederId: string
  grantedKw: number
  minKw: number
  status: 'HELD' | 'CONFIRMED' | 'RELEASED'
  releaseReason: string | null
  expiresAt: string | null
}

export interface CapacityChangeResult {
  feeder: Feeder
  curtailmentApplied: boolean
  adjustedReservations: number
  releasedReservations: number
}

export type SessionStatus = 'REQUESTED' | 'WAITING' | 'RESERVED' | 'CHARGING' | 'PAUSED' | 'COMPLETED' | 'FAILED' | 'CANCELLED'
export const TERMINAL_SESSION: SessionStatus[] = ['COMPLETED', 'FAILED', 'CANCELLED']

export interface Session {
  sessionId: string
  vehicleId: string
  status: SessionStatus
  statusReason: string | null
  stationId: string | null
  chargerId: string | null
  feederId: string | null
  reservationId: string | null
  allocatedPowerKw: number | null
  energyRequestedKwh: number | null
  deliveredEnergyKwh: number
  currentSocPercent: number
  initialSocPercent: number
  targetSocPercent: number
  departureAt: string
  attempt: number
  createdAt: string
  updatedAt: string
  startedAt: string | null
  endedAt: string | null
}

export interface Transition {
  fromStatus: SessionStatus | null
  toStatus: SessionStatus
  trigger: string
  reason: string | null
  at: string
}

export interface Allocation {
  allocationId: string
  sessionId: string
  attempt: number
  outcome: 'CREATED' | 'REJECTED_RETRYABLE' | 'REJECTED_FINAL' | 'ABORTED'
  rejectionReason: string | null
  chargerId: string | null
  grantedPowerKw: number | null
  decidedAt: string
}

export interface Incident {
  incidentId: string
  type: string
  severity: 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL' | string
  status: 'OPEN' | 'RECOVERING' | 'RESOLVED' | string
  subjectType: string
  subjectId: string
  summary: string
  openedAt: string
  resolvedAt: string | null
  resolution: string | null
  timeToRecoverSec: number | null
}

export interface SimScenario {
  name: string
  description: string
  vehicles: number
  speed: number
  durationSimSec: number
}

export interface SimRun {
  runId: string
  scenario: string
  status: 'RUNNING' | 'FINISHED' | 'FAILED' | 'STOPPED'
  startedAt: string
  finishedAt: string | null
  params: { vehicles: number; speed: number; arrivalsPerSimHour: number | null }
  summary: Record<string, unknown> | null
  logTail: string[]
}

export interface PromResult {
  metric: Record<string, string>
  value: [number, string]
}

export interface ResilienceState {
  service: string
  desiredReplicas: number
  readyReplicas: number
  state: 'UP' | 'DOWN' | 'STARTING' | 'STOPPING'
}

export interface KeepAliveState {
  enabled: boolean
  available: boolean
  intervalSec: number
  stationsKeptOnline: number
  lastBeatAt: string | null
  lastError: string
}

export interface TelemetryState {
  enabled: boolean
  available: boolean
  speed: number
  intervalSec: number
  sessionsMetered: number
  lastReadingAt: string | null
  lastError: string
}
