import { api } from '../api/client'
import type { Feeder, Incident, Page, Session, Station, Vehicle } from '../api/types'
import { Bar, Card, DataTable, ErrorBanner, Loading, StatusBadge, Tile } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { kw, pct, ratio, short, ts } from '../lib/format'

export interface OverviewData {
  vehicles: number
  stations: Station[]
  feeders: Feeder[]
  active: Session[]
  incidents: Incident[]
}

export async function loadOverview(signal: AbortSignal): Promise<OverviewData> {
  const [veh, stations, feeders, active, incidents] = await Promise.all([
    api.get<Page<Vehicle>>('/api/v1/vehicles', { size: 1 }, signal),
    api.page<Station>('/api/v1/stations', {}, signal),
    api.page<Feeder>('/api/v1/feeders', {}, signal),
    api.page<Session>('/api/v1/sessions', { activeOnly: true }, signal),
    api.page<Incident>('/api/v1/incidents', {}, signal),
  ])
  return { vehicles: veh.totalItems, stations: stations.items, feeders: feeders.items, active: active.items, incidents: incidents.items.filter((i) => i.status !== 'RESOLVED') }
}

export default function Overview() {
  const { data, error, loading, stale, reload, updatedAt } = usePolling(loadOverview)
  return (
    <>
      <div className="page-head">
        <div>
          <h1>Overview</h1>
          <span className="muted">Live from the API gateway, refreshed every 2 s{updatedAt ? ` · last update ${updatedAt.toLocaleTimeString()}` : ''}</span>
        </div>
      </div>
      <ErrorBanner error={error} stale={stale} onRetry={reload} />
      {loading && <Loading what="overview" />}
      {data && <OverviewBody d={data} />}
    </>
  )
}

export function OverviewBody({ d }: { d: OverviewData }) {
  const online = d.stations.filter((s) => s.status === 'ONLINE').length
  const capacity = d.feeders.reduce((a, f) => a + f.capacityKw, 0)
  const committed = d.feeders.reduce((a, f) => a + f.committedKw, 0)
  const charging = d.active.filter((s) => s.status === 'CHARGING').length
  return (
    <>
      <div className="grid tiles">
        <Tile label="Registered vehicles" value={d.vehicles} />
        <Tile label="Charging stations" value={d.stations.length} sub={`${online} online · ${d.stations.length - online} offline`} tone={d.stations.length > 0 && online === 0 ? 'warn' : undefined} />
        <Tile label="Active sessions" value={d.active.length} sub={`${charging} charging`} />
        <Tile label="Total grid capacity" value={kw(capacity, 0)} sub={`${d.feeders.length} feeders`} />
        <Tile label="Allocated power" value={kw(committed)} sub={pct(ratio(committed, capacity) * 100)} />
        <Tile label="Available power" value={kw(capacity - committed)} />
        <Tile label="Open incidents" value={d.incidents.length} tone={d.incidents.length > 0 ? 'bad' : 'ok'} />
      </div>
      <div className="grid cols-2" style={{ marginTop: '1rem' }}>
        <Card title="Active sessions">
          <DataTable
            rows={d.active}
            rowKey={(s) => s.sessionId}
            empty="No active charging sessions."
            columns={[
              { header: 'Session', cell: (s) => <code>{short(s.sessionId)}</code> },
              { header: 'Status', cell: (s) => <StatusBadge status={s.status} /> },
              { header: 'SoC', cell: (s) => `${s.currentSocPercent.toFixed(0)} → ${s.targetSocPercent.toFixed(0)} %`, className: 'num' },
              { header: 'Power', cell: (s) => kw(s.allocatedPowerKw), className: 'num' },
            ]}
          />
        </Card>
        <Card title="Open incidents">
          <DataTable
            rows={d.incidents}
            rowKey={(i) => i.incidentId}
            empty="No open incidents."
            columns={[
              { header: 'Type', cell: (i) => i.type },
              { header: 'Severity', cell: (i) => <StatusBadge status={i.severity} /> },
              { header: 'Subject', cell: (i) => <code>{short(i.subjectId)}</code> },
              { header: 'Opened', cell: (i) => ts(i.openedAt) },
            ]}
          />
        </Card>
        <Card title="Feeder utilisation">
          <DataTable
            rows={d.feeders}
            rowKey={(f) => f.feederId}
            empty="No feeders registered."
            columns={[
              { header: 'Feeder', cell: (f) => f.name },
              { header: 'Used', cell: (f) => <Bar value={ratio(f.committedKw, f.capacityKw)} label={`${f.name} utilisation`} /> },
              { header: 'Committed / capacity', cell: (f) => `${f.committedKw.toFixed(1)} / ${f.capacityKw.toFixed(0)} kW`, className: 'num' },
            ]}
          />
        </Card>
      </div>
    </>
  )
}
