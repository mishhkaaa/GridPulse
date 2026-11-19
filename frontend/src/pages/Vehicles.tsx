import { useState, type FormEvent } from 'react'
import { api } from '../api/client'
import type { Page, Vehicle } from '../api/types'
import { ActionResult, Card, DataTable, ErrorBanner, Field, Loading, useAction } from '../components/ui'
import { usePolling } from '../hooks/usePolling'
import { kw, kwh, short, ts } from '../lib/format'

const CONNECTORS = ['CCS2', 'TYPE2', 'CHADEMO']
const PRIORITIES = ['STANDARD', 'PRIORITY', 'EMERGENCY']

export interface VehicleForm {
  registrationNumber: string
  batteryCapacityKwh: string
  maxChargePowerKw: string
  connectorType: string
  priorityClass: string
}

/** Client-side validation mirrors the contract limits so obviously invalid input never leaves the browser (the server still validates). */
export function validateVehicle(f: VehicleForm): string[] {
  const errs: string[] = []
  if (!f.registrationNumber.trim()) errs.push('Registration number is required.')
  const bat = Number(f.batteryCapacityKwh)
  const max = Number(f.maxChargePowerKw)
  if (!(bat > 0)) errs.push('Battery capacity must be greater than 0 kWh.')
  if (!(max > 0)) errs.push('Maximum charge power must be greater than 0 kW.')
  return errs
}

export default function Vehicles() {
  const list = usePolling((s) => api.get<Page<Vehicle>>('/api/v1/vehicles', { size: 50 }, s), 5000)
  const [selected, setSelected] = useState<Vehicle>()
  const [form, setForm] = useState<VehicleForm>({ registrationNumber: '', batteryCapacityKwh: '60', maxChargePowerKw: '11', connectorType: 'CCS2', priorityClass: 'STANDARD' })
  const [problems, setProblems] = useState<string[]>([])
  const create = useAction<Vehicle>()

  const submit = async (e: FormEvent) => {
    e.preventDefault()
    const errs = validateVehicle(form)
    setProblems(errs)
    if (errs.length) return
    const v = await create.run(() =>
      api.post<Vehicle>('/api/v1/vehicles', {
        registrationNumber: form.registrationNumber.trim(), batteryCapacityKwh: Number(form.batteryCapacityKwh),
        maxChargePowerKw: Number(form.maxChargePowerKw), connectorType: form.connectorType, priorityClass: form.priorityClass,
      }, { idempotent: true }),
    )
    if (v) {
      list.reload()
      setForm({ ...form, registrationNumber: '' })
    }
  }

  const set = (k: keyof VehicleForm) => (e: { target: { value: string } }) => setForm({ ...form, [k]: e.target.value })

  return (
    <>
      <div className="page-head"><div><h1>Vehicles</h1><span className="muted">Registered EVs and their charging requirements</span></div></div>
      <Card title="Register a vehicle">
        <form className="form" onSubmit={submit} noValidate>
          <Field label="Registration number"><input value={form.registrationNumber} onChange={set('registrationNumber')} placeholder="e.g. AB-123-CD" /></Field>
          <Field label="Battery capacity (kWh)"><input type="number" min="1" step="any" value={form.batteryCapacityKwh} onChange={set('batteryCapacityKwh')} /></Field>
          <Field label="Max charge power (kW)"><input type="number" min="1" step="any" value={form.maxChargePowerKw} onChange={set('maxChargePowerKw')} /></Field>
          <Field label="Connector"><select value={form.connectorType} onChange={set('connectorType')}>{CONNECTORS.map((c) => <option key={c}>{c}</option>)}</select></Field>
          <Field label="Priority class"><select value={form.priorityClass} onChange={set('priorityClass')}>{PRIORITIES.map((c) => <option key={c}>{c}</option>)}</select></Field>
          <button className="primary" type="submit" disabled={create.busy}>{create.busy ? 'Registering…' : 'Register vehicle'}</button>
        </form>
        {problems.length > 0 && <div className="banner banner-warn" role="alert">{problems.join(' ')}</div>}
        <ActionResult action={create} success={(v: Vehicle) => <>Registered {v.registrationNumber} as <code>{v.vehicleId}</code></>} />
      </Card>
      <div className="grid cols-2" style={{ marginTop: '1rem' }}>
        <Card title={`Vehicles${list.data ? ` (${list.data.totalItems})` : ''}`}>
          <ErrorBanner error={list.error} stale={list.stale} onRetry={list.reload} />
          {list.loading && <Loading what="vehicles" />}
          {list.data && (
            <DataTable
              rows={list.data.items}
              rowKey={(v) => v.vehicleId}
              selected={selected?.vehicleId}
              onRowClick={setSelected}
              empty="No vehicles registered yet. Use the form above."
              columns={[
                { header: 'Registration', cell: (v) => v.registrationNumber },
                { header: 'Battery', cell: (v) => kwh(v.batteryCapacityKwh, 0), className: 'num' },
                { header: 'Max power', cell: (v) => kw(v.maxChargePowerKw, 0), className: 'num' },
                { header: 'Connector', cell: (v) => v.connectorType },
                { header: 'Priority', cell: (v) => v.priorityClass },
              ]}
            />
          )}
        </Card>
        <Card title="Vehicle details">
          {!selected ? <p className="empty">Select a vehicle to see its details.</p> : (
            <dl className="kv">
              <dt>Vehicle id</dt><dd><code>{selected.vehicleId}</code></dd>
              <dt>Registration</dt><dd>{selected.registrationNumber}</dd>
              <dt>Battery capacity</dt><dd>{kwh(selected.batteryCapacityKwh, 1)}</dd>
              <dt>Max charge power</dt><dd>{kw(selected.maxChargePowerKw)}</dd>
              <dt>Connector</dt><dd>{selected.connectorType}</dd>
              <dt>Priority class</dt><dd>{selected.priorityClass}</dd>
              <dt>Registered</dt><dd>{ts(selected.createdAt)} ({short(selected.vehicleId)})</dd>
            </dl>
          )}
        </Card>
      </div>
    </>
  )
}
