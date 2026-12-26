import type { ID, ISODate } from './common';

/** M2 Governance / e-AGM + M5 Privacy (lightly modelled for phase-3 stubs). */

export type AgmStatus = 'scheduled' | 'quorum_pending' | 'in_progress' | 'closed';

export interface Agm {
  id: ID;
  title: string;
  scheduledAt: ISODate;
  status: AgmStatus;
  quorumPercent: number; // live attendance toward quorum
  resolutionCount: number;
}

export type VoteChoice = 'for' | 'against' | 'abstain';

export interface Resolution {
  id: ID;
  agmId: ID;
  title: string;
  description: string;
  closesAt: ISODate;
  myVote?: VoteChoice; // undefined = not yet cast
  tally?: { for: number; against: number; abstain: number };
}

/** M5 Privacy — consents + directory masking + 30-day visitor-data purge. */
export interface Consent {
  id: ID;
  label: string;
  description: string;
  granted: boolean;
  required: boolean;
}

export interface PurgeStatus {
  visitorDataRetentionDays: number; // 30 per M5
  nextPurgeAt: ISODate;
  recordsPendingPurge: number;
  adsDisabled: true; // brand promise: always true
  trackersDisabled: true;
}
