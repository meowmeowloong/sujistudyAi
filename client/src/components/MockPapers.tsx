import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { BookOpen, Circle, CircleCheck, CircleX, ClipboardPlus, PenLine, Send } from 'lucide-react';
import { ApiError, generateQuestionVariant, getAttemptDiagnosis, getDiagnosis, getPaperGeneration, getPaperPair, getPapers, startPaperGeneration, submitAttempt } from '../api';
import type { Diagnosis, DiagnosisQuestion, MockQuestion, PaperJobView, PaperPair, VariantQuestionView } from '../api';
import type { PaperTarget } from '../lib/assistantLinks';
import { errorMessage, evTypeLabel, formatOptions, requestFailure } from '../lib/formatters';
import RichText from './RichText';
import { useToast } from './Toast';
import { RequestNotice, Skeleton } from './Ui';

const PAPER_POLL_INTERVAL_MS = 1500;
const paperStages: Record<PaperJobView['stage'], string> = {
  PREPARING: '准备中',
  SELECTING: '筛选考点',
  GENERATING: '生成题目',
  SAVING: '保存试卷',
  DONE: '已完成',
};

const questionStates = {
  unanswered: { label: '未答', icon: Circle },
  answered: { label: '已答', icon: PenLine },
  correct: { label: '答对', icon: CircleCheck },
  wrong: { label: '答错', icon: CircleX },
};

type GradedPaper = { paperId: number; questions: Map<number, DiagnosisQuestion> };
type AttemptReceipt = { attemptId: number; paperId: number; answers: Parameters<typeof submitAttempt>[2] };

function attemptReceiptKey(runId: string) {
  return `sujistudy.mock-attempt:${runId}`;
}

function readAttemptReceipt(runId: string): AttemptReceipt | null {
  try {
    const receipt = JSON.parse(window.sessionStorage.getItem(attemptReceiptKey(runId)) ?? 'null') as AttemptReceipt | null;
    if (!receipt || !Number.isSafeInteger(receipt.attemptId) || !Number.isSafeInteger(receipt.paperId)
      || !Array.isArray(receipt.answers) || !receipt.answers.every((entry) => entry
        && Number.isSafeInteger(entry.questionNo) && typeof entry.answer === 'string')) return null;
    return receipt;
  } catch {
    return null;
  }
}

function storeAttemptReceipt(runId: string, receipt: AttemptReceipt | null) {
  try {
    const key = attemptReceiptKey(runId);
    if (receipt) window.sessionStorage.setItem(key, JSON.stringify(receipt));
    else window.sessionStorage.removeItem(key);
  } catch {
    // The submitted result is still available in the current view when storage is unavailable.
  }
}

function gradeFor(paperId: number, diagnosis: Diagnosis): GradedPaper {
  return { paperId, questions: new Map(diagnosis.questions.map((question) => [question.questionNo, question])) };
}

function MockDiagnosis({ diagnosis, historical = false, showQuestions = false }: {
  diagnosis: Diagnosis; historical?: boolean; showQuestions?: boolean;
}) {
  const headingId = useId();

  return <section className="mock-diagnosis" aria-labelledby={headingId}>
    <h3 id={headingId}>{historical ? '批改结果' : '最近一次提交'}</h3>
    <p role="status">答对 {diagnosis.correct} ／ {diagnosis.total} 题，正确率 {Math.round(diagnosis.accuracy * 100)}%</p>
    {diagnosis.points.length > 0 && <ul className="mock-diagnosis-points">
      {diagnosis.points.map((point, index) => <li className="mock-diagnosis-point" key={point.pointName ?? index}>
        <span>{point.pointName ?? '未标注考点'}</span>
        <div className="mock-diagnosis-metrics">
          <span>错 {point.wrong} ／ 共 {point.total} 题</span>
          <span>正确率 {Math.round(point.accuracy * 100)}%</span>
          {point.weak && <span className="badge badge-failed">薄弱</span>}
          {point.frequent && <span className="badge">高频</span>}
        </div>
      </li>)}
    </ul>}
    {showQuestions && <ul className="mock-diagnosis-points" aria-label="判分明细">
      {diagnosis.questions.map(({ questionNo, reasoning, correct }) => <li className="mock-diagnosis-point" key={questionNo}>
        <strong>第 {questionNo} 题 · {correct ? '答对' : '答错'}</strong>
        {reasoning && <p>{reasoning}</p>}
      </li>)}
    </ul>}
  </section>;
}

