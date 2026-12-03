import { useCallback, useState, type ReactNode } from 'react'
import { ApiError } from '../api/client'

const TONE: Record<string, string> = {
  ONLINE: 'ok', AVAILABLE: 'ok', COMPLETED: 'ok', CONFIRMED: 'ok', RESOLVED: 'ok', UP: 'ok', FINISHED: 'ok', CREATED: 'ok', CHARGING: 'info', RUNNING: 'info', OCCUPIED: 'info',
  RESERVED: 'info', HELD: 'info', RECOVERING: 'info', REQUESTED: 'warn', WAITING: 'warn', PAUSED: 'warn', OPEN: 'bad', LOW: 'ok', MEDIUM: 'warn', HIGH: 'bad', CRITICAL: 'bad',
  OFFLINE: 'bad', FAULTED: 'bad', FAILED: 'bad', DOWN: 'bad', CANCELLED: 'muted', RELEASED: 'muted', STOPPED: 'muted', REJECTED_RETRYABLE: 'warn', REJECTED_FINAL: 'bad', ABORTED: 'muted',
}

export function StatusBadge({ status }: { status: string }) {
  return <span className={`badge badge-${TONE[status] ?? 'muted'}`}>{status}</span>
}

export function Tile({ label, value, sub, tone }: { label: string; value: ReactNode; sub?: ReactNode; tone?: 'ok' | 'warn' | 'bad' }) {
  return (
    <div className={`tile ${tone ? `tile-${tone}` : ''}`}>
      <div className="tile-label">{label}</div>
      <div className="tile-value">{value}</div>
      {sub && <div className="tile-sub">{sub}</div>}
    </div>
  )
}

export function Card({ title, actions, children }: { title: string; actions?: ReactNode; children: ReactNode }) {
  return (
    <section className="card" aria-label={title}>
      <header className="card-head">
        <h2>{title}</h2>
        <div className="card-actions">{actions}</div>
      </header>
      {children}
    </section>
  )
}

export function Loading({ what = 'data' }: { what?: string }) {
  return <p className="muted" role="status">Loading {what}…</p>
}

export function Empty({ children }: { children: ReactNode }) {
  return <p className="empty">{children}</p>
}

export function ErrorBanner({ error, stale, onRetry }: { error?: ApiError; stale?: boolean; onRetry?: () => void }) {
  if (!error) return null
  return (
    <div className="banner banner-bad" role="alert">
      <span>
        {stale ? 'Showing the last data received. ' : ''}
        {error.describe()}
        {error.correlationId ? ` [correlation ${error.correlationId}]` : ''}
      </span>
      {onRetry && <button onClick={onRetry}>Retry</button>}
    </div>
  )
}

export function Bar({ value, label, tone }: { value: number; label: string; tone?: 'ok' | 'warn' | 'bad' }) {
  const p = Math.round(Math.min(1, Math.max(0, value)) * 100)
  const auto = tone ?? (p >= 90 ? 'bad' : p >= 70 ? 'warn' : 'ok')
  return (
    <div className="bar" role="progressbar" aria-label={label} aria-valuemin={0} aria-valuemax={100} aria-valuenow={p} title={`${label}: ${p} %`}>
      <div className={`bar-fill bar-${auto}`} style={{ width: `${p}%` }} />
    </div>
  )
}

export interface Column<T> {
  header: string
  cell: (row: T) => ReactNode
  className?: string
}

export function DataTable<T>({ columns, rows, rowKey, onRowClick, selected, empty }: {
  columns: Column<T>[]
  rows: T[]
  rowKey: (row: T) => string
  onRowClick?: (row: T) => void
  selected?: string
  empty?: ReactNode
}) {
  if (rows.length === 0) return <Empty>{empty ?? 'Nothing to show.'}</Empty>
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>{columns.map((c) => <th key={c.header} scope="col">{c.header}</th>)}</tr>
        </thead>
        <tbody>
          {rows.map((r) => {
            const k = rowKey(r)
            return (
              <tr
                key={k}
                className={`${onRowClick ? 'clickable' : ''} ${selected === k ? 'selected' : ''}`}
                onClick={onRowClick ? () => onRowClick(r) : undefined}
                onKeyDown={onRowClick ? (e) => { if (e.key === 'Enter') onRowClick(r) } : undefined}
                tabIndex={onRowClick ? 0 : undefined}
              >
                {columns.map((c) => <td key={c.header} className={c.className}>{c.cell(r)}</td>)}
              </tr>
            )
          })}
        </tbody>
      </table>
    </div>
  )
}

export function Field({ label, children, hint }: { label: string; children: ReactNode; hint?: string }) {
  return (
    <label className="field">
      <span>{label}</span>
      {children}
      {hint && <small className="muted">{hint}</small>}
    </label>
  )
}

export interface ActionState<R> {
  busy: boolean
  error?: ApiError
  /** only ever set from a response the server actually returned */
  result?: R
  run: (fn: () => Promise<R>) => Promise<R | undefined>
  clear: () => void
}

/** Runs a mutating call. `result` exists only after the server answered with success: the UI never reports success optimistically. */
export function useAction<R>(): ActionState<R> {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<ApiError>()
  const [result, setResult] = useState<R>()
  const run = useCallback(async (fn: () => Promise<R>) => {
    setBusy(true)
    setError(undefined)
    setResult(undefined)
    try {
      const r = await fn()
      setResult(r)
      return r
    } catch (e) {
      setError(e instanceof ApiError ? e : new ApiError(0, 'UNKNOWN', 'Unexpected error', String(e)))
      return undefined
    } finally {
      setBusy(false)
    }
  }, [])
  const clear = useCallback(() => {
    setError(undefined)
    setResult(undefined)
  }, [])
  return { busy, error, result, run, clear }
}

export function ActionResult<R>({ action, success }: { action: ActionState<R>; success: (r: R) => ReactNode }) {
  return (
    <>
      {action.error && <div className="banner banner-bad" role="alert">{action.error.describe()}</div>}
      {action.result !== undefined && <div className="banner banner-ok" role="status">{success(action.result)}</div>}
    </>
  )
}
