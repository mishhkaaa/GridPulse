import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '../api/client'

export interface Polled<T> {
  data: T | undefined
  error: ApiError | undefined
  loading: boolean
  /** true once a poll failed but older data is still shown */
  stale: boolean
  updatedAt: Date | undefined
  reload: () => void
}

/** Polls `fn` every `intervalMs` (OD-08: 2 s). Pauses while the tab is hidden, keeps the last good data when a poll fails (and says so). */
export function usePolling<T>(fn: (signal: AbortSignal) => Promise<T>, intervalMs = 2000, deps: unknown[] = []): Polled<T> {
  const [data, setData] = useState<T>()
  const [error, setError] = useState<ApiError>()
  const [loading, setLoading] = useState(true)
  const [updatedAt, setUpdatedAt] = useState<Date>()
  const [tick, setTick] = useState(0)
  const fnRef = useRef(fn)
  fnRef.current = fn

  useEffect(() => {
    const ctl = new AbortController()
    let timer: ReturnType<typeof setTimeout> | undefined
    let stopped = false

    const run = async () => {
      if (stopped) return
      if (document.hidden) {
        timer = setTimeout(run, intervalMs)
        return
      }
      try {
        const r = await fnRef.current(ctl.signal)
        if (stopped) return
        setData(r)
        setError(undefined)
        setUpdatedAt(new Date())
      } catch (e) {
        if (stopped || (e instanceof DOMException && e.name === 'AbortError')) return
        setError(e instanceof ApiError ? e : new ApiError(0, 'UNKNOWN', 'Unexpected error', String(e)))
      } finally {
        if (!stopped) {
          setLoading(false)
          timer = setTimeout(run, intervalMs)
        }
      }
    }
    setLoading(true)
    void run()
    return () => {
      stopped = true
      ctl.abort()
      if (timer) clearTimeout(timer)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [intervalMs, tick, ...deps])

  const reload = useCallback(() => setTick((t) => t + 1), [])
  return { data, error, loading: loading && data === undefined, stale: error !== undefined && data !== undefined, updatedAt, reload }
}
