import { useEffect, useMemo, useState } from 'react';
import { ChevronLeft, ChevronRight, Download, RefreshCw } from 'lucide-react';
import { getFlashcardProgress, saveFlashcardProgress } from '../api';
import type { FlashcardInterval, FlashcardProgressItem, PackView } from '../api';
import { buildPackFlashcards, downloadAnkiCsv, isFlashcardDue } from '../lib/flashcards';
import { errorMessage } from '../lib/formatters';
import RichText from './RichText';
import { Skeleton } from './Ui';

type FlashcardFilter = 'all' | 'due';

const intervalOptions: { tag: FlashcardInterval; label: string }[] = [
  { tag: 'TODAY', label: '今天再看' },
  { tag: 'THREE_DAYS', label: '3 天后' },
  { tag: 'SEVEN_DAYS', label: '7 天后' },
];

function toProgressMap(items: readonly FlashcardProgressItem[]): Record<string, FlashcardProgressItem> {
  const map: Record<string, FlashcardProgressItem> = {};
  for (const item of items) map[item.cardKey] = item;
  return map;
}

export default function FlashcardsView({ pack, active }: { pack: PackView; active: boolean }) {
  const runId = pack.pack.runId;
  const cards = useMemo(() => buildPackFlashcards(pack), [pack]);
  const [progress, setProgress] = useState<Record<string, FlashcardProgressItem>>({});
  const [loading, setLoading] = useState(active);
  const [loadError, setLoadError] = useState('');
  const [reloadCount, setReloadCount] = useState(0);
  const [filter, setFilter] = useState<FlashcardFilter>('all');
  const [index, setIndex] = useState(0);
  const [flipped, setFlipped] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');

  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    setLoading(true);
    setLoadError('');
    getFlashcardProgress(runId, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      setProgress(toProgressMap(result?.items ?? []));
      setIndex(0);
      setFlipped(false);
      setSaveError('');
    }).catch((cause: unknown) => {
      if (controller.signal.aborted) return;
      setLoadError(errorMessage(cause) || '加载闪卡进度失败，可先本地复习。');
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [active, reloadCount, runId]);

  const dueCards = cards.filter((card) => isFlashcardDue(progress[card.cardKey]));
  const visibleCards = filter === 'due' ? dueCards : cards;
  const safeIndex = visibleCards.length > 0 ? Math.min(Math.max(index, 0), visibleCards.length - 1) : 0;
  const currentCard = visibleCards[safeIndex];
  const position = currentCard ? safeIndex + 1 : 0;
  const visibleTags = currentCard ? currentCard.tags.filter((tag) => tag !== currentCard.section) : [];

  function selectFilter(next: FlashcardFilter) {
    setFilter(next);
    setIndex(0);
    setFlipped(false);
    setSaveError('');
  }

  function moveCard(delta: number) {
    if (visibleCards.length === 0) return;
    setIndex(Math.min(Math.max(safeIndex + delta, 0), visibleCards.length - 1));
    setFlipped(false);
    setSaveError('');
  }

  async function rateCurrent(intervalTag: FlashcardInterval) {
    if (!currentCard || saving) return;
    const card = currentCard;
    const currentIndex = safeIndex;
    setSaving(true);
    setSaveError('');
    try {
      const result = await saveFlashcardProgress(runId, card.cardKey, intervalTag);
      const nextProgress = { ...progress };
      for (const item of result?.items ?? []) nextProgress[item.cardKey] = item;
      if (result?.item) nextProgress[result.item.cardKey] = result.item;
      setProgress(nextProgress);
      setFlipped(false);

      if (filter === 'due') {
        const remaining = cards.filter((entry) => isFlashcardDue(nextProgress[entry.cardKey]));
        if (remaining.length === 0) {
          setIndex(0);
        } else if (remaining.some((entry) => entry.cardKey === card.cardKey)) {
          const currentPos = remaining.findIndex((entry) => entry.cardKey === card.cardKey);
          setIndex((currentPos + 1) % remaining.length);
        } else {
          setIndex(Math.min(currentIndex, remaining.length - 1));
        }
      } else {
        setIndex((currentIndex + 1) % Math.max(cards.length, 1));
      }
    } catch (cause) {
      setSaveError(errorMessage(cause) || '保存复习进度失败，请重试。');
    } finally {
      setSaving(false);
    }
  }

  return <section className="flashcards-panel" aria-label="闪卡复习">
    {loadError && !loading && <div className="flashcards-notice glass" role="alert">
      <span>{loadError}</span>
      <button type="button" className="flashcards-retry" onClick={() => setReloadCount((count) => count + 1)}>
        <RefreshCw aria-hidden="true" size={15} />重试
      </button>
    </div>}
    {loading ? <Skeleton label="正在加载闪卡进度…" /> : <>
      <div className="flashcards-toolbar">
        <div className="flashcards-filter" role="group" aria-label="闪卡筛选">
          <button type="button" aria-pressed={filter === 'all'} onClick={() => selectFilter('all')}>全部卡片</button>
          <button type="button" aria-pressed={filter === 'due'} onClick={() => selectFilter('due')}>今日待复习</button>
        </div>
        <span className="flashcards-progress-summary" role="status" aria-live="polite">
          第 {position} / {visibleCards.length} 张 · 今日待复习 {dueCards.length} 张
        </span>
        <button type="button" className="flashcards-export" disabled={cards.length === 0}
          onClick={() => downloadAnkiCsv(cards, pack.pack.title)}>
          <Download aria-hidden="true" size={15} />导出 Anki CSV
        </button>
      </div>
      {currentCard ? <article className="flashcards-stage glass" aria-label={`闪卡 ${position} / ${visibleCards.length}`}>
        <header className="flashcards-card-header">
          <span className="flashcards-card-section">{currentCard.section}</span>
          {visibleTags.length > 0 && <ul className="flashcards-tags" role="list" aria-label="卡片标签">
            {visibleTags.map((tag) => <li className="flashcards-tag" key={tag}>{tag}</li>)}
          </ul>}
        </header>
        {!flipped ? <div className="flashcards-face flashcards-face-front">
          <p className="flashcards-front-text preserve">{currentCard.front}</p>
          <button type="button" className="primary flashcards-flip"
            onClick={() => { setFlipped(true); setSaveError(''); }}>点击翻看答案</button>
        </div> : <div className="flashcards-face flashcards-face-back">
          <RichText text={currentCard.back} />
          {saveError && <p className="error" role="alert">{saveError}</p>}
          <div className="flashcards-intervals" role="group" aria-label="下次复习间隔">
            {intervalOptions.map(({ tag, label }) => <button type="button" key={tag}
              className={`flashcards-interval flashcards-interval--${tag.toLocaleLowerCase()}`}
              disabled={saving} onClick={() => void rateCurrent(tag)}>{label}</button>)}
          </div>
          <button type="button" className="quiet flashcards-flip" disabled={saving}
            onClick={() => { setFlipped(false); setSaveError(''); }}>翻回正面</button>
        </div>}
        <footer className="flashcards-nav">
          <button type="button" onClick={() => moveCard(-1)} disabled={saving || safeIndex <= 0}>
            <ChevronLeft aria-hidden="true" size={16} />上一张
          </button>
          <button type="button" onClick={() => moveCard(1)} disabled={saving || safeIndex >= visibleCards.length - 1}>
            下一张<ChevronRight aria-hidden="true" size={16} />
          </button>
        </footer>
      </article> : <p className="muted">{filter === 'due' && cards.length > 0 ? '今日暂无待复习闪卡。' : '暂无闪卡。'}</p>}
    </>}
  </section>;
}
