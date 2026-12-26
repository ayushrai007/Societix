import { request } from './http/client';
import { idempotencyKey } from './idempotency';
import * as fx from '@/data/fixtures';
import type {
  DuesSummary,
  Ledger,
  Transaction,
  Bill,
  Resident,
  Society,
} from '@/data/types';

/** M1 Treasury + identity reads. Paths mirror docs/archive/04-api-specification.md. */

export const treasury = {
  getResident: () => request<Resident>('/me', () => fx.resident),
  getSociety: () => request<Society>('/society', () => fx.society),

  getDues: () => request<DuesSummary>('/invoices?status=due', () => fx.duesSummary),

  getLedger: () => request<Ledger>('/ledger/entries', () => fx.ledger),

  getTransactions: () =>
    request<Transaction[]>('/payments', () => fx.transactions),

  getBills: () => request<Bill[]>('/invoices', () => fx.bills),

  payInvoice: (invoiceId: string, amountMinor: number) =>
    request<Transaction>(
      `/invoices/${invoiceId}/payments`,
      () => ({
        id: 'txn_' + Date.now().toString(36),
        invoiceId,
        amountMinor,
        status: 'paid' as const,
        method: 'upi' as const,
        paidAt: new Date().toISOString(),
        refNumber: String(Math.floor(1000 + Math.random() * 9000)),
      }),
      {
        method: 'POST',
        body: { amountMinor },
        headers: { 'Idempotency-Key': idempotencyKey() },
      },
    ),
};
