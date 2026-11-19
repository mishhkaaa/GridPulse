/** Units are always explicit (kW, kWh, %, s); timestamps are UTC from the services and shown in the viewer's locale with the zone. */

export const kw = (v: number | null | undefined, digits = 1) => (v == null ? '-' : `${v.toFixed(digits)} kW`)
export const kwh = (v: number | null | undefined, digits = 2) => (v == null ? '-' : `${v.toFixed(digits)} kWh`)
export const pct = (v: number | null | undefined, digits = 0) => (v == null ? '-' : `${v.toFixed(digits)} %`)

export function ratio(part: number, whole: number): number {
  return whole > 0 ? Math.min(1, Math.max(0, part / whole)) : 0
}

export function ts(iso: string | null | undefined): string {
  if (!iso) return '-'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return d.toLocaleString(undefined, { dateStyle: 'short', timeStyle: 'medium' })
}

export function duration(sec: number | null | undefined): string {
  if (sec == null) return '-'
  if (sec < 60) return `${Math.round(sec)} s`
  const m = Math.floor(sec / 60)
  const s = Math.round(sec % 60)
  return m < 60 ? `${m} min ${s} s` : `${Math.floor(m / 60)} h ${m % 60} min`
}

export const short = (id: string | null | undefined) => (id ? id.slice(0, 8) : '-')
