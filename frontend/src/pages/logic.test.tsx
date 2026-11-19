import { renderHook, waitFor, act } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { ApiError } from '../api/client'
import { usePolling } from '../hooks/usePolling'
import { curtailmentPreview } from './GridPage'
import { validateSession } from './Sessions'
import { validateSim } from './Simulation'
import { loadHealth } from './Health'
import { mockFetch } from '../test/helpers'

const feeder = { feederId: 'f', name: 'F', capacityKw: 50, committedKw: 30, availableKw: 20, version: 3, updatedAt: '' }

describe('capacity reduction preview', () => {
  it('explains curtailment when committed power would not fit', () => {
    expect(curtailmentPreview(feeder, 20)).toContain('Curtailment of 10.0 kW')
    expect(curtailmentPreview(feeder, 30)).toContain('No curtailment')
    expect(curtailmentPreview(feeder, 100)).toContain('No curtailment')
    expect(curtailmentPreview(feeder, -1)).toContain('0 kW or more')
  })
})

describe('session form validation', () => {
  const ok = { vehicleId: 'v', stationId: '', initialSoc: '20', targetSoc: '80', departureMinutes: '60' }
  it('accepts a valid request', () => expect(validateSession(ok)).toEqual([]))
  it('rejects a target below the initial charge, missing vehicle, out of range values', () => {
    expect(validateSession({ ...ok, targetSoc: '10' })).toEqual(['The target state of charge must be higher than the initial one.'])
    expect(validateSession({ ...ok, vehicleId: '' })).toEqual(['Choose a vehicle.'])
    expect(validateSession({ ...ok, targetSoc: '120' })[0]).toContain('between 0 and 100')
    expect(validateSession({ ...ok, departureMinutes: '0' })[0]).toContain('at least 1 minute')
  })
})

describe('simulation form validation mirrors the control API limits', () => {
  it('checks vehicles 1-100, speed 1-60 and an optional rate', () => {
    expect(validateSim({ scenario: 'real-flow', vehicles: '5', speed: '4', arrivals: '' })).toEqual([])
    expect(validateSim({ scenario: '', vehicles: '0', speed: '99', arrivals: '0' })).toHaveLength(4)
  })
})

describe('usePolling', () => {
  it('keeps the last good data and flags it stale when a later poll fails', async () => {
    let n = 0
    const { result } = renderHook(() => usePolling(async () => {
      n += 1
      if (n === 1) return 'first'
      throw new ApiError(503, 'SERVICE_UNAVAILABLE', 'down', '')
    }, 20))
    await waitFor(() => expect(result.current.data).toBe('first'))
    await waitFor(() => expect(result.current.stale).toBe(true))
    expect(result.current.data).toBe('first')
    expect(result.current.error?.code).toBe('SERVICE_UNAVAILABLE')
  })

  it('reload fetches again immediately', async () => {
    let n = 0
    const { result } = renderHook(() => usePolling(async () => ++n, 60_000))
    await waitFor(() => expect(result.current.data).toBe(1))
    act(() => result.current.reload())
    await waitFor(() => expect(result.current.data).toBe(2))
  })
})

describe('System health data', () => {
  it('is parsed from real Prometheus instant-query results', async () => {
    const vec = (value: string, metric = {}) => ({ status: 'success', data: { result: [{ metric, value: [0, value] }] } })
    mockFetch({
      'GET /prom/api/v1/query': (url) => {
        const q = decodeURIComponent(url.split('query=')[1])
        if (q.startsWith('up{')) return { body: { status: 'success', data: { result: [{ metric: { service: 'b-service' }, value: [0, '1'] }, { metric: { service: 'a-service' }, value: [0, '0'] }] } } }
        if (q.includes('records_lag')) return { body: vec('7') }
        if (q.includes('outbox')) return { body: vec('2') }
        if (q.includes('dlq')) return { body: vec('1') }
        if (q.includes('histogram_quantile')) return { body: vec('0.0421') }
        return { body: vec('NaN') }
      },
    })
    const h = await loadHealth(new AbortController().signal)
    expect(h.up).toEqual([{ service: 'a-service', up: false }, { service: 'b-service', up: true }])
    expect(h).toMatchObject({ lag: 7, outbox: 2, dlq: 1, p95Sec: 0.0421, errorRate: null })   // NaN (no traffic) is "unknown", not 0
  })
})
