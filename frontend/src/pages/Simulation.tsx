import { useState, type FormEvent } from 'react'
import { api } from '../api/client'
import type { SimRun, SimScenario } from '../api/types'
import { ActionResult, Card, DataTable, ErrorBanner, Field, Loading, StatusBadge, useAction } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { ts } from '../lib/format'

export interface SimForm {
  scenario: string
  vehicles: string
  speed: string
  arrivals: string
}

/** Mirrors the limits enforced by the simulation-control API (it re-validates; this only avoids a pointless round trip). */
export function validateSim(f: SimForm): string[] {
  const errs: string[] = []
  if (!f.scenario) errs.push('Choose a scenario.')
  const v = Number(f.vehicles)
  const s = Number(f.speed)
  if (!(Number.isInteger(v) && v >= 1 && v <= 100)) errs.push('Vehicle count must be a whole number from 1 to 100.')
  if (!(s >= 1 && s <= 60)) errs.push('Speed must be between 1 and 60.')
  if (f.arrivals !== '' && !(Number(f.arrivals) >= 1 && Number(f.arrivals) <= 3600)) errs.push('Request rate must be between 1 and 3600 per simulated hour.')
  return errs
}

export default function Simulation() {
  const scenarios = usePolling((s) => api.get<SimScenario[]>('/sim/scenarios', undefined, s), 60000)
  const runs = usePolling((s) => api.get<SimRun[]>('/sim/runs', undefined, s), 2000)
  const [form, setForm] = useState<SimForm>({ scenario: '', vehicles: '', speed: '', arrivals: '' })
  const [problems, setProblems] = useState<string[]>([])
  const start = useAction<SimRun>()
  const stop = useAction<SimRun>()

  const chosen = scenarios.data?.find((s) => s.name === form.scenario)
  const pick = (name: string) => {
    const sc = scenarios.data?.find((s) => s.name === name)
    setForm({ scenario: name, vehicles: sc ? String(sc.vehicles) : '', speed: sc ? String(sc.speed) : '', arrivals: '' })
  }
  const submit = async (e: FormEvent) => {
    e.preventDefault()
    const errs = validateSim(form)
    setProblems(errs)
    if (errs.length) return
    const r = await start.run(() => api.post<SimRun>('/sim/runs', { scenario: form.scenario, vehicles: Number(form.vehicles), speed: Number(form.speed), ...(form.arrivals ? { arrivalsPerSimHour: Number(form.arrivals) } : {}) }))
    if (r) runs.reload()
  }
  const running = runs.data?.find((r) => r.status === 'RUNNING')
  const counts = (r: SimRun) => {
    const c = (r.summary?.counts ?? {}) as Record<string, number>
    return Object.keys(c).length ? Object.entries(c).map(([k, v]) => `${k}: ${v}`).join(' · ') : '-'
  }

  return (
    <>
      <div className="page-head"><div><h1>Simulation control</h1><span className="muted">Starts allow-listed scenarios of the Python simulator through a local control API (no shell access from the browser)</span></div></div>
      <ErrorBanner error={scenarios.error} onRetry={scenarios.reload} />
      {scenarios.error && <div className="banner banner-warn" role="note">Start the control API with <code>python -m gridpulse_sim.control</code> from the simulator directory.</div>}
      <Card title="Start a simulation">
        {scenarios.loading && <Loading what="scenarios" />}
        {scenarios.data && (
          <form className="form" onSubmit={submit} noValidate>
            <Field label="Scenario" hint={chosen?.description.slice(0, 140)}><select value={form.scenario} onChange={(e) => pick(e.target.value)}><option value="">Select…</option>{scenarios.data.map((s) => <option key={s.name}>{s.name}</option>)}</select></Field>
            <Field label="Vehicle count (1-100)"><input type="number" min="1" max="100" value={form.vehicles} onChange={(e) => setForm({ ...form, vehicles: e.target.value })} /></Field>
            <Field label="Speed (simulated s per wall s)"><input type="number" min="1" max="60" step="any" value={form.speed} onChange={(e) => setForm({ ...form, speed: e.target.value })} /></Field>
            <Field label="Request rate (per simulated hour, optional)"><input type="number" min="1" max="3600" value={form.arrivals} onChange={(e) => setForm({ ...form, arrivals: e.target.value })} /></Field>
            <button className="primary" type="submit" disabled={start.busy || !!running}>{start.busy ? 'Starting…' : running ? 'A run is in progress' : 'Start simulation'}</button>
          </form>
        )}
        {problems.length > 0 && <div className="banner banner-warn" role="alert">{problems.join(' ')}</div>}
        <ActionResult action={start} success={(r: SimRun) => <>Simulation <code>{r.runId}</code> is {r.status}.</>} />
      </Card>
      <div style={{ marginTop: '1rem' }}>
        <Card title="Runs">
          <ErrorBanner error={runs.error} stale={runs.stale} onRetry={runs.reload} />
          <ActionResult action={stop} success={(r: SimRun) => <>Run {r.runId} is {r.status}.</>} />
          <DataTable
            rows={runs.data ?? []}
            rowKey={(r) => r.runId}
            empty="No simulations started yet."
            columns={[
              { header: 'Run', cell: (r) => <code>{r.runId}</code> },
              { header: 'Scenario', cell: (r) => r.scenario },
              { header: 'Status', cell: (r) => <StatusBadge status={r.status} /> },
              { header: 'Parameters', cell: (r) => `${r.params.vehicles} vehicles · speed ${r.params.speed}${r.params.arrivalsPerSimHour ? ` · ${r.params.arrivalsPerSimHour}/h` : ''}` },
              { header: 'Started', cell: (r) => ts(r.startedAt) },
              { header: 'Results', cell: (r) => counts(r) },
              { header: '', cell: (r) => r.status === 'RUNNING' ? <button className="danger" onClick={async () => { await stop.run(() => api.post<SimRun>(`/sim/runs/${r.runId}/stop`)); runs.reload() }} disabled={stop.busy}>Stop</button> : null },
            ]}
          />
          {running && running.logTail.length > 0 && <pre className="log" aria-label="Simulator output">{running.logTail.join('\n')}</pre>}
        </Card>
      </div>
    </>
  )
}
