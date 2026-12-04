import { lazy, Suspense, useCallback, useEffect, useState, useSyncExternalStore } from 'react';
import { ApiError, getSessionKey, getSetupStatus, getToken, me, setToken, subscribeToToken } from './api';
import type { SetupStatus, UserProfile } from './api';
import LoginPage from './components/LoginPage';
import SetupWizard from './components/SetupWizard';
import { ToastProvider } from './components/Toast';
import { Brand, Skeleton } from './components/Ui';
import { errorMessage } from './lib/formatters';

const Workspace = lazy(() => import('./components/Workspace'));

function Session({
  token,
  onAccountDisabled,
}: {
  token: string;
  onAccountDisabled: (message: string) => void;
}) {
  const [profile, setProfile] = useState<UserProfile | null>(null);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    void me(controller.signal).then((result) => {
      if (!controller.signal.aborted && token === getToken()) setProfile(result);
    }).catch((cause: unknown) => {
      if (controller.signal.aborted || token !== getToken()) return;
      if (cause instanceof ApiError && cause.status === 403 && cause.code === 'ACCOUNT_DISABLED') {
        onAccountDisabled(errorMessage(cause));
        return;
      }
      setError(errorMessage(cause));
    });
    return () => controller.abort();
  }, [attempt, onAccountDisabled, token]);

  if (profile) return <Suspense fallback={<main className="session-state">
    <Brand /><Skeleton label="正在加载工作区…" />
  </main>}>
    <Workspace profile={profile} token={token} />
  </Suspense>;

  return <main className="session-state">
    <Brand />
    <div className="panel">
      {error ? <>
        <p className="error" role="alert">{error}</p>
        <div className="account-actions">
          <button type="button" onClick={() => { setError(''); setAttempt((value) => value + 1); }}>重试</button>
          <button type="button" onClick={() => setToken(null)}>退出登录</button>
        </div>
      </> : <p role="status">正在验证登录…</p>}
    </div>
  </main>;
}

export default function App() {
  const token = useSyncExternalStore(subscribeToToken, getToken);
  const [setupState, setSetupState] = useState<'checking' | 'needed' | 'ready'>('checking');
  const [setupStatus, setSetupStatus] = useState<SetupStatus | null>(null);
  const [authNotice, setAuthNotice] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    void getSetupStatus(controller.signal).then((status) => {
      if (controller.signal.aborted) return;
      if (status && status.initialized === false) {
        setSetupStatus(status);
        setSetupState('needed');
      } else {
        setSetupState('ready');
      }
    }).catch(() => {
      if (!controller.signal.aborted) setSetupState('ready');
    });
    return () => controller.abort();
  }, []);

  const handleAccountDisabled = useCallback((message: string) => {
    setAuthNotice(message);
    setToken(null);
  }, []);

  if (setupState === 'checking') {
    return <ToastProvider key="setup-checking">
      <main className="session-state">
        <Brand />
        <div className="panel">
          <p role="status">正在检查系统状态…</p>
        </div>
      </main>
    </ToastProvider>;
  }

  if (setupState === 'needed') {
    return <ToastProvider key="setup-wizard">
      <SetupWizard
        initialStatus={setupStatus}
        onCompleted={() => {
          setAuthNotice('');
          setSetupState('ready');
        }}
        onAlreadyInitialized={() => setSetupState('ready')}
      />
    </ToastProvider>;
  }

  return <ToastProvider key={getSessionKey()}>
    {token
      ? <Session token={token} onAccountDisabled={handleAccountDisabled} />
      : <LoginPage notice={authNotice} onClearNotice={() => setAuthNotice('')} />}
  </ToastProvider>;
}
