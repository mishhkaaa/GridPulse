import { useState } from 'react'
import { api } from '../api/client'
import type { PromResult } from '../api/types'
import { Card, DataTable, ErrorBanner, Loading, StatusBadge, Tile } from '../components/ui'
import { usePolling } from '../hooks/usePolling'

const GRAFANA = (import.meta.env.VITE_GRAFANA_URL as string | undefined) ?? 'http://localhost:3000'

interface PromResponse {
  status: string
  data: { result: PromResult[] }
}

/** Read-only instant queries through the /prom proxy. Everything on this screen is a real Prometheus series; there is no static status. */
export async function prom(query: string, signal?: AbortSignal): Promise<PromResult[]> {
  const r = await api.get<PromResponse>('/prom/api/v1/query', { query }, signal)
  return r.data.result
}

export interface HealthData {
  up: { service: string; up: boolean }[]
  lag: number
  outbox: number
  dlq: number
  p95Sec: number | null
  errorRate: number | null
}

export async function loadHealth(signal: AbortSignal): Promise<HealthData> {
  const [up, lag, outbox, dlq, p95, err] = await Promise.all([
    prom('up{job=~"gridpulse-services|gridpulse-infra-apps"}', signal),
    prom('max(kafka_consumer_fetch_manager_records_lag_max)', signal),
    prom('sum(gridpulse_outbox_pending)', signal),
    prom('sum(gridpulse_dlq_unreplayed)', signal),
    prom('histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))', signal),
    prom('sum(rate(http_server_requests_seconds_count{status=~"5.."}[1m])) / sum(rate(http_server_requests_seconds_count[1m]))', signal),
  ])
  const num = (r: PromResult[]) => (r[0] ? Number(r[0].value[1]) : null)
  return {
    up: up.map((r) => ({ service: r.metric.service ?? r.metric.instance, up: r.value[1] === '1' })).sort((a, b) => a.service.localeCompare(b.service)),
    lag: num(lag) ?? 0, outbox: num(outbox) ?? 0, dlq: num(dlq) ?? 0,
    p95Sec: (() => { const v = num(p95); return v !== null && Number.isFinite(v) ? v : null })(),
    errorRate: (() => { const v = num(err); return v !== null && Number.isFinite(v) ? v : null })(),
  }
}

export default function Health() {
  const { data, error, loading, stale, reload, updatedAt } = usePolling(loadHealth, 5000)
  const [traceId, setTraceId] = useState('')
  const exploreUrl = (id: string) => {
    const left = JSON.stringify({ datasource: 'tempo', queries: [{ refId: 'A', queryType: 'traceql', query: id }], range: { from: 'now-1h', to: 'now' } })
    return `${GRAFANA}/explore?left=${encodeURIComponent(left)}`
  }
  const down = data?.up.filter((u) => !u.up).length ?? 0
  return (
    <>
      <div className="page-head"><div><h1>System health</h1><span className="muted">Live Prometheus data{updatedAt ? ` · last update ${updatedAt.toLocaleTimeString()}` : ''}</span></div></div>
      <ErrorBanner error={error} stale={stale} onRetry={reload} />
      {error && !data && <div className="banner banner-warn" role="note">Prometheus is read through the <code>/prom</code> proxy; start the observability stack with <code>bash scripts/infra-up.sh obs</code>.</div>}
      {loading && <Loading what="metrics" />}
      {data && (
        <>
          <div className="grid tiles">
            <Tile label="Services up" value={`${data.up.length - down} / ${data.up.length}`} tone={down > 0 ? 'bad' : 'ok'} />
            <Tile label="Kafka consumer lag (max)" value={data.lag} sub="records behind" tone={data.lag > 100 ? 'warn' : 'ok'} />
            <Tile label="Outbox backlog" value={data.outbox} sub="events not yet published" tone={data.outbox > 50 ? 'warn' : 'ok'} />
            <Tile label="Unreplayed dead letters" value={data.dlq} tone={data.dlq > 0 ? 'warn' : 'ok'} />
            <Tile label="Latency p95" value={data.p95Sec === null ? '-' : `${(data.p95Sec * 1000).toFixed(0)} ms`} sub="all services, 1 min" />
            <Tile label="Server error rate" value={data.errorRate === null ? '-' : `${(data.errorRate * 100).toFixed(1)} %`} tone={data.errorRate && data.errorRate > 0.01 ? 'bad' : 'ok'} />
          </div>
          <div className="grid cols-2" style={{ marginTop: '1rem' }}>
            <Card title="Services">
              <DataTable rows={data.up} rowKey={(u) => u.service} empty="No scrape targets found." columns={[{ header: 'Service', cell: (u) => u.service }, { header: 'State', cell: (u) => <StatusBadge status={u.up ? 'UP' : 'DOWN'} /> }]} />
            </Card>
            <Card title="Dashboards and traces">
              <ul>
                {[['gp-system-overview', 'System overview'], ['gp-kafka-processing', 'Kafka and event processing'], ['gp-ev-grid', 'EV charging and grid allocation'], ['gp-resilience-recovery', 'Resilience and recovery']].map(([uid, name]) => (
                  <li key={uid}><a href={`${GRAFANA}/d/${uid}`} target="_blank" rel="noreferrer">{name}</a></li>
                ))}
              </ul>
              <h2>Trace lookup</h2>
              <p className="muted">Every request returns <code>X-Correlation-Id</code>; send a W3C <code>traceparent</code> header to choose the trace id, then open it in Grafana (Tempo).</p>
              <form className="form" onSubmit={(e) => { e.preventDefault(); if (traceId.trim()) window.open(exploreUrl(traceId.trim()), '_blank', 'noreferrer') }}>
                <label className="field"><span>Trace id (32 hex characters)</span><input value={traceId} onChange={(e) => setTraceId(e.target.value)} pattern="[0-9a-fA-F]{32}" placeholder="e.g. aa3d45bf285d41839d6fc53cf8601f04" /></label>
                <button type="submit" disabled={!/^[0-9a-fA-F]{32}$/.test(traceId.trim())}>Open in Grafana</button>
              </form>
            </Card>
          </div>
        </>
      )}
    </>
  )
}
