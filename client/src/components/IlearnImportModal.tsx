import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { FormEvent, KeyboardEvent, MouseEvent } from 'react';
import QRCode from 'qrcode';
import { GlassSelect } from './GlassSelect';
import { GraduationCap, LogOut, QrCode, RefreshCw, Search, ShieldCheck, Video, X } from 'lucide-react';
import {
  fetchIlearnCaptchaBlob,
  getIlearnImportJob,
  getIlearnSession,
  isIlearnSessionExpired,
  listIlearnCourseRecords,
  listIlearnCourses,
  listIlearnTerms,
  loginIlearn,
  logoutIlearn,
  pollIlearnQrLogin,
  requestIlearnWechatCode,
  startIlearnImport,
  startIlearnQrLogin,
  verifyIlearnLogin,
} from '../api';
import type {
  IlearnCourse,
  IlearnImportJobStatus,
  IlearnImportJobView,
  IlearnPerspective,
  IlearnRecord,
  IlearnSessionView,
  IlearnTerm,
  Material,
} from '../api';
import { errorMessage } from '../lib/formatters';
import { useToast } from './Toast';
import { Skeleton } from './Ui';

const EMPTY_SESSION: IlearnSessionView = {
  connected: false,
  studentName: null,
  studentNo: null,
  schoolName: null,
  updatedAt: null,
};

type Step = 'login' | 'wechat' | 'browse';
type LoginMode = 'qr' | 'password';
type QrState = 'loading' | 'ready' | 'expired' | 'failed';

type ImportProgress = {
  current: number;
  total: number;
  title: string;
  job: IlearnImportJobView | null;
};

type ImportSummary = {
  succeeded: number;
  subtitleCount: number;
  failures: { title: string; reason: string }[];
};

/** 导入任务轮询间隔取 900 毫秒，兼顾进度刷新频率与服务端压力。 */
const IMPORT_POLL_INTERVAL_MS = 900;
/** 扫码登录轮询间隔取 3000 毫秒，匹配统一身份认证状态检查频率。 */
const QR_POLL_INTERVAL_MS = 3000;

const IMPORT_STAGE_LABELS: Record<IlearnImportJobStatus, string> = {
  QUEUED: '排队中',
  DOWNLOADING: '正在下载录播视频',
  FINALIZING: '正在创建材料并加入处理队列',
  DONE: '导入完成',
  FAILED: '导入失败',
};

function isTerminalImportStatus(status: IlearnImportJobStatus) {
  return status === 'DONE' || status === 'FAILED';
}

function formatBytes(bytes: number) {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 MB';
  const megabytes = bytes / (1024 * 1024);
  if (megabytes < 1024) return `${megabytes >= 100 ? Math.round(megabytes) : megabytes.toFixed(1)} MB`;
  const gigabytes = megabytes / 1024;
  return `${gigabytes >= 100 ? Math.round(gigabytes) : gigabytes.toFixed(2)} GB`;
}

function formatSpeed(bytesPerSecond: number) {
  if (!Number.isFinite(bytesPerSecond) || bytesPerSecond <= 0) return '';
  const megabytes = bytesPerSecond / (1024 * 1024);
  if (megabytes >= 1) return `${megabytes.toFixed(1)} MB/s`;
  return `${Math.max(1, Math.round(bytesPerSecond / 1024))} KB/s`;
}

function importPercent(job: IlearnImportJobView) {
  if (!Number.isFinite(job.bytesTotal) || job.bytesTotal <= 0) return null;
  const done = Math.max(0, Math.min(job.bytesTotal, job.bytesDone));
  return Math.min(100, Math.floor((done / job.bytesTotal) * 100));
}

/** 轮询等待，卸载或中止时立即以 AbortError 结束，避免残留定时器。 */
function waitForPollTick(signal: AbortSignal, intervalMs = IMPORT_POLL_INTERVAL_MS) {
  return new Promise<void>((resolve, reject) => {
    if (signal.aborted) {
      reject(new DOMException('已取消轮询', 'AbortError'));
      return;
    }
    const timer = window.setTimeout(() => {
      signal.removeEventListener('abort', onAbort);
      resolve();
    }, intervalMs);
    function onAbort() {
      window.clearTimeout(timer);
      reject(new DOMException('已取消轮询', 'AbortError'));
    }
    signal.addEventListener('abort', onAbort, { once: true });
  });
}

function isAbortError(cause: unknown): boolean {
  return (cause instanceof Error || cause instanceof DOMException) && cause.name === 'AbortError';
}

function ImportJobProgress({ job }: { job: IlearnImportJobView }) {
  const percent = importPercent(job);
  const sizeText = job.bytesTotal > 0
    ? `${formatBytes(job.bytesDone)} / ${formatBytes(job.bytesTotal)}`
    : `${formatBytes(job.bytesDone)} 已下载`;
  const speedText = formatSpeed(job.speedBytesPerSec);
  const stageText = job.message?.trim() || IMPORT_STAGE_LABELS[job.status] || '正在导入';
  return <div className="ilearn-import-job">
    <div className="ilearn-import-job-head">
      <span className="ilearn-import-job-stage">{stageText}</span>
      {percent !== null && <span className="ilearn-import-job-percent">{percent}%</span>}
    </div>
    {percent === null
      ? <progress className="ilearn-import-job-bar is-indeterminate" aria-label="当前节下载进度"
        aria-valuetext={stageText} />
      : <progress className="ilearn-import-job-bar" aria-label="当前节下载进度" value={percent} max={100}
        aria-valuenow={percent} aria-valuemin={0} aria-valuemax={100}
        aria-valuetext={`已下载 ${percent}%`} />}
    <p className="muted ilearn-import-job-meta">
      <span>{sizeText}</span>
      {speedText && <span>{speedText}</span>}
    </p>
  </div>;
}

export interface IlearnImportModalProps {
  session: IlearnSessionView | null;
  trigger: HTMLElement;
  onSessionChange: (session: IlearnSessionView) => void;
  onUploaded?: (material: Material) => void;
  onClose: () => void;
}

function isBackdropHit(event: MouseEvent<HTMLDialogElement>) {
  if (event.target !== event.currentTarget) return false;
  const { left, right, top, bottom } = event.currentTarget.getBoundingClientRect();
  const { clientX, clientY } = event;
  return clientX < left || clientX >= right || clientY < top || clientY >= bottom;
}

