import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import DemoTools, { verdict } from './DemoTools'
import { mockFetch, page } from '../test/helpers'

const down = { service: 'allocation-service', desiredReplicas: 0, readyReplicas: 0, state: 'DOWN' }
const up = { service: 'allocation-service', desiredReplicas: 1, readyReplicas: 1, state: 'UP' }
const tele = { enabled: true, available: true, speed: 60, intervalSec: 3, sessionsMetered: 1, lastReadingAt: null, lastError: '' }
const keep = { enabled: true, available: true, intervalSec: 5, stationsKeptOnline: 2, lastBeatAt: null, lastError: '' }

describe('verdict', () => {
  it('separates answering, controlled 503 and anything else', () => {
    expect(verdict(200).label).toBe('ANSWERING')
    expect(verdict(503).tone).toBe('bad')
    expect(verdict(0).label).toBe('NO ANSWER')
    expect(verdict(404).label).toBe('HTTP 404')
  })
})

describe('Demo tools page', () => {
  it('asks for confirmation, then posts only the action "down", and shows only what the server answered', async () => {
    const { calls } = mockFetch({
      'GET /sim/demo/resilience': () => ({ body: up }),
      'POST /sim/demo/resilience': () => ({ body: down }),
      'GET /sim/demo/keepalive': () => ({ body: keep }),
      'GET /sim/demo/telemetry': () => ({ body: tele }),
      'GET /api/v1/allocations': () => ({ status: 503, body: { title: 'Service unavailable', code: 'SERVICE_UNAVAILABLE' } }),
      'GET /api/v1/': () => ({ body: page([]) }),
    })
    render(<DemoTools />)
    await userEvent.click(await screen.findByRole('button', { name: 'Take Allocation service down' }))
    expect(calls.filter((c) => c.method === 'POST')).toHaveLength(0)           // nothing is sent before the confirmation
    await userEvent.click(await screen.findByRole('button', { name: 'Yes, take it down' }))
    expect(await screen.findByRole('status')).toHaveTextContent('Allocation service is now DOWN')
    expect(calls.filter((c) => c.method === 'POST').map((c) => c.body)).toEqual([{ action: 'down' }])
    expect(await screen.findByText('UNAVAILABLE (controlled 503)')).toBeInTheDocument()
    expect(screen.getAllByText('ANSWERING').length).toBe(4)                    // the other four services keep answering
  })

  it('shows the keep-alive state and lets the operator switch it off', async () => {
    const { calls } = mockFetch({
      'GET /sim/demo/resilience': () => ({ body: up }),
      'GET /sim/demo/keepalive': () => ({ body: keep }),
      'GET /sim/demo/telemetry': () => ({ body: tele }),
      'POST /sim/demo/keepalive': () => ({ body: { ...keep, enabled: false } }),
      'GET /api/v1/': () => ({ body: page([]) }),
    })
    render(<DemoTools />)
    await userEvent.click(await screen.findByRole('button', { name: 'Turn keep-alive off' }))
    expect(await screen.findByRole('status')).toHaveTextContent('Keep-alive is off')
    expect(calls.filter((c) => c.method === 'POST').map((c) => c.body)).toEqual([{ enabled: false }])
  })

  it('lets the operator switch the simulated charger meters off and says what happens then', async () => {
    const { calls } = mockFetch({
      'GET /sim/demo/resilience': () => ({ body: up }),
      'GET /sim/demo/keepalive': () => ({ body: keep }),
      'GET /sim/demo/telemetry': () => ({ body: tele }),
      'POST /sim/demo/telemetry': () => ({ body: { ...tele, enabled: false } }),
      'GET /api/v1/': () => ({ body: page([]) }),
    })
    render(<DemoTools />)
    await userEvent.click(await screen.findByRole('button', { name: 'Turn demo telemetry off' }))
    expect(await screen.findByText('Demo telemetry is off.')).toBeInTheDocument()
    expect(calls.filter((c) => c.method === 'POST').map((c) => c.body)).toEqual([{ enabled: false }])
  })
})
