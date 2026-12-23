import { request } from './http/client';
import { idempotencyKey } from './idempotency';
import * as fx from '@/data/fixtures';
import type {
  FrequentVisitor,
  GatePass,
  Invite,
  InviteDuration,
  VisitorCategory,
} from '@/data/types';

/** M4 Gate — pre-approve invites, gate passes. */

export interface CreateInviteInput {
  guestName: string;
  category: VisitorCategory;
  duration: InviteDuration;
  visitDate: string;
  isPrivate: boolean;
}

function sixDigitCode() {
  return String(Math.floor(100000 + Math.random() * 900000));
}

export const gate = {
  getFrequentVisitors: () =>
    request<FrequentVisitor[]>('/gate/visits?frequent=true', () => fx.frequentVisitors),

  getGatePasses: () => request<GatePass[]>('/gate/passes', () => fx.gatePasses),

  createInvite: (input: CreateInviteInput) =>
    request<Invite>(
      '/gate/passes',
      () => {
        const code = sixDigitCode();
        return {
          id: 'inv_' + Date.now().toString(36),
          token: 'societix:invite:' + code,
          code,
          guestName: input.guestName || 'Guest',
          category: input.category,
          duration: input.duration,
          visitDate: input.visitDate,
          flatCode: fx.resident.flats[0].code,
          societyName: fx.society.name,
          city: fx.society.city,
          isPrivate: input.isPrivate,
          createdBy: fx.resident.name,
        };
      },
      {
        method: 'POST',
        body: input,
        headers: { 'Idempotency-Key': idempotencyKey() },
      },
    ),
};
