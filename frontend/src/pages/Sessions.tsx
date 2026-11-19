import { useState, type FormEvent } from 'react'
import { api } from '../api/client'
import type { Allocation, Page, Session, Station, Transition, Vehicle } from '../api/types'
import { TERMINAL_SESSION } from '../api/types'
import { ActionResult, Bar, Card, DataTable, ErrorBanner, Field, Loading, StatusBadge, useAction } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { kw, kwh, ratio, short, ts } from '../lib/format'

export interface SessionForm {
  vehicleId: string
  stationId: string
  initialSoc: string
  targetSoc: string
  departureMinutes: string
}

export function validateSession(f: SessionForm): string[] {
  const errs: string[] = []
  const a = Number(f.initialSoc)
  const b = Number(f.targetSoc)
  const m = Number(f.departureMinutes)
  if (!f.vehicleId) errs.push('Choose a vehicle.')
  if (!(a >= 0 && a <= 100) || !(b >= 0 && b <= 100)) errs.push('State of charge must be between 0 and 100 %.')
  else if (!(b > a)) errs.push('The target state of charge must be higher than the initial one.')
  if (!(m >= 1)) errs.push('Departure must be at least 1 minute from now.')
  return errs
}

export default function Sessions() {
  const [scope, setScope] = useState<'active' | 'all'>('active')
  const sessions = usePolling((s) => api.page<Session>('/api/v1/sessions', scope === 'active' ? { activeOnly: true } : {}, s), 2000, [scope])
  const refs = usePolling(async (s) => {
    const [v, st] = await Promise.all([api.page<Vehicle>('/api/v1/vehicles', {}, s), api.page<Station>('/api/v1/stations', {}, s)])
    return { vehicles: v.items, stations: st.items }
  }, 15000)
  const [selectedId, setSelectedId] = useState<string>()
  const selected = sessions.data?.items.find((s) => s.sessionId === selectedId)
  const detail = usePolling(async (s) => {
    if (!selectedId) return undefined
    const [t, a] = await Promise.all([
      api.get<Page<Transition>>(`/api/v1/sessions/${selectedId}/transitions`, undefined, s),
      api.get<Page<Allocation>>('/api/v1/allocations', { sessionId: selectedId }, s),
    ])
    return { transitions: t.items, allocations: a.items }
  }, 2000, [selectedId])

  const [form, setForm] = useState<SessionForm>({ vehicleId: '', stationId: '', initialSoc: '20', targetSoc: '80', departureMinutes: '120' })
  const [problems, setProblems] = useState<string[]>([])
  const create = useAction<Session>()
  const act = useAction<Session>()

  const submit = async (e: FormEvent) => {
    e.preventDefault()
    const errs = validateSession(form)
    setProblems(errs)
    if (errs.length) return
    const departureAt = new Date(Date.now() + Number(form.departureMinutes) * 60_000).toISOString()
    const r = await create.run(() => api.post<Session>('/api/v1/sessions', {
      vehicleId: form.vehicleId, ...(form.stationId ? { stationId: form.stationId } : {}),
      initialSocPercent: Number(form.initialSoc), targetSocPercent: Number(form.targetSoc), departureAt,
    }, { idempotent: true }))
    if (r) {
      setSelectedId(r.sessionId)
      sessions.reload()
    }
  }
  const control = async (s: Session, verb: 'pause' | 'resume' | 'cancel') => {
    const r = await act.run(() => api.post<Session>(`/api/v1/sessions/${s.sessionId}/${verb}`, verb === 'cancel' ? { reason: 'OPERATOR' } : {}))
    if (r) {
      sessions.reload()
      detail.reload()
    }
  }
  const set = (k: keyof SessionForm) => (e: { target: { value: string } }) => setForm({ ...form, [k]: e.target.value })
  const vehicleName = (id: string) => refs.data?.vehicles.find((v) => v.vehicleId === id)?.registrationNumber ?? short(id)

  return (
    <>
      <div className="page-head"><div><h1>Charging sessions</h1><span className="muted">Submit requests and follow them from allocation to completion</span></div></div>
      <Card title="New charging request">
        <form className="form" onSubmit={submit} noValidate>
          <Field label="Vehicle"><select value={form.vehicleId} onChange={set('vehicleId')}><option value="">Select…</option>{refs.data?.vehicles.map((v) => <option key={v.vehicleId} value={v.vehicleId}>{v.registrationNumber}</option>)}</select></Field>
          <Field label="Station (optional)"><select value={form.stationId} onChange={set('stationId')}><option value="">Any station</option>{refs.data?.stations.map((s) => <option key={s.stationId} value={s.stationId}>{s.name} ({s.status})</option>)}</select></Field>
          <Field label="Initial charge (%)"><input type="number" min="0" max="100" value={form.initialSoc} onChange={set('initialSoc')} /></Field>
          <Field label="Target charge (%)"><input type="number" min="0" max="100" value={form.targetSoc} onChange={set('targetSoc')} /></Field>
          <Field label="Departure in (minutes)"><input type="number" min="1" value={form.departureMinutes} onChange={set('departureMinutes')} /></Field>
          <button className="primary" type="submit" disabled={create.busy}>{create.busy ? 'Submitting…' : 'Request charging'}</button>
        </form>
        {problems.length > 0 && <div className="banner banner-warn" role="alert">{problems.join(' ')}</div>}
        <ActionResult action={create} success={(s: Session) => <>Request accepted: session <code>{short(s.sessionId)}</code> is {s.status}. Allocation continues asynchronously.</>} />
      </Card>

      <div className="grid cols-2" style={{ marginTop: '1rem' }}>
        <Card
          title={`Sessions${sessions.data ? ` (${sessions.data.totalItems})` : ''}`}
          actions={<select aria-label="Session filter" value={scope} onChange={(e) => setScope(e.target.value as 'active' | 'all')}><option value="active">Active</option><option value="all">All incl. history</option></select>}
        >
          <ErrorBanner error={sessions.error} stale={sessions.stale} onRetry={sessions.reload} />
          {sessions.loading && <Loading what="sessions" />}
          {sessions.data && (
            <DataTable
              rows={sessions.data.items}
              rowKey={(s) => s.sessionId}
              selected={selectedId}
              onRowClick={(s) => setSelectedId(s.sessionId)}
              empty={scope === 'active' ? 'No active sessions.' : 'No sessions yet.'}
              columns={[
                { header: 'Session', cell: (s) => <code>{short(s.sessionId)}</code> },
                { header: 'Vehicle', cell: (s) => vehicleName(s.vehicleId) },
                { header: 'Status', cell: (s) => <StatusBadge status={s.status} /> },
                { header: 'Progress', cell: (s) => <Bar value={ratio(s.currentSocPercent - s.initialSocPercent, s.targetSocPercent - s.initialSocPercent)} label={`Session ${short(s.sessionId)} progress`} tone="ok" /> },
                { header: 'Created', cell: (s) => ts(s.createdAt) },
              ]}
            />
          )}
        </Card>

        <Card title="Session details">
          {!selected ? <p className="empty">Select a session to follow its allocation and progress.</p> : (
            <>
              <dl className="kv">
                <dt>Status</dt><dd><StatusBadge status={selected.status} /> {selected.statusReason ?? ''}</dd>
                <dt>Charge</dt><dd>{selected.currentSocPercent.toFixed(1)} % of target {selected.targetSocPercent.toFixed(0)} % (from {selected.initialSocPercent.toFixed(0)} %)</dd>
                <dt>Energy</dt><dd>{kwh(selected.deliveredEnergyKwh, 3)} of {kwh(selected.energyRequestedKwh, 3)}</dd>
                <dt>Allocated power</dt><dd>{kw(selected.allocatedPowerKw)}</dd>
                <dt>Charger</dt><dd>{selected.chargerId ? <code>{short(selected.chargerId)}</code> : '-'}</dd>
                <dt>Allocation round</dt><dd>{selected.attempt}</dd>
                <dt>Departure</dt><dd>{ts(selected.departureAt)}</dd>
              </dl>
              <div className="card-actions" style={{ margin: '.75rem 0' }}>
                {selected.status === 'CHARGING' && <button onClick={() => control(selected, 'pause')} disabled={act.busy}>Pause</button>}
                {selected.status === 'PAUSED' && <button onClick={() => control(selected, 'resume')} disabled={act.busy}>Resume</button>}
                {!TERMINAL_SESSION.includes(selected.status) && <button className="danger" onClick={() => control(selected, 'cancel')} disabled={act.busy}>Cancel session</button>}
              </div>
              <ActionResult action={act} success={(s: Session) => <>Session is now {s.status}.</>} />
              <h2>Allocation decisions</h2>
              {detail.data && (
                <DataTable
                  rows={detail.data.allocations}
                  rowKey={(a) => a.allocationId}
                  empty="No allocation decision yet."
                  columns={[
                    { header: 'Round', cell: (a) => a.attempt, className: 'num' },
                    { header: 'Outcome', cell: (a) => <StatusBadge status={a.outcome} /> },
                    { header: 'Reason', cell: (a) => a.rejectionReason ?? '-' },
                    { header: 'Granted', cell: (a) => kw(a.grantedPowerKw), className: 'num' },
                  ]}
                />
              )}
              <h2 style={{ marginTop: '.75rem' }}>History</h2>
              <ol className="timeline">
                {(detail.data?.transitions ?? []).map((t, i) => (
                  <li key={i}><StatusBadge status={t.toStatus} /> <span className="muted">{ts(t.at)} · {t.trigger}{t.reason ? ` · ${t.reason}` : ''}</span></li>
                ))}
              </ol>
            </>
          )}
        </Card>
      </div>
    </>
  )
}
