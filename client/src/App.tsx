import { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';
import type { MouseEvent } from 'react';
import { ApiError, getSessionKey, getSetupStatus, getToken, me, setToken, subscribeToToken } from './api';
import type { SetupStatus, UserProfile } from './api';
import LandingPage from './components/LandingPage';
import LoginPage from './components/LoginPage';
import SetupWizard from './components/SetupWizard';
import { ToastProvider } from './components/Toast';
import { Brand, Skeleton } from './components/Ui';
import { errorMessage } from './lib/formatters';

type SetupState =
  | { phase: 'checking' }
  | { phase: 'needed'; status: SetupStatus }
  | { phase: 'ready'; deployMode?: SetupStatus['deployMode']; icpNumber?: string };

const Workspace = lazy(() => import('./components/Workspace'));

function isBackdropHit(event: MouseEvent<HTMLDialogElement>) {
  if (event.target !== event.currentTarget) return false;
  const { left, right, top, bottom } = event.currentTarget.getBoundingClientRect();
  const { clientX, clientY } = event;
  return clientX < left || clientX >= right || clientY < top || clientY >= bottom;
}

function LoginDialog({ notice, onClearNotice, onClose }: {
  notice: string;
  onClearNotice: () => void;
  onClose: () => void;
}) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const pressedBackdrop = useRef(false);

  useLayoutEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    dialog.showModal();
    dialog.querySelector<HTMLInputElement>('input[autocomplete="username"]')?.focus({ preventScroll: true });
    return () => { if (dialog.open) dialog.close(); };
  }, []);

  return <dialog ref={dialogRef} className="login-dialog glass" aria-label="登录"
    onMouseDown={(event) => { pressedBackdrop.current = isBackdropHit(event); }}
    onClick={(event) => {
      const wasPressedOnBackdrop = pressedBackdrop.current;
      pressedBackdrop.current = false;
      if (wasPressedOnBackdrop && isBackdropHit(event)) onClose();
    }}
    onCancel={(event) => { event.preventDefault(); onClose(); }}>
    <LoginPage dialog notice={notice} onClearNotice={onClearNotice} />
  </dialog>;
}

function SignedOut({ deployMode, icpNumber, notice, onClearNotice }: {
  deployMode?: SetupStatus['deployMode'];
  icpNumber?: string;
  notice: string;
  onClearNotice: () => void;
}) {
  const [loginOpen, setLoginOpen] = useState(Boolean(notice));
  const loginTrigger = useRef<HTMLButtonElement | null>(null);
  const open = loginOpen || Boolean(notice);

  // 账户被停用等场景会带着通知进入，此时也要按用户主动打开处理，
  // 否则提交时清掉通知会把整个弹窗连同输入内容一起卸载。
  useEffect(() => {
    if (notice) setLoginOpen(true);
  }, [notice]);

  // 弹窗卸载、站点从 inert 恢复之后再还焦点，否则焦点会被浏览器回落为 body。
  useEffect(() => {
    if (open) return;
    const timer = window.setTimeout(() => {
      const trigger = loginTrigger.current;
      if (trigger?.isConnected) trigger.focus({ preventScroll: true });
    }, 0);
    return () => window.clearTimeout(timer);
  }, [open]);

  function openLogin(trigger: HTMLButtonElement | null) {
    loginTrigger.current = trigger;
    setLoginOpen(true);
  }
  function closeLogin() {
    setLoginOpen(false);
    onClearNotice();
  }

  return <>
    <LandingPage onLogin={openLogin} onEnter={openLogin} deployMode={deployMode} icpNumber={icpNumber} />
    {open && <LoginDialog notice={notice} onClearNotice={onClearNotice} onClose={closeLogin} />}
  </>;
}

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
  const [setupState, setSetupState] = useState<SetupState>({ phase: 'checking' });
  const [authNotice, setAuthNotice] = useState('');

  useEffect(() => {
    if (setupState.phase !== 'checking') return;
    const controller = new AbortController();
    void getSetupStatus(controller.signal).then((status) => {
      if (controller.signal.aborted) return;
      if (status?.initialized === false) {
        setSetupState({ phase: 'needed', status });
      } else {
        setSetupState({ phase: 'ready', deployMode: status?.deployMode, icpNumber: status?.icpNumber });
      }
    }).catch(() => {
      if (!controller.signal.aborted) setSetupState({ phase: 'ready' });
    });
    return () => controller.abort();
  }, [setupState.phase]);

  const handleAccountDisabled = useCallback((message: string) => {
    setAuthNotice(message);
    setToken(null);
  }, []);

  if (setupState.phase === 'checking') {
    return <ToastProvider key="setup-checking">
      <main className="session-state">
        <Brand />
        <div className="panel">
          <p role="status">正在检查系统状态…</p>
        </div>
      </main>
    </ToastProvider>;
  }

  if (setupState.phase === 'needed') {
    return <ToastProvider key="setup-wizard">
      <SetupWizard
        initialStatus={setupState.status}
        onCompleted={({ config }) => {
          setAuthNotice('');
          setSetupState({ phase: 'ready', deployMode: config.deployMode, icpNumber: setupState.status.icpNumber });
        }}
        onAlreadyInitialized={() => setSetupState({ phase: 'checking' })}
      />
    </ToastProvider>;
  }

  return <ToastProvider key={getSessionKey()}>
    {token
      ? <Session token={token} onAccountDisabled={handleAccountDisabled} />
      : <SignedOut deployMode={setupState.deployMode} icpNumber={setupState.icpNumber} notice={authNotice}
          onClearNotice={() => setAuthNotice('')} />}
  </ToastProvider>;
}
