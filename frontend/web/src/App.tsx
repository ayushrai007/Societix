import { createBrowserRouter, RouterProvider } from 'react-router-dom';
import { AppLayout } from '@/AppLayout';
import { OverviewPage } from '@/pages/OverviewPage';
import { ResidentsPage } from '@/pages/ResidentsPage';
import { VisitorsPage } from '@/pages/VisitorsPage';
import { StaffPage } from '@/pages/StaffPage';
import { AccountingPage } from '@/pages/AccountingPage';
import { ComplaintsPage } from '@/pages/ComplaintsPage';
import { NoticesPage } from '@/pages/NoticesPage';
import { AmenitiesPage } from '@/pages/AmenitiesPage';
import { GovernancePage } from '@/pages/GovernancePage';
import { PrivacyPage } from '@/pages/PrivacyPage';
import { SettingsPage } from '@/pages/SettingsPage';

const router = createBrowserRouter([
  {
    path: '/',
    element: <AppLayout />,
    children: [
      { index: true, element: <OverviewPage /> },
      { path: 'residents', element: <ResidentsPage /> },
      { path: 'visitors', element: <VisitorsPage /> },
      { path: 'staff', element: <StaffPage /> },
      { path: 'accounting', element: <AccountingPage /> },
      { path: 'complaints', element: <ComplaintsPage /> },
      { path: 'notices', element: <NoticesPage /> },
      { path: 'amenities', element: <AmenitiesPage /> },
      { path: 'governance', element: <GovernancePage /> },
      { path: 'privacy', element: <PrivacyPage /> },
      { path: 'settings', element: <SettingsPage /> },
    ],
  },
]);

export function App() {
  return <RouterProvider router={router} />;
}
