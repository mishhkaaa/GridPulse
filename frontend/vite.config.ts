import { defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'

// The browser only ever talks to its own origin; the dev server (and nginx in the container) forwards:
//   /api  -> API gateway :8080      (the ONLY business entry point; no service is called directly)
//   /sim  -> simulation control :8099 (local runner, allow-listed scenarios, no shell access)
//   /prom -> Prometheus :9090        (read-only instant queries for the System Health screen)
const gateway = process.env.GATEWAY_URL ?? 'http://localhost:8080'
const sim = process.env.SIM_CONTROL_URL ?? 'http://localhost:8099'
const prom = process.env.PROMETHEUS_URL ?? 'http://localhost:9090'

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': { target: gateway, changeOrigin: true },
      '/sim': { target: sim, changeOrigin: true, rewrite: (p) => p.replace(/^\/sim/, '') },
      '/prom': { target: prom, changeOrigin: true, rewrite: (p) => p.replace(/^\/prom/, '') },
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    css: false,
  },
})
