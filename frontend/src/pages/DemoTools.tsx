import { useState } from 'react'
import { ApiError, api } from '../api/client'
import type { KeepAliveState, ResilienceState, TelemetryState } from '../api/types'
import { ActionResult, Card, DataTable, ErrorBanner, Loading, useAction } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { ts } from '../lib/format'

/** One business API per service, read through the gateway. Allocation is the service the demo takes down. */
export const PROBES: { service: string; owner: string; path: string }[] = [
  { service: 'Vehicle service', owner: 'vehicle_db', path: '/api/v1/vehicles' },
  { service: 'Station service', owner: 'station_db', path: '/api/v1/stations' },
  { service: 'Grid Capacity service', owner: 'grid_db', path: '/api/v1/feeders' },
  { service: 'Charging Session service', owner: 'session_db', path: '/api/v1/sessions' },
  { service: 'Allocation service', owner: 'allocation_db', path: '/api/v1/allocations' },
]

export interface ProbeResult {
  service: string
  owner: string
  path: string
  status: number
  ms: number
}

export function verdict(status: number): { label: string; tone: 'ok' | 'bad' | 'warn' } {
  if (status >= 200 && status < 300) return { label: 'ANSWERING', tone: 'ok' }
  if (status === 503 || status === 504 || status === 502) return { label: 'UNAVAILABLE (controlled 503)', tone: 'bad' }
  if (status === 0) return { label: 'NO ANSWER', tone: 'bad' }
  return { label: `HTTP ${status}`, tone: 'warn' }
}

async function probe(p: (typeof PROBES)[number], signal: AbortSignal): Promise<ProbeResult> {
  const t0 = performance.now()
  let status = 200
  try {
    await api.get(p.path, { size: 1 }, signal)
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') throw e
    status = e instanceof ApiError ? e.status : 0
  }
  return { ...p, status, ms: Math.round(performance.now() - t0) }
}

const STATE_TONE: Record<string, string> = { UP: 'ok', DOWN: 'bad', STARTING: 'warn', STOPPING: 'warn' }

