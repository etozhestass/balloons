import { useCallback } from 'react';
import { Navigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import Station from '@counter/pages/Inflation';
import { InfoHolder } from '../types';
import { GlobalError } from '../components/GlobalError';

export default function Inflation({ infoHolder }: { infoHolder: InfoHolder }) {
  const { t } = useTranslation();
  const { info, token, fetchInfo } = infoHolder;
  const refreshAccess = useCallback(() => void fetchInfo(), [fetchInfo]);
  if (!token || !info.login) return <Navigate to="/login" replace state={{ returnTo: '/inflation' }} />;
  if (!info.canInflate) return <GlobalError title={t('errors.noAccess')} message={t('errors.contactAdmin')} />;
  return <Station key={token} token={token} onSessionExpired={refreshAccess} />;
}