function ReferenceAnswer({ answer, steps, answerLabel = '答案' }: Pick<MockQuestion, 'answer' | 'steps'> & {
  answerLabel?: string;
}) {
  return <>
    {answer && <div className="mock-answer"><strong>{answerLabel}</strong><RichText text={answer} /></div>}
    {steps && <div className="mock-steps"><strong>解题步骤</strong><RichText text={steps} /></div>}
  </>;
}

function normalizeChoice(value: string | null | undefined): string {
  const cleaned = (value ?? '').trim().replace(/^[\s*_`]+/, '');
  const match = cleaned.match(/^([A-Za-z])(?=$|[.．、:：)）\s])/);
  return (match ? match[1] : cleaned).replace(/[\s*_`]+$/, '').toUpperCase();
}

function variantOptionValue(label: string, index: number): string {
  return /^[a-z]$/i.test(label) ? label.toUpperCase() : String.fromCharCode(65 + index);
}

function variantAnswerMatches(
  variant: VariantQuestionView,
  options: readonly { label: string; text: string }[],
  selected: string,
): boolean {
  if (!selected.trim() || options.length === 0) return false;
  const reference = normalizeChoice(variant.answer);
  if (!reference) return false;
  if (normalizeChoice(selected) === reference) return true;
  const selectedOption = options.find(({ label }, index) => variantOptionValue(label, index) === selected);
  return selectedOption ? normalizeChoice(selectedOption.text) === reference : false;
}

