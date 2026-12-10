import { useEffect, useState } from 'react'
import { NavLink, Navigate, Route, Routes } from 'react-router-dom'
import Login from './auth/Login'
import { AUTH_EVENT, clearSession, currentSession, type Session } from './auth/session'
import Overview from './pages/Overview'
import Vehicles from './pages/Vehicles'
import Stations from './pages/Stations'
import GridPage from './pages/GridPage'
import Sessions from './pages/Sessions'
import Incidents from './pages/Incidents'
import Simulation from './pages/Simulation'
import DemoTools from './pages/DemoTools'
import Health from './pages/Health'

const NAV: [string, string][] = [
  ['/', 'Overview'], ['/vehicles', 'Vehicles'], ['/stations', 'Charging stations'], ['/grid', 'Grid management'],
  ['/sessions', 'Charging sessions'], ['/incidents', 'Incidents'], ['/simulation', 'Simulation control'], ['/demo', 'Demo tools'], ['/health', 'System health'],
]

export default function App() {
  const [session, setSession] = useState<Session | null>(() => currentSession())
  const [notice, setNotice] = useState('')

  useEffect(() => {
    const onAuth = (e: Event) => {
      const reason = (e as CustomEvent<{ reason: string }>).detail?.reason
      setSession(currentSession())
      if (reason === 'expired' || reason === 'unauthorized') setNotice('Your session has expired. Please sign in again.')
      else if (reason === 'logout') setNotice('')
    }
    window.addEventListener(AUTH_EVENT, onAuth)
    // proactive expiry: drop the session at its exp instead of waiting for the first 401
    const t = window.setInterval(() => { if (!currentSession()) setSession(null) }, 15000)
    return () => { window.removeEventListener(AUTH_EVENT, onAuth); window.clearInterval(t) }
  }, [])

  if (!session) return <Login notice={notice} />

  return (
    <div className="app">
      <nav className="nav" aria-label="Main">
        <div className="brand">Grid<span>Pulse</span></div>
        {NAV.map(([to, label]) => (
          <NavLink key={to} to={to} end={to === '/'} className={({ isActive }) => (isActive ? 'active' : '')}>{label}</NavLink>
        ))}
        <div className="whoami">
          <span title={session.roles.join(', ')}>{session.username}</span>
          <button type="button" onClick={() => clearSession('logout')}>Log out</button>
        </div>
      </nav>
      <main>
        <Routes>
          <Route path="/" element={<Overview />} />
          <Route path="/vehicles" element={<Vehicles />} />
          <Route path="/stations" element={<Stations />} />
          <Route path="/grid" element={<GridPage />} />
          <Route path="/sessions" element={<Sessions />} />
          <Route path="/incidents" element={<Incidents />} />
          <Route path="/simulation" element={<Simulation />} />
          <Route path="/demo" element={<DemoTools />} />
          <Route path="/health" element={<Health />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </main>
    </div>
  )
}
