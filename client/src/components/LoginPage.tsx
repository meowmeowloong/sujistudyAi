import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { BookOpen } from 'lucide-react';
import { getAuthConfig, login, register, sendRegistrationCode } from '../api';
import type { AuthConfig } from '../api';
import { errorMessage } from '../lib/formatters';
import ThemeToggle from './ThemeToggle';
import { Brand } from './Ui';

const resendWaitSeconds = 60;

export default function LoginPage({ notice = '', onClearNotice, dialog = false }: {
  notice?: string;
  onClearNotice?: () => void;
  /** Embed the account form inside a <dialog> instead of a standalone page. */
  dialog?: boolean;
}) {
  const [config, setConfig] = useState<AuthConfig | null>(null);
  const [registering, setRegistering] = useState(false);
  const [registeredIdentifier, setRegisteredIdentifier] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [sendingCode, setSendingCode] = useState(false);
  const [codeNotice, setCodeNotice] = useState('');
  const [resendAt, setResendAt] = useState(0);
  const [secondsLeft, setSecondsLeft] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    void getAuthConfig(controller.signal).then((result) => {
      if (!controller.signal.aborted) setConfig(result);
    }).catch(() => {
      // Keep login available if the registration settings are unavailable.
    });
    return () => controller.abort();
  }, []);

  useEffect(() => {
    if (!resendAt) return;
    const timer = window.setInterval(() => {
      const remaining = Math.max(0, Math.ceil((resendAt - Date.now()) / 1000));
      setSecondsLeft(remaining);
      if (remaining === 0) window.clearInterval(timer);
    }, 1000);
    return () => window.clearInterval(timer);
  }, [resendAt]);

  const canRegister = config?.accountManagementEnabled && config.registrationMode !== 'off';
  const emailRegistration = registering && config?.registrationMode === 'jlu-email';
  const requiresCode = registering && config?.emailVerifyEnabled === true;
  const mode = registering ? 'register' : 'login';
  const identifierName = emailRegistration ? 'email' : 'username';
  const identifierId = `${mode}-${identifierName}`;
  const passwordId = `${mode}-password`;
  const emailId = `${mode}-email`;
  const verificationCodeId = `${mode}-verification-code`;
  const loginLabel = '账户';
  const registrationLabel = emailRegistration ? '邮箱' : '用户名';
  const emailDomain = config?.allowedEmailDomains[0];
  const emailPlaceholder = emailDomain ? `name@${emailDomain}` : undefined;
  const identifierPlaceholder = registering
    ? (emailRegistration ? emailPlaceholder : undefined)
    : '邮箱或用户名';
  const allowedDomains = (emailRegistration || requiresCode)
    && config?.allowedEmailDomains.map((domain) => `@${domain}`).join('、');
  const submitLabel = registering ? '注册' : '登录';

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || sendingCode) return;
    const fields = new FormData(event.currentTarget);
    const identifier = String(fields.get(identifierName) ?? '').trim();
    const password = String(fields.get('password') ?? '');
    setBusy(true);
    setError('');
    onClearNotice?.();
    try {
      if (registering) {
        const email = String(fields.get('email') ?? '').trim();
        const account = emailRegistration ? { email } : { username: identifier, ...(requiresCode ? { email } : {}) };
        await register({
          ...account,
          password,
          ...(requiresCode ? { verificationCode: String(fields.get('verificationCode') ?? '').trim() } : {}),
        });
        setRegisteredIdentifier(identifier);
        setCodeNotice('');
        setRegistering(false);
      } else {
        await login(identifier, password);
      }
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setBusy(false);
    }
  }

  async function sendCode(form: HTMLFormElement | null) {
    if (!requiresCode || busy || sendingCode || secondsLeft > 0) return;
    const emailField = form?.elements.namedItem('email');
    if (!(emailField instanceof HTMLInputElement) || !emailField.reportValidity()) return;
    setSendingCode(true);
    setCodeNotice('');
    setError('');
    onClearNotice?.();
    try {
      await sendRegistrationCode(emailField.value.trim());
      setSecondsLeft(resendWaitSeconds);
      setResendAt(Date.now() + resendWaitSeconds * 1000);
      setCodeNotice('验证码已发送，请查收邮件。');
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setSendingCode(false);
    }
  }

  const card = (
    <section className="sign-in-card" aria-labelledby="sign-in-title">
        <h2 id="sign-in-title">{registering ? '注册账户' : '登录'}</h2>
        {registeredIdentifier && <p role="status">注册成功，请登录。</p>}
        <form key={mode} className="account-form" method="post" onSubmit={submit}>
          <label htmlFor={identifierId}>{registering ? registrationLabel : loginLabel}</label>
          <input id={identifierId} name={identifierName} type={emailRegistration ? 'email' : 'text'}
            placeholder={identifierPlaceholder}
            defaultValue={registering ? undefined : registeredIdentifier}
            autoComplete={emailRegistration ? 'email' : 'username'} autoCapitalize="none"
            autoCorrect="off" spellCheck={false} enterKeyHint="next" required
            readOnly={emailRegistration && sendingCode}
            aria-describedby={emailRegistration && allowedDomains ? 'registration-domains' : undefined}
            onChange={emailRegistration ? () => setCodeNotice('') : undefined} />
          {requiresCode && !emailRegistration && <>
            <label htmlFor={emailId}>邮箱</label>
            <input id={emailId} name="email" type="email" autoComplete="email" placeholder={emailPlaceholder}
              required readOnly={sendingCode} aria-describedby={allowedDomains ? 'registration-domains' : undefined}
              onChange={() => setCodeNotice('')} />
          </>}
          {allowedDomains && <p id="registration-domains" className="muted">请使用 {allowedDomains} 邮箱。</p>}
          <label htmlFor={passwordId}>密码</label>
          <input id={passwordId} name="password" type="password"
            autoComplete={registering ? 'new-password' : 'current-password'}
            enterKeyHint={requiresCode ? 'next' : 'go'} required />
          {requiresCode && <>
            <label htmlFor={verificationCodeId}>邮箱验证码</label>
            <div className="account-code-field">
              <input id={verificationCodeId} name="verificationCode" inputMode="numeric" pattern="[0-9]{6}"
                maxLength={6} autoComplete="one-time-code" required />
              <button type="button" disabled={busy || sendingCode || secondsLeft > 0}
                onClick={(event) => void sendCode(event.currentTarget.form)}>
                {sendingCode ? '正在发送…' : secondsLeft > 0 ? `${secondsLeft} 秒后重发` : '发送验证码'}
              </button>
            </div>
            {codeNotice && <p className="muted" role="status">{codeNotice}</p>}
          </>}
          {(error || notice) && <p className="error" role="alert">{error || notice}</p>}
          <button type="submit" className="primary" disabled={busy || sendingCode}>
            {busy ? `正在${submitLabel}…` : submitLabel}
          </button>
        </form>
        {canRegister && <button type="button" disabled={busy || sendingCode} onClick={() => {
          setRegisteredIdentifier('');
          setCodeNotice('');
          setError('');
          onClearNotice?.();
          setRegistering(!registering);
        }}>{registering ? '返回登录' : '注册账户'}</button>}
      </section>
  );

  if (dialog) return card;

  return <main className="sign-in">
    <header className="sign-in-header"><Brand /><ThemeToggle /></header>
    <div className="sign-in-layout">
      <section className="sign-in-intro" aria-labelledby="welcome-title">
        <div className="sign-in-book"><BookOpen size={34} strokeWidth={1.5} aria-hidden="true" /></div>
        <div>
          <h1 id="welcome-title">把课程材料整理成复习笔记</h1>
          <p>上传视频、讲义与笔记、课件等材料，按出处回看考点，用模拟卷自测。</p>
        </div>
      </section>
      {card}
    </div>
  </main>;
}
