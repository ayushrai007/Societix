import type { Problem } from '@/data/types';

/**
 * Single mock/real swap point (mirrors the resident app). Today returns typed
 * fixtures with a little latency; set VITE_USE_MOCKS=false to hit /api/v1.
 */
export const USE_MOCKS =
  (import.meta.env.VITE_USE_MOCKS ?? 'true').toString().toLowerCase() !== 'false';

const BASE_URL = (import.meta.env.VITE_API_URL as string) ?? 'https://api.societix.example/api/v1';
const MOCK_LATENCY_MS = 220;

const delay = (ms: number) => new Promise((r) => setTimeout(r, ms));

export class ApiError extends Error {
  problem: Problem;
  constructor(problem: Problem) {
    super(problem.detail ?? problem.title);
    this.name = 'ApiError';
    this.problem = problem;
  }
}

interface Options {
  method?: 'GET' | 'POST' | 'PATCH' | 'PUT' | 'DELETE';
  body?: unknown;
  headers?: Record<string, string>;
}

async function realRequest<T>(path: string, options: Options = {}): Promise<T> {
  const res = await fetch(`${BASE_URL}${path}`, {
    method: options.method ?? 'GET',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json', ...options.headers },
    body: options.body != null ? JSON.stringify(options.body) : undefined,
  });
  if (!res.ok) {
    const problem = (await res.json().catch(() => ({
      type: 'about:blank',
      title: res.statusText,
      status: res.status,
    }))) as Problem;
    throw new ApiError(problem);
  }
  return (await res.json()) as T;
}

export async function request<T>(
  path: string,
  mock: () => T | Promise<T>,
  options: Options = {},
): Promise<T> {
  if (USE_MOCKS) {
    await delay(MOCK_LATENCY_MS);
    return mock();
  }
  return realRequest<T>(path, options);
}
