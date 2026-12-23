/** Admin/committee domain types. Money = integer paise, dates = ISO strings. */

export type Paise = number;
export type ISODate = string;
export type ID = string;

export interface Problem {
  type: string;
  title: string;
  status: number;
  detail?: string;
  code?: string;
  traceId?: string;
}

export interface Workspace {
  id: ID;
  name: string;
  kind: string; // "Society workspace"
  city: string;
  flats: number;
  residents: number;
}

export interface AdminUser {
  id: ID;
  name: string;
  role: string; // "Society Admin"
  initials: string;
}

/* ---- Overview ---- */
export interface OverviewStats {
  collectionRatePct: number;
  outstandingMinor: Paise;
  openComplaints: number;
  visitorsToday: number;
  monthlyCollectedMinor: Paise;
  monthlyBilledMinor: Paise;
  defaulters: number;
}

export interface PendingActions {
  moveIn: number;
  staff: number;
  services: number;
  complaintsInProgress: number;
  alreadyPaidRequests: number;
}

export interface CollectionPoint {
  month: string; // "Jul"
  collectedMinor: Paise;
  billedMinor: Paise;
}

/* ---- Residents ---- */
export type ResidentStatus = 'active' | 'pending' | 'inactive';
export interface ResidentRow {
  id: ID;
  name: string;
  flat: string;
  block: string;
  relation: 'owner' | 'tenant';
  phone: string;
  status: ResidentStatus;
  duesMinor: Paise;
}

/* ---- Visitors ---- */
export type VisitorStatus = 'in' | 'out' | 'expected' | 'denied';
export interface VisitorRow {
  id: ID;
  name: string;
  purpose: string;
  flat: string;
  checkIn: ISODate;
  checkOut?: ISODate;
  status: VisitorStatus;
}

/* ---- Staff ---- */
export type StaffStatus = 'on_duty' | 'off_duty';
export interface StaffMember {
  id: ID;
  name: string;
  role: string; // Guard, Housekeeping, ...
  phone: string;
  shift: string;
  status: StaffStatus;
}

/* ---- Accounting ---- */
export interface InvoiceRow {
  id: ID;
  flat: string;
  title: string;
  amountMinor: Paise;
  dueDate: ISODate;
  status: 'paid' | 'due' | 'overdue' | 'partially_paid';
}
export interface PayoutRow {
  id: ID;
  vendor: string;
  category: string;
  amountMinor: Paise;
  requestedBy: string;
  status: 'pending' | 'approved' | 'rejected';
  date: ISODate;
}
export interface LedgerAccountRow {
  id: ID;
  code: string;
  name: string;
  type: 'asset' | 'liability' | 'income' | 'expense' | 'equity';
  balanceMinor: Paise;
}

/* ---- Complaints ---- */
export type ComplaintStatus = 'open' | 'in_progress' | 'resolved' | 'closed';
export type ComplaintPriority = 'low' | 'medium' | 'high';
export interface Complaint {
  id: ID;
  ticket: string;
  title: string;
  flat: string;
  category: string;
  priority: ComplaintPriority;
  status: ComplaintStatus;
  createdAt: ISODate;
}

/* ---- Notices ---- */
export interface NoticeRow {
  id: ID;
  title: string;
  category: string;
  audience: string;
  postedAt: ISODate;
  published: boolean;
}

/* ---- Amenities ---- */
export interface AmenityRow {
  id: ID;
  name: string;
  emoji: string;
  location: string;
  openHours: string;
  maxUsers: number;
  bookingsToday: number;
  status: 'open' | 'closed' | 'maintenance';
}
