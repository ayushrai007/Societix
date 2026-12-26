import { useQuery, useMutation } from '@tanstack/react-query';
import { treasury, gate, community, governance, privacy, CreateInviteInput } from '@/services';
import { queryClient } from '@/lib/query';
import type { VoteChoice } from '@/data/types';

/** Thin typed wrappers over TanStack Query so screens stay declarative. */

export const useResident = () => useQuery({ queryKey: ['me'], queryFn: treasury.getResident });
export const useSociety = () => useQuery({ queryKey: ['society'], queryFn: treasury.getSociety });
export const useDues = () => useQuery({ queryKey: ['dues'], queryFn: treasury.getDues });
export const useLedger = () => useQuery({ queryKey: ['ledger'], queryFn: treasury.getLedger });
export const useTransactions = () =>
  useQuery({ queryKey: ['transactions'], queryFn: treasury.getTransactions });
export const useBills = () => useQuery({ queryKey: ['bills'], queryFn: treasury.getBills });

export const useFrequentVisitors = () =>
  useQuery({ queryKey: ['frequentVisitors'], queryFn: gate.getFrequentVisitors });
export const useGatePasses = () =>
  useQuery({ queryKey: ['gatePasses'], queryFn: gate.getGatePasses });
export const useCreateInvite = () =>
  useMutation({ mutationFn: (input: CreateInviteInput) => gate.createInvite(input) });

export const useNotices = () => useQuery({ queryKey: ['notices'], queryFn: community.getNotices });
export const useForumPosts = () =>
  useQuery({ queryKey: ['forum'], queryFn: community.getForumPosts });
export const useAmenities = () =>
  useQuery({ queryKey: ['amenities'], queryFn: community.getAmenities });
export const useAmenityClasses = () =>
  useQuery({ queryKey: ['amenityClasses'], queryFn: community.getAmenityClasses });
export const useBookings = () =>
  useQuery({ queryKey: ['bookings'], queryFn: community.getBookings });
export const useDirectory = () =>
  useQuery({ queryKey: ['directory'], queryFn: community.getDirectory });
export const useSocietyContacts = () =>
  useQuery({ queryKey: ['societyContacts'], queryFn: community.getSocietyContacts });
export const useTodos = () => useQuery({ queryKey: ['todos'], queryFn: community.getTodos });

export const useAgms = () => useQuery({ queryKey: ['agms'], queryFn: governance.getAgms });
export const useResolutions = (agmId: string) =>
  useQuery({ queryKey: ['resolutions', agmId], queryFn: () => governance.getResolutions(agmId) });
export const useCastVote = (agmId: string) =>
  useMutation({
    mutationFn: ({ resolutionId, choice }: { resolutionId: string; choice: VoteChoice }) =>
      governance.castVote(resolutionId, choice),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ['resolutions', agmId] }),
  });

export const useConsents = () => useQuery({ queryKey: ['consents'], queryFn: privacy.getConsents });
export const usePurgeStatus = () =>
  useQuery({ queryKey: ['purgeStatus'], queryFn: privacy.getPurgeStatus });
export const useSetConsent = () =>
  useMutation({
    mutationFn: ({ id, granted }: { id: string; granted: boolean }) =>
      privacy.setConsent(id, granted),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ['consents'] }),
  });
