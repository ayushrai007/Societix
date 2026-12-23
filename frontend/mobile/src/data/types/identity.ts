import type { ID, ISODate, Paise } from './common';

/** Resident / Flat / society identity (M1 Treasury + shared). */

export interface Society {
  id: ID;
  name: string;
  city: string;
}

export interface Flat {
  id: ID;
  code: string; // e.g. "T-2-610"
  block: string; // e.g. "T-2"
  societyId: ID;
  societyName: string;
  passcode: string;
}

export type RelationType = 'owner' | 'tenant';

export interface Resident {
  id: ID;
  name: string;
  phone: string;
  relation: RelationType;
  rewards: number;
  profileCompletion: number; // 0..100
  flats: Flat[];
  familyMembers: FamilyMember[];
  dailyHelps: DailyHelp[];
  vehicles: Vehicle[];
  pets: Pet[];
}

export interface FamilyMember {
  id: ID;
  name: string;
  relation: string;
}

export interface DailyHelp {
  id: ID;
  name: string;
  role: string; // "Maid", "Cook", ...
}

export interface Vehicle {
  id: ID;
  type: 'car' | 'bike';
  number: string;
}

export interface Pet {
  id: ID;
  type: string;
  name: string;
}
