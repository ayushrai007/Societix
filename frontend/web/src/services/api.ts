import { request } from './client';
import * as fx from '@/data/fixtures';

/** Admin reads. Paths mirror docs/archive/04-api-specification.md where applicable. */
export const api = {
  getWorkspace: () => request('/society', () => fx.workspace),
  getAdminUser: () => request('/me', () => fx.adminUser),

  getOverviewStats: () => request('/overview/stats', () => fx.overviewStats),
  getPendingActions: () => request('/overview/pending', () => fx.pendingActions),
  getCollection: () => request('/overview/collection', () => fx.collection),

  getResidents: () => request('/residents', () => fx.residents),
  getVisitors: () => request('/gate/visits', () => fx.visitors),
  getStaff: () => request('/staff', () => fx.staff),

  getInvoices: () => request('/invoices', () => fx.invoices),
  getPayouts: () => request('/payouts', () => fx.payouts),
  getLedgerAccounts: () => request('/ledger/accounts', () => fx.ledgerAccounts),
  approvePayout: (id: string) =>
    request(`/payouts/${id}/approve`, () => ({ id, status: 'approved' as const }), {
      method: 'POST',
      headers: { 'Idempotency-Key': crypto.randomUUID() },
    }),

  getComplaints: () => request('/complaints', () => fx.complaints),
  getNotices: () => request('/notices', () => fx.notices),
  getAmenities: () => request('/amenities', () => fx.amenities),
};
