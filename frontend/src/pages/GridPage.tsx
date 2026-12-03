import { useState, type FormEvent } from 'react'
import { api } from '../api/client'
import type { CapacityChangeResult, Feeder, Reservation } from '../api/types'
import { ActionResult, Bar, Card, DataTable, ErrorBanner, Field, Loading, StatusBadge, useAction } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { kw, pct, ratio, short } from '../lib/format'

/** What a capacity change would do, computed locally from the numbers on screen (the server decides and answers authoritatively). */
export function curtailmentPreview(feeder: Feeder, newCapacityKw: number): string {
  if (!(newCapacityKw >= 0)) return 'Enter a capacity of 0 kW or more.'
  const excess = feeder.committedKw - newCapacityKw
  if (excess <= 0) return `No curtailment: ${kw(feeder.committedKw)} committed fits into ${kw(newCapacityKw)}.`
  return `Curtailment of ${kw(excess)}: ${kw(feeder.committedKw)} is committed but only ${kw(newCapacityKw)} would remain. Reservations are reduced (never below their minimum), lowest priority first, then released.`
}

export default function GridPage() {
  const feeders = usePolling((s) => api.page<Feeder>('/api/v1/feeders', {}, s))
  const [selectedId, setSelectedId] = useState<string>()
  const selected = feeders.data?.items.find((f) => f.feederId === selectedId)
  const reservations = usePolling(
    async (s) => (selectedId ? (await api.page<Reservation>('/api/v1/reservations', { feederId: selectedId }, s)).items.filter((r) => r.status !== 'RELEASED') : []),
    2000,
    [selectedId],
  )
  const [newCap, setNewCap] = useState('')
  const [reason, setReason] = useState('SIMULATED_FAULT')
  const change = useAction<CapacityChangeResult>()

  const apply = async (e: FormEvent) => {
    e.preventDefault()
    if (!selected) return
    const r = await change.run(() => api.put<CapacityChangeResult>(`/api/v1/feeders/${selected.feederId}/capacity`, { capacityKw: Number(newCap), reason, expectedVersion: selected.version }))
    if (r) {
      feeders.reload()
      reservations.reload()
    }
  }

  return (
    <>
      <div className="page-head"><div><h1>Grid management</h1><span className="muted">Feeder capacity, committed power and what happens when capacity drops</span></div></div>
      <ErrorBanner error={feeders.error} stale={feeders.stale} onRetry={feeders.reload} />
      {feeders.loading && <Loading what="feeders" />}
      {feeders.data && (
        <Card title="Feeders">
          <DataTable
            rows={feeders.data.items}
            rowKey={(f) => f.feederId}
            selected={selectedId}
            onRowClick={(f) => { setSelectedId(f.feederId); setNewCap(String(f.capacityKw)); change.clear() }}
            empty="No feeders registered."
            columns={[
              { header: 'Feeder', cell: (f) => f.name },
              { header: 'Capacity', cell: (f) => kw(f.capacityKw, 0), className: 'num' },
              { header: 'Allocated', cell: (f) => kw(f.committedKw), className: 'num' },
              { header: 'Available', cell: (f) => kw(f.availableKw), className: 'num' },
              { header: 'Utilisation', cell: (f) => <span><Bar value={ratio(f.committedKw, f.capacityKw)} label={`${f.name} utilisation`} /> {pct(ratio(f.committedKw, f.capacityKw) * 100)}</span> },
            ]}
          />
        </Card>
      )}
      <div className="grid cols-2" style={{ marginTop: '1rem' }}>
        <Card title="Capacity reduction simulation">
          {!selected ? <p className="empty">Select a feeder above.</p> : (
            <form className="form" onSubmit={apply}>
              <Field label={`New capacity for ${selected.name} (kW)`}><input type="number" min="0" step="any" value={newCap} onChange={(e) => setNewCap(e.target.value)} /></Field>
              <Field label="Reason"><select value={reason} onChange={(e) => setReason(e.target.value)}>{['SIMULATED_FAULT', 'TRANSFORMER_DERATE', 'RESTORED', 'CONFIGURED'].map((r) => <option key={r}>{r}</option>)}</select></Field>
              <button className="danger" type="submit" disabled={change.busy || newCap === ''}>{change.busy ? 'Applying…' : 'Apply capacity change'}</button>
            </form>
          )}
          {selected && newCap !== '' && <div className="banner banner-warn" role="note">{curtailmentPreview(selected, Number(newCap))}</div>}
          <ActionResult action={change} success={(r: CapacityChangeResult) => <>Capacity is now {kw(r.feeder.capacityKw, 0)}. {r.curtailmentApplied ? `Curtailment applied: ${r.adjustedReservations} reservations reduced, ${r.releasedReservations} released.` : 'No curtailment was needed.'}</>} />
        </Card>
        <Card title="Current allocations on the selected feeder">
          {!selected ? <p className="empty">Select a feeder above.</p> : (
            <DataTable
              rows={reservations.data ?? []}
              rowKey={(r) => r.reservationId}
              empty="No active reservations on this feeder."
              columns={[
                { header: 'Session', cell: (r) => <code>{short(r.sessionId)}</code> },
                { header: 'Status', cell: (r) => <StatusBadge status={r.status} /> },
                { header: 'Granted', cell: (r) => kw(r.grantedKw), className: 'num' },
                { header: 'Minimum', cell: (r) => kw(r.minKw), className: 'num' },
              ]}
            />
          )}
        </Card>
      </div>
    </>
  )
}
