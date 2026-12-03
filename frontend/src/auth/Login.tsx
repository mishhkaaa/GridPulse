import { useState, type FormEvent } from 'react'
import { ApiError, login } from '../api/client'
import { saveSession } from './session'

export default function Login({ notice }: { notice?: string }) {
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  async function submit(e: FormEvent) {
    e.preventDefault()
    setBusy(true)
    setError('')
    try {
      const r = await login(username.trim(), password)
      setPassword('')
      saveSession({ token: r.accessToken, username: r.username, roles: r.roles, expiresAt: Date.now() + r.expiresInSec * 1000 })
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) setError('Wrong username or password.')
      else if (err instanceof ApiError && err.status === 429) setError('Too many attempts. Wait a moment and try again.')
      else if (err instanceof ApiError && err.status === 0) setError('The server could not be reached. Is the gateway running?')
      else setError(err instanceof ApiError ? err.describe() : 'Sign-in failed.')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="login">
      <form onSubmit={submit} aria-label="Sign in">
        <div className="brand">Grid<span>Pulse</span></div>
        <h1>Sign in</h1>
        {notice && <p role="status" className="notice">{notice}</p>}
        {error && <p role="alert" className="error">{error}</p>}
        <label>Username<input name="username" autoComplete="username" value={username} onChange={(e) => setUsername(e.target.value)} required /></label>
        <label>Password<input name="password" type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required /></label>
        <button type="submit" disabled={busy || !username || !password}>{busy ? 'Signing in...' : 'Sign in'}</button>
      </form>
    </div>
  )
}
