import { request } from './http/client';
import { idempotencyKey } from './idempotency';
import * as fx from '@/data/fixtures';
import type { Agm, Resolution, Consent, PurgeStatus, VoteChoice } from '@/data/types';

/** M2 Governance / e-AGM + M5 Privacy (phase-3 stubs). */

export const governance = {
  getAgms: () => request<Agm[]>('/agms', () => fx.agms),

  getResolutions: (agmId: string) =>
    request<Resolution[]>(
      `/agms/${agmId}/resolutions`,
      () => fx.resolutions.filter((r) => r.agmId === agmId),
    ),

  castVote: (resolutionId: string, choice: VoteChoice) =>
    request<Resolution>(
      `/resolutions/${resolutionId}/votes`,
      () => {
        const base = fx.resolutions.find((r) => r.id === resolutionId)!;
        return { ...base, myVote: choice };
      },
      {
        method: 'POST',
        body: { choice },
        headers: { 'Idempotency-Key': idempotencyKey() },
      },
    ),
};

export const privacy = {
  getConsents: () => request<Consent[]>('/consents', () => fx.consents),

  setConsent: (id: string, granted: boolean) =>
    request<Consent>(
      `/consents/${id}`,
      () => {
        const base = fx.consents.find((c) => c.id === id)!;
        return { ...base, granted };
      },
      { method: 'PATCH', body: { granted } },
    ),

  getPurgeStatus: () => request<PurgeStatus>('/privacy/purge-status', () => fx.purgeStatus),
};
