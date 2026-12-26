import type { ID, ISODate } from './common';

/** M4 Gate — visitors, pre-approve invites, gate passes. */

export type InviteDuration = 'one_day' | 'long_duration';

/** The colorful category picker in the pre-approve sheet (native emoji glyphs). */
export type VisitorCategory =
  | 'guest'
  | 'cake'
  | 'food'
  | 'gaming'
  | 'party'
  | 'movie'
  | 'cab'
  | 'delivery';

export interface Invite {
  id: ID;
  token: string; // encoded into the QR
  code: string; // 6-digit numeric code shown under the QR
  guestName: string;
  category: VisitorCategory;
  duration: InviteDuration;
  visitDate: ISODate;
  flatCode: string;
  societyName: string;
  city: string;
  isPrivate: boolean;
  createdBy: string; // "Ayush+2"
}

export type GatePassDirection = 'received' | 'given';

export interface GatePass {
  id: ID;
  direction: GatePassDirection;
  guestName: string;
  category: VisitorCategory;
  visitDate: ISODate;
  status: 'pending' | 'approved' | 'expired' | 'used';
  code: string;
}

export interface Visit {
  id: ID;
  visitorName: string;
  purpose: string;
  checkInAt: ISODate;
  checkOutAt?: ISODate;
  photoColor?: string; // placeholder avatar tint (no real photo in mocks)
}

/** A recently/frequently pre-approved contact shown on the home avatar strip. */
export interface FrequentVisitor {
  id: ID;
  name: string;
  category: VisitorCategory;
}
