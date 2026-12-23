import type { ID, ISODate } from './common';

/** Community: notices, forum, amenities, directory. */

export type NoticeCategory = 'general' | 'maintenance' | 'event' | 'ad' | 'emergency';

export interface Notice {
  id: ID;
  title: string;
  body: string;
  category: NoticeCategory;
  postedAt: ISODate;
  isAd: boolean;
  unread: boolean;
  saved: boolean;
}

export interface ForumPost {
  id: ID;
  authorName: string;
  authorEmoji: string; // avatar glyph in mocks
  postedAt: ISODate;
  body: string;
  likes: number;
  comments: number;
  views: number;
  liked: boolean;
}

export type AmenityStatus = 'open' | 'closed' | 'maintenance';

export interface Amenity {
  id: ID;
  name: string;
  emoji: string;
  location: string;
  openHours: string;
  maxUsers: number;
  paid: boolean;
  status: AmenityStatus;
}

export interface AmenityClass {
  id: ID;
  name: string;
  emoji: string;
  location: string;
  instructors: number;
  schedule: string;
}

export interface Booking {
  id: ID;
  amenityName: string;
  slot: string;
  date: ISODate;
  status: 'confirmed' | 'pending' | 'rejected';
}

export type DirectoryKind =
  | 'resident'
  | 'service'
  | 'committee'
  | 'emergency'
  | 'guard';

export interface DirectoryContact {
  id: ID;
  name: string;
  role: string;
  phone: string;
  kind: DirectoryKind;
  emoji: string;
}

export interface SocietyContact {
  id: ID;
  name: string;
  role: string;
  phone: string;
  group: 'emergency' | 'security' | 'housekeeping';
}

/** A to-do / onboarding nudge shown on home + society landing. */
export interface TodoItem {
  id: ID;
  title: string;
  subtitle: string;
  status: 'pending' | 'done';
  action: string;
}
