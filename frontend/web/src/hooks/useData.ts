import { useQuery, useMutation } from '@tanstack/react-query';
import { api } from '@/services/api';
import { queryClient } from '@/lib/query';

export const useWorkspace = () => useQuery({ queryKey: ['workspace'], queryFn: api.getWorkspace });
export const useAdminUser = () => useQuery({ queryKey: ['adminUser'], queryFn: api.getAdminUser });

export const useOverviewStats = () => useQuery({ queryKey: ['overviewStats'], queryFn: api.getOverviewStats });
export const usePendingActions = () => useQuery({ queryKey: ['pendingActions'], queryFn: api.getPendingActions });
export const useCollection = () => useQuery({ queryKey: ['collection'], queryFn: api.getCollection });

export const useResidents = () => useQuery({ queryKey: ['residents'], queryFn: api.getResidents });
export const useVisitors = () => useQuery({ queryKey: ['visitors'], queryFn: api.getVisitors });
export const useStaff = () => useQuery({ queryKey: ['staff'], queryFn: api.getStaff });

export const useInvoices = () => useQuery({ queryKey: ['invoices'], queryFn: api.getInvoices });
export const usePayouts = () => useQuery({ queryKey: ['payouts'], queryFn: api.getPayouts });
export const useLedgerAccounts = () => useQuery({ queryKey: ['ledgerAccounts'], queryFn: api.getLedgerAccounts });
export const useApprovePayout = () =>
  useMutation({
    mutationFn: (id: string) => api.approvePayout(id),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ['payouts'] }),
  });

export const useComplaints = () => useQuery({ queryKey: ['complaints'], queryFn: api.getComplaints });
export const useNotices = () => useQuery({ queryKey: ['notices'], queryFn: api.getNotices });
export const useAmenities = () => useQuery({ queryKey: ['amenities'], queryFn: api.getAmenities });
