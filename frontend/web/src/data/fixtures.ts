import type {
  Workspace,
  AdminUser,
  OverviewStats,
  PendingActions,
  CollectionPoint,
  ResidentRow,
  VisitorRow,
  StaffMember,
  InvoiceRow,
  PayoutRow,
  LedgerAccountRow,
  Complaint,
  NoticeRow,
  AmenityRow,
} from './types';

export const workspace: Workspace = {
  id: 'ws_greenwood',
  name: 'Greenwood Heights',
  kind: 'Society workspace',
  city: 'Bengaluru',
  flats: 320,
  residents: 742,
};

export const adminUser: AdminUser = {
  id: 'adm_1',
  name: 'Admin User',
  role: 'Society Admin',
  initials: 'AS',
};

export const overviewStats: OverviewStats = {
  collectionRatePct: 92,
  outstandingMinor: 48230000,
  openComplaints: 12,
  visitorsToday: 64,
  monthlyCollectedMinor: 138400000,
  monthlyBilledMinor: 150000000,
  defaulters: 18,
};

export const pendingActions: PendingActions = {
  moveIn: 3,
  staff: 2,
  services: 5,
  complaintsInProgress: 2,
  alreadyPaidRequests: 13,
};

export const collection: CollectionPoint[] = [
  { month: 'Jul', collectedMinor: 121000000, billedMinor: 150000000 },
  { month: 'Aug', collectedMinor: 133000000, billedMinor: 150000000 },
  { month: 'Sep', collectedMinor: 128500000, billedMinor: 150000000 },
  { month: 'Oct', collectedMinor: 141000000, billedMinor: 150000000 },
  { month: 'Nov', collectedMinor: 136000000, billedMinor: 150000000 },
  { month: 'Dec', collectedMinor: 138400000, billedMinor: 150000000 },
];

export const residents: ResidentRow[] = [
  { id: 'r1', name: 'Ayush Ranjan', flat: 'T-2-610', block: 'T-2', relation: 'owner', phone: '91630 27266', status: 'active', duesMinor: 0 },
  { id: 'r2', name: 'Priya Nair', flat: 'T-4-203', block: 'T-4', relation: 'owner', phone: '98450 11223', status: 'active', duesMinor: 427500 },
  { id: 'r3', name: 'Rahul Shetty', flat: 'A-1-104', block: 'A-1', relation: 'tenant', phone: '99000 55441', status: 'pending', duesMinor: 0 },
  { id: 'r4', name: 'Fatima Khan', flat: 'B-3-512', block: 'B-3', relation: 'owner', phone: '90080 77332', status: 'active', duesMinor: 855000 },
  { id: 'r5', name: 'Gopal Karmakar', flat: 'C-2-301', block: 'C-2', relation: 'owner', phone: '90000 00001', status: 'active', duesMinor: 0 },
  { id: 'r6', name: 'Sunita Rao', flat: 'A-2-808', block: 'A-2', relation: 'tenant', phone: '90000 00002', status: 'inactive', duesMinor: 1282500 },
];

export const visitors: VisitorRow[] = [
  { id: 'v1', name: 'Flipkart Delivery', purpose: 'Delivery', flat: 'T-2-610', checkIn: '2026-12-23T09:12:00Z', status: 'in' },
  { id: 'v2', name: 'Dablu Kumar', purpose: 'Guest', flat: 'T-4-203', checkIn: '2026-12-23T08:40:00Z', checkOut: '2026-12-23T10:05:00Z', status: 'out' },
  { id: 'v3', name: 'Ola Cab', purpose: 'Cab', flat: 'B-3-512', checkIn: '2026-12-23T10:30:00Z', status: 'expected' },
  { id: 'v4', name: 'Unknown Vendor', purpose: 'Service', flat: 'A-1-104', checkIn: '2026-12-23T07:55:00Z', status: 'denied' },
];

export const staff: StaffMember[] = [
  { id: 's1', name: 'Ramesh Singh', role: 'Head Guard', phone: '90000 10010', shift: '6 AM – 2 PM', status: 'on_duty' },
  { id: 's2', name: 'Lakshmi Devi', role: 'Housekeeping', phone: '90000 10011', shift: '7 AM – 3 PM', status: 'on_duty' },
  { id: 's3', name: 'Suresh Patil', role: 'Electrician', phone: '90000 10012', shift: 'On call', status: 'off_duty' },
  { id: 's4', name: 'Imran Shaikh', role: 'Gardener', phone: '90000 10013', shift: '6 AM – 12 PM', status: 'off_duty' },
];

