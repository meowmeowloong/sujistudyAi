import { clearLocalSlides, revokeLocalSlide } from './lib/localSlideCache';
import { clearLocalVideos, revokeLocalVideo } from './lib/localVideoCache';

export interface User {
  id: number;
  username: string;
  role: string;
}

export interface AuthConfig {
  deployMode: 'local' | 'cloud' | 'desktop';
  registrationMode: 'off' | 'open' | 'jlu-email';
  allowedEmailDomains: string[];
  accountManagementEnabled: boolean;
  emailVerifyEnabled?: boolean;
  initialized?: boolean;
  defaultDailyQuota?: number;
}

export type ModelCapability = 'chat' | 'asr' | 'ocr' | 'embedding';

export interface ModelSlotConfig {
  configured: boolean;
  baseUrl: string | null;
  model: string | null;
  keyMask: string | null;
}

export interface ModelSlotsConfig {
  chat: ModelSlotConfig;
  asr: ModelSlotConfig;
  ocr: ModelSlotConfig;
  embedding?: ModelSlotConfig;
}

export interface LlmConfig extends ModelSlotConfig {
  slots?: ModelSlotsConfig;
}

export interface ModelSlotPayload {
  baseUrl: string;
  model: string;
  apiKey: string;
}

export interface ModelConnectivityResult {
  ok: boolean;
  latencyMs: number;
  message: string;
}

export interface UserProfile extends User {
  quota: { limit: number; used: number; remaining: number; unlimited?: boolean };
  llm: LlmConfig;
  hasChatModel?: boolean;
}

export interface SetupStatus {
  initialized: boolean;
  deployMode: 'local' | 'cloud' | 'desktop';
  registrationMode: 'off' | 'open' | 'jlu-email';
  allowedEmailDomains: string[];
  defaultDailyQuota: number;
  emailVerifyEnabled?: boolean;
  icpNumber?: string;
}

export interface UpdateCheckResult {
  currentVersion: string;
  latestVersion: string | null;
  hasUpdate: boolean;
  status: 'UPDATE_AVAILABLE' | 'UP_TO_DATE' | 'DISABLED' | 'UNAVAILABLE';
  releaseUrl: string | null;
  installerUrl: string | null;
  portableUrl: string | null;
  publishedAt: string | null;
  releaseNotes: string | null;
  checkedAt: string;
  message: string | null;
}

export interface FfmpegBinaryStatus {
  available: boolean;
  source: string;
  path: string | null;
  version: string | null;
}

export interface FfmpegStatus {
  available: boolean;
  installing: boolean;
  downloadConfigured: boolean;
  progressPercent: number;
  downloadProgressPercent: number;
  phase: string;
  lastError: string | null;
  ffmpeg: FfmpegBinaryStatus;
  ffprobe: FfmpegBinaryStatus;
}

export interface DesktopTrialGuide {
  provider?: string;
  name?: string;
  url?: string;
  description?: string;
  [key: string]: unknown;
}

export interface DesktopStatus {
  deployMode: 'local' | 'cloud' | 'desktop';
  dataDir: string;
  onboardingCompleted: boolean;
  usingTrialGateway: boolean;
  trialGatewayConfigured: boolean;
  trialGatewayUrl: string | null;
  trialRemainingUnits: number;
  trialLimitUnits: number;
  machineCodeHash: string;
  modelsConfigured: boolean;
  ffmpeg: FfmpegStatus;
}

export interface DesktopSessionResponse {
  token: string;
  previewToken?: string;
  user: User;
  onboardingCompleted: boolean;
}

export interface DesktopTrialClaimResponse {
  claimed: boolean;
  remainingUnits: number;
  limitUnits: number;
  expiresAt: string;
  guides: DesktopTrialGuide[];
  usingTrialGateway: boolean;
  modelsConfigured: boolean;
  onboardingCompleted: boolean;
  status: DesktopStatus;
}

export interface DesktopApplyKeyPayload {
  baseUrl: string;
  apiKey: string;
  models: Partial<Record<ModelCapability, string>>;
}

export interface SetupInitializePayload {
  deployMode: 'local' | 'cloud';
  adminUsername: string;
  adminEmail?: string;
  adminPassword: string;
  registrationMode?: 'off' | 'open' | 'jlu-email';
  allowedEmailDomains?: string[] | string;
  defaultDailyQuota?: number;
  emailVerifyEnabled?: boolean;
  models?: Partial<Record<ModelCapability, ModelSlotPayload>>;
}

interface LoginResponse {
  token: string;
  previewToken?: string;
  user: User;
}

export interface SetupInitializeResponse extends LoginResponse {
  config: AuthConfig;
}

export interface AdminSettings {
  deployMode: 'local' | 'cloud';
  registrationMode: 'off' | 'open' | 'jlu-email';
  allowedEmailDomains: string[];
  defaultDailyQuota: number;
  emailVerifyEnabled?: boolean;
  models: ModelSlotsConfig;
}

export interface AdminSettingsPayload {
  deployMode?: 'local' | 'cloud';
  registrationMode?: 'off' | 'open' | 'jlu-email';
  allowedEmailDomains?: string[] | string;
  defaultDailyQuota?: number;
  emailVerifyEnabled?: boolean;
}

export interface AdminModelPayload {
  baseUrl: string;
  model: string;
  apiKey?: string;
}

export interface AdminUserView {
  id: number;
  username: string;
  email: string | null;
  role: string;
  status: 'ACTIVE' | 'DISABLED' | string;
  dailyQuotaOverride: number | null;
  effectiveDailyQuota: number | null;
  usedToday: number;
  remainingToday: number | null;
  unlimited: boolean;
  hasOwnChatKey: boolean;
  createdAt: string;
}

export interface AdminUserPage {
  items: AdminUserView[];
  total: number;
  page: number;
  size: number;
}

export interface AdminAuditLog {
  id: number;
  actorId: number | null;
  actorUsername: string;
  action: string;
  targetType: string;
  targetId: string | null;
  summary: string | null;
  clientIp: string | null;
  createdAt: string;
}

export interface AdminAuditPage {
  items: AdminAuditLog[];
  total: number;
  page: number;
  size: number;
}

export interface AdminAuditFilters {
  action?: string;
  from?: string;
  to?: string;
}

export interface AdminCreateUserPayload {
  username?: string;
  email?: string;
  password: string;
  role?: 'USER' | 'ADMIN';
  dailyQuotaOverride?: number | null;
}

export interface AdminUpdateUserPayload {
  status?: 'ACTIVE' | 'DISABLED';
  role?: 'USER' | 'ADMIN';
  dailyQuotaOverride?: number | null;
  clearQuotaOverride?: boolean;
}

export interface Material {
  id: number;
  title: string;
  materialType: string;
  pageCount?: number | null;
  durationSec?: number | null;
  createdAt?: string | null;
  status?: string;
  preprocessStage?: string | null;
  preprocessError?: string | null;
  ocrPagesSpec?: string | null;
}

