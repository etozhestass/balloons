import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import i18n from './i18n/config';
import Inflation from './pages/Inflation';
import Login from './pages/Login';

const TOKEN_KEY = 'counter.token';

interface Info {
  login: string | null
  language: 'RU' | 'EN'
}

export default function App() {
  const { t } = useTranslation();
  const [token, setToken] = useState(() => localStorage.getItem(TOKEN_KEY));
  const [info, setInfo] = useState<Info>();
  const [reconnecting, setReconnecting] = useState(false);

  function login(token: string) {
    localStorage.setItem(TOKEN_KEY, token);
    setInfo(undefined);
    setToken(token);
  }

  const logout = useCallback(() => {
    localStorage.removeItem(TOKEN_KEY);
    setToken(null);
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    let retry: number | undefined;

    async function load() {
      try {
        const response = await fetch('/api/info', {
          headers: token ? { Authorization: `Bearer ${token}` } : undefined,
          cache: 'no-store',
          signal: AbortSignal.any([controller.signal, AbortSignal.timeout(10000)]),
        });
        if (controller.signal.aborted) return;
        if (token && (response.status === 401 || response.status === 403)) {
          logout();
          return;
        }
        if (!response.ok) throw Error();
        const data = await response.json() as Info;
        if (controller.signal.aborted) return;
        document.documentElement.lang = data.language.toLowerCase();
        if (i18n.language !== document.documentElement.lang) void i18n.changeLanguage(document.documentElement.lang);
        setInfo(data);
        setReconnecting(false);
        if (token && !data.login) logout();
      } catch {
        if (controller.signal.aborted) return;
        setReconnecting(true);
        retry = window.setTimeout(() => void load(), 2500);
      }
    }

    void load();
    return () => {
      controller.abort();
      window.clearTimeout(retry);
    };
  }, [token, logout]);

  if (!info) return <p role="status">{t(reconnecting ? 'auth.errors.connecting' : 'common.loading')}</p>;
  if (!token || !info.login) return <Login onLogin={login} />;

  return (
    <>
      <header className="account">
        <strong>Balloon Counter</strong>
        <span>{info.login}</span>
        <button onClick={logout}>{t('auth.logout')}</button>
      </header>
      <Inflation key={token} token={token} onSessionExpired={logout} />
    </>
  );
}
