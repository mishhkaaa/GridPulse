import { useState } from 'react'
import { api } from '../api/client'
import type { Claim, Station } from '../api/types'
import { ActionResult, Card, DataTable, ErrorBanner, Loading, StatusBadge, useAction } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { kw, short } from '../lib/format'

export default function Stations() {
  const { data, error, loading, stale, reload } = usePolling(async (s) => {
    const [stations, claims] = await Promise.all([
      api.page<Station>('/api/v1/stations', {}, s),
      api.page<Claim>('/api/v1/claims', {}, s),
    ])
    return { stations: stations.items, claims: claims.items.filter((c) => c.status !== 'RELEASED') }
  })
  const [open, setOpen] = useState<string>()
  const [confirming, setConfirming] = useState<string>()
  const toggle = useAction<Station>()

  const apply = async (st: Station) => {
    const target = st.status === 'ONLINE' ? 'offline' : 'online'
    setConfirming(undefined)
    const r = await toggle.run(() => api.post<Station>(`/api/v1/stations/${st.stationId}/${target}`))
    if (r) reload()
  }
  const online = data?.stations.filter((s) => s.status === 'ONLINE').length ?? 0

  return (
    <>
      <div className="page-head"><div><h1>Charging stations</h1><span className="muted">{data ? `${online} of ${data.stations.length} stations online` : 'Stations, chargers and their occupancy'}</span></div></div>
      <ErrorBanner error={error} stale={stale} onRetry={reload} />
      <ActionResult action={toggle} success={(s: Station) => <>Station {s.name} is now {s.status}.</>} />
      {loading && <Loading what="stations" />}
      {data && (
        <Card title="Stations">
          <DataTable
            rows={data.stations}
            rowKey={(s) => s.stationId}
            empty="No stations registered."
            columns={[
              { header: 'Station', cell: (s) => <button className="linklike" onClick={() => setOpen(open === s.stationId ? undefined : s.stationId)} aria-expanded={open === s.stationId}>{s.name}</button> },
              { header: 'Status', cell: (s) => <StatusBadge status={s.status} /> },
              { header: 'Chargers', cell: (s) => `${s.chargers.length} · ${s.chargers.filter((c) => c.status === 'OCCUPIED').length} occupied`, className: 'num' },
              { header: 'Feeder', cell: (s) => <code>{short(s.feederId)}</code> },
              {
                header: 'Control',
                cell: (s) => confirming === s.stationId
                  ? <span><button className="danger" onClick={() => apply(s)} disabled={toggle.busy}>Confirm {s.status === 'ONLINE' ? 'take offline' : 'bring online'}</button> <button onClick={() => setConfirming(undefined)}>Cancel</button></span>
                  : <button onClick={() => setConfirming(s.stationId)} disabled={toggle.busy}>{s.status === 'ONLINE' ? 'Take offline' : 'Bring online'}</button>,
              },
            ]}
          />
          {data.stations.filter((s) => s.stationId === open).map((s) => (
            <div key={s.stationId} style={{ marginTop: '1rem' }}>
              <h2>Chargers of {s.name}</h2>
              <DataTable
                rows={s.chargers}
                rowKey={(c) => c.chargerId}
                columns={[
                  { header: 'Charger', cell: (c) => <code>{short(c.chargerId)}</code> },
                  { header: 'Status', cell: (c) => <StatusBadge status={c.status} /> },
                  { header: 'Power limit', cell: (c) => kw(c.maxPowerKw, 0), className: 'num' },
                  { header: 'Connector', cell: (c) => c.connectorType },
                  { header: 'Occupied by session', cell: (c) => { const cl = data.claims.find((x) => x.chargerId === c.chargerId); return cl ? <code>{short(cl.sessionId)} ({cl.status})</code> : '-' } },
                ]}
              />
            </div>
          ))}
        </Card>
      )}
    </>
  )
}