export type MaterialType = 'VIDEO' | 'LECTURE_PDF' | 'SLIDE' | 'QUIZ' | 'ASSIGNMENT' | 'PAST_EXAM';

export interface OcrPagesResult {
  material: Material;
  processedPages: number[];
  updatedBlocks: number;
}

export interface VideoSummary {
  status: 'MISSING' | 'GENERATING' | 'READY' | 'FAILED';
  error: string | null;
  sentences: { text: string; startMs: number; endMs: number }[];
}

export type VideoEmphasisCategory = 'MUST_TEST' | 'TRAP' | 'SCOPE' | 'HOMEWORK';

export interface VideoEmphasisItem {
  id: number | null;
  seq: number | null;
  category: VideoEmphasisCategory;
  summary: string;
  quoteText: string;
  matchedKeywords: string;
  startMs: number;
  endMs: number;
  segmentIds: string;
}

export interface VideoEmphasis {
  status: 'MISSING' | 'GENERATING' | 'READY' | 'FAILED';
  error: string | null;
  items: VideoEmphasisItem[];
}

export interface UploadSessionInfo {
  uploadId: string;
  totalParts: number;
}

export interface UploadInitPayload {
  fileHash?: string;
  fileSize?: number;
}

export interface PresignPartPayload extends UploadInitPayload {
  partSize?: number;
}

export interface PresignedUploadPart {
  url: string;
  expiresInSeconds: number;
  partNo: number;
}

export interface UploadStatus {
  uploadId: string;
  materialId: number;
  totalParts: number;
  doneParts: number;
  status: string;
  uploadedParts: number[];
}

export interface ActiveUpload {
  uploadId: string;
  materialId: number;
  materialTitle: string;
  materialType: MaterialType;
  totalParts: number;
  doneParts: number;
  uploadedParts: number[];
  createdAt: string;
}

export interface HarnessStep {
  id?: number;
  stepIndex: number;
  role: string;
  status: string;
  durationMs: number;
  errorMessage?: string | null;
  attempt?: number;
  tokenUsage?: number | null;
  modelName?: string | null;
  fallbackUsed?: boolean;
  promptSnippet?: string | null;
  errorType?: string | null;
}

export interface RunView {
  run: { runId: string; status: string; attempts: number; failedRole?: string | null };
  steps: HarnessStep[];
  totalTokenUsage?: number;
  tokenSoftBudget?: number;
  tokenSoftBudgetExceeded?: boolean;
}

export interface NoteSummary {
  runId: string;
  title: string;
  updatedAt: string;
  pointCount: number;
}

export interface PackPoint {
  id: number;
  packId: number;
  section: string;
  pointName: string;
  conclusion: string;
  status: string;
  orderIndex: number;
  examPaperHits?: number;
  pastExamHits?: number;
  totalQuestionHits?: number;
  examHeatScore?: number;
  examYearsJson?: string | null;
}

export interface PackPointQuestion {
  id: number;
  packId: number;
  pointId: number;
  materialId: number;
  questionId: number;
  sourceType: string;
  yearTag: string | null;
  isRepeatStem: boolean;
  matchReason: string | null;
}

export type SupplementMode = 'MODEL_KNOWLEDGE' | 'WEB_SEARCH';

export interface SupplementSource {
  index: number;
  title: string;
  url: string;
  cited: boolean;
}

export interface PointSupplement {
  id: number;
  pointId: number;
  mode: SupplementMode;
  content: string;
  sources: SupplementSource[];
  model: string;
  createdAt: string;
}

export interface PackEvidence {
  id: number;
  pointId?: number;
  evType: string;
  locatorJson: string | null;
  snippet: string | null;
  status: string;
  reason: string | null;
}

export interface PackQuickRef {
  id: number;
  packId: number;
  content: string;
  evType: string;
  locatorJson: string;
  orderIndex: number;
}

export interface PackContrastEvidence extends Omit<PackEvidence, 'pointId'> {
  contrastId: number;
  side: 'L' | 'R';
}

export interface PackContrast {
  id: number;
  title: string | null;
  leftName: string;
  leftDesc: string | null;
  rightName: string;
  rightDesc: string | null;
  leftEvidence: PackContrastEvidence[];
  rightEvidence: PackContrastEvidence[];
}

export interface PackEmphasis {
  id: number;
  packId: number;
  materialId: number;
  pointId: number | null;
  category: VideoEmphasisCategory;
  summary: string;
  startMs: number;
  endMs: number;
  orderIndex: number;
}

export interface PackView {
  pack: { id: number; runId: string; title: string; status: string; structureJson: string | null; createdAt?: string | null };
  points: { point: PackPoint; evidences: PackEvidence[] }[];
  quickRefs: PackQuickRef[];
  contrasts: PackContrast[];
  supplements: PointSupplement[];
  emphases?: PackEmphasis[];
  pointQuestions?: PackPointQuestion[];
  masteredPointIds?: number[];
}

export type StudyProgressView = {
  runId: string;
  masteredPointIds: number[];
};

export type PointMasteryResult = {
  runId: string;
  pointId: number;
  mastered: boolean;
  masteredPointIds: number[];
};

export type FlashcardInterval = 'TODAY' | 'THREE_DAYS' | 'SEVEN_DAYS';

export interface FlashcardProgressItem {
  cardKey: string;
  intervalTag: FlashcardInterval;
  nextReviewAt: string;
  updatedAt: string;
}

export interface FlashcardProgressList {
  runId: string;
  items: FlashcardProgressItem[];
}

export interface FlashcardSaveResult {
  runId: string;
  item: FlashcardProgressItem;
  items: FlashcardProgressItem[];
}

export interface VariantQuestionView {
  variantOfQuestionNo: number;
  questionType: string;
  stem: string;
  options: string[] | null;
  answer: string;
  steps: string | null;
  source: Record<string, string> | null;
}

export interface AssistantCitation {
  pointId: number;
  evidenceId: number;
  pointName: string;
  snippet: string | null;
}

export interface AssistantReply {
  sessionId: string;
  messageId?: number | null;
  answer: string;
  citations: AssistantCitation[];
  tools?: AssistantToolEvent[];
}

export interface AssistantToolEvent {
  callId: string;
  name: string;
  status: 'running' | 'completed' | 'failed';
  summary?: string | null;
  runId?: string | null;
  paperId?: number | null;
  jobId?: string | null;
  attemptId?: number | null;
}

export type AssistantStreamHandlers = {
  onDelta?: (text: string) => void;
  onTool?: (tool: AssistantToolEvent) => void;
};

export interface AssistantSessionSummary {
  sessionId: string;
  title: string;
  runId?: string | null;
  runTitle?: string | null;
  parentSessionId?: string | null;
  branchUpToMsgId?: number | null;
  messageCount: number;
  createdAt: string;
  updatedAt: string;
}