export default function DemoTools() {
  const state = usePolling((s) => api.get<ResilienceState>('/sim/demo/resilience', undefined, s), 2000)
  const probes = usePolling((s) => Promise.all(PROBES.map((p) => probe(p, s))), 2000)
  const keep = usePolling((s) => api.get<KeepAliveState>('/sim/demo/keepalive', undefined, s), 3000)
  const tele = usePolling((s) => api.get<TelemetryState>('/sim/demo/telemetry', undefined, s), 3000)
  const [confirming, setConfirming] = useState(false)
  const change = useAction<ResilienceState>()
  const toggle = useAction<KeepAliveState>()
  const toggleTele = useAction<TelemetryState>()

  const act = async (action: 'down' | 'restore') => {
    setConfirming(false)
    const r = await change.run(() => api.post<ResilienceState>('/sim/demo/resilience', { action }))
    if (r) state.reload()
  }
  const flip = async (enabled: boolean) => {
    const r = await toggle.run(() => api.post<KeepAliveState>('/sim/demo/keepalive', { enabled }))
    if (r) keep.reload()
  }
  const flipTele = async (enabled: boolean) => {
    const r = await toggleTele.run(() => api.post<TelemetryState>('/sim/demo/telemetry', { enabled }))
    if (r) tele.reload()
  }
  const st = state.data

  return (
    <>
      <div className="page-head"><div><h1>Demo tools</h1><span className="muted">Resilience demonstration and station keep-alive (admin only, through the local control API)</span></div></div>
      <Card title="Resilience: one service goes down, the others keep answering">
        <ErrorBanner error={state.error} onRetry={state.reload} />
        {state.error && <div className="banner banner-warn" role="note">Start the control API with <code>python -m gridpulse_sim.control --host 0.0.0.0</code> from the simulator directory (kubectl must be on its PATH).</div>}
        {state.loading && !st && <Loading what="Allocation service state" />}
        {st && (
          <p>
            <strong>Allocation service</strong> (Kubernetes Deployment <code>{st.service}</code>):{' '}
            <span className={`badge badge-${STATE_TONE[st.state] ?? 'muted'}`}>{st.state}</span>{' '}
            <span className="muted">desired {st.desiredReplicas} · ready {st.readyReplicas}</span>
          </p>
        )}
        <div className="form">
          {!confirming && <button className="danger" disabled={change.busy || st?.state === 'DOWN' || st?.state === 'STOPPING'} onClick={() => setConfirming(true)}>Take Allocation service down</button>}
          {confirming && (
            <span>
              Scale <code>allocation-service</code> to 0 replicas?{' '}
              <button className="danger" onClick={() => act('down')} disabled={change.busy}>Yes, take it down</button>{' '}
              <button onClick={() => setConfirming(false)}>Cancel</button>
            </span>
          )}
          <button className="primary" disabled={change.busy || st?.state === 'UP' || st?.state === 'STARTING'} onClick={() => act('restore')}>Restore Allocation service</button>
        </div>
        <ActionResult action={change} success={(r: ResilienceState) => <>Allocation service is now {r.state} (desired {r.desiredReplicas}, ready {r.readyReplicas}).</>} />
        <p className="muted">Watch the table below while it is down: the other four services keep answering, and only Allocation returns a controlled 503. A charging request made during the outage is accepted and waits; after the restore it is allocated (Kafka and the outbox keep it).</p>
        <ErrorBanner error={probes.error} stale={probes.stale} onRetry={probes.reload} />
        <DataTable
          rows={probes.data ?? []}
          rowKey={(r) => r.service}
          empty="Probing…"
          columns={[
            { header: 'Service', cell: (r) => r.service },
            { header: 'Own database', cell: (r) => <code>{r.owner}</code> },
            { header: 'Probe (via gateway)', cell: (r) => <code>GET {r.path}</code> },
            { header: 'Result', cell: (r) => { const v = verdict(r.status); return <span className={`badge badge-${v.tone}`}>{v.label}</span> } },
            { header: 'HTTP', cell: (r) => r.status || '-' },
            { header: 'ms', cell: (r) => r.ms },
          ]}
        />
      </Card>
      <div style={{ marginTop: '1rem' }}>
        <Card title="Station keep-alive">
          <ErrorBanner error={keep.error} onRetry={keep.reload} />
          {keep.data && (
            <>
              <p>
                <span className={`badge badge-${keep.data.enabled ? 'ok' : 'muted'}`}>{keep.data.enabled ? 'ON' : 'OFF'}</span>{' '}
                {keep.data.enabled
                  ? <>Every station that is online gets a heartbeat every {keep.data.intervalSec} s ({keep.data.stationsKeptOnline} kept online{keep.data.lastBeatAt ? `, last at ${ts(keep.data.lastBeatAt)}` : ''}).</>
                  : <>Off: stations drop to OFFLINE 15 s after their last heartbeat (the real failure detection).</>}
              </p>
              {keep.data.lastError && <div className="banner banner-warn" role="note">{keep.data.lastError}</div>}
              <button className={keep.data.enabled ? '' : 'primary'} disabled={toggle.busy || (!keep.data.available && !keep.data.enabled)} onClick={() => flip(!keep.data!.enabled)}>
                {keep.data.enabled ? 'Turn keep-alive off' : 'Turn keep-alive on'}
              </button>
              {!keep.data.available && <div className="banner banner-warn" role="note">The control API has no GRIDPULSE_ADMIN_PASSWORD in its environment, so it cannot send heartbeats.</div>}
              <ActionResult action={toggle} success={(r: KeepAliveState) => <>Keep-alive is {r.enabled ? 'on' : 'off'}.</>} />
              <p className="muted">It never brings an OFFLINE station online: use <em>Charging stations → Bring online</em> once, and the station then stays online. Turn it off to show the heartbeat timeout and the station-offline incident.</p>
            </>
          )}
        </Card>
      </div>
      <div style={{ marginTop: '1rem' }}>
        <Card title="Demo telemetry (simulated charger meters)">
          <ErrorBanner error={tele.error} onRetry={tele.reload} />
          {tele.data && (
            <>
              <p>
                <span className={`badge badge-${tele.data.enabled ? 'ok' : 'muted'}`}>{tele.data.enabled ? 'ON' : 'OFF'}</span>{' '}
                {tele.data.enabled
                  ? <>Sending a meter reading every {tele.data.intervalSec} s for each charging session ({tele.data.sessionsMetered} metered now), time-compressed {tele.data.speed}x: one real second is one simulated minute, so a session visibly progresses and completes.</>
                  : <>Off: a charging session gets no meter readings, so after about 30 s the Station service declares its charger FAULTED (TELEMETRY_SILENT) and the session is PAUSED.</>}
              </p>
              {tele.data.lastError && <div className="banner banner-warn" role="note">{tele.data.lastError}</div>}
              <button className={tele.data.enabled ? '' : 'primary'} disabled={toggleTele.busy || (!tele.data.available && !tele.data.enabled)} onClick={() => flipTele(!tele.data!.enabled)}>
                {tele.data.enabled ? 'Turn demo telemetry off' : 'Turn demo telemetry on'}
              </button>
              <ActionResult action={toggleTele} success={(r: TelemetryState) => <>Demo telemetry is {r.enabled ? 'on' : 'off'}.</>} />
              <p className="muted">In production the charger hardware sends these readings (here the Python simulator does). The readings go to Kafka, the Metering service consumes them, and its progress events drive the session to COMPLETED.</p>
            </>
          )}
        </Card>
      </div>
    </>
  )
}
