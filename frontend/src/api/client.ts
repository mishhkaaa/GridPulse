import type { Page } from './types'
import { clearSession, currentSession } from '../auth/session'

/** RFC 9457 problem+json as produced by every GridPulse service and the gateway (stable machine-readable `code`). */
export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly detail: string
  readonly correlationId?: string

  constructor(status: number, code: string, title: string, detail: string, correlationId?: string) {
    super(title)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.detail = detail
    this.correlationId = correlationId
  }

  /** One line for the UI: what failed and why, never a stack trace. */
  describe(): string {
    const base = this.status === 0 ? this.message : `${this.message} (${this.code}, HTTP ${this.status})`
    return this.detail && this.detail !== this.message ? `${base}: ${this.detail}` : base
  }
}

export interface RequestOptions {
  /** Adds a fresh Idempotency-Key (POST /vehicles|/stations|/feeders|/sessions, contract common.yaml). */
  idempotent?: boolean
  signal?: AbortSignal
  /** Do not send credentials and do not treat a 401 as an expired session (login itself). */
  anonymous?: boolean
  query?: Record<string, string | number | boolean | undefined>
}

function url(path: string, query?: RequestOptions['query']): string {
  if (!query) return path
  const q = Object.entries(query)
    .filter(([, v]) => v !== undefined && v !== '')
    .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(String(v))}`)
    .join('&')
  return q ? `${path}?${q}` : path
}

export async function request<T>(method: string, path: string, body?: unknown, opts: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (opts.idempotent) headers['Idempotency-Key'] = crypto.randomUUID()
  const session = opts.anonymous ? null : currentSession()
  if (session) headers.Authorization = `Bearer ${session.token}`
  let res: Response
  try {
    res = await fetch(url(path, opts.query), { method, headers, body: body === undefined ? undefined : JSON.stringify(body), signal: opts.signal })
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') throw e
    throw new ApiError(0, 'NETWORK', 'The server could not be reached', e instanceof Error ? e.message : String(e))
  }
  const correlationId = res.headers.get('x-correlation-id') ?? undefined
  const text = await res.text()
  let data: unknown = null
  if (text) {
    try {
      data = JSON.parse(text)
    } catch {
      data = null
    }
  }
  if (res.status === 401 && !opts.anonymous) clearSession('unauthorized')   // expired or revoked: the app returns to the login screen
  if (!res.ok) {
    const p = (data ?? {}) as { title?: string; detail?: string; code?: string }
    throw new ApiError(res.status, p.code ?? `HTTP_${res.status}`, p.title ?? res.statusText ?? 'Request failed', p.detail ?? '', correlationId)
  }
  return data as T
}

export const api = {
  get: <T>(path: string, query?: RequestOptions['query'], signal?: AbortSignal) => request<T>('GET', path, undefined, { query, signal }),
  post: <T>(path: string, body?: unknown, opts?: RequestOptions) => request<T>('POST', path, body ?? {}, opts),
  put: <T>(path: string, body?: unknown, opts?: RequestOptions) => request<T>('PUT', path, body, opts),
  page: <T>(path: string, query?: RequestOptions['query'], signal?: AbortSignal) => request<Page<T>>('GET', path, undefined, { query: { size: 200, ...query }, signal }),
}

export interface LoginResponse {
  accessToken: string
  tokenType: string
  expiresInSec: number
  username: string
  roles: string[]
}

export const login = (username: string, password: string) =>
  request<LoginResponse>('POST', '/api/v1/auth/login', { username, password }, { anonymous: true })