export interface AssistantMessageItem {
  id: number;
  role: 'user' | 'assistant';
  content: string;
  citations: AssistantCitation[];
  tools?: AssistantToolEvent[];
  createdAt: string;
}

export interface AssistantSessionDetail extends Omit<AssistantSessionSummary, 'messageCount'> {
  messages: AssistantMessageItem[];
}

export interface Question {
  id: number;
  questionNo: string;
  stem: string | null;
  imageRefsJson?: string | null;
  optionsJson: string | null;
  answer: string | null;
  section: string | null;
  pageNo?: number | null;
  slideNo?: number | null;
}

export interface MockQuestion {
  questionNo: number;
  questionType: string;
  stem: string;
  options: (string | null)[] | null;
  answer: string | null;
  steps: string | null;
  source: Record<string, string> | null;
}

export interface PaperView {
  id: number;
  description: string | null;
  variant: 'ANSWER' | 'BLANK';
  questions: MockQuestion[];
}

export interface PaperPair {
  answer: PaperView;
  blank: PaperView;
}

export interface PaperJobStart {
  jobId: string;
  estimatedMs: number;
}

export interface PaperJobView {
  status: 'RUNNING' | 'DONE' | 'FAILED';
  stage: 'PREPARING' | 'SELECTING' | 'GENERATING' | 'SAVING' | 'DONE';
  percent: number;
  elapsedMs: number;
  estimatedMs: number;
  error: string | null;
  papers: PaperPair | null;
}

export interface DiagnosisQuestion {
  questionNo: number;
  pointName: string | null;
  correct: boolean;
  reasoning: string | null;
}

export interface DiagnosisPoint {
  pointName: string | null;
  total: number;
  wrong: number;
  accuracy: number;
  weak: boolean;
  frequent: boolean;
}

export interface Diagnosis {
  attemptId: number;
  createdAt: string;
  total: number;
  correct: number;
  accuracy: number;
  questions: DiagnosisQuestion[];
  points: DiagnosisPoint[];
}

export interface KnowledgeView {
  windowDays: number;
  totalAnswers: number;
  correctAnswers: number;
  accuracy: number;
  weakPoints: {
    pointName: string;
    total: number;
    wrong: number;
    accuracy: number;
    lastAt: string;
  }[];
}

export interface IlearnSessionView {
  connected: boolean;
  studentName: string | null;
  studentNo: string | null;
  schoolName: string | null;
  updatedAt: string | null;
}

export type IlearnLoginStatus = 'SUCCESS' | 'NEED_WECHAT_CODE' | 'WRONG_PASSWORD' | 'FAILED';

export interface IlearnLoginResponse {
  status: IlearnLoginStatus;
  message: string;
  session: IlearnSessionView | null;
}

export type IlearnWechatCodeStatus = 'SUCCESS' | 'CAPTCHA_ERROR' | 'TOO_FREQUENT' | 'SESSION_EXPIRED' | 'FAILED';

export interface IlearnWechatCodeResponse {
  status: IlearnWechatCodeStatus;
  message: string;
}

export type IlearnVerifyStatus = 'SUCCESS' | 'WRONG_CODE' | 'SESSION_EXPIRED' | 'FAILED';

export interface IlearnVerifyResponse {
  status: IlearnVerifyStatus;
  message: string;
  session: IlearnSessionView | null;
}

export interface IlearnQrLoginStartResponse {
  uuid: string;
  qrUrl: string;
  expiresInSeconds: number;
}

export type IlearnQrLoginStatus = 'PENDING' | 'SUCCESS' | 'EXPIRED' | 'FAILED';

export interface IlearnQrLoginPollResponse {
  status: IlearnQrLoginStatus;
  message: string;
  session: IlearnSessionView | null;
}

export interface IlearnTerm {
  id: string;
  year: string;
  num: string;
  name: string;
  label: string;
  selected: boolean;
}

export interface IlearnCourse {
  id: string;
  classId: string;
  courseId: string;
  courseName: string;
  teacherName: string;
  termId: string;
  weekTime: string | null;
  schoolName: string | null;
}

export interface IlearnRecord {
  id: string;
  resourceId: string;
  title: string;
  teacherName: string;
  courseName: string;
  currentDate: string | null;
  currentWeek: string | null;
  timeRange: string | null;
  videoTimes: string | null;
  roomName: string | null;
}

export type IlearnPerspective = 'HDMI' | 'TEACHER';

export interface IlearnImportVideoRequest {
  resourceId: string;
  title?: string;
  perspective: IlearnPerspective;
  usePlatformSubtitle: boolean;
}

export interface IlearnImportVideoResponse {
  material: Material;
  subtitleImported: boolean;
  perspective: string;
}

export type IlearnImportJobStatus = 'QUEUED' | 'DOWNLOADING' | 'FINALIZING' | 'DONE' | 'FAILED';

export interface IlearnImportJobResult {
  materialId: number;
  subtitleImported: boolean;
  perspective: string;
}

export interface IlearnImportJobView {
  jobId: string;
  status: IlearnImportJobStatus;
  bytesDone: number;
  bytesTotal: number;
  speedBytesPerSec: number;
  message: string;
  result: IlearnImportJobResult | null;
  errorCode: string | null;
}

const tokenKey = 'sujistudy.token';
const tokenEvent = 'sujistudy:token-change';
const loginUrl = '/api/auth/login';
const llmConfigUrl = '/api/me/llm-config';
const harnessUrl = '/api/harness';
const runsUrl = `${harnessUrl}/runs`;
const assistantUrl = '/api/assistant';
const previewRefreshUrl = '/api/auth/preview-token';

interface Session {
  token: string | null;
  key: number;
  previewToken?: string;
  previewRefresh?: Promise<string | null>;
  pendingPasswordReset?: Promise<unknown>;
}

let session: Session = { token: null, key: 0 };

export function getToken() {
  return window.localStorage.getItem(tokenKey);
}

function getSession() {
  const token = getToken();
  if (session.token !== token) session = { token, key: session.key + 1 };
  return session;
}

export function getSessionKey() {
  return getSession().key;
}

export function setToken(token: string | null, previewToken?: string | null, { keepWorkspace = false } = {}) {
  const previous = getSession();
  const sameWorkspace = previous.token === token || keepWorkspace;
  if (token) window.localStorage.setItem(tokenKey, token);
  else window.localStorage.removeItem(tokenKey);
  session = { token, key: sameWorkspace ? previous.key : previous.key + 1 };
  if (token && previewToken) rememberPreviewToken(session, previewToken);
  if (!token || (previous.token && !sameWorkspace)) {
    clearLocalVideos();
    clearLocalSlides();
  }
  window.dispatchEvent(new Event(tokenEvent));
}

