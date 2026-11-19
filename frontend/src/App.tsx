import { NavLink, Navigate, Route, Routes } from 'react-router-dom'
import Overview from './pages/Overview'
import Vehicles from './pages/Vehicles'
import Stations from './pages/Stations'
import GridPage from './pages/GridPage'
import Sessions from './pages/Sessions'
import Incidents from './pages/Incidents'
import Simulation from './pages/Simulation'
import Health from './pages/Health'

const NAV: [string, string][] = [
  ['/', 'Overview'], ['/vehicles', 'Vehicles'], ['/stations', 'Charging stations'], ['/grid', 'Grid management'],
  ['/sessions', 'Charging sessions'], ['/incidents', 'Incidents'], ['/simulation', 'Simulation control'], ['/health', 'System health'],
]

export default function App() {
  return (
    <div className="app">
      <nav className="nav" aria-label="Main">
        <div className="brand">Grid<span>Pulse</span></div>
        {NAV.map(([to, label]) => (
          <NavLink key={to} to={to} end={to === '/'} className={({ isActive }) => (isActive ? 'active' : '')}>{label}</NavLink>
        ))}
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
          <Route path="/health" element={<Health />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </main>
    </div>
  )
}
