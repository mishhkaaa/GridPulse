import { render, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import Overview, { OverviewBody, type OverviewData } from './Overview'
import { mockFetch, page } from '../test/helpers'

const feeder = (n: number, cap: number, used: number) => ({ feederId: `f${n}`, name: `Feeder ${n}`, capacityKw: cap, committedKw: used, availableKw: cap - used, version: 0, updatedAt: '2026-11-19T10:00:00Z' })
const data: OverviewData = {
  vehicles: 26,
  stations: [
    { stationId: 's1', name: 'S1', feederId: 'f1', status: 'ONLINE', chargers: [], createdAt: '' },
    { stationId: 's2', name: 'S2', feederId: 'f1', status: 'OFFLINE', chargers: [], createdAt: '' },
    { stationId: 's3', name: 'S3', feederId: 'f2', status: 'OFFLINE', chargers: [], createdAt: '' },
  ],
  feeders: [feeder(1, 50, 20), feeder(2, 100, 30)],
  active: [{ sessionId: 'aaaaaaaa-1', vehicleId: 'v', status: 'CHARGING', currentSocPercent: 50, targetSocPercent: 80, allocatedPowerKw: 7.2 } as never],
  incidents: [{ incidentId: 'i1', type: 'STATION_OUTAGE', severity: 'HIGH', status: 'OPEN', subjectType: 'STATION', subjectId: 'bbbbbbbb-2', summary: '', openedAt: '2026-11-19T10:00:00Z', resolvedAt: null, resolution: null, timeToRecoverSec: null }],
}

/** The tile whose LABEL is exactly `label` (a card may reuse the same words as its title). */
const tileOf = (label: string) => [...document.querySelectorAll('.tile')].find((t) => t.querySelector('.tile-label')?.textContent === label) as HTMLElement

describe('Overview', () => {
  it('shows totals computed from the real lists, with units', () => {
    render(<OverviewBody d={data} />)
    const tile = tileOf
    expect(within(tile('Registered vehicles')).getByText('26')).toBeInTheDocument()
    expect(within(tile('Charging stations')).getByText('3')).toBeInTheDocument()
    expect(within(tile('Charging stations')).getByText('1 online · 2 offline')).toBeInTheDocument()
    expect(within(tile('Active sessions')).getByText('1 charging')).toBeInTheDocument()
    expect(within(tile('Total grid capacity')).getByText('150 kW')).toBeInTheDocument()
    expect(within(tile('Allocated power')).getByText('50.0 kW')).toBeInTheDocument()
    expect(within(tile('Available power')).getByText('100.0 kW')).toBeInTheDocument()
    expect(within(tile('Open incidents')).getByText('1')).toBeInTheDocument()
  })

  it('has explicit empty states instead of blank tables', () => {
    render(<OverviewBody d={{ ...data, active: [], incidents: [], feeders: [] }} />)
    expect(screen.getByText('No active charging sessions.')).toBeInTheDocument()
    expect(screen.getByText('No open incidents.')).toBeInTheDocument()
    expect(screen.getByText('No feeders registered.')).toBeInTheDocument()
  })

  it('loads through the gateway and filters resolved incidents out of the open count', async () => {
    mockFetch({
      'GET /api/v1/vehicles': () => ({ body: { ...page([]), totalItems: 4 } }),
      'GET /api/v1/stations': () => ({ body: page(data.stations) }),
      'GET /api/v1/feeders': () => ({ body: page(data.feeders) }),
      'GET /api/v1/sessions': () => ({ body: page([]) }),
      'GET /api/v1/incidents': () => ({ body: page([...data.incidents, { ...data.incidents[0], incidentId: 'i2', status: 'RESOLVED' }]) }),
    })
    render(<Overview />)
    await waitFor(() => expect(screen.getByText('Registered vehicles')).toBeInTheDocument())
    const open = tileOf('Open incidents')
    expect(within(open).getByText('1')).toBeInTheDocument()
  })

  it('says so when the gateway is unreachable instead of showing zeros', async () => {
    mockFetch({})   // every route answers 404 problem+json
    render(<Overview />)
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent(/NO_ROUTE|no route/i)
    expect(screen.queryByText('Registered vehicles')).not.toBeInTheDocument()
  })
})
