import type { ID, ISODate, Paise } from './common';

/** M1 Treasury — invoices, payments, ledger, transactions. */

export type InvoiceStatus = 'due' | 'paid' | 'partially_paid' | 'overdue';

export interface Invoice {
  id: ID;
  flatId: ID;
  title: string; // "Maintenance Charges Type D — Q3 (Oct–Dec) 2026"
  period: string;
  amountMinor: Paise;
  dueDate: ISODate;
  status: InvoiceStatus;
  refNumber: string;
}

export type PaymentStatus = 'paid' | 'failed' | 'pending';
export type PaymentMethod = 'upi' | 'van' | 'card' | 'netbanking';

export interface Transaction {
  id: ID;
  invoiceId?: ID;
  amountMinor: Paise;
  status: PaymentStatus;
  method: PaymentMethod;
  paidAt: ISODate;
  refNumber: string;
  receiptUrl?: string;
}

/** A single line in the resident ledger (debit = bill raised, credit = payment). */
export type LedgerDirection = 'debit' | 'credit';

export interface LedgerEntry {
  id: ID;
  date: ISODate;
  description: string;
  amountMinor: Paise;
  direction: LedgerDirection;
  refNumber: string;
}

export interface Ledger {
  periodLabel: string; // "Default (24 Sep 2026 - 23 Dec 2026)"
  openingBalanceMinor: Paise;
  closingBalanceMinor: Paise;
  entries: LedgerEntry[];
}

export interface DuesSummary {
  totalDueMinor: Paise;
  invoices: Invoice[];
}

/** Bill categories on the "My Bills" quick-grid. */
export type BillKind = 'maintenance' | 'utility' | 'rent';

export interface Bill {
  id: ID;
  kind: BillKind;
  title: string;
  amountMinor: Paise;
  dueDate: ISODate;
  status: InvoiceStatus;
}
