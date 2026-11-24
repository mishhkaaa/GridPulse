/** Bearer-token session (ADR-0020). Kept in sessionStorage: it survives a page reload but not a closed tab, and is never written to logs or URLs. */
export interface Session {
  token: string
  username: string
  roles: string[]
  /** epoch ms */
  expiresAt: number
}

const KEY = 'gridpulse.session'
export const AUTH_EVENT = 'gridpulse-auth'

let memory: Session | null = null

function read(): Session | null {
  if (memory) return memory
  try {
    const raw = sessionStorage.getItem(KEY)
    if (!raw) return null
    memory = JSON.parse(raw) as Session
    return memory
  } catch {
    return null
  }
}

/** The current session, or null when absent or expired (an expired one is dropped). */
export function currentSession(now = Date.now()): Session | null {
  const s = read()
  if (s && s.expiresAt <= now) {
    clearSession('expired')
    return null
  }
  return s
}

export function saveSession(s: Session): void {
  memory = s
  try {
    sessionStorage.setItem(KEY, JSON.stringify(s))
  } catch {
    /* storage unavailable: keep in memory only */
  }
  window.dispatchEvent(new CustomEvent(AUTH_EVENT, { detail: { reason: 'login' } }))
}

export function clearSession(reason: 'logout' | 'expired' | 'unauthorized'): void {
  memory = null
  try {
    sessionStorage.removeItem(KEY)
  } catch {
    /* ignore */
  }
  window.dispatchEvent(new CustomEvent(AUTH_EVENT, { detail: { reason } }))
}

export const isAdmin = (s: Session | null): boolean => !!s && s.roles.includes('ADMIN')
