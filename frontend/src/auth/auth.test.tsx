import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import App from '../App'
import { api } from '../api/client'
import { mockFetch } from '../test/helpers'
import { clearSession, currentSession, saveSession } from './session'
import { MemoryRouter } from 'react-router-dom'

const fresh = (extra = {}) => ({ token: 'tok-1', username: 'operator', roles: ['OPERATOR'], expiresAt: Date.now() + 60_000, ...extra })

describe('authentication', () => {
  beforeEach(() => clearSession('logout'))
  afterEach(() => clearSession('logout'))

  it('sends the bearer token on API requests once signed in', async () => {
    const { calls } = mockFetch({ 'GET /api/v1/vehicles': () => ({ body: { items: [] } }) })
    saveSession(fresh())
    await api.get('/api/v1/vehicles')
    expect(calls[0].headers.Authorization).toBe('Bearer tok-1')
  })

  it('does not send credentials when signed out', async () => {
    const { calls } = mockFetch({ 'GET /api/v1/vehicles': () => ({ body: { items: [] } }) })
    await api.get('/api/v1/vehicles')
    expect(calls[0].headers.Authorization).toBeUndefined()
  })

  it('drops an expired session instead of sending a stale token', () => {
    saveSession(fresh({ expiresAt: Date.now() - 1 }))
    expect(currentSession()).toBeNull()
  })

  it('a 401 from the API ends the session', async () => {
    mockFetch({ 'GET /api/v1/vehicles': () => ({ status: 401, body: { title: 'Authentication required', code: 'UNAUTHENTICATED' } }) })
    saveSession(fresh())
    await expect(api.get('/api/v1/vehicles')).rejects.toMatchObject({ status: 401 })
    expect(currentSession()).toBeNull()
  })

  it('shows the login form when signed out, rejects bad credentials and signs in with good ones', async () => {
    mockFetch({
      'POST /api/v1/auth/login': (_u, init) => {
        const b = JSON.parse(String(init?.body))
        return b.password === 'right'
          ? { body: { accessToken: 'tok-2', tokenType: 'Bearer', expiresInSec: 1800, username: b.username, roles: ['OPERATOR'] } }
          : { status: 401, body: { title: 'Invalid credentials', code: 'INVALID_CREDENTIALS' } }
      },
      'GET /api/v1': () => ({ body: { items: [], page: 0, size: 200, totalItems: 0, totalPages: 1 } }),
    })
    render(<MemoryRouter><App /></MemoryRouter>)
    fireEvent.change(screen.getByLabelText('Username'), { target: { value: 'operator' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'wrong' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Wrong username or password')
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'right' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    await waitFor(() => expect(currentSession()?.username).toBe('operator'))
    expect(await screen.findByRole('button', { name: 'Log out' })).toBeInTheDocument()
  })

  it('shows an expiry notice when the session is revoked while the app is open', async () => {
    mockFetch({ 'GET /api/v1': () => ({ body: { items: [], page: 0, size: 200, totalItems: 0, totalPages: 1 } }) })
    saveSession(fresh())
    render(<MemoryRouter><App /></MemoryRouter>)
    expect(await screen.findByRole('button', { name: 'Log out' })).toBeInTheDocument()
    clearSession('unauthorized')
    expect(await screen.findByRole('status')).toHaveTextContent('session has expired')
  })
})