export function subscribeToToken(listener: () => void) {
  function onStorage(event: StorageEvent) {
    if (event.storageArea === window.localStorage && (event.key === tokenKey || event.key === null)) {
      getSession();
      clearLocalVideos();
      clearLocalSlides();
      listener();
    }
  }
  window.addEventListener(tokenEvent, listener);
  window.addEventListener('storage', onStorage);
  return () => {
    window.removeEventListener(tokenEvent, listener);
    window.removeEventListener('storage', onStorage);
  };
}

export class ApiError extends Error {
  readonly status: number;
  readonly code?: string;
  readonly materialId?: number;

  constructor(message: string, status: number, code?: string, materialId?: number) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.materialId = materialId;
  }
}

async function sendRequest(url: string, options?: RequestInit): Promise<Response> {
  const current = getSession();
  const { token } = current;
  const headers = new Headers(options?.headers);
  if (token) headers.set('Authorization', `Bearer ${token}`);

  let response: Response;
  try {
    response = await fetch(url, { ...options, headers });
  } catch (cause) {
    if (options?.signal?.aborted) throw cause;
    throw new Error('连接服务器失败，请稍后重试。', { cause });
  }

  if (!response.ok) {
    if (response.status === 401 && url !== loginUrl && token && current === getSession() && !options?.signal?.aborted) {
      // The old token can expire before the password reset response delivers its replacement.
      if (current.pendingPasswordReset) {
        const clearInvalidSession = () => {
          if (current === getSession() && !options?.signal?.aborted) setToken(null);
        };
        void current.pendingPasswordReset.then(clearInvalidSession, clearInvalidSession);
      } else {
        setToken(null);
      }
    }
    const body: { error?: unknown; message?: unknown; code?: unknown; materialId?: unknown } | null =
      await response.json().catch(() => null);
    const message = [body?.error, body?.message].find((value): value is string =>
      typeof value === 'string' && value.trim().length > 0);
    const code = typeof body?.code === 'string' ? body.code : undefined;
    const materialId = typeof body?.materialId === 'number' ? body.materialId : undefined;
    throw new ApiError(message ?? `请求失败（HTTP ${response.status}）`, response.status, code, materialId);
  }

  return response;
}

async function request<T>(url: string, options?: RequestInit): Promise<T> {
  const response = await sendRequest(url, options);
  const body = await response.text();
  return (body.trim() ? JSON.parse(body) : undefined) as T;
}

export function getSetupStatus(signal?: AbortSignal) {
  return request<SetupStatus>('/api/setup/status', { signal, cache: 'no-store' });
}

export function checkAppUpdate(force = false, signal?: AbortSignal) {
  const query = force ? '?force=true' : '';
  return request<UpdateCheckResult>(`/api/setup/update-check${query}`, { signal, cache: 'no-store' });
}

export function getDesktopStatus(signal?: AbortSignal) {
  return request<DesktopStatus>('/api/desktop/status', { signal, cache: 'no-store' });
}

export function ensureDesktopSession() {
  return request<DesktopSessionResponse>('/api/desktop/session', {
    method: 'POST',
    cache: 'no-store',
  });
}

export function claimDesktopTrial() {
  return request<DesktopTrialClaimResponse>('/api/desktop/trial/claim', {
    method: 'POST',
    cache: 'no-store',
  });
}