function MockQuestionCard({ id, question, blank, answer, submitting, reviewed, result, reference, runId, paperId, onAnswer, onOpenSettings, onGenerationSettled }: {
  id: string;
  question: MockQuestion;
  blank: boolean;
  answer: string;
  submitting: boolean;
  reviewed: boolean;
  result?: DiagnosisQuestion;
  reference?: MockQuestion;
  runId: string;
  paperId: number;
  onAnswer: (answer: string) => void;
  onOpenSettings: () => void;
  onGenerationSettled: () => void;
}) {
  const [variant, setVariant] = useState<VariantQuestionView | null>(null);
  const [variantStems, setVariantStems] = useState<string[]>([]);
  const [variantAnswer, setVariantAnswer] = useState('');
  const [variantChecked, setVariantChecked] = useState(false);
  const [variantGenerating, setVariantGenerating] = useState(false);
  const [variantFailure, setVariantFailure] = useState<ReturnType<typeof requestFailure> | null>(null);
  const { options, fallback } = formatOptions(question.options);
  const variantOptions = variant ? formatOptions(variant.options).options : [];
  const variantObjective = variantOptions.length > 0;
  const variantCorrect = Boolean(variant && variantAnswerMatches(variant, variantOptions, variantAnswer));
  const questionLabel = `第 ${question.questionNo} 题`;
  const answerLabel = `${questionLabel}作答`;
  const { pointName, materialId, page, question: sourceQuestion, evType, ...otherSource } = question.source ?? {};
  const source = [
    pointName && `考点 ${pointName}`,
    materialId && `材料 ${materialId}`,
    page && `第 ${page} 页`,
    sourceQuestion && `题号 ${sourceQuestion}`,
    evType && evTypeLabel({ evType }),
    ...Object.entries(otherSource).map(([key, value]) => `${key} ${value}`),
  ].filter(Boolean).join(' · ');

  async function requestVariant() {
    if (variantGenerating) return;
    setVariantGenerating(true);
    setVariantFailure(null);
    setVariantChecked(false);
    try {
      const next = await generateQuestionVariant(runId, paperId, question.questionNo, variantStems);
      setVariant(next);
      setVariantAnswer('');
      setVariantChecked(false);
      setVariantStems((stems) => (stems.includes(next.stem) ? stems : [...stems, next.stem]));
    } catch (cause) {
      const notice = requestFailure(cause);
      setVariantFailure(cause instanceof ApiError && cause.status === 429 && !notice.quotaExhausted
        ? { message: notice.message || '今日免费额度已用完，请在设置中填写自己的 API Key。', quotaExhausted: true }
        : notice);
    } finally {
      setVariantGenerating(false);
      onGenerationSettled();
    }
  }

  return <article className="point-card mock-question" id={id} tabIndex={-1} aria-label={questionLabel}>
    <h3>{questionLabel} <span className="badge">{question.questionType}</span></h3>
    <RichText text={question.stem} className="mock-stem" />
    {fallback && <RichText text={fallback} />}
    {(!blank || reviewed) && <>
      {options.length > 0 && <ul className="mock-options" aria-label="选项">
        {options.map(({ label, text }, index) => <li key={`${label}-${index}`}>
          <span className="mock-option-label">{label}．</span>
          <RichText text={text} className="mock-option-content" />
        </li>)}
      </ul>}
      {!blank && <ReferenceAnswer answer={question.answer} steps={question.steps} />}
    </>}
    {source && <p className="mock-source muted">出处：{source}</p>}
    {blank && !reviewed && (options.length > 0
      ? <div className="mock-answer-options" role="radiogroup" aria-label={answerLabel}>
          {options.map(({ label, text }, index) => {
            const optionId = `${id}-option-${index}`;
            const value = /^[a-z]$/i.test(label) ? label.toUpperCase() : String.fromCharCode(65 + index);
            return <div className="mock-answer-option" key={optionId}>
              <input type="radio" id={optionId} name={id} value={value} disabled={submitting}
                checked={answer === value} aria-labelledby={`${optionId}-label ${optionId}-content`}
                onChange={() => onAnswer(value)} />
              <label className="mock-option-label" id={`${optionId}-label`} htmlFor={optionId}>{label}．</label>
              <div className="mock-option-content" id={`${optionId}-content`}><RichText text={text} /></div>
            </div>;
          })}
        </div>
      : <textarea className="mock-writing-area" aria-label={answerLabel} placeholder="写下你的答案"
          value={answer} disabled={submitting} onChange={(event) => onAnswer(event.target.value)} />)}
    {result && <p className={`mock-question-result ${result.correct ? 'badge-done' : 'badge-failed'}`}>
      {result.correct ? <CircleCheck aria-hidden="true" size={16} /> : <CircleX aria-hidden="true" size={16} />}
      <span>{result.correct ? '答对' : '答错'}{result.reasoning && `：${result.reasoning}`}</span>
    </p>}
    {result?.correct === false && <>
      <details className="mock-review">
        <summary>查看参考答案与步骤</summary>
        {reference && (reference.answer || reference.steps)
          ? <ReferenceAnswer answer={reference.answer} steps={reference.steps} answerLabel="参考答案" />
          : <p className="muted">暂无参考答案与解题步骤。</p>}
      </details>
      <div className="mock-variant-actions">
        <button type="button" className="mock-variant-trigger glass" disabled={variantGenerating}
          onClick={() => void requestVariant()}>
          <ClipboardPlus aria-hidden="true" size={15} />一键出变式题重练
        </button>
      </div>
      {variantGenerating && <p className="muted mock-variant-loading" role="status">正在生成变式题…</p>}
      {variantFailure && <RequestNotice failure={variantFailure} onOpenSettings={onOpenSettings} />}
      {variant && <section className="mock-variant-card glass" aria-label="变式题重练">
        <header className="mock-variant-header">
          <span className="badge mock-variant-badge">{variant.questionType}</span>
          <span className="muted">变式题重练</span>
        </header>
        <RichText text={variant.stem} className="mock-variant-stem" />
        {variantObjective
          ? <div className="mock-variant-options" role="radiogroup" aria-label="变式题选项">
              {variantOptions.map(({ label, text }, optionIndex) => {
                const optionId = `${id}-variant-option-${optionIndex}`;
                const value = variantOptionValue(label, optionIndex);
                return <div className="mock-variant-option" key={optionId}>
                  <input type="radio" id={optionId} name={`${id}-variant`} value={value}
                    checked={variantAnswer === value}
                    aria-labelledby={`${optionId}-label ${optionId}-content`}
                    onChange={() => { setVariantAnswer(value); setVariantChecked(false); }} />
                  <label className="mock-option-label" id={`${optionId}-label`} htmlFor={optionId}>{label}．</label>
                  <div className="mock-option-content" id={`${optionId}-content`}><RichText text={text} /></div>
                </div>;
              })}
            </div>
          : <textarea className="mock-variant-textarea" aria-label="变式题作答" placeholder="写下你的答案"
              value={variantAnswer}
              onChange={(event) => { setVariantAnswer(event.target.value); setVariantChecked(false); }} />}
        <div className="mock-variant-controls">
          <button type="button" className="primary mock-variant-check" onClick={() => setVariantChecked(true)}>核对答案</button>
          <button type="button" className="mock-variant-next" disabled={variantGenerating}
            onClick={() => void requestVariant()}>再练一题</button>
        </div>
        {variantChecked && <div className="mock-variant-result">
          {variantObjective && <p className={`mock-variant-feedback ${variantCorrect ? 'mock-variant-feedback--correct' : 'mock-variant-feedback--review'}`} role="status">
            {variantCorrect ? '回答正确' : '对照解析巩固'}
          </p>}
          <div className="mock-variant-reference">
            <ReferenceAnswer answer={variant.answer} steps={variant.steps} answerLabel="参考答案" />
          </div>
        </div>}
      </section>}
    </>}
  </article>;
}

