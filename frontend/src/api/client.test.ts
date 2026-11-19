import { describe, expect, it } from 'vitest'
import { ApiError, api } from './client'
import { mockFetch } from '../test/helpers'

/** Awaits a promise that must reject and returns the ApiError. */
async function fail(p: Promise<unknown>): Promise<ApiError> {
  try {
    await p
  } catch (e) {
    return e as ApiError
  }
  throw new Error('expected the request to be rejected')
}

describe('api client', () => {
  it('turns problem+json into an ApiError with the stable code and a readable one-liner', async () => {
    mockFetch({ 'GET /api/v1/sessions/x': () => ({ status: 409, body: { title: 'Conflict', code: 'INVALID_STATE_TRANSITION', detail: 'Session is COMPLETED' }, headers: { 'x-correlation-id': 'c-1' } }) })
    const err = await fail(api.get('/api/v1/sessions/x'))
    expect(err).toBeInstanceOf(ApiError)
    expect(err.status).toBe(409)
    expect(err.code).toBe('INVALID_STATE_TRANSITION')
    expect(err.correlationId).toBe('c-1')
    expect(err.describe()).toBe('Conflict (INVALID_STATE_TRANSITION, HTTP 409): Session is COMPLETED')
  })

  it('reports an unreachable server as status 0 instead of throwing a raw TypeError', async () => {
    globalThis.fetch = (() => Promise.reject(new TypeError('Failed to fetch'))) as typeof fetch
    const err = await fail(api.get('/api/v1/vehicles'))
    expect(err.status).toBe(0)
    expect(err.code).toBe('NETWORK')
    expect(err.describe()).toContain('could not be reached')
  })

  it('survives a non-JSON error body (e.g. an HTML 502 from a proxy)', async () => {
    globalThis.fetch = (() => Promise.resolve(new Response('<html>Bad gateway</html>', { status: 502, statusText: 'Bad Gateway' }))) as typeof fetch
    const err = await fail(api.get('/api/v1/vehicles'))
    expect(err.status).toBe(502)
    expect(err.code).toBe('HTTP_502')
  })

  it('adds a fresh Idempotency-Key only when asked, and builds the query string without empty values', async () => {
    const { calls } = mockFetch({ 'POST /api/v1/vehicles': () => ({ status: 201, body: { vehicleId: 'v1' } }), 'GET /api/v1/sessions': () => ({ body: { items: [] } }) })
    await api.post('/api/v1/vehicles', { registrationNumber: 'A' }, { idempotent: true })
    await api.post('/api/v1/vehicles', { registrationNumber: 'B' }, { idempotent: true })
    await api.get('/api/v1/sessions', { activeOnly: true, status: '', size: 5 })
    const [a, b, g] = calls
    expect(a.headers['Idempotency-Key']).toMatch(/^[0-9a-f-]{36}$/)
    expect(b.headers['Idempotency-Key']).not.toBe(a.headers['Idempotency-Key'])
    expect(g.headers['Idempotency-Key']).toBeUndefined()
    expect(g.url).toBe('/api/v1/sessions?activeOnly=true&size=5')
  })
})