export function applyDesktopPresetKey(payload: DesktopApplyKeyPayload) {
  return request<DesktopStatus>('/api/desktop/models/apply-key', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export function getDesktopFfmpegStatus(signal?: AbortSignal) {
  return request<FfmpegStatus>('/api/desktop/ffmpeg/status', { signal, cache: 'no-store' });
}

export function installDesktopFfmpeg() {
  return request<FfmpegStatus>('/api/desktop/ffmpeg/install', { method: 'POST' });
}

export function completeDesktopOnboarding() {
  return request<DesktopStatus>('/api/desktop/complete', { method: 'POST' });
}

export async function initializeSystem(payload: SetupInitializePayload) {
  const current = getSession();
  const result = await request<SetupInitializeResponse>('/api/setup/initialize', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
  if (current === getSession()) setToken(result.token, result.previewToken);
  return result;
}

export function getAuthConfig(signal?: AbortSignal) {
  return request<AuthConfig>('/api/auth/config', { signal, cache: 'no-store' });
}

export function getAdminSettings(signal?: AbortSignal) {
  return request<AdminSettings>('/api/admin/settings', { signal, cache: 'no-store' });
}

export function updateAdminSettings(payload: AdminSettingsPayload) {
  return request<AdminSettings>('/api/admin/settings', {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export function saveAdminModel(capability: ModelCapability, payload: AdminModelPayload) {
  return request<ModelSlotsConfig>(`/api/admin/models/${capability}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export function deleteAdminModel(capability: ModelCapability) {
  return request<void>(`/api/admin/models/${capability}`, { method: 'DELETE' });
}

export function testAdminModel(capability: ModelCapability, payload: AdminModelPayload) {
  return request<ModelConnectivityResult>(`/api/admin/models/${capability}/test`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export function listAdminUsers(params: { q?: string; page?: number; size?: number } = {}, signal?: AbortSignal) {
  const query = new URLSearchParams();
  if (params.q && params.q.trim()) query.set('q', params.q.trim());
  query.set('page', String(params.page ?? 1));
  query.set('size', String(params.size ?? 20));
  return request<AdminUserPage>(`/api/admin/users?${query}`, { signal, cache: 'no-store' });
}

export function listAdminAuditLogs(params: AdminAuditFilters & { page?: number; size?: number } = {}, signal?: AbortSignal) {
  const query = new URLSearchParams({ action: params.action ?? '' });
  if (params.from) query.set('from', params.from);
  if (params.to) query.set('to', params.to);
  query.set('page', String(params.page ?? 1));
  query.set('size', String(params.size ?? 20));
  return request<AdminAuditPage>(`/api/admin/audit-logs?${query}`, { signal, cache: 'no-store' });
}

export function createAdminUser(payload: AdminCreateUserPayload) {
  return request<AdminUserView>('/api/admin/users', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export function updateAdminUser(id: number, payload: AdminUpdateUserPayload) {
  return request<AdminUserView>(`/api/admin/users/${id}`, {
    method: 'PATCH',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export function resetAdminUserQuota(id: number) {
  return request<void>(`/api/admin/users/${id}/quota/reset`, { method: 'POST' });
}

export async function resetAdminUserPassword(id: number, password: string) {
  const current = getSession();
  const reset = request<{ selfSessionRefreshed: true; token: string; previewToken?: string } | undefined>(
    `/api/admin/users/${id}/password`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ password }),
  }).then((result) => {
    if (result?.selfSessionRefreshed === true && result.token && current === getSession()) {
      setToken(result.token, result.previewToken ?? null, { keepWorkspace: true });
    }
    return result;
  });
  current.pendingPasswordReset = reset;
  try {
    return await reset;
  } finally {
    if (current.pendingPasswordReset === reset) current.pendingPasswordReset = undefined;
  }
}

export function forceLogoutAdminUser(id: number) {
  return request<void>(`/api/admin/users/${id}/revoke-tokens`, { method: 'POST' });
}

export async function login(identifier: string, password: string) {
  const current = getSession();
  const result = await request<LoginResponse>(loginUrl, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: identifier, password }),
  });
  if (current === getSession()) setToken(result.token, result.previewToken);
  return result;
}

type RegistrationAccount = ({ username: string; email?: string } | { email: string }) & {
  password: string;
  verificationCode?: string;
};

export function register(account: RegistrationAccount) {
  return request<User>('/api/auth/register', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(account),
  });
}

export function sendRegistrationCode(email: string) {
  return request<void>('/api/auth/register/send-code', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email }),
  });
}

export async function me(signal?: AbortSignal) {
  const current = getSession();
  const { previewToken, ...profile } = await request<UserProfile & { previewToken?: string }>('/api/me', {
    signal,
    cache: 'no-store',
  });
  if (!signal?.aborted && current.token && current === getSession() && previewToken) {
    rememberPreviewToken(current, previewToken);
  }
  return profile;
}

export function getKnowledge(signal?: AbortSignal) {
  return request<KnowledgeView>('/api/me/knowledge', { signal, cache: 'no-store' });
}

export function getLlmConfig(signal?: AbortSignal) {
  return request<LlmConfig>(llmConfigUrl, { signal, cache: 'no-store' });
}

export function saveLlmConfig(config: ModelSlotPayload) {
  return request<LlmConfig>(llmConfigUrl, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(config),
  });
}

export function deleteLlmConfig() {
  return request<void>(llmConfigUrl, { method: 'DELETE' });
}

export function saveModelSlotConfig(capability: ModelCapability, config: ModelSlotPayload) {
  return request<LlmConfig>(`${llmConfigUrl}/${capability}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(config),
  });
}

export function deleteModelSlotConfig(capability: ModelCapability) {
  return request<void>(`${llmConfigUrl}/${capability}`, { method: 'DELETE' });
}

export function testModelSlotConfig(capability: ModelCapability, config: ModelSlotPayload) {
  return request<ModelConnectivityResult>(`${llmConfigUrl}/${capability}/test`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(config),
  });
}

export interface ModelListResult {
  ok: boolean;
  models: string[];
  message: string;
}

export function listModelSlotModels(config: { capability?: ModelCapability; baseUrl: string; apiKey?: string }) {
  return request<ModelListResult>(`${llmConfigUrl}/models`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(config),
  });
}

function previewTokenExpiry(token?: string) {
  const payload = token?.split('.')[1];
  if (!payload) return undefined;
  try {
    const { exp } = JSON.parse(window.atob(payload.replace(/-/g, '+').replace(/_/g, '/')));
    return typeof exp === 'number' && Number.isFinite(exp) ? exp * 1000 : undefined;
  } catch {
    return undefined;
  }
}

function rememberPreviewToken(current: Session, token: string) {
  if (token === current.token) return;
  if ((previewTokenExpiry(token) ?? 0) >= (previewTokenExpiry(current.previewToken) ?? 0)) {
    current.previewToken = token;
  }
}

export function isPreviewTokenExpired(token?: string) {
  const expiry = previewTokenExpiry(token);
  return expiry !== undefined && expiry <= Date.now();
}

export function getPreviewToken() {
  const { previewToken } = getSession();
  return isPreviewTokenExpired(previewToken) ? undefined : previewToken;
}

export function refreshPreviewToken(previousToken?: string): Promise<string | null> {
  const current = getSession();
  if (!current.token) return Promise.resolve(null);
  const existingToken = getPreviewToken();
  if (previousToken && existingToken && existingToken !== previousToken) return Promise.resolve(existingToken);
  if (!current.previewRefresh) {
    current.previewRefresh = request<{ previewToken: string }>(previewRefreshUrl, { method: 'POST', cache: 'no-store' })
      .then(({ previewToken }) => {
        if (current !== getSession() || !previewToken) return null;
        rememberPreviewToken(current, previewToken);
        return getPreviewToken() ?? null;
      })
      .finally(() => { current.previewRefresh = undefined; });
  }
  return current.previewRefresh;
}

export function materialPreviewUrl(materialId: number, page?: number) {
  const endpoint = page === undefined ? 'content' : `pages/${page}`;
  const path = `/api/materials/${materialId}/${endpoint}`;
  const token = getPreviewToken();
  return token ? `${path}?${new URLSearchParams({ access_token: token })}` : path;
}

export interface PageTextBlock {
  type: string;
  text: string;
}

export interface PageText {
  materialId: number;
  pageNo: number;
  blocks: PageTextBlock[];
}

// 页面图片缺失时读取该页解析文本，凭证与图片地址一致。
export function getMaterialPageText(materialId: number, page: number, signal?: AbortSignal) {
  const token = getPreviewToken();
  const query = token ? `?${new URLSearchParams({ access_token: token })}` : '';
  return request<PageText>(`/api/materials/${materialId}/pages/${page}/text${query}`, { signal, cache: 'no-store' });
}

export interface MaterialAsset {
  objectKey: string;
  filename: string;
  width?: number | null;
  height?: number | null;
  sizeBytes?: number | null;
  lineNo?: number | null;
  section?: string | null;
  anchorText?: string | null;
  ocrText?: string | null;
  ocrStatus?: string | null;
}

export interface AssetOcrResult {
  materialId: number;
  recognized: number;
  skipped: number;
  failed: number;
  remaining: number;
  total: number;
}

// Markdown 材料没有页面图，直接取正文渲染。
export async function getMaterialMarkdown(materialId: number, signal?: AbortSignal) {
  const token = getPreviewToken();
  const query = token ? `?${new URLSearchParams({ access_token: token })}` : '';
  const response = await sendRequest(`/api/materials/${materialId}/content${query}`, { signal, cache: 'no-store' });
  return response.text();
}

export function listMaterialAssets(materialId: number, signal?: AbortSignal) {
  return request<MaterialAsset[]>(`/api/materials/${materialId}/assets`, { signal, cache: 'no-store' });
}

export function ocrMaterialAssets(
  materialId: number,
  options?: { maxImages?: number; filename?: string; force?: boolean; retryFailed?: boolean },
  signal?: AbortSignal,
) {
  return request<AssetOcrResult>(`/api/materials/${materialId}/assets/ocr`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(options ?? {}),
    signal,
  });
}

export function listMaterials(signal?: AbortSignal) {
  return request<Material[]>('/api/materials', { signal });
}

export function createMaterial(type: MaterialType, title: string, ocrPagesSpec?: string | null) {
  const spec = ocrPagesSpec?.trim();
  const body: { type: MaterialType; title: string; ocrPagesSpec?: string } = { type, title };
  if (spec) body.ocrPagesSpec = spec;
  return request<Material>('/api/materials', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
}

export function ocrMaterialPages(materialId: number, pagesSpec: string, signal?: AbortSignal) {
  return request<OcrPagesResult>(`/api/materials/${materialId}/ocr-pages`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ pagesSpec }),
    signal,
  });
}

