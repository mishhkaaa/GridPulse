import { describe, expect, it } from 'vitest'
import { duration, kw, kwh, pct, ratio, short } from './format'

describe('format', () => {
  it('always shows units and a dash for missing values', () => {
    expect(kw(6.633)).toBe('6.6 kW')
    expect(kw(22, 0)).toBe('22 kW')
    expect(kwh(1.2155, 3)).toBe('1.216 kWh')
    expect(pct(79.6)).toBe('80 %')
    expect(kw(null)).toBe('-')
    expect(kwh(undefined)).toBe('-')
  })
  it('ratio is clamped to 0..1 and safe for a zero denominator', () => {
    expect(ratio(5, 10)).toBe(0.5)
    expect(ratio(15, 10)).toBe(1)
    expect(ratio(-1, 10)).toBe(0)
    expect(ratio(5, 0)).toBe(0)
  })
  it('formats durations and ids', () => {
    expect(duration(42)).toBe('42 s')
    expect(duration(125)).toBe('2 min 5 s')
    expect(duration(7500)).toBe('2 h 5 min')
    expect(duration(null)).toBe('-')
    expect(short('61b8557e-433f-4e1b-b330-88acfe111cb2')).toBe('61b8557e')
  })
})
