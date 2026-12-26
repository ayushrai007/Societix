import type {
  Resident,
  Society,
  Invoice,
  Transaction,
  Ledger,
  DuesSummary,
  Bill,
  FrequentVisitor,
  GatePass,
  Notice,
  ForumPost,
  Amenity,
  AmenityClass,
  Booking,
  DirectoryContact,
  SocietyContact,
  TodoItem,
  Agm,
  Resolution,
  Consent,
  PurgeStatus,
} from '../types';

export const society: Society = {
  id: 'soc_solaris',
  name: 'Solaris Bonhooghly Association of Apartment Owners',
  city: 'Kolkata',
};

export const resident: Resident = {
  id: 'res_ayush',
  name: 'Ayush+2',
  phone: '9163027266',
  relation: 'owner',
  rewards: 0,
  profileCompletion: 12,
  flats: [
    {
      id: 'flat_t2_610',
      code: 'T-2-610',
      block: 'T-2',
      societyId: society.id,
      societyName: society.name,
      passcode: '925330',
    },
  ],
  familyMembers: [{ id: 'fam_1', name: 'Rajesh Kumar R.', relation: 'Father' }],
  dailyHelps: [{ id: 'help_1', name: 'mithu das', role: 'Maid' }],
  vehicles: [],
  pets: [],
};

export const duesSummary: DuesSummary = {
  totalDueMinor: 0,
  invoices: [],
};

export const ledger: Ledger = {
  periodLabel: 'Default (24 Sep 2026 - 23 Dec 2026)',
  openingBalanceMinor: 0,
  closingBalanceMinor: 0,
  entries: [
    {
      id: 'le_1',
      date: '2026-10-01',
      description:
        'Maintenance Charges Type D Bill for the Period of 3rd Quarter (Oct - Dec) 2026',
      amountMinor: 427500,
      direction: 'debit',
      refNumber: '1424',
    },
    {
      id: 'le_2',
      date: '2026-12-02',
      description: 'Payment Successful.',
      amountMinor: 427500,
      direction: 'credit',
      refNumber: '1424',
    },
  ],
};

export const transactions: Transaction[] = [
  {
    id: 'txn_1620',
    amountMinor: 427500,
    status: 'paid',
    method: 'upi',
    paidAt: '2026-12-02',
    refNumber: '1620',
    receiptUrl: 'societix://receipts/1620',
  },
  {
    id: 'txn_1516',
    amountMinor: 427500,
    status: 'paid',
    method: 'upi',
    paidAt: '2026-09-12',
    refNumber: '1516',
    receiptUrl: 'societix://receipts/1516',
  },
  {
    id: 'txn_1357',
    amountMinor: 427500,
    status: 'paid',
    method: 'van',
    paidAt: '2026-06-05',
    refNumber: '1357',
    receiptUrl: 'societix://receipts/1357',
  },
  {
    id: 'txn_1355',
    amountMinor: 427500,
    status: 'failed',
    method: 'upi',
    paidAt: '2026-06-04',
    refNumber: '1355',
  },
];

export const bills: Bill[] = [
  {
    id: 'bill_maint',
    kind: 'maintenance',
    title: 'Maintenance Bill',
    amountMinor: 0,
    dueDate: '2027-01-01',
    status: 'paid',
  },
  {
    id: 'bill_util',
    kind: 'utility',
    title: 'Utility',
    amountMinor: 128000,
    dueDate: '2026-12-28',
    status: 'due',
  },
  {
    id: 'bill_rent',
    kind: 'rent',
    title: 'Pay Rent',
    amountMinor: 2500000,
    dueDate: '2027-01-05',
    status: 'due',
  },
];

export const frequentVisitors: FrequentVisitor[] = [
  { id: 'fv_1', name: 'Dablu ku...', category: 'guest' },
  { id: 'fv_2', name: 'Flipkart', category: 'delivery' },
  { id: 'fv_3', name: 'mithu das', category: 'guest' },
];