export function getMaterial(materialId: number, signal?: AbortSignal) {
  return request<Material>(`/api/materials/${materialId}`, { signal });
}

export async function deleteMaterial(materialId: number): Promise<void> {
  await request<void>(`/api/materials/${materialId}`, { method: 'DELETE' });
  revokeLocalVideo(materialId);
  revokeLocalSlide(materialId);
}

export function getVideoSummary(materialId: number, signal?: AbortSignal) {
  return request<VideoSummary>(`/api/materials/${materialId}/summary`, { signal });
}

export function regenerateVideoSummary(materialId: number, signal?: AbortSignal) {
  return request<VideoSummary>(`/api/materials/${materialId}/summary/regenerate`, { method: 'POST', signal });
}

export function getVideoEmphasis(materialId: number, signal?: AbortSignal) {
  return request<VideoEmphasis>(`/api/materials/${materialId}/emphasis`, { signal });
}

export function regenerateVideoEmphasis(materialId: number, signal?: AbortSignal) {
  return request<VideoEmphasis>(`/api/materials/${materialId}/emphasis/regenerate`, { method: 'POST', signal });
}

export function prepareMaterial(materialId: number) {
  return request<Material>(`/api/materials/${materialId}/prepare`, { method: 'POST' });
}

export function importVideoFromUrl(url: string, title: string) {
  return request<Material>('/api/materials/import-video', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ url, title }),
  });
}

export function importLocalVideoPath(path: string, title?: string) {
  const body: { path: string; title?: string } = { path };
  const trimmedTitle = title?.trim();
  if (trimmedTitle) body.title = trimmedTitle;
  return request<Material>('/api/materials/local-video', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
}

export function importLocalFilePath(path: string, type?: MaterialType, title?: string) {
  const body: { path: string; type?: MaterialType; title?: string } = { path };
  if (type) body.type = type;
  const trimmedTitle = title?.trim();
  if (trimmedTitle) body.title = trimmedTitle;
  return request<Material>('/api/materials/local-file', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
}

export function isIlearnSessionExpired(error: unknown): boolean {
  return error instanceof ApiError && error.status === 409 && error.code === 'ILEARN_SESSION_EXPIRED';
}

export function getIlearnSession(signal?: AbortSignal) {
  return request<IlearnSessionView>('/api/ilearn/session', { signal, cache: 'no-store' });
}

export function loginIlearn(username: string, password: string) {
  return request<IlearnLoginResponse>('/api/ilearn/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  });
}

export async function fetchIlearnCaptchaBlob(signal?: AbortSignal): Promise<Blob> {
  const response = await sendRequest('/api/ilearn/captcha', { signal, cache: 'no-store' });
  return response.blob();
}

export function requestIlearnWechatCode(imageCaptcha: string) {
  return request<IlearnWechatCodeResponse>('/api/ilearn/wechat-code', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ imageCaptcha }),
  });
}

export function verifyIlearnLogin(imageCaptcha: string, wechatCode: string) {
  return request<IlearnVerifyResponse>('/api/ilearn/login/verify', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ imageCaptcha, wechatCode }),
  });
}

export function startIlearnQrLogin(signal?: AbortSignal) {
  return request<IlearnQrLoginStartResponse>('/api/ilearn/qr-login/start', {
    method: 'POST',
    signal,
  });
}

export function pollIlearnQrLogin(uuid: string, signal?: AbortSignal) {
  return request<IlearnQrLoginPollResponse>(`/api/ilearn/qr-login/${encodeURIComponent(uuid)}`, {
    signal,
    cache: 'no-store',
  });
}

export function logoutIlearn(): Promise<void> {
  return request<void>('/api/ilearn/session', { method: 'DELETE' });
}

export function listIlearnTerms(signal?: AbortSignal) {
  return request<IlearnTerm[]>('/api/ilearn/terms', { signal, cache: 'no-store' });
}

export function listIlearnCourses(year: string, term: string, signal?: AbortSignal) {
  const params = new URLSearchParams({ year, term });
  return request<IlearnCourse[]>(`/api/ilearn/courses?${params}`, { signal, cache: 'no-store' });
}

export function listIlearnCourseRecords(classId: string, termId: string, signal?: AbortSignal) {
  const params = new URLSearchParams({ termId });
  return request<IlearnRecord[]>(`/api/ilearn/courses/${encodeURIComponent(classId)}/records?${params}`, {
    signal,
    cache: 'no-store',
  });
}

export function importIlearnVideo(payload: IlearnImportVideoRequest) {
  return request<IlearnImportVideoResponse>('/api/ilearn/import-video', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

/** 提交后台导入任务，后端返回 202 与任务号；`request` 对任意 2xx 都按成功解析。 */
export function startIlearnImport(payload: IlearnImportVideoRequest) {
  return request<{ jobId: string }>('/api/ilearn/import', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  });
}

export function getIlearnImportJob(jobId: string, signal?: AbortSignal) {
  return request<IlearnImportJobView>(`/api/ilearn/import/jobs/${encodeURIComponent(jobId)}`, {
    signal,
    cache: 'no-store',
  });
}

export function initUpload(materialId: number, totalParts: number, payload: UploadInitPayload = {}) {
  return request<UploadSessionInfo>('/api/uploads/init', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ materialId, totalParts, ...payload }),
  });
}

export function uploadPart(uploadId: string, partNo: number, file: Blob) {
  const body = new FormData();
  body.append('file', file, 'part.bin');
  return request<{ partNo: number; received: boolean }>(
    `/api/uploads/${encodeURIComponent(uploadId)}/parts/${partNo}`,
    { method: 'PUT', body },
  );
}

export function presignUploadPart(
  uploadId: string,
  partNo: number,
  payload: PresignPartPayload = {},
  signal?: AbortSignal,
) {
  return request<PresignedUploadPart>(
    `/api/uploads/${encodeURIComponent(uploadId)}/parts/${partNo}/presign`,
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    },
  );
}

export async function putPresignedPart(url: string, file: Blob, signal?: AbortSignal): Promise<void> {
  let response: Response;
  try {
    response = await fetch(url, { method: 'PUT', body: file, signal });
  } catch (cause) {
    if (signal?.aborted) throw cause;
    throw new Error('直传分片到 MinIO 失败，请检查网络或 CORS 配置。', { cause });
  }
  if (!response.ok) {
    throw new Error(`直传分片到 MinIO 失败（HTTP ${response.status}）`);
  }
}

