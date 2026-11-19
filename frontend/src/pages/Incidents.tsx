import { useState } from 'react'
import { api } from '../api/client'
import type { Incident } from '../api/types'
import { ActionResult, Card, DataTable, ErrorBanner, Loading, StatusBadge, useAction } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { duration, short, ts } from '../lib/format'

export default function Incidents() {
  const [view, setView] = useState<'active' | 'resolved'>('active')
  const list = usePolling(async (s) => (await api.page<Incident>('/api/v1/incidents', {}, s)).items, 3000)
  const [selectedId, setSelectedId] = useState<string>()
  const resolve = useAction<Incident>()

  const all = list.data ?? []
  const rows = all.filter((i) => (view === 'active' ? i.status !== 'RESOLVED' : i.status === 'RESOLVED'))
  const selected = all.find((i) => i.incidentId === selectedId)
  const doResolve = async (i: Incident) => {
    const r = await resolve.run(() => api.post<Incident>(`/api/v1/incidents/${i.incidentId}/resolve`))
    if (r) list.reload()
  }

  return (
    <>
      <div className="page-head"><div><h1>Incidents</h1><span className="muted">Detected failures and their recovery</span></div></div>
      <ErrorBanner error={list.error} stale={list.stale} onRetry={list.reload} />
      {list.loading && <Loading what="incidents" />}
      <div className="grid cols-2">
        <Card
          title={`${view === 'active' ? 'Active' : 'Resolved'} incidents (${rows.length})`}
          actions={<select aria-label="Incident filter" value={view} onChange={(e) => setView(e.target.value as 'active' | 'resolved')}><option value="active">Active</option><option value="resolved">Resolved</option></select>}
        >
          <DataTable
            rows={rows}
            rowKey={(i) => i.incidentId}
            selected={selectedId}
            onRowClick={(i) => setSelectedId(i.incidentId)}
            empty={view === 'active' ? 'No active incidents.' : 'No resolved incidents yet.'}
            columns={[
              { header: 'Type', cell: (i) => i.type },
              { header: 'Severity', cell: (i) => <StatusBadge status={i.severity} /> },
              { header: 'Status', cell: (i) => <StatusBadge status={i.status} /> },
              { header: 'Opened', cell: (i) => ts(i.openedAt) },
            ]}
          />
        </Card>
        <Card title="Incident timeline">
          {!selected ? <p className="empty">Select an incident.</p> : (
            <>
              <p>{selected.summary}</p>
              <ol className="timeline">
                <li><strong>Opened</strong> <span className="muted">{ts(selected.openedAt)} · {selected.type} on {selected.subjectType.toLowerCase()} <code>{short(selected.subjectId)}</code></span></li>
                {selected.status === 'RECOVERING' && <li><strong>Recovering</strong> <span className="muted">recovery in progress</span></li>}
                {selected.resolvedAt && <li><strong>Resolved</strong> <span className="muted">{ts(selected.resolvedAt)} · {selected.resolution ?? ''} · time to recover {duration(selected.timeToRecoverSec)}</span></li>}
              </ol>
              {selected.status !== 'RESOLVED' && <button onClick={() => doResolve(selected)} disabled={resolve.busy}>Mark resolved manually</button>}
              <ActionResult action={resolve} success={(i: Incident) => <>Incident {short(i.incidentId)} is now {i.status}.</>} />
            </>
          )}
        </Card>
      </div>
    </>
  )
}
