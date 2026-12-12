import { FormEvent, useState } from 'react';
import { useTranslation } from 'react-i18next';

export default function Login({ onLogin }: { onLogin: (token: string) => void }) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    const form = new FormData(event.currentTarget);
    setBusy(true);
    setError('');
    try {
      const response = await fetch('/api/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ login: form.get('login'), password: form.get('password') }),
        signal: AbortSignal.timeout(10000),
      });
      if (response.status === 401 || response.status === 403) {
        setError(t('auth.errors.invalidCredentials'));
        return;
      }
      if (!response.ok) throw Error();
      const { token } = await response.json() as { token: string };
      onLogin(token);
    } catch {
      setError(t('auth.errors.loginFailed'));
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="login">
      <strong>Balloon Counter</strong>
      <h1>{t('auth.login')}</h1>
      <form onSubmit={event => void submit(event)}>
        <label>
          {t('auth.username')}
          <input name="login" autoComplete="username" autoCapitalize="none" autoCorrect="off" required disabled={busy} />
        </label>
        <label>
          {t('auth.password')}
          <input name="password" type="password" autoComplete="current-password" required disabled={busy} />
        </label>
        {error && <div role="alert">{error}</div>}
        <button type="submit" disabled={busy}>{t(busy ? 'common.loading' : 'auth.loginButton')}</button>
      </form>
    </main>
  );
}
