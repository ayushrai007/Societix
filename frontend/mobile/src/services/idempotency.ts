/**
 * Client-generated Idempotency-Key for pay / vote / invite / migration writes
 * (docs/archive/06-frontend-architecture.md §5). Safe retries never double-apply.
 */
export function idempotencyKey(): string {
  // RN has global crypto.randomUUID on Hermes/modern engines; fall back if not.
  const g = globalThis as { crypto?: { randomUUID?: () => string } };
  if (g.crypto?.randomUUID) return g.crypto.randomUUID();
  return 'idem-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
}
