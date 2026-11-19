import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import Vehicles, { validateVehicle } from './Vehicles'
import { mockFetch, page } from '../test/helpers'

const vehicle = { vehicleId: '8cbf6783-9698-4f83-aa5e-013033dfbc80', registrationNumber: 'AB-1', batteryCapacityKwh: 60, maxChargePowerKw: 11, connectorType: 'CCS2', priorityClass: 'STANDARD', version: 0, createdAt: '2026-11-19T10:00:00Z' }

describe('validateVehicle', () => {
  it('requires a registration number and positive numbers', () => {
    expect(validateVehicle({ registrationNumber: ' ', batteryCapacityKwh: '0', maxChargePowerKw: '-3', connectorType: 'CCS2', priorityClass: 'STANDARD' })).toHaveLength(3)
    expect(validateVehicle({ registrationNumber: 'A', batteryCapacityKwh: '60', maxChargePowerKw: '11', connectorType: 'CCS2', priorityClass: 'STANDARD' })).toEqual([])
  })
})

describe('Vehicles page', () => {
  it('does not call the API for invalid input and shows the problems', async () => {
    const { calls } = mockFetch({ 'GET /api/v1/vehicles': () => ({ body: page([]) }) })
    render(<Vehicles />)
    await userEvent.click(await screen.findByRole('button', { name: 'Register vehicle' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Registration number is required.')
    expect(calls.filter((c) => c.method === 'POST')).toHaveLength(0)
  })

  it('reports success ONLY from the server response (with the real id) and refreshes the list', async () => {
    const { calls } = mockFetch({
      'GET /api/v1/vehicles': () => ({ body: page([vehicle]) }),
      'POST /api/v1/vehicles': () => ({ status: 201, body: { ...vehicle, vehicleId: 'new-id-123', registrationNumber: 'XY-9' } }),
    })
    render(<Vehicles />)
    await userEvent.type(await screen.findByPlaceholderText('e.g. AB-123-CD'), 'XY-9')
    await userEvent.click(screen.getByRole('button', { name: 'Register vehicle' }))
    expect(await screen.findByRole('status')).toHaveTextContent('Registered XY-9 as new-id-123')
    const post = calls.find((c) => c.method === 'POST')!
    expect(post.headers['Idempotency-Key']).toBeTruthy()
    expect(post.body).toMatchObject({ registrationNumber: 'XY-9', batteryCapacityKwh: 60, maxChargePowerKw: 11 })
    await waitFor(() => expect(calls.filter((c) => c.method === 'GET').length).toBeGreaterThan(1))   // list reloaded
  })

  it('shows the server error and NO success message when registration is rejected', async () => {
    mockFetch({
      'GET /api/v1/vehicles': () => ({ body: page([]) }),
      'POST /api/v1/vehicles': () => ({ status: 409, body: { title: 'Conflict', code: 'CONFLICT', detail: 'registrationNumber already registered' } }),
    })
    render(<Vehicles />)
    await userEvent.type(await screen.findByPlaceholderText('e.g. AB-123-CD'), 'DUP-1')
    await userEvent.click(screen.getByRole('button', { name: 'Register vehicle' }))
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('CONFLICT')
    expect(alert).toHaveTextContent('registrationNumber already registered')
    expect(screen.queryByText(/^Registered .+ as /)).not.toBeInTheDocument()
  })

  it('shows an explicit empty state', async () => {
    mockFetch({ 'GET /api/v1/vehicles': () => ({ body: page([]) }) })
    render(<Vehicles />)
    expect(await screen.findByText('No vehicles registered yet. Use the form above.')).toBeInTheDocument()
  })
})
