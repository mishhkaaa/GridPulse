import { vi } from 'vitest'

export type Handler = (url: string, init?: RequestInit) => { status?: number; body?: unknown; headers?: Record<string, string> } | Promise<{ status?: number; body?: unknown; headers?: Record<string, string> }>

/** Replaces global fetch. Routes are matched by "METHOD /path" prefix; every call is recorded for assertions. */
export function mockFetch(routes: Record<string, Handler>) {
  const calls: { method: string; url: string; headers: Record<string, string>; body?: unknown }[] = []
  const fn = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = (init?.method ?? 'GET').toUpperCase()
    const path = url.split('?')[0]
    calls.push({ method, url, headers: (init?.headers ?? {}) as Record<string, string>, body: init?.body ? JSON.parse(String(init.body)) : undefined })
    const key = Object.keys(routes).find((k) => k === `${method} ${path}`) ?? Object.keys(routes).find((k) => `${method} ${path}`.startsWith(k))
    if (!key) return new Response(JSON.stringify({ title: 'no route', code: 'NO_ROUTE' }), { status: 404, headers: { 'content-type': 'application/problem+json' } })
    const r = await routes[key](url, init)
    const status = r.status ?? 200
    return new Response(r.body === undefined ? null : JSON.stringify(r.body), { status, headers: { 'content-type': status >= 400 ? 'application/problem+json' : 'application/json', ...(r.headers ?? {}) } })
  })
  vi.stubGlobal('fetch', fn)
  return { calls, fn }
}

export const page = <T,>(items: T[]) => ({ items, page: 0, size: 200, totalItems: items.length, totalPages: 1 })
