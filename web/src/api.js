export class ApiError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

export function describe(e) {
  if (!(e instanceof ApiError)) return 'Cannot reach the server.';
  const prefix = { 400: 'Check your input', 401: 'Please sign in again', 403: 'Your role does not allow this',
    404: 'Not found', 409: 'Conflict', 429: 'Too many requests', 503: 'Temporarily unavailable' };
  return `${prefix[e.status] ?? 'Server error'}: ${e.message} (${e.code})`;
}

export const canBill = (role) => role === 'TENANT_ADMIN' || role === 'BILLING_MANAGER';

let tokens = null; // { accessToken, refreshToken } after sign-in
let refreshing = null; // the one refresh request in flight, if any

async function raw(path, method, body) {
  const headers = { 'Content-Type': 'application/json' };
  if (tokens && !path.startsWith('/auth/login') && !path.startsWith('/auth/refresh')) headers.Authorization = `Bearer ${tokens.accessToken}`;
  const res = await fetch(`/api${path}`, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await res.text();
  const data = text ? JSON.parse(text) : null;
  if (!res.ok) throw new ApiError(res.status, data?.code ?? 'ERROR', data?.message ?? res.statusText);
  return data;
}

export async function api(path, method = 'GET', body) {
  try {
    return await raw(path, method, body);
  } catch (e) {
    if (!(e instanceof ApiError) || e.status !== 401 || !tokens || path.startsWith('/auth')) throw e;
    // A refresh token works once, so concurrent requests share one refresh.
    refreshing ??= raw('/auth/refresh', 'POST', { refreshToken: tokens.refreshToken })
      .then(t => { tokens = t; }).finally(() => { refreshing = null; });
    await refreshing;
    return raw(path, method, body);
  }
}

export async function login(tenant, email, password) {
  tokens = await raw('/auth/login', 'POST', { tenant, email, password });
}

export async function logout() {
  try { await raw('/auth/logout', 'POST'); } finally { tokens = null; }
}