function formatSessionIdentity(session: IlearnSessionView) {
  const parts = [session.studentName, session.studentNo, session.schoolName].filter(
    (value): value is string => Boolean(value && value.trim()),
  );
  return parts.length > 0 ? parts.join(' · ') : '已连接学在吉大';
}

function formatRecordMeta(record: IlearnRecord) {
  const weekTime = [record.currentWeek, record.timeRange].filter(Boolean).join(' ');
  return [
    record.currentDate,
    weekTime || null,
    record.videoTimes,
    record.teacherName,
    record.roomName,
  ].filter((value): value is string => Boolean(value && value.trim()));
}

export default function IlearnImportModal({
  session: initialSession,
  trigger,
  onSessionChange,
  onUploaded,
  onClose,
}: IlearnImportModalProps) {
  const id = useId();
  const toast = useToast();
  const dialogRef = useRef<HTMLDialogElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const pressedBackdrop = useRef(false);
  const mounted = useRef(true);
  const onSessionChangeRef = useRef(onSessionChange);
  const onUploadedRef = useRef(onUploaded);
  const toastRef = useRef(toast);
  onSessionChangeRef.current = onSessionChange;
  onUploadedRef.current = onUploaded;
  toastRef.current = toast;

  const [session, setSession] = useState<IlearnSessionView>(initialSession ?? EMPTY_SESSION);
  const [checkingSession, setCheckingSession] = useState(initialSession === null);
  const checkingSessionRef = useRef(checkingSession);
  checkingSessionRef.current = checkingSession;
  const [step, setStep] = useState<Step>(initialSession?.connected ? 'browse' : 'login');
  const [loginMode, setLoginMode] = useState<LoginMode>('qr');

  // 扫码登录状态
  const [qrState, setQrState] = useState<QrState>('loading');
  const [qrImageUrl, setQrImageUrl] = useState<string | null>(null);
  const [qrError, setQrError] = useState('');
  const qrController = useRef<AbortController | null>(null);

  // 登录表单状态
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [loggingIn, setLoggingIn] = useState(false);
  const [loginError, setLoginError] = useState('');

  // 微信二次认证状态
  const [wechatPrompt, setWechatPrompt] = useState('');
  const [captchaUrl, setCaptchaUrl] = useState<string | null>(null);
  const [captchaLoading, setCaptchaLoading] = useState(false);
  const [captchaError, setCaptchaError] = useState('');
  const [imageCaptcha, setImageCaptcha] = useState('');
  const [wechatCode, setWechatCode] = useState('');
  const [sendingWechatCode, setSendingWechatCode] = useState(false);
  const [wechatCooldown, setWechatCooldown] = useState(0);
  const [wechatNotice, setWechatNotice] = useState<{ tone: 'info' | 'error'; text: string } | null>(null);
  const [verifying, setVerifying] = useState(false);
  const activeCaptchaUrl = useRef<string | null>(null);
  const captchaController = useRef<AbortController | null>(null);

  // 已登录态：学期、课程、录播与导入状态
  const [loggingOut, setLoggingOut] = useState(false);
  const [terms, setTerms] = useState<IlearnTerm[]>([]);
  const [termsLoading, setTermsLoading] = useState(false);
  const [termsError, setTermsError] = useState('');
  const [termsReloadKey, setTermsReloadKey] = useState(0);
  const [selectedTermId, setSelectedTermId] = useState('');

  const [courses, setCourses] = useState<IlearnCourse[]>([]);
  const [coursesLoading, setCoursesLoading] = useState(false);
  const [coursesError, setCoursesError] = useState('');
  const [coursesReloadKey, setCoursesReloadKey] = useState(0);
  const [courseSearch, setCourseSearch] = useState('');
  const [selectedCourse, setSelectedCourse] = useState<IlearnCourse | null>(null);

  const [records, setRecords] = useState<IlearnRecord[]>([]);
  const [recordsLoading, setRecordsLoading] = useState(false);
  const [recordsError, setRecordsError] = useState('');
  const [recordsReloadKey, setRecordsReloadKey] = useState(0);
  const [recordSearch, setRecordSearch] = useState('');
  const [selectedResourceIds, setSelectedResourceIds] = useState<Set<string>>(() => new Set());

  const [perspective, setPerspective] = useState<IlearnPerspective>('HDMI');
  const [usePlatformSubtitle, setUsePlatformSubtitle] = useState(true);
  const [importing, setImporting] = useState(false);
  const [importProgress, setImportProgress] = useState<ImportProgress | null>(null);
  const [importSummary, setImportSummary] = useState<ImportSummary | null>(null);
  const importController = useRef<AbortController | null>(null);

  const cancelImportPolling = useCallback(() => {
    importController.current?.abort();
    importController.current = null;
  }, []);

  const cancelQrPolling = useCallback(() => {
    qrController.current?.abort();
    qrController.current = null;
  }, []);

  const revokeCaptchaUrl = useCallback(() => {
    if (activeCaptchaUrl.current) {
      URL.revokeObjectURL(activeCaptchaUrl.current);
      activeCaptchaUrl.current = null;
    }
    setCaptchaUrl(null);
  }, []);

  const resetBrowseState = useCallback(() => {
    cancelImportPolling();
    setTerms([]);
    setTermsError('');
    setSelectedTermId('');
    setCourses([]);
    setCoursesError('');
    setCourseSearch('');
    setSelectedCourse(null);
    setRecords([]);
    setRecordsError('');
    setRecordSearch('');
    setSelectedResourceIds(new Set());
    setImportProgress(null);
    setImportSummary(null);
  }, [cancelImportPolling]);

  const resetWechatState = useCallback(() => {
    captchaController.current?.abort();
    captchaController.current = null;
    revokeCaptchaUrl();
    setCaptchaLoading(false);
    setCaptchaError('');
    setImageCaptcha('');
    setWechatCode('');
    setWechatCooldown(0);
    setWechatNotice(null);
    setWechatPrompt('');
  }, [revokeCaptchaUrl]);

  const handleSessionExpired = useCallback((message?: string, summary?: ImportSummary) => {
    cancelQrPolling();
    resetWechatState();
    resetBrowseState();
    if (summary) setImportSummary(summary);
    setSession(EMPTY_SESSION);
    onSessionChangeRef.current(EMPTY_SESSION);
    setStep('login');
    setLoginError(message?.trim() || '学在吉大会话已过期，请重新登录。');
  }, [cancelQrPolling, resetBrowseState, resetWechatState]);

  const enterBrowse = useCallback((nextSession: IlearnSessionView | null, toastText = '已连接学在吉大。') => {
    const resolved: IlearnSessionView = nextSession?.connected
      ? nextSession
      : { ...EMPTY_SESSION, ...nextSession, connected: true };
    cancelQrPolling();
    setQrState('loading');
    setQrImageUrl(null);
    setQrError('');
    setPassword('');
    setLoginError('');
    resetWechatState();
    resetBrowseState();
    setSession(resolved);
    onSessionChangeRef.current(resolved);
    setStep('browse');
    toastRef.current(toastText, 'success');
  }, [cancelQrPolling, resetBrowseState, resetWechatState]);

  const startQrFlow = useCallback(async () => {
    cancelQrPolling();
    const controller = new AbortController();
    qrController.current = controller;
    const { signal } = controller;
    const stopped = () => signal.aborted || !mounted.current;

    setQrState('loading');
    setQrImageUrl(null);
    setQrError('');

    try {
      const { uuid, qrUrl } = await startIlearnQrLogin(signal);
      if (stopped()) return;
      if (!uuid || !qrUrl) {
        throw new Error('未能获取登录二维码，请刷新重试。');
      }
      const svg = await QRCode.toString(qrUrl, {
        type: 'svg',
        width: 184,
        margin: 2,
        errorCorrectionLevel: 'L',
      });
      if (stopped()) return;
      setQrImageUrl(`data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}`);
      setQrState('ready');

      while (!stopped()) {
        await waitForPollTick(signal, QR_POLL_INTERVAL_MS);
        if (stopped()) return;
        const response = await pollIlearnQrLogin(uuid, signal);
        if (stopped()) return;

        if (response.status === 'PENDING') {
          continue;
        }
        if (response.status === 'SUCCESS') {
          if (response.session?.connected) {
            enterBrowse(response.session, '扫码登录学在吉大成功。');
            return;
          }
          cancelQrPolling();
          setQrState('failed');
          setQrError(response.message?.trim() || '扫码登录未返回有效会话，请刷新二维码重试。');
          return;
        }
        if (response.status === 'EXPIRED') {
          cancelQrPolling();
          setQrState('expired');
          setQrError('');
          return;
        }
        cancelQrPolling();
        setQrState('failed');
        setQrError(response.message?.trim() || '扫码登录失败，请刷新二维码重试。');
        return;
      }
    } catch (cause) {
      if (stopped() || isAbortError(cause)) return;
      if (qrController.current === controller) {
        qrController.current = null;
      }
      setQrState('failed');
      setQrError(errorMessage(cause) || '获取登录二维码失败，请刷新重试。');
    }
  }, [cancelQrPolling, enterBrowse]);

  const loadCaptcha = useCallback(async () => {
    captchaController.current?.abort();
    const controller = new AbortController();
    captchaController.current = controller;
    setCaptchaLoading(true);
    setCaptchaError('');
    try {
      const blob = await fetchIlearnCaptchaBlob(controller.signal);
      if (controller.signal.aborted || !mounted.current) return;
      const nextUrl = URL.createObjectURL(blob);
      if (activeCaptchaUrl.current) URL.revokeObjectURL(activeCaptchaUrl.current);
      activeCaptchaUrl.current = nextUrl;
      setCaptchaUrl(nextUrl);
    } catch (cause) {
      if (controller.signal.aborted || !mounted.current) return;
      if (isIlearnSessionExpired(cause)) {
        handleSessionExpired(errorMessage(cause) || '验证会话已过期，请重新输入账号和密码登录。');
        return;
      }
      setCaptchaError(errorMessage(cause) || '图形验证码加载失败，请点击重试。');
    } finally {
      if (!controller.signal.aborted && mounted.current) setCaptchaLoading(false);
    }
  }, [handleSessionExpired]);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      cancelImportPolling();
      cancelQrPolling();
      captchaController.current?.abort();
      if (activeCaptchaUrl.current) {
        URL.revokeObjectURL(activeCaptchaUrl.current);
        activeCaptchaUrl.current = null;
      }
    };
  }, [cancelImportPolling, cancelQrPolling]);

  useLayoutEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    dialog.showModal();
    closeButton.current?.focus({ preventScroll: true });
    return () => {
      if (dialog.open) dialog.close();
      if (trigger.isConnected && !trigger.closest('[hidden]')) {
        trigger.focus({ preventScroll: true });
      }
    };
  }, [trigger]);

  // 若打开弹窗时父级尚未拿到会话状态，兜底拉取一次；父级先一步返回时直接采用并解除骨架屏。
  useEffect(() => {
    if (initialSession !== null) {
      if (checkingSessionRef.current) {
        setSession(initialSession);
        setStep(initialSession.connected ? 'browse' : 'login');
        setCheckingSession(false);
      }
      return;
    }
    const controller = new AbortController();
    setCheckingSession(true);
    void getIlearnSession(controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      setSession(result);
      onSessionChangeRef.current(result);
      setStep(result.connected ? 'browse' : 'login');
    }).catch(() => {
      if (!controller.signal.aborted) setStep('login');
    }).finally(() => {
      if (!controller.signal.aborted) setCheckingSession(false);
    });
    return () => controller.abort();
  }, [initialSession]);

  // 未登录且处于扫码页签时自动启动二维码与轮询，离开该状态或卸载时立即中止。
  useEffect(() => {
    if (checkingSession || step !== 'login' || loginMode !== 'qr') {
      cancelQrPolling();
      return;
    }
    void startQrFlow();
    return () => cancelQrPolling();
  }, [checkingSession, step, loginMode, startQrFlow, cancelQrPolling]);

  // 微信验证码发送冷却倒计时，离开二次验证步骤或卸载时自动清理定时器。
  useEffect(() => {
    if (step !== 'wechat' || wechatCooldown <= 0) return;
    const timer = window.setInterval(() => {
      setWechatCooldown((seconds) => (seconds <= 1 ? 0 : seconds - 1));
    }, 1000);
    return () => window.clearInterval(timer);
  }, [step, wechatCooldown > 0]);

  // 进入二次验证步骤时加载图形验证码，离开时清理。
  useEffect(() => {
    if (step !== 'wechat') return;
    void loadCaptcha();
    return () => {
      captchaController.current?.abort();
      captchaController.current = null;
      if (activeCaptchaUrl.current) {
        URL.revokeObjectURL(activeCaptchaUrl.current);
        activeCaptchaUrl.current = null;
      }
      setCaptchaUrl(null);
    };
  }, [step, loadCaptcha]);

  // 已登录态：加载学期列表。
  useEffect(() => {
    if (step !== 'browse' || checkingSession) return;
    const controller = new AbortController();
    setTermsLoading(true);
    setTermsError('');
    void listIlearnTerms(controller.signal).then((list) => {
      if (controller.signal.aborted) return;
      setTerms(list);
      const preferred = list.find((item) => item.selected) ?? list[0] ?? null;
      setSelectedTermId(preferred?.id ?? '');
    }).catch((cause) => {
      if (controller.signal.aborted) return;
      if (isIlearnSessionExpired(cause)) {
        handleSessionExpired(errorMessage(cause));
        return;
      }
      setTermsError(errorMessage(cause) || '学期列表加载失败，请重试。');
    }).finally(() => {
      if (!controller.signal.aborted) setTermsLoading(false);
    });
    return () => controller.abort();
  }, [step, checkingSession, termsReloadKey, handleSessionExpired]);

  const activeTerm = useMemo(
    () => terms.find((term) => term.id === selectedTermId) ?? null,
    [terms, selectedTermId],
  );

  // 选中学期变化时加载课程列表。
  useEffect(() => {
    if (step !== 'browse' || !activeTerm) {
      setCourses([]);
      setSelectedCourse(null);
      return;
    }
    const controller = new AbortController();
    setCoursesLoading(true);
    setCoursesError('');
    setCourseSearch('');
    setSelectedCourse(null);
    setRecords([]);
    setRecordsError('');
    setRecordSearch('');
    setSelectedResourceIds(new Set());
    void listIlearnCourses(activeTerm.year, activeTerm.num, controller.signal).then((list) => {
      if (!controller.signal.aborted) setCourses(list);
    }).catch((cause) => {
      if (controller.signal.aborted) return;
      if (isIlearnSessionExpired(cause)) {
        handleSessionExpired(errorMessage(cause));
        return;
      }
      setCoursesError(errorMessage(cause) || '课程列表加载失败，请重试。');
    }).finally(() => {
      if (!controller.signal.aborted) setCoursesLoading(false);
    });
    return () => controller.abort();
  }, [step, activeTerm, coursesReloadKey, handleSessionExpired]);

  // 选中课程变化时加载录播节次列表。
  useEffect(() => {
    if (step !== 'browse' || !selectedCourse || !activeTerm) {
      setRecords([]);
      setRecordsError('');
      return;
    }
    const controller = new AbortController();
    setRecordsLoading(true);
    setRecordsError('');
    setRecordSearch('');
    setSelectedResourceIds(new Set());
    setImportSummary(null);
    const termId = selectedCourse.termId || activeTerm.id;
    void listIlearnCourseRecords(selectedCourse.classId, termId, controller.signal).then((list) => {
      if (!controller.signal.aborted) setRecords(list);
    }).catch((cause) => {
      if (controller.signal.aborted) return;
      if (isIlearnSessionExpired(cause)) {
        handleSessionExpired(errorMessage(cause));
        return;
      }
      setRecordsError(errorMessage(cause) || '录播列表加载失败，请重试。');
    }).finally(() => {
      if (!controller.signal.aborted) setRecordsLoading(false);
    });
    return () => controller.abort();
  }, [step, selectedCourse, activeTerm, recordsReloadKey, handleSessionExpired]);

  const filteredCourses = useMemo(() => {
    const keyword = courseSearch.trim().toLocaleLowerCase();
    if (!keyword) return courses;
    return courses.filter((course) =>
      [course.courseName, course.teacherName, course.schoolName, course.weekTime]
        .filter(Boolean)
        .some((value) => value!.toLocaleLowerCase().includes(keyword)),
    );
  }, [courses, courseSearch]);

  const filteredRecords = useMemo(() => {
    const keyword = recordSearch.trim().toLocaleLowerCase();
    if (!keyword) return records;
    return records.filter((record) =>
      [record.title, record.teacherName, record.currentDate, record.currentWeek, record.timeRange, record.roomName]
        .filter(Boolean)
        .some((value) => value!.toLocaleLowerCase().includes(keyword)),
    );
  }, [records, recordSearch]);

  const selectableVisibleIds = useMemo(
    () => filteredRecords.filter((record) => Boolean(record.resourceId)).map((record) => record.resourceId),
    [filteredRecords],
  );

  const allVisibleSelected = selectableVisibleIds.length > 0
    && selectableVisibleIds.every((resourceId) => selectedResourceIds.has(resourceId));

  const selectedRecords = useMemo(
    () => records.filter((record) => record.resourceId && selectedResourceIds.has(record.resourceId)),
    [records, selectedResourceIds],
  );

  function closeFromBackdrop(event: MouseEvent<HTMLDialogElement>) {
    const wasPressedOnBackdrop = pressedBackdrop.current;
    pressedBackdrop.current = false;
    if (!importing && wasPressedOnBackdrop && isBackdropHit(event)) onClose();
  }

  function switchLoginMode(nextMode: LoginMode) {
    if (nextMode === loginMode || loggingIn) return;
    if (nextMode !== 'qr') cancelQrPolling();
    setLoginMode(nextMode);
  }

  function handleTabKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
    event.preventDefault();
    const nextMode: LoginMode = loginMode === 'qr' ? 'password' : 'qr';
    switchLoginMode(nextMode);
    const nextTabId = nextMode === 'qr' ? `${id}-tab-qr` : `${id}-tab-password`;
    document.getElementById(nextTabId)?.focus();
  }

  async function submitLogin(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    cancelQrPolling();
    const account = username.trim();
    if (!account || !password || loggingIn) return;
    setLoggingIn(true);
    setLoginError('');
    try {
      const response = await loginIlearn(account, password);
      if (!mounted.current) return;
      if (response.status === 'SUCCESS') {
        enterBrowse(response.session);
        return;
      }
      if (response.status === 'NEED_WECHAT_CODE') {
        setPassword('');
        setWechatPrompt(response.message?.trim() || '当前设备需要微信二次验证，请输入图形验证码后获取微信验证码。');
        setWechatNotice(null);
        setImageCaptcha('');
        setWechatCode('');
        setWechatCooldown(0);
        setStep('wechat');
        return;
      }
      setLoginError(response.message?.trim() || '账号或密码有误，请核对后重试。');
    } catch (cause) {
      if (!mounted.current) return;
      setLoginError(errorMessage(cause) || '登录失败，请稍后重试，或退回视频链接导入。');
    } finally {
      if (mounted.current) setLoggingIn(false);
    }
  }

  async function handleRequestWechatCode() {
    const captcha = imageCaptcha.trim();
    if (!captcha || sendingWechatCode || verifying || wechatCooldown > 0) return;
    setSendingWechatCode(true);
    setWechatNotice(null);
    try {
      const response = await requestIlearnWechatCode(captcha);
      if (!mounted.current) return;
      if (response.status === 'SUCCESS') {
        setWechatCooldown(60);
        setWechatNotice({ tone: 'info', text: response.message?.trim() || '微信验证码已发送，请在微信中查收。' });
        return;
      }
      if (response.status === 'SESSION_EXPIRED') {
        handleSessionExpired(response.message?.trim() || '验证会话已过期，请重新输入账号和密码登录。');
        return;
      }
      if (response.status === 'CAPTCHA_ERROR') {
        setWechatNotice({ tone: 'error', text: response.message?.trim() || '图形验证码错误，请重新输入。' });
        setImageCaptcha('');
        void loadCaptcha();
        return;
      }
      if (response.status === 'TOO_FREQUENT') {
        setWechatNotice({ tone: 'error', text: response.message?.trim() || '请求过于频繁，请稍后再试。' });
        return;
      }
      setWechatNotice({ tone: 'error', text: response.message?.trim() || '获取微信验证码失败，请重试。' });
    } catch (cause) {
      if (!mounted.current) return;
      if (isIlearnSessionExpired(cause)) {
        handleSessionExpired(errorMessage(cause) || '验证会话已过期，请重新输入账号和密码登录。');
        return;
      }
      setWechatNotice({ tone: 'error', text: errorMessage(cause) || '获取微信验证码失败，请重试。' });
    } finally {
      if (mounted.current) setSendingWechatCode(false);
    }
  }

  async function submitWechatVerify(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const captcha = imageCaptcha.trim();
    const code = wechatCode.trim();
    if (!captcha || !code || verifying) return;
    setVerifying(true);
    setWechatNotice(null);
    try {
      const response = await verifyIlearnLogin(captcha, code);
      if (!mounted.current) return;
      if (response.status === 'SUCCESS') {
        enterBrowse(response.session);
        return;
      }
      if (response.status === 'SESSION_EXPIRED') {
        handleSessionExpired(response.message?.trim() || '验证会话已过期，请重新输入账号和密码登录。');
        return;
      }
      if (response.status === 'WRONG_CODE') {
        setWechatNotice({ tone: 'error', text: response.message?.trim() || '验证码错误，请核对后重试。' });
        void loadCaptcha();
        return;
      }
      setWechatNotice({ tone: 'error', text: response.message?.trim() || '二次验证失败，请重试。' });
    } catch (cause) {
      if (!mounted.current) return;
      if (isIlearnSessionExpired(cause)) {
        handleSessionExpired(errorMessage(cause) || '验证会话已过期，请重新输入账号和密码登录。');
        return;
      }
      setWechatNotice({ tone: 'error', text: errorMessage(cause) || '二次验证失败，请重试。' });
    } finally {
      if (mounted.current) setVerifying(false);
    }
  }

  async function handleLogout() {
    if (importing || loggingOut) return;
    setLoggingOut(true);
    try {
      await logoutIlearn();
      if (!mounted.current) return;
      cancelQrPolling();
      resetBrowseState();
      setSession(EMPTY_SESSION);
      onSessionChangeRef.current(EMPTY_SESSION);
      setLoginError('');
      setStep('login');
      toastRef.current('已退出学在吉大。', 'info');
    } catch (cause) {
      if (!mounted.current) return;
      if (isIlearnSessionExpired(cause)) {
        handleSessionExpired();
        return;
      }
      toast(errorMessage(cause) || '退出学在吉大失败，请重试。', 'error');
    } finally {
      if (mounted.current) setLoggingOut(false);
    }
  }

  function toggleRecord(resourceId: string, checked: boolean) {
    setSelectedResourceIds((previous) => {
      const next = new Set(previous);
      if (checked) next.add(resourceId);
      else next.delete(resourceId);
      return next;
    });
  }

  function toggleAllVisible() {
    if (selectableVisibleIds.length === 0) return;
    setSelectedResourceIds((previous) => {
      const next = new Set(previous);
      if (allVisibleSelected) {
        for (const resourceId of selectableVisibleIds) next.delete(resourceId);
      } else {
        for (const resourceId of selectableVisibleIds) next.add(resourceId);
      }
      return next;
    });
  }

  async function handleBatchImport() {
    if (importing || selectedRecords.length === 0) return;
    const queue = [...selectedRecords];
    cancelImportPolling();
    const controller = new AbortController();
    importController.current = controller;
    const { signal } = controller;
    setImporting(true);
    setImportSummary(null);
    let succeeded = 0;
    let subtitleCount = 0;
    const succeededIds = new Set<string>();
    const failures: { title: string; reason: string }[] = [];
    let expiredNotice = '';

    const progressOf = (index: number, record: IlearnRecord, job: IlearnImportJobView | null): ImportProgress => ({
      current: index + 1,
      total: queue.length,
      title: record.title,
      job,
    });
    const stopped = () => signal.aborted || !mounted.current;

    for (let index = 0; index < queue.length; index += 1) {
      const record = queue[index];
      if (stopped()) return;
      setImportProgress(progressOf(index, record, null));
      try {
        const { jobId } = await startIlearnImport({
          resourceId: record.resourceId,
          title: record.title,
          perspective,
          usePlatformSubtitle,
        });
        if (stopped()) return;
        let job = await getIlearnImportJob(jobId, signal);
        while (!isTerminalImportStatus(job.status)) {
          if (stopped()) return;
          setImportProgress(progressOf(index, record, job));
          await waitForPollTick(signal);
          if (stopped()) return;
          job = await getIlearnImportJob(jobId, signal);
        }
        if (stopped()) return;
        setImportProgress(progressOf(index, record, job));

        if (job.status === 'FAILED') {
          const reason = job.message?.trim() || IMPORT_STAGE_LABELS.FAILED;
          failures.push({ title: record.title, reason });
          if (job.errorCode === 'ILEARN_SESSION_EXPIRED') {
            expiredNotice = succeeded > 0
              ? `已导入 ${succeeded} 节录播，随后学在吉大会话过期，请重新登录后继续导入其余节次。`
              : reason || '学在吉大会话已过期，请重新登录。';
            break;
          }
          continue;
        }

        succeeded += 1;
        if (job.result?.subtitleImported) subtitleCount += 1;
        succeededIds.add(record.resourceId);
        const materialId = job.result?.materialId;
        if (typeof materialId === 'number') {
          onUploadedRef.current?.({
            id: materialId,
            title: record.title,
            materialType: 'VIDEO',
            status: 'PROCESSING',
          });
        }
      } catch (cause) {
        if (stopped()) return;
        if (isIlearnSessionExpired(cause)) {
          const reason = errorMessage(cause) || '学在吉大会话已过期，请重新登录。';
          failures.push({ title: record.title, reason });
          expiredNotice = succeeded > 0
            ? `已导入 ${succeeded} 节录播，随后学在吉大会话过期，请重新登录后继续导入其余节次。`
            : reason;
          break;
        }
        failures.push({
          title: record.title,
          reason: errorMessage(cause) || '视频导入失败，请稍后重试。',
        });
      }
    }

    if (stopped()) return;
    importController.current = null;
    setImporting(false);
    setImportProgress(null);
    const summary: ImportSummary = { succeeded, subtitleCount, failures };
    setImportSummary(summary);
    if (succeededIds.size > 0) {
      setSelectedResourceIds((previous) => {
        const next = new Set(previous);
        for (const resourceId of succeededIds) next.delete(resourceId);
        return next;
      });
    }

    if (expiredNotice) {
      toast(expiredNotice, 'error');
      handleSessionExpired(expiredNotice, summary);
      return;
    }

    if (failures.length === 0) {
      const subtitleTip = subtitleCount > 0 ? `（其中 ${subtitleCount} 节已载入平台字幕）` : '';
      toast(`已导入 ${succeeded} 节录播${subtitleTip}。`, 'success');
    } else if (succeeded > 0) {
      toast(`已导入 ${succeeded} 节录播，${failures.length} 节失败。`, 'error');
    } else {
      toast(`所选 ${failures.length} 节录播均导入失败，请查看失败明细。`, 'error');
    }
  }

  return <dialog ref={dialogRef} className="ilearn-modal" aria-labelledby={`${id}-title`}
    aria-describedby={`${id}-subtitle`}
    onMouseDown={(event) => { pressedBackdrop.current = isBackdropHit(event); }}
    onClick={closeFromBackdrop}
    onCancel={(event) => {
      event.preventDefault();
      if (!importing) onClose();
    }}>
    <header className="ilearn-modal-header">
      <div className="ilearn-modal-heading">
        <h2 id={`${id}-title`}><GraduationCap aria-hidden="true" />学在吉大选课导入</h2>
        <p id={`${id}-subtitle`} className="muted">
          {step === 'browse' ? formatSessionIdentity(session) : '登录吉大统一身份认证，浏览课程并批量导入课堂录播'}
        </p>
      </div>
      <div className="ilearn-modal-header-actions">
        {step === 'browse' && <button type="button" className="button-small" disabled={importing || loggingOut}
          onClick={() => void handleLogout()}>
          <LogOut aria-hidden="true" />{loggingOut ? '正在退出…' : '退出学在吉大'}
        </button>}
        <button ref={closeButton} type="button" className="icon-button quiet" aria-label="关闭学在吉大导入"
          disabled={importing} onClick={onClose}>
          <X aria-hidden="true" />
        </button>
      </div>
    </header>

    <div className="ilearn-modal-body">
      {checkingSession && <Skeleton label="正在检查学在吉大连接状态…" />}

      {!checkingSession && step === 'login' && <div className="ilearn-auth-form">
        <p className="ilearn-security-note">
          <ShieldCheck aria-hidden="true" />
          <span>仅用于本次吉大统一身份认证，不保存明文密码；会话加密保存在本机以便重启后免登。</span>
        </p>
        {loginError && <p className="error" role="alert">{loginError}</p>}
        {importSummary && importSummary.failures.length > 0 && <div className="ilearn-import-summary is-compact"
          role="group" aria-label="本次导入失败明细">
          <p className="muted">本次导入失败明细：</p>
          <ul className="ilearn-failure-list" role="list">
            {importSummary.failures.map((item, idx) => <li key={`${item.title}-${idx}`}>
              <strong>{item.title}</strong>：{item.reason}
            </li>)}
          </ul>
        </div>}

        <div className="ilearn-login-tabs" role="tablist" aria-label="学在吉大登录方式" onKeyDown={handleTabKeyDown}>
          <button
            id={`${id}-tab-qr`}
            type="button"
            role="tab"
            aria-selected={loginMode === 'qr'}
            aria-controls={`${id}-panel-qr`}
            className={`ilearn-login-tab${loginMode === 'qr' ? ' is-active' : ''}`}
            disabled={loggingIn}
            onClick={() => switchLoginMode('qr')}
          >
            <QrCode aria-hidden="true" />
            扫码登录
          </button>
          <button
            id={`${id}-tab-password`}
            type="button"
            role="tab"
            aria-selected={loginMode === 'password'}
            aria-controls={`${id}-panel-password`}
            className={`ilearn-login-tab${loginMode === 'password' ? ' is-active' : ''}`}
            disabled={loggingIn}
            onClick={() => switchLoginMode('password')}
          >
            密码登录
          </button>
        </div>

        {loginMode === 'qr' && <div
          id={`${id}-panel-qr`}
          className="ilearn-qr-panel"
          role="tabpanel"
          aria-labelledby={`${id}-tab-qr`}
        >
          <div className={`ilearn-qr-frame${qrState === 'failed' ? ' is-failed' : ''}`}>
            {qrState === 'loading' && (
              <div className="ilearn-qr-placeholder" role="status" aria-live="polite">
                正在生成登录二维码…
              </div>
            )}
            {qrImageUrl && qrState !== 'loading' && (
              <img className="ilearn-qr-image" src={qrImageUrl} alt="智慧吉大扫码登录二维码" />
            )}
            {qrState === 'expired' && (
              <div className="ilearn-qr-overlay" role="status" aria-live="polite">
                <span>二维码已失效</span>
              </div>
            )}
            {qrState === 'failed' && !qrImageUrl && (
              <div className="ilearn-qr-placeholder is-failed">
                <span>二维码加载失败</span>
              </div>
            )}
          </div>
          {qrState === 'failed' && qrError && <p className="error" role="alert">{qrError}</p>}
          <p className="muted ilearn-qr-hint">
            先在微信或企业微信中加入「智慧吉大」，使用微信扫一扫确认登录；成功后自动跳转。
          </p>
          {(qrState === 'expired' || qrState === 'failed') && <div className="ilearn-qr-actions">
            <button type="button" className="button-small" onClick={() => void startQrFlow()}>
              <RefreshCw aria-hidden="true" />
              刷新二维码
            </button>
          </div>}
        </div>}

        {loginMode === 'password' && <form
          id={`${id}-panel-password`}
          className="ilearn-password-form"
          role="tabpanel"
          aria-labelledby={`${id}-tab-password`}
          onSubmit={(event) => void submitLogin(event)}
        >
          <div className="ilearn-field">
            <label htmlFor={`${id}-username`}>学号／校园网账号</label>
            <input id={`${id}-username`} autoComplete="username" value={username} disabled={loggingIn}
              placeholder="请输入吉大统一身份认证账号" onChange={(event) => setUsername(event.target.value)} />
          </div>
          <div className="ilearn-field">
            <label htmlFor={`${id}-password`}>密码</label>
            <input id={`${id}-password`} type="password" autoComplete="current-password" value={password}
              disabled={loggingIn} placeholder="请输入统一身份认证密码" onChange={(event) => setPassword(event.target.value)} />
          </div>
          <div className="ilearn-auth-actions">
            <button type="submit" className="primary" disabled={loggingIn || !username.trim() || !password}>
              {loggingIn ? '正在登录…' : '登录学在吉大'}
            </button>
          </div>
        </form>}
      </div>}

      {!checkingSession && step === 'wechat' && <form className="ilearn-auth-form" onSubmit={(event) => void submitWechatVerify(event)}>
        <p className="muted" role="status">{wechatPrompt || '请输入图形验证码并获取微信验证码以完成登录。'}</p>
        <div className="ilearn-captcha-row">
          <button type="button" className="ilearn-captcha-preview" disabled={captchaLoading || verifying}
            aria-label="点击刷新图形验证码" onClick={() => void loadCaptcha()}>
            {captchaUrl ? <img src={captchaUrl} alt="图形验证码" /> : <span>{captchaLoading ? '正在加载验证码…' : '点击获取验证码'}</span>}
          </button>
          <button type="button" className="button-small" disabled={captchaLoading || verifying}
            onClick={() => void loadCaptcha()}>
            <RefreshCw aria-hidden="true" />刷新验证码
          </button>
        </div>
        {captchaError && <p className="error" role="alert">{captchaError}</p>}

        <div className="ilearn-field">
          <label htmlFor={`${id}-image-captcha`}>图形验证码</label>
          <div className="form-row">
            <input id={`${id}-image-captcha`} autoComplete="off" value={imageCaptcha} disabled={verifying}
              placeholder="请输入上方图形验证码" onChange={(event) => setImageCaptcha(event.target.value)} />
            <button type="button" disabled={sendingWechatCode || verifying || wechatCooldown > 0 || !imageCaptcha.trim()}
              onClick={() => void handleRequestWechatCode()}>
              {sendingWechatCode ? '正在发送…' : wechatCooldown > 0 ? `${wechatCooldown} 秒后重发` : '获取微信验证码'}
            </button>
          </div>
        </div>

        {wechatNotice && <p className={wechatNotice.tone === 'error' ? 'error' : 'muted'}
          role={wechatNotice.tone === 'error' ? 'alert' : 'status'}>{wechatNotice.text}</p>}

        <div className="ilearn-field">
          <label htmlFor={`${id}-wechat-code`}>微信验证码</label>
          <input id={`${id}-wechat-code`} autoComplete="one-time-code" value={wechatCode} disabled={verifying}
            placeholder="请输入微信收到的动态验证码" onChange={(event) => setWechatCode(event.target.value)} />
        </div>

        <div className="ilearn-auth-actions">
          <button type="button" disabled={verifying} onClick={() => {
            resetWechatState();
            setLoginError('');
            setStep('login');
          }}>返回重新输入账号</button>
          <button type="submit" className="primary"
            disabled={verifying || !imageCaptcha.trim() || !wechatCode.trim()}>
            {verifying ? '正在验证…' : '完成验证'}
          </button>
        </div>
      </form>}

      {!checkingSession && step === 'browse' && <div className="ilearn-browse">
        <div className="ilearn-term-bar">
          <label htmlFor={`${id}-term`}>学期</label>
          <GlassSelect
            id={`${id}-term`}
            aria-label="学期"
            value={selectedTermId}
            disabled={termsLoading || importing || terms.length === 0}
            placeholder={termsLoading ? '正在加载学期…' : '暂无可选学期'}
            options={terms.map((term) => ({ value: term.id, label: term.label || term.name }))}
            onChange={(value) => setSelectedTermId(value)}
          />
          <button type="button" className="button-small" disabled={termsLoading || importing}
            onClick={() => setTermsReloadKey((value) => value + 1)}>
            <RefreshCw aria-hidden="true" />刷新学期
          </button>
        </div>
        {termsError && <p className="error" role="alert">{termsError}</p>}

        <div className="ilearn-browser">
          <section className="ilearn-pane ilearn-courses-pane" aria-labelledby={`${id}-courses-heading`}>
            <div className="ilearn-pane-header">
              <h3 id={`${id}-courses-heading`}>课程列表</h3>
              {courses.length > 0 && <span className="badge">{filteredCourses.length} 门</span>}
            </div>
            <label className="material-search">
              <Search aria-hidden="true" />
              <input type="search" aria-label="搜索课程" placeholder="搜索课程名称或教师" value={courseSearch}
                disabled={importing} onChange={(event) => setCourseSearch(event.target.value)} />
            </label>
            <div className="ilearn-pane-scroll">
              {coursesLoading && <Skeleton label="正在加载课程…" />}
              {!coursesLoading && coursesError && <div className="ilearn-pane-state">
                <p className="error" role="alert">{coursesError}</p>
                <button type="button" className="button-small"
                  onClick={() => setCoursesReloadKey((value) => value + 1)}>重试</button>
              </div>}
              {!coursesLoading && !coursesError && activeTerm && courses.length === 0 &&
                <p className="muted ilearn-pane-state">当前学期暂无可选课程。</p>}
              {!coursesLoading && !coursesError && courses.length > 0 && filteredCourses.length === 0 &&
                <p className="muted ilearn-pane-state">没有匹配的课程。</p>}
              {!coursesLoading && !coursesError && filteredCourses.length > 0 && <ul className="ilearn-course-list" role="list">
                {filteredCourses.map((course) => {
                  const active = selectedCourse?.classId === course.classId;
                  const subtitle = [course.teacherName, course.weekTime, course.schoolName]
                    .filter((value): value is string => Boolean(value && value.trim()))
                    .join(' · ');
                  return <li key={course.classId || course.id}>
                    <button type="button" className="ilearn-course-item" aria-pressed={active} disabled={importing}
                      onClick={() => setSelectedCourse(course)}>
                      <strong>{course.courseName}</strong>
                      {subtitle && <span className="muted">{subtitle}</span>}
                    </button>
                  </li>;
                })}
              </ul>}
            </div>
          </section>

          <section className="ilearn-pane ilearn-records-pane" aria-labelledby={`${id}-records-heading`}>
            <div className="ilearn-pane-header">
              <h3 id={`${id}-records-heading`}>
                {selectedCourse ? `录播节次 · ${selectedCourse.courseName}` : '录播节次'}
              </h3>
              <button type="button" className="button-small"
                disabled={importing || selectableVisibleIds.length === 0}
                onClick={toggleAllVisible}>
                {allVisibleSelected ? '取消全选' : '全选'}
              </button>
            </div>
            <label className="material-search">
              <Search aria-hidden="true" />
              <input type="search" aria-label="搜索录播节次" placeholder="搜索节次标题、日期或教师" value={recordSearch}
                disabled={importing || !selectedCourse} onChange={(event) => setRecordSearch(event.target.value)} />
            </label>
            <div className="ilearn-pane-scroll">
              {!selectedCourse && <p className="muted ilearn-pane-state">请先在左侧选择一门课程查看课堂录播。</p>}
              {selectedCourse && recordsLoading && <Skeleton label="正在加载录播节次…" />}
              {selectedCourse && !recordsLoading && recordsError && <div className="ilearn-pane-state">
                <p className="error" role="alert">{recordsError}</p>
                <button type="button" className="button-small"
                  onClick={() => setRecordsReloadKey((value) => value + 1)}>重试</button>
              </div>}
              {selectedCourse && !recordsLoading && !recordsError && records.length === 0 &&
                <p className="muted ilearn-pane-state">该课程暂无可导入的录播节次。</p>}
              {selectedCourse && !recordsLoading && !recordsError && records.length > 0 && filteredRecords.length === 0 &&
                <p className="muted ilearn-pane-state">没有匹配的录播节次。</p>}
              {selectedCourse && !recordsLoading && !recordsError && filteredRecords.length > 0 && <ul className="ilearn-record-list" role="list">
                {filteredRecords.map((record) => {
                  const disabled = importing || !record.resourceId;
                  const checked = Boolean(record.resourceId) && selectedResourceIds.has(record.resourceId);
                  const meta = formatRecordMeta(record);
                  return <li key={record.id || record.resourceId}>
                    <label className={`ilearn-record-item${checked ? ' is-selected' : ''}`}>
                      <input type="checkbox" checked={checked} disabled={disabled}
                        onChange={(event) => toggleRecord(record.resourceId, event.target.checked)} />
                      <span className="ilearn-record-info">
                        <strong>{record.title}</strong>
                        {meta.length > 0 && <span className="muted ilearn-record-meta">{meta.join(' · ')}</span>}
                        {!record.resourceId && <span className="muted ilearn-record-meta">暂无可导入视频资源</span>}
                      </span>
                    </label>
                  </li>;
                })}
              </ul>}
            </div>
          </section>
        </div>

        <footer className="ilearn-footer">
          <div className="ilearn-options">
            <fieldset className="ilearn-perspective" disabled={importing}>
              <legend>机位选择</legend>
              <div className="ilearn-radio-group">
                <label className="ilearn-radio-option">
                  <input type="radio" name={`${id}-perspective`} value="HDMI" checked={perspective === 'HDMI'}
                    onChange={() => setPerspective('HDMI')} />
                  <span>HDMI 课件屏（推荐）</span>
                </label>
                <label className="ilearn-radio-option">
                  <input type="radio" name={`${id}-perspective`} value="TEACHER" checked={perspective === 'TEACHER'}
                    onChange={() => setPerspective('TEACHER')} />
                  <span>教师画面</span>
                </label>
              </div>
            </fieldset>

            <div className="ilearn-subtitle-option">
              <label className="ilearn-checkbox-label">
                <input type="checkbox" checked={usePlatformSubtitle} disabled={importing}
                  onChange={(event) => setUsePlatformSubtitle(event.target.checked)} />
                <span>优先使用平台自带字幕（跳过语音转写）</span>
              </label>
              <p className="muted ilearn-option-hint">平台无字幕时自动回退语音转写；取消勾选则强制走语音转写</p>
            </div>
          </div>

          {importProgress && <div className="ilearn-import-progress" role="status" aria-live="polite">
            <span>正在导入第 {importProgress.current} ／ {importProgress.total} 节：{importProgress.title}</span>
            <progress value={importProgress.current - 1} max={importProgress.total}
              aria-label="录播批量导入进度" />
            {importProgress.job && <ImportJobProgress job={importProgress.job} />}
          </div>}

          {importSummary && !importing && <div className="ilearn-import-summary">
            <p className={importSummary.failures.length > 0 ? 'error' : 'muted'}
              role={importSummary.failures.length > 0 ? 'alert' : 'status'}>
              {importSummary.failures.length === 0
                ? `已完成导入，共成功 ${importSummary.succeeded} 节录播${importSummary.subtitleCount > 0 ? `（${importSummary.subtitleCount} 节已载入平台字幕）` : ''}。`
                : `导入结束：成功 ${importSummary.succeeded} 节，失败 ${importSummary.failures.length} 节。`}
            </p>
            {importSummary.failures.length > 0 && <ul className="ilearn-failure-list" role="list">
              {importSummary.failures.map((item, idx) => <li key={`${item.title}-${idx}`}>
                <strong>{item.title}</strong>：{item.reason}
              </li>)}
            </ul>}
          </div>}

          <div className="ilearn-footer-actions">
            <span className="muted">已选 {selectedRecords.length} 节录播</span>
            <button type="button" className="primary"
              disabled={importing || selectedRecords.length === 0}
              onClick={() => void handleBatchImport()}>
              <Video aria-hidden="true" />
              {importProgress
                ? `正在导入第 ${importProgress.current} ／ ${importProgress.total} 节…`
                : `导入已选（${selectedRecords.length}）`}
            </button>
          </div>
        </footer>
      </div>}
    </div>
  </dialog>;
}