export function completeUpload(uploadId: string) {
  return request<{ objectKey: string }>(`/api/uploads/${encodeURIComponent(uploadId)}/complete`, {
    method: 'POST',
  });
}

export function getUploadStatus(uploadId: string, signal?: AbortSignal) {
  return request<UploadStatus>(`/api/uploads/${encodeURIComponent(uploadId)}`, {
    signal,
    cache: 'no-store',
  });
}

export function listActiveUploads(signal?: AbortSignal) {
  return request<ActiveUpload[]>('/api/uploads/active', {
    signal,
    cache: 'no-store',
  });
}

export function startRun(materialIds: number[]) {
  return request<{ runId: string; status: string }>(runsUrl, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ materialIds }),
  });
}

export function listNotes(signal?: AbortSignal): Promise<NoteSummary[]> {
  return request<NoteSummary[]>(runsUrl, { signal });
}

export function loadSamplePack(): Promise<NoteSummary> {
  return request<NoteSummary>(`${harnessUrl}/sample`, { method: 'POST' });
}

export function getRun(runId: string, signal?: AbortSignal) {
  return request<RunView>(`${runsUrl}/${encodeURIComponent(runId)}`, { signal });
}

export function getPack(runId: string, signal?: AbortSignal) {
  return request<PackView>(`${runsUrl}/${encodeURIComponent(runId)}/pack`, { signal });
}

export function getStudyProgress(runId: string, signal?: AbortSignal) {
  return request<StudyProgressView>(`${runsUrl}/${encodeURIComponent(runId)}/progress`, { signal, cache: 'no-store' });
}

export function setPointMastery(runId: string, pointId: number, mastered: boolean) {
  return request<PointMasteryResult>(`${runsUrl}/${encodeURIComponent(runId)}/points/${pointId}/mastery`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ mastered }),
  });
}

export function getFlashcardProgress(runId: string, signal?: AbortSignal): Promise<FlashcardProgressList> {
  return request<FlashcardProgressList>(`${runsUrl}/${encodeURIComponent(runId)}/flashcards/progress`, {
    signal,
    cache: 'no-store',
  });
}

export function saveFlashcardProgress(
  runId: string,
  cardKey: string,
  intervalTag: FlashcardInterval,
): Promise<FlashcardSaveResult> {
  return request<FlashcardSaveResult>(`${runsUrl}/${encodeURIComponent(runId)}/flashcards/progress`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ cardKey, intervalTag }),
  });
}

export function reorganizePack(runId: string, signal?: AbortSignal) {
  return request<PackView>(`${runsUrl}/${encodeURIComponent(runId)}/reorganize`, {
    method: 'POST',
    signal,
  });
}

export function refreshPackExamFrequency(runId: string, materialIds?: number[], signal?: AbortSignal) {
  return request<PackView>(`${runsUrl}/${encodeURIComponent(runId)}/exam-frequency/refresh`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ materialIds: materialIds ?? [] }),
    signal,
  });
}

export function askAssistant(runId: string, message: string, sessionId?: string, signal?: AbortSignal) {
  return request<AssistantReply>(`${runsUrl}/${encodeURIComponent(runId)}/assistant/chat`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ sessionId, message }),
    signal,
  });
}

export async function askAssistantStream(
  runId: string,
  message: string,
  sessionId?: string,
  handlers?: AssistantStreamHandlers,
  signal?: AbortSignal,
): Promise<AssistantReply> {
  return readAssistantStream(`${runsUrl}/${encodeURIComponent(runId)}/assistant/chat/stream`,
    { sessionId, message }, handlers, signal);
}

export function streamAssistantChat(
  runId: string | null,
  message: string,
  sessionId?: string,
  handlers?: AssistantStreamHandlers,
  signal?: AbortSignal,
): Promise<AssistantReply> {
  return readAssistantStream(`${assistantUrl}/chat/stream`, { runId, sessionId, message }, handlers, signal);
}

async function readAssistantStream(
  url: string,
  body: { runId?: string | null; sessionId?: string; message: string },
  handlers?: AssistantStreamHandlers,
  signal?: AbortSignal,
): Promise<AssistantReply> {
  signal?.throwIfAborted();
  const response = await sendRequest(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify(body),
    signal,
  });
  const interrupted = '回答流意外中断，请重试。';
  const reader = response.body?.getReader();
  if (!reader) {
    signal?.throwIfAborted();
    throw new ApiError(interrupted, 500);
  }

  const decoder = new TextDecoder('utf-8');
  let buffer = '';
  let skipLineFeed = false;
  let eventName = '';
  let dataLines: string[] = [];
  const cancelReader = () => { void reader.cancel().catch(() => {}); };
  signal?.addEventListener('abort', cancelReader, { once: true });
  try {
    while (true) {
      signal?.throwIfAborted();
      const { done, value } = await reader.read().catch(() => {
        signal?.throwIfAborted();
        throw new ApiError(interrupted, 500);
      });
      signal?.throwIfAborted();
      const chunk = decoder.decode(value, { stream: !done });
      if (chunk) {
        // 跨数据块的 CRLF 只算一次换行。
        buffer += skipLineFeed && chunk.startsWith('\n') ? chunk.slice(1) : chunk;
        skipLineFeed = chunk.endsWith('\r');
      }

      let start = 0;
      for (const ending of buffer.matchAll(/\r\n|[\r\n]/g)) {
        const line = buffer.slice(start, ending.index);
        start = ending.index + ending[0].length;
        if (line) {
          const colon = line.indexOf(':');
          const field = colon < 0 ? line : line.slice(0, colon);
          if (field !== 'event' && field !== 'data') continue;
          const fieldValue = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '');
          if (field === 'event') eventName = fieldValue;
          else dataLines.push(fieldValue);
          continue;
        }

        const event = eventName;
        const data = dataLines.join('\n');
        eventName = '';
        dataLines = [];
        if (!data) continue;
        switch (event) {
          case 'token':
          case 'delta': {
            const parsed: { text?: unknown; token?: unknown } | string | null = parseAssistantEvent(data, interrupted);
            const text = typeof parsed === 'string' ? parsed : parsed?.text ?? parsed?.token;
            if (typeof text !== 'string') throw new ApiError(interrupted, 500);
            handlers?.onDelta?.(text);
            signal?.throwIfAborted();
            break;
          }
          case 'tool_call':
          case 'tool_result': {
            const tool: AssistantToolEvent | null = parseAssistantEvent(data, interrupted);
            if (!isAssistantToolEvent(tool)) throw new ApiError(interrupted, 500);
            handlers?.onTool?.(tool);
            signal?.throwIfAborted();
            break;
          }
          case 'done': {
            const reply: AssistantReply | null = parseAssistantEvent(data, interrupted);
            if (typeof reply?.sessionId !== 'string' || typeof reply.answer !== 'string' || !Array.isArray(reply.citations)) {
              throw new ApiError(interrupted, 500);
            }
            if (reply.tools != null && (!Array.isArray(reply.tools) || !reply.tools.every(isAssistantToolEvent))) {
              throw new ApiError(interrupted, 500);
            }
            return reply;
          }
          case 'error': {
            const parsed: { error?: unknown } | null = parseAssistantEvent(data, interrupted);
            throw new ApiError(typeof parsed?.error === 'string' ? parsed.error : interrupted, 500);
          }
        }
      }
      buffer = buffer.slice(start);
      if (done) throw new ApiError(interrupted, 500);
    }
  } finally {
    signal?.removeEventListener('abort', cancelReader);
    cancelReader();
    reader.releaseLock();
  }
}