function PaperProgress({ progress }: { progress: PaperJobView }) {
  const { stage, percent, elapsedMs, estimatedMs } = progress;
  const elapsed = Math.max(0, Math.round(elapsedMs / 1000));
  const remaining = Math.max(0, Math.ceil((estimatedMs - elapsedMs) / 1000));
  return <div className="paper-progress">
    <strong>{paperStages[stage]} · {percent}%</strong>
    <progress className="paper-progress-meter" max={100} value={percent} aria-label="模拟卷生成进度" />
    <p role="status">已用 {elapsed} 秒 · {elapsedMs >= estimatedMs
      ? '已超出预计时间，仍在生成'
      : `预计还需 ${remaining} 秒`}</p>
  </div>;
}

export default function MockPapers({ id, runId, active, target, onOpenSettings, onGenerationSettled }: {
  id?: string;
  runId: string;
  active: boolean;
  target?: PaperTarget | null;
  onOpenSettings: () => void;
  onGenerationSettled: () => void;
}) {
  const [description, setDescription] = useState('');
  const [papers, setPapers] = useState<PaperPair | null>(null);
  const [variant, setVariant] = useState<keyof PaperPair>(target?.attemptId ? 'blank' : 'answer');
  const [loading, setLoading] = useState(false);
  const [generating, setGenerating] = useState(!!target?.jobId && !target.paperId);
  const [jobId, setJobId] = useState<string | null>(target?.paperId ? null : target?.jobId ?? null);
  const [progress, setProgress] = useState<PaperJobView | null>(null);
  const [loadError, setLoadError] = useState('');
  const [generateError, setGenerateError] = useState<ReturnType<typeof requestFailure> | null>(null);
  const [answers, setAnswers] = useState<Record<number, string>>({});
  const [gradedPaper, setGradedPaper] = useState<GradedPaper | null>(null);
  const [diagnosis, setDiagnosis] = useState<Diagnosis | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState<ReturnType<typeof requestFailure> | null>(null);
  const [diagnosisError, setDiagnosisError] = useState('');
  const [wrongOnly, setWrongOnly] = useState(false);
  const [jumpQuestionId, setJumpQuestionId] = useState<string | null>(null);
  const diagnosisRequest = useRef<AbortController | null>(null);
  const draftChanged = useRef(false);
  const viewId = useId();
  const toast = useToast();
  const selectedPaperId = target?.paperId;
  const selectedAttemptId = target?.attemptId;
  const paper = papers?.[variant];
  const blank = variant === 'blank';
  const historicalGrade = selectedAttemptId && selectedPaperId && diagnosis
    ? gradeFor(selectedPaperId, diagnosis) : null;
  const grade = historicalGrade ?? gradedPaper;
  const questionResults = blank && grade && grade.paperId === paper?.id ? grade.questions : null;
  const references = new Map(papers?.answer.questions.map((question) => [question.questionNo, question]));
  const questions = paper?.questions ?? [];
  const total = questions.length;
  const completed = questions.filter(({ questionNo }) => answers[questionNo]?.trim()).length;
  const visibleQuestions = wrongOnly && questionResults
    ? questions.filter(({ questionNo }) => questionResults.get(questionNo)?.correct === false)
    : questions;

  useEffect(() => {
    if (!active || papers || generating || (target && !selectedPaperId)) return;
    const controller = new AbortController();
    setLoading(true);
    setLoadError('');

    async function loadPaperPair() {
      try {
        const result = selectedPaperId ? await getPaperPair(runId, selectedPaperId, controller.signal)
          : await getPapers(runId, controller.signal);
        if (!controller.signal.aborted) setPapers(result);
      } catch (cause) {
        if (!controller.signal.aborted) setLoadError(errorMessage(cause));
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    }

    void loadPaperPair();
    return () => controller.abort();
  }, [active, generating, papers, runId, selectedPaperId, target]);

  useEffect(() => {
    if (!active || (target && !selectedAttemptId)) return;
    const controller = new AbortController();
    diagnosisRequest.current = controller;
    setDiagnosisError('');
    const request = selectedAttemptId ? getAttemptDiagnosis(runId, selectedAttemptId, controller.signal)
      : getDiagnosis(runId, controller.signal);
    void request.then((result) => {
      if (!controller.signal.aborted) setDiagnosis(result);
    }).catch((cause: unknown) => {
      if (controller.signal.aborted || (!selectedAttemptId && cause instanceof ApiError && cause.status === 404)) return;
      setDiagnosisError(errorMessage(cause));
    });
    return () => controller.abort();
  }, [active, runId, selectedAttemptId, target]);

  useLayoutEffect(() => {
    const blankPaper = papers?.blank;
    if (!active || !blankPaper || !diagnosis || gradedPaper || submitting || draftChanged.current) return;
    const receipt = readAttemptReceipt(runId);
    if (!receipt || receipt.attemptId !== diagnosis.attemptId || receipt.paperId !== blankPaper.id) return;

    const submittedAnswers = Object.fromEntries(receipt.answers.map(({ questionNo, answer }) => [questionNo, answer]));
    if (receipt.answers.length !== blankPaper.questions.length
      || !blankPaper.questions.every(({ questionNo }) => Object.hasOwn(submittedAnswers, questionNo))) return;
    setAnswers(submittedAnswers);
    setGradedPaper(gradeFor(blankPaper.id, diagnosis));
  }, [active, diagnosis, gradedPaper, papers, runId, submitting]);

  useLayoutEffect(() => {
    if (!active || !blank || !jumpQuestionId) return;
    const target = document.getElementById(jumpQuestionId);
    const reduceMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
    target?.focus({ preventScroll: true });
    target?.scrollIntoView?.({ block: 'start', behavior: reduceMotion ? 'instant' : 'smooth' });
    setJumpQuestionId(null);
  }, [active, blank, jumpQuestionId]);

  useEffect(() => {
    if (!active || !jobId) return;
    const currentJobId = jobId;
    const controller = new AbortController();
    const { signal } = controller;
    let timer: number;

    async function poll() {
      try {
        const result = await getPaperGeneration(runId, currentJobId, signal);
        if (signal.aborted) return;
        setProgress(result);
        if (result.status === 'RUNNING') {
          timer = window.setTimeout(poll, PAPER_POLL_INTERVAL_MS);
          return;
        }
        if (result.status === 'FAILED' || !result.papers) {
          throw new ApiError(result.error ?? '生成失败', 500);
        }

        if (currentJobId !== target?.jobId) storeAttemptReceipt(runId, null);
        draftChanged.current = false;
        setPapers(result.papers);
        setVariant('answer');
        setAnswers({});
        setGradedPaper(null);
        setWrongOnly(false);
        setSubmitError(null);
        toast('模拟卷已生成。', 'success');
      } catch (cause) {
        if (signal.aborted) return;
        const error = cause instanceof ApiError && cause.status === 404
          ? new ApiError('生成任务已失效，请重新生成', 404)
          : cause;
        setGenerateError(requestFailure(error));
      }

      setJobId(null);
      setProgress(null);
      setGenerating(false);
      onGenerationSettled();
    }

    timer = window.setTimeout(poll, PAPER_POLL_INTERVAL_MS);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [active, jobId, onGenerationSettled, runId, target?.jobId, toast]);

  async function generate() {
    if (!active || loading || generating || submitting) return;
    setGenerating(true);
    setGenerateError(null);
    setLoadError('');
    try {
      const start = await startPaperGeneration(runId, description.trim() || null);
      setProgress({
        status: 'RUNNING', stage: 'PREPARING', percent: 5, elapsedMs: 0,
        estimatedMs: start.estimatedMs, error: null, papers: null,
      });
      setJobId(start.jobId);
    } catch (cause) {
      setGenerateError(requestFailure(cause));
      setGenerating(false);
      onGenerationSettled();
    }
  }

  function updateAnswer(questionNo: number, answer: string) {
    if (submitting || answer === (answers[questionNo] ?? '')) return;
    if (!draftChanged.current) {
      draftChanged.current = true;
      storeAttemptReceipt(runId, null);
    }
    setAnswers((current) => ({ ...current, [questionNo]: answer }));
    setGradedPaper(null);
    setWrongOnly(false);
    setSubmitError(null);
  }

  async function submit() {
    if (!papers || !blank || generating || submitting) return;
    const blankPaper = papers.blank;
    const submittedAnswers = blankPaper.questions.map(({ questionNo }) => ({ questionNo, answer: answers[questionNo] ?? '' }));
    setSubmitting(true);
    setSubmitError(null);
    try {
      const result = await submitAttempt(runId, blankPaper.id, submittedAnswers);
      diagnosisRequest.current?.abort();
      draftChanged.current = false;
      storeAttemptReceipt(runId, { attemptId: result.attemptId, paperId: blankPaper.id, answers: submittedAnswers });
      setDiagnosis(result);
      setGradedPaper(gradeFor(blankPaper.id, result));
      setDiagnosisError('');
      toast('作答已判分。', 'success');
    } catch (cause) {
      setSubmitError(requestFailure(cause));
    } finally {
      setSubmitting(false);
    }
  }

  function questionId(questionNo: number) {
    return `${viewId}-question-${questionNo}`;
  }

  function jumpToQuestion(questionNo: number) {
    if (wrongOnly && questionResults?.get(questionNo)?.correct !== false) setWrongOnly(false);
    setJumpQuestionId(questionId(questionNo));
  }

  return <div className="mock-panel" id={id} tabIndex={target ? -1 : undefined} hidden={!active}>
    {!selectedAttemptId && <form className="mock-form" onSubmit={(event) => {
      event.preventDefault();
      void generate();
    }}>
      <label htmlFor={`${viewId}-description`}>出题要求（选填）</label>
      <div className="form-row">
        <input id={`${viewId}-description`} placeholder="只考 TCP 与 HTTP，难度接近期末"
          value={description} onChange={(event) => setDescription(event.target.value)} />
      </div>
      <div className="mock-heading">
        <button type="submit" className="primary" disabled={loading || generating || submitting}>
          <ClipboardPlus aria-hidden="true" size={17} />生成模拟卷
        </button>
        {!generating && !description.trim() && <span className="muted">将按默认模板出题</span>}
      </div>
    </form>}
    {loading && <Skeleton label="正在加载模拟卷…" />}
    {generating && progress && <PaperProgress progress={progress} />}
    {generateError && <RequestNotice failure={generateError} onOpenSettings={onOpenSettings} />}
    {loadError === '尚未生成模拟卷' ? <p className="muted">还没有模拟卷。</p>
      : loadError && <p className="error" role="alert">{loadError}</p>}
    {diagnosisError && <p className="error" role="alert">{diagnosisError}</p>}
    {selectedAttemptId && diagnosis && <MockDiagnosis diagnosis={diagnosis} historical showQuestions={!paper} />}
    {paper && <>
      <div className="mock-heading" role="group" aria-label="模拟卷版本">
        <button type="button" aria-pressed={!blank} onClick={() => setVariant('answer')}>
          <BookOpen aria-hidden="true" size={16} />附答案
        </button>
        <button type="button" aria-pressed={blank} onClick={() => setVariant('blank')}>
          <PenLine aria-hidden="true" size={16} />留白作答
        </button>
      </div>
      {paper.description && <p className="muted preserve">{paper.description}</p>}
      {blank && !selectedAttemptId && <div className="mock-progress">
        <div className="mock-progress-heading">
          <strong>作答进度</strong>
          <span aria-live="polite">已答 {completed} ／ 共 {total} 题</span>
        </div>
        <progress className="mock-progress-track" aria-label="作答进度" max={Math.max(total, 1)} value={completed} />
        <nav className="mock-question-nav" aria-label="题号跳转">
          {questions.map(({ questionNo }) => {
            const result = questionResults?.get(questionNo);
            const state = result ? (result.correct ? 'correct' : 'wrong') : answers[questionNo]?.trim() ? 'answered' : 'unanswered';
            const { label, icon: Icon } = questionStates[state];
            return <button className="mock-question-jump" key={questionNo} type="button" data-state={state}
              aria-label={`第 ${questionNo} 题，${label}`} onClick={() => jumpToQuestion(questionNo)}>
              {questionNo}<Icon aria-hidden="true" size={14} />
            </button>;
          })}
        </nav>
      </div>}
      {questionResults && <div className="mock-filter" role="group" aria-label="题目筛选">
        <button type="button" aria-pressed={!wrongOnly} onClick={() => setWrongOnly(false)}>全部题目</button>
        <button type="button" aria-pressed={wrongOnly} onClick={() => setWrongOnly(true)}>只看错题</button>
      </div>}
      {wrongOnly && questionResults && visibleQuestions.length === 0 && <p className="muted" role="status">这次没有错题。</p>}
      <div className="point-group">
        {visibleQuestions.map((question) => <MockQuestionCard key={`${paper.id}-${question.questionNo}`}
          id={questionId(question.questionNo)} question={question} blank={blank} submitting={submitting}
          reviewed={!!selectedAttemptId}
          answer={answers[question.questionNo] ?? ''} onAnswer={(answer) => updateAnswer(question.questionNo, answer)}
          result={questionResults?.get(question.questionNo)} reference={references.get(question.questionNo)}
          runId={runId} paperId={paper.id} onOpenSettings={onOpenSettings}
          onGenerationSettled={onGenerationSettled} />)}
      </div>
      {blank && !selectedAttemptId && <>
        <button type="button" className="primary" disabled={generating || submitting} onClick={() => void submit()}>
          <Send aria-hidden="true" size={16} />提交作答
        </button>
        {submitting && <p className="muted" role="status">正在判分…</p>}
        {submitError && <RequestNotice failure={submitError} onOpenSettings={onOpenSettings} />}
        {diagnosis && <MockDiagnosis diagnosis={diagnosis} />}
      </>}
    </>}
  </div>;
}
