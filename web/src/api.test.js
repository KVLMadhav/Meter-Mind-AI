import { describe as suite, expect, it } from 'vitest';
import { ApiError, canBill, describe } from './api';

suite('ui rules', () => {
  it('only billing roles see billing actions', () => {
    expect(canBill('VIEWER')).toBe(false);
    expect(canBill('DEVELOPER')).toBe(false);
    expect(canBill('BILLING_MANAGER')).toBe(true);
  });
  it('explains errors', () => {
    expect(describe(new ApiError(409, 'STALE_RECONCILIATION', 'Run it again'))).toContain('Conflict');
    expect(describe(new ApiError(403, 'FORBIDDEN', 'no'))).toContain('role');
    expect(describe(new ApiError(429, 'TOO_MANY_LOGIN_ATTEMPTS', 'Try again later'))).toContain('Too many requests');
    expect(describe(new TypeError('x'))).toContain('Cannot reach');
  });
});