export const gatePasses: GatePass[] = [];

export const notices: Notice[] = [
  {
    id: 'ntc_1',
    title: 'Water tank cleaning — Tower T-2',
    body: 'The overhead and underground tanks for Tower T-2 will be cleaned on 27 Dec between 10 AM and 2 PM. Water supply will be interrupted during this window. Please store water in advance.',
    category: 'maintenance',
    postedAt: '2026-12-20T10:30:00Z',
    isAd: false,
    unread: true,
    saved: false,
  },
  {
    id: 'ntc_2',
    title: 'New Year community potluck — RSVP now',
    body: 'Join your neighbours for a New Year potluck at the clubhouse lawn on 31 Dec, 7 PM onwards. Bring a dish to share. RSVP on the Forum so we can plan seating.',
    category: 'event',
    postedAt: '2026-12-19T17:03:00Z',
    isAd: false,
    unread: true,
    saved: false,
  },
  {
    id: 'ntc_3',
    title: 'Quarterly maintenance invoices generated',
    body: 'Q4 (Jan–Mar) maintenance invoices are now available under Payments → Dues. Kindly clear dues before the 10th to avoid a late fee.',
    category: 'general',
    postedAt: '2026-12-15T09:00:00Z',
    isAd: false,
    unread: false,
    saved: true,
  },
];

export const forumPosts: ForumPost[] = [
  {
    id: 'fp_1',
    authorName: 'Society Committee',
    authorEmoji: '🏢',
    postedAt: '2026-12-17T10:01:00Z',
    body: 'AGM 2026 is scheduled for 5 Jan. Three resolutions are up for e-voting — the new gym equipment budget, the solar rooftop proposal, and revised visitor timings. Please read and vote from the Governance tab.',
    likes: 24,
    comments: 6,
    views: 112,
    liked: false,
  },
  {
    id: 'fp_2',
    authorName: 'Priya (T-4-203)',
    authorEmoji: '🙋‍♀️',
    postedAt: '2026-12-12T12:02:00Z',
    body: 'Found a friendly tabby near Gate 2 last evening — seems to belong to someone in T-4. DM me if it’s yours! 🐱',
    likes: 41,
    comments: 12,
    views: 230,
    liked: true,
  },
];

export const amenities: Amenity[] = [
  {
    id: 'am_pool',
    name: 'Swimming Pool',
    emoji: '🏊',
    location: 'Clubhouse',
    openHours: '6 AM – 9 PM',
    maxUsers: 30,
    paid: false,
    status: 'open',
  },
  {
    id: 'am_gym',
    name: 'Gymnasium',
    emoji: '🏋️',
    location: 'Tower T-1 Basement',
    openHours: '5 AM – 11 PM',
    maxUsers: 20,
    paid: false,
    status: 'open',
  },
  {
    id: 'am_hall',
    name: 'Banquet Hall',
    emoji: '🎉',
    location: 'Clubhouse 2F',
    openHours: '9 AM – 11 PM',
    maxUsers: 120,
    paid: true,
    status: 'open',
  },
];

export const amenityClasses: AmenityClass[] = [
  {
    id: 'cl_yoga',
    name: 'Morning Yoga',
    emoji: '🧘',
    location: 'Clubhouse Lawn',
    instructors: 1,
    schedule: 'Mon–Fri · 6:30 AM',
  },
  {
    id: 'cl_swim',
    name: 'Kids Swimming',
    emoji: '🏊',
    location: 'Pool',
    instructors: 2,
    schedule: 'Sat–Sun · 8 AM',
  },
];

export const bookings: Booking[] = [
  {
    id: 'bk_1',
    amenityName: 'Banquet Hall',
    slot: '7 PM – 11 PM',
    date: '2026-12-31',
    status: 'confirmed',
  },
];

