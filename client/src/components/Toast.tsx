import { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { CheckCircle2, Info, TriangleAlert, X } from 'lucide-react';

type Tone = 'success' | 'info' | 'error';
type Notify = (message: string, tone?: Tone) => void;
type Notice = { id: number; message: string; tone: Tone };
const ToastContext = createContext<Notify>(() => {});
const icons = { success: CheckCircle2, info: Info, error: TriangleAlert };

export const useToast = () => useContext(ToastContext);

export function ToastProvider({ children }: { children: ReactNode }) {
  const [notices, setNotices] = useState<Notice[]>([]);
  const nextId = useRef(0);
  const timers = useRef(new Map<number, number>());

  const dismiss = useCallback((id: number) => {
    window.clearTimeout(timers.current.get(id));
    timers.current.delete(id);
    setNotices((items) => items.filter((notice) => notice.id !== id));
  }, []);

  const notify = useCallback<Notify>((message, tone = 'info') => {
    const id = ++nextId.current;
    setNotices((items) => [...items.slice(-2), { id, message, tone }]);
    timers.current.set(id, window.setTimeout(() => dismiss(id), 5200));
  }, [dismiss]);

  useEffect(() => {
    const active = timers.current;
    return () => {
      for (const timer of active.values()) window.clearTimeout(timer);
      active.clear();
    };
  }, []);

  return <ToastContext.Provider value={notify}>
    {children}
    <div className="toast-stack">
      {notices.map(({ id, message, tone }) => {
        const Icon = icons[tone];
        return <div key={id} className={`toast toast-${tone}`}>
          <Icon size={18} aria-hidden="true" />
          <span role={tone === 'error' ? 'alert' : 'status'}>{message}</span>
          <button type="button" className="icon-button quiet" aria-label="关闭提示" onClick={() => dismiss(id)}>
            <X size={16} aria-hidden="true" />
          </button>
        </div>;
      })}
    </div>
  </ToastContext.Provider>;
}
