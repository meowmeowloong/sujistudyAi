import { useCallback, useEffect, useRef, useState } from 'react';
import { getPack, getRun } from '../api';
import type { PackView, RunView } from '../api';
import { requestFailure } from './formatters';

type StudyRun = {
  id: string | null;
  generated: boolean;
  loading: boolean;
  run: RunView | null;
  pack: PackView | null;
  failure: ReturnType<typeof requestFailure> | null;
};

export function useStudyRun(initialId: string | null, onLoaded: (pack: PackView, generated: boolean) => void) {
  const [studyRun, setStudyRun] = useState<StudyRun>({
    id: initialId, generated: false, loading: !!initialId, run: null, pack: null, failure: null,
  });
  const task = useRef<AbortController | null>(null);
  const timer = useRef<number>();
  const cancel = useCallback(() => {
    task.current?.abort();
    window.clearTimeout(timer.current);
  }, []);

  useEffect(() => cancel, [cancel]);

  const load = useCallback((id: string | null, generated = false) => {
    cancel();
    setStudyRun({ id, generated, loading: !!id, run: null, pack: null, failure: null });
    if (!id) return;

    const controller = new AbortController();
    task.current = controller;
    const { signal } = controller;

    async function poll(runId: string) {
      try {
        const run = await getRun(runId, signal);
        if (signal.aborted) return;
        setStudyRun((current) => ({ ...current, run }));
        if (run.run.status === 'PENDING' || run.run.status === 'RUNNING') {
          timer.current = window.setTimeout(() => void poll(runId), 2500);
        } else if (run.run.status === 'FAILED') {
          setStudyRun((current) => ({
            ...current,
            loading: false,
            failure: { message: '这次生成没有完成，可以返回材料库重新生成。', quotaExhausted: false },
          }));
        } else {
          const pack = await getPack(runId, signal);
          if (signal.aborted) return;
          setStudyRun((current) => ({ ...current, pack, loading: false }));
          onLoaded(pack, generated);
        }
      } catch (cause) {
        if (!signal.aborted) setStudyRun((current) => ({ ...current, loading: false, failure: requestFailure(cause) }));
      }
    }

    void poll(id);
  }, [cancel, onLoaded]);

  const updatePack = useCallback((nextPack: PackView) => {
    setStudyRun((current) => {
      const matchesRun = current.id === nextPack.pack.runId || current.pack?.pack.runId === nextPack.pack.runId;
      if (!current.id || !matchesRun) return current;
      return { ...current, pack: nextPack };
    });
  }, []);

  return { studyRun, load, updatePack };
}