export const invoices: InvoiceRow[] = [
  { id: 'i1', flat: 'T-4-203', title: 'Maintenance Q4 2026', amountMinor: 427500, dueDate: '2027-01-10', status: 'due' },
  { id: 'i2', flat: 'B-3-512', title: 'Maintenance Q4 2026', amountMinor: 855000, dueDate: '2026-12-10', status: 'overdue' },
  { id: 'i3', flat: 'T-2-610', title: 'Maintenance Q4 2026', amountMinor: 427500, dueDate: '2027-01-10', status: 'paid' },
  { id: 'i4', flat: 'A-2-808', title: 'Maintenance Q3+Q4', amountMinor: 1282500, dueDate: '2026-11-10', status: 'overdue' },
];

export const payouts: PayoutRow[] = [
  { id: 'p1', vendor: 'BrightClean Services', category: 'Housekeeping', amountMinor: 4500000, requestedBy: 'Sunita Rao', status: 'pending', date: '2026-12-20' },
  { id: 'p2', vendor: 'PowerGrid Diesel', category: 'Generator fuel', amountMinor: 2800000, requestedBy: 'Gopal Karmakar', status: 'pending', date: '2026-12-19' },
  { id: 'p3', vendor: 'GreenScape', category: 'Gardening', amountMinor: 1200000, requestedBy: 'Sunita Rao', status: 'approved', date: '2026-12-15' },
];

export const ledgerAccounts: LedgerAccountRow[] = [
  { id: 'a1', code: '1000', name: 'Bank — Operating', type: 'asset', balanceMinor: 284500000 },
  { id: 'a2', code: '1100', name: 'Sinking Fund', type: 'asset', balanceMinor: 920000000 },
  { id: 'a3', code: '4000', name: 'Maintenance Income', type: 'income', balanceMinor: 138400000 },
  { id: 'a4', code: '5000', name: 'Security & Guarding', type: 'expense', balanceMinor: 42000000 },
  { id: 'a5', code: '5100', name: 'Housekeeping', type: 'expense', balanceMinor: 27000000 },
];

export const complaints: Complaint[] = [
  { id: 'c1', ticket: 'BS-373648', title: 'Lift not working in Tower B', flat: 'B-3-512', category: 'Lift', priority: 'high', status: 'in_progress', createdAt: '2026-12-21T06:30:00Z' },
  { id: 'c2', ticket: 'BS-373620', title: 'Water leakage in parking', flat: 'A-1-104', category: 'Plumbing', priority: 'medium', status: 'open', createdAt: '2026-12-20T11:10:00Z' },
  { id: 'c3', ticket: 'BS-373599', title: 'Streetlight out near gate 2', flat: '—', category: 'Electrical', priority: 'low', status: 'open', createdAt: '2026-12-19T19:40:00Z' },
  { id: 'c4', ticket: 'BS-373540', title: 'Noise complaint — late party', flat: 'T-4-203', category: 'Nuisance', priority: 'medium', status: 'resolved', createdAt: '2026-12-16T22:05:00Z' },
];

export const notices: NoticeRow[] = [
  { id: 'n1', title: 'Water tank cleaning — Tower T-2', category: 'Maintenance', audience: 'Tower T-2', postedAt: '2026-12-20T10:30:00Z', published: true },
  { id: 'n2', title: 'New Year community potluck', category: 'Event', audience: 'All residents', postedAt: '2026-12-19T17:03:00Z', published: true },
  { id: 'n3', title: 'Q4 maintenance invoices generated', category: 'Finance', audience: 'All owners', postedAt: '2026-12-15T09:00:00Z', published: true },
  { id: 'n4', title: 'Draft: revised parking rules', category: 'General', audience: 'All residents', postedAt: '2026-12-22T14:00:00Z', published: false },
];

export const amenities: AmenityRow[] = [
  { id: 'am1', name: 'Swimming Pool', emoji: '🏊', location: 'Clubhouse', openHours: '6 AM – 9 PM', maxUsers: 30, bookingsToday: 12, status: 'open' },
  { id: 'am2', name: 'Gymnasium', emoji: '🏋️', location: 'T-1 Basement', openHours: '5 AM – 11 PM', maxUsers: 20, bookingsToday: 8, status: 'open' },
  { id: 'am3', name: 'Banquet Hall', emoji: '🎉', location: 'Clubhouse 2F', openHours: '9 AM – 11 PM', maxUsers: 120, bookingsToday: 1, status: 'maintenance' },
  { id: 'am4', name: 'Tennis Court', emoji: '🎾', location: 'North Lawn', openHours: '6 AM – 8 PM', maxUsers: 8, bookingsToday: 4, status: 'open' },
];
