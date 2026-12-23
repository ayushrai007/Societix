import type { Problem } from '@/data/types';

/**
 * The single data swap point.
 *
 * Today `USE_MOCKS` is true: callers pass a `mock` thunk that resolves from
 * typed fixtures, and we return it (with a small latency so TanStack Query's
 * loading states behave like the real thing).
 *
 * Later, set EXPO_PUBLIC_USE_MOCKS=false. Then every call hits the real
 * `/api/v1` gateway with the same method/path the services already declare —
 * no screen or service signature changes. The generated OpenAPI client can
 * replace `realRequest` wholesale.
 */

export const USE_MOCKS =
  (process.env.EXPO_PUBLIC_USE_MOCKS ?? 'true').toLowerCase() !== 'false';

const BASE_URL = process.env.EXPO_PUBLIC_API_URL ?? 'https://api.societix.example/api/v1';
const MOCK_LATENCY_MS = 280;

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PATCH' | 'PUT' | 'DELETE';
  body?: unknown;
  headers?: Record<string, string>;
}

function delay(ms: number) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export class ApiError extends Error {
  problem: Problem;
  constructor(problem: Problem) {
    super(problem.detail ?? problem.title);
    this.name = 'ApiError';
    this.problem = problem;
  }
}

async function realRequest<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const res = await fetch(`${BASE_URL}${path}`, {
    method: options.method ?? 'GET',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      ...options.headers,
    },
    body: options.body != null ? JSON.stringify(options.body) : undefined,
  });

  if (!res.ok) {
    // Backend returns RFC 9457 problem+json on error.
    const problem = (await res.json().catch(() => ({
      type: 'about:blank',
      title: res.statusText,
      status: res.status,
    }))) as Problem;
    throw new ApiError(problem);
  }
  return (await res.json()) as T;
}

/**
 * `request` is what services call. `path`/`options` describe the real endpoint
 * (so the contract is documented at the call site); `mock` produces the fixture
 * result used while USE_MOCKS is on.
 */
export async function request<T>(
  path: string,
  mock: () => T | Promise<T>,
  options: RequestOptions = {},
): Promise<T> {
  if (USE_MOCKS) {
    await delay(MOCK_LATENCY_MS);
    return mock();
  }
  return realRequest<T>(path, options);
}