function parseAssistantEvent<T>(data: string, interrupted: string): T {
  try {
    return JSON.parse(data);
  } catch {
    throw new ApiError(interrupted, 500);
  }
}

function isAssistantToolEvent(tool: AssistantToolEvent | null): tool is AssistantToolEvent {
  return typeof tool?.callId === 'string' && typeof tool.name === 'string'
    && (tool.status === 'running' || tool.status === 'completed' || tool.status === 'failed');
}

export function listConversations(signal?: AbortSignal) {
  return request<AssistantSessionSummary[]>(`${assistantUrl}/sessions`, { signal, cache: 'no-store' });
}

export function createConversation(runId: string | null, signal?: AbortSignal) {
  return request<AssistantSessionDetail>(`${assistantUrl}/sessions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ runId }),
    signal,
  });
}

export function getConversation(sessionId: string, signal?: AbortSignal) {
  return request<AssistantSessionDetail>(`${assistantUrl}/sessions/${encodeURIComponent(sessionId)}`, {
    signal, cache: 'no-store',
  });
}

export function deleteConversation(sessionId: string, signal?: AbortSignal): Promise<void> {
  return request<void>(`${assistantUrl}/sessions/${encodeURIComponent(sessionId)}`, { method: 'DELETE', signal });
}

export function listAssistantSessions(runId: string, signal?: AbortSignal) {
  return request<AssistantSessionSummary[]>(`${runsUrl}/${encodeURIComponent(runId)}/assistant/sessions`, {
    signal,
    cache: 'no-store',
  });
}

export function getAssistantSession(runId: string, sessionId: string, signal?: AbortSignal) {
  return request<AssistantSessionDetail>(
    `${runsUrl}/${encodeURIComponent(runId)}/assistant/sessions/${encodeURIComponent(sessionId)}`,
    { signal, cache: 'no-store' },
  );
}

export function deleteAssistantSession(runId: string, sessionId: string): Promise<void> {
  return request<void>(
    `${runsUrl}/${encodeURIComponent(runId)}/assistant/sessions/${encodeURIComponent(sessionId)}`,
    { method: 'DELETE' },
  );
}

export function branchConversation(
  sessionId: string,
  messageId: number,
  runId?: string | null,
): Promise<AssistantSessionDetail> {
  const url = runId
    ? `${runsUrl}/${encodeURIComponent(runId)}/assistant/sessions/${encodeURIComponent(sessionId)}/branch`
    : `${assistantUrl}/sessions/${encodeURIComponent(sessionId)}/branch`;
  return request<AssistantSessionDetail>(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ messageId }),
  });
}

export function supplementPoint(runId: string, pointId: number, mode: SupplementMode, signal?: AbortSignal) {
  return request<PointSupplement>(`${runsUrl}/${encodeURIComponent(runId)}/points/${pointId}/supplement`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ mode }),
    signal,
  });
}

export function generatePaper(runId: string, description: string | null): Promise<PaperPair> {
  return request<PaperPair>(`${runsUrl}/${encodeURIComponent(runId)}/papers`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ description }),
  });
}

export function startPaperGeneration(runId: string, description: string | null): Promise<PaperJobStart> {
  return request<PaperJobStart>(`${runsUrl}/${encodeURIComponent(runId)}/papers/jobs`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ description }),
  });
}

export function getPaperGeneration(runId: string, jobId: string, signal?: AbortSignal): Promise<PaperJobView> {
  return request<PaperJobView>(`${runsUrl}/${encodeURIComponent(runId)}/papers/jobs/${encodeURIComponent(jobId)}`, {
    signal,
    cache: 'no-store',
  });
}

export function getPapers(runId: string, signal?: AbortSignal): Promise<PaperPair> {
  return request<PaperPair>(`${runsUrl}/${encodeURIComponent(runId)}/papers`, { signal });
}

export function getPaperPair(runId: string, paperId: number, signal?: AbortSignal): Promise<PaperPair> {
  return request<PaperPair>(`${runsUrl}/${encodeURIComponent(runId)}/papers/${paperId}`, { signal, cache: 'no-store' });
}

export function generateQuestionVariant(
  runId: string,
  paperId: number,
  questionNo: number,
  previousStems?: string[],
): Promise<VariantQuestionView> {
  return request<VariantQuestionView>(
    `${runsUrl}/${encodeURIComponent(runId)}/papers/${paperId}/questions/${questionNo}/variant`,
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ previousStems: previousStems ?? [] }),
    },
  );
}

export function submitAttempt(
  runId: string,
  paperId: number,
  answers: { questionNo: number; answer: string }[],
): Promise<Diagnosis> {
  return request<Diagnosis>(`${runsUrl}/${encodeURIComponent(runId)}/attempts`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ paperId, answers }),
  });
}

export function getDiagnosis(runId: string, signal?: AbortSignal): Promise<Diagnosis> {
  return request<Diagnosis>(`${runsUrl}/${encodeURIComponent(runId)}/diagnosis`, { signal });
}

export function getAttemptDiagnosis(runId: string, attemptId: number, signal?: AbortSignal): Promise<Diagnosis> {
  return request<Diagnosis>(`${runsUrl}/${encodeURIComponent(runId)}/attempts/${attemptId}`, { signal, cache: 'no-store' });
}

export function recognizeQuestionImages(materialId: number, questionId: number, signal?: AbortSignal) {
  return request<{ questionId: number; recognizedImages: number; skippedImages: number }>(
    `/api/materials/${materialId}/questions/${questionId}/ocr-images`,
    { method: 'POST', signal },
  );
}

export function listQuestions(materialId: number, signal?: AbortSignal) {
  return request<Question[]>(`/api/materials/${materialId}/questions`, { signal });
}

export function parseLocator(locatorJson: string | null): Record<string, unknown> {
  if (!locatorJson) return {};
  try {
    const value: unknown = JSON.parse(locatorJson);
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      return value as Record<string, unknown>;
    }
  } catch {
    return {};
  }
  return {};
}