export const directory: DirectoryContact[] = [
  { id: 'dc_1', name: 'Gopal Karmakar', role: 'Secretary', phone: '+91 90000 00001', kind: 'committee', emoji: '🧑‍💼' },
  { id: 'dc_2', name: 'Sunita Rao', role: 'Treasurer', phone: '+91 90000 00002', kind: 'committee', emoji: '🧑‍💼' },
  { id: 'dc_3', name: 'Main Gate Security', role: 'Guard Desk', phone: '+91 90000 00010', kind: 'guard', emoji: '💂' },
  { id: 'dc_4', name: 'Society Electrician', role: 'Electrical', phone: '+91 90000 00020', kind: 'service', emoji: '🔌' },
  { id: 'dc_5', name: 'Ambulance', role: 'Emergency', phone: '102', kind: 'emergency', emoji: '🚑' },
  { id: 'dc_6', name: 'Ayush+2', role: 'T-2-610', phone: '9163027266', kind: 'resident', emoji: '🏠' },
];

export const societyContacts: SocietyContact[] = [
  { id: 'sc_1', name: 'Gopal Karmakar', role: 'Society Manager', phone: '+91 90000 00001', group: 'emergency' },
  { id: 'sc_2', name: 'Main Gate', role: 'Security', phone: '+91 90000 00010', group: 'security' },
  { id: 'sc_3', name: 'Housekeeping Desk', role: 'Housekeeping', phone: '+91 90000 00030', group: 'housekeeping' },
];

export const todos: TodoItem[] = [
  {
    id: 'todo_1',
    title: 'Add Daily Help',
    subtitle: 'Secure Daily Entry',
    status: 'pending',
    action: 'Add Now',
  },
  {
    id: 'todo_2',
    title: 'Complete your profile',
    subtitle: 'You are 12% done',
    status: 'pending',
    action: 'Continue',
  },
];

export const agms: Agm[] = [
  {
    id: 'agm_2026',
    title: 'Annual General Meeting 2026',
    scheduledAt: '2027-01-05T18:00:00Z',
    status: 'quorum_pending',
    quorumPercent: 42,
    resolutionCount: 3,
  },
];

export const resolutions: Resolution[] = [
  {
    id: 'res_gym',
    agmId: 'agm_2026',
    title: 'Approve new gym equipment budget (₹4.5L)',
    description:
      'Replace ageing cardio machines and add a strength rack. Funded from the sinking fund surplus.',
    closesAt: '2027-01-05T20:00:00Z',
  },
  {
    id: 'res_solar',
    agmId: 'agm_2026',
    title: 'Solar rooftop installation proposal',
    description:
      'Install 60 kW rooftop solar across towers to cut common-area electricity costs. Payback ~4 years.',
    closesAt: '2027-01-05T20:00:00Z',
  },
  {
    id: 'res_visitor',
    agmId: 'agm_2026',
    title: 'Revise visitor entry timings',
    description: 'Restrict non-resident visitor entry to 6 AM – 11 PM except pre-approved guests.',
    closesAt: '2027-01-05T20:00:00Z',
    myVote: 'for',
    tally: { for: 88, against: 12, abstain: 5 },
  },
];

export const consents: Consent[] = [
  {
    id: 'con_dir',
    label: 'Show my phone number in the resident directory',
    description: 'Other residents can see your number in the directory. You stay reachable either way.',
    granted: false,
    required: false,
  },
  {
    id: 'con_forum',
    label: 'Show my flat number on forum posts',
    description: 'Display T-2-610 next to your name when you post.',
    granted: true,
    required: false,
  },
  {
    id: 'con_tos',
    label: 'Essential account processing',
    description: 'Required to run your account, billing, and gate access.',
    granted: true,
    required: true,
  },
];

export const purgeStatus: PurgeStatus = {
  visitorDataRetentionDays: 30,
  nextPurgeAt: '2027-01-22T00:00:00Z',
  recordsPendingPurge: 7,
  adsDisabled: true,
  trackersDisabled: true,
};
