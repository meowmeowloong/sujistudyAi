import { ListVideo, X } from 'lucide-react';
import { useId, useLayoutEffect, useRef } from 'react';
import type { MouseEvent, RefObject } from 'react';
import type { Material } from '../api';
import VideoSummaryPreview from './VideoSummaryPreview';

function isBackdropHit(event: MouseEvent<HTMLDialogElement>) {
  if (event.target !== event.currentTarget) return false;
  const { left, right, top, bottom } = event.currentTarget.getBoundingClientRect();
  const { clientX, clientY } = event;
  return clientX < left || clientX >= right || clientY < top || clientY >= bottom;
}

export default function VideoSummaryModal({ material, trigger, fallbackFocus, onClose }: {
  material: Material;
  trigger: HTMLElement;
  fallbackFocus?: RefObject<HTMLElement>;
  onClose: () => void;
}) {
  const id = useId();
  const dialogRef = useRef<HTMLDialogElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const pressedBackdrop = useRef(false);

  useLayoutEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    dialog.showModal();
    closeButton.current?.focus({ preventScroll: true });
    return () => {
      if (dialog.open) dialog.close();
      const anchor = trigger.isConnected && !trigger.closest('[hidden]') ? trigger : fallbackFocus?.current;
      anchor?.focus({ preventScroll: true });
    };
  }, [trigger, fallbackFocus]);

  function closeFromBackdrop(event: MouseEvent<HTMLDialogElement>) {
    const wasPressedOnBackdrop = pressedBackdrop.current;
    pressedBackdrop.current = false;
    if (wasPressedOnBackdrop && isBackdropHit(event)) onClose();
  }

  return <dialog ref={dialogRef} className="video-summary-modal" aria-labelledby={`${id}-title`}
    aria-describedby={`${id}-material`}
    onMouseDown={(event) => { pressedBackdrop.current = isBackdropHit(event); }}
    onClick={closeFromBackdrop}
    onCancel={(event) => { event.preventDefault(); onClose(); }}>
    <header className="video-summary-header">
      <div>
        <h2 id={`${id}-title`}><ListVideo aria-hidden="true" />视频总结</h2>
        <p id={`${id}-material`} className="muted">{material.title}</p>
      </div>
      <button ref={closeButton} type="button" className="icon-button quiet" aria-label="关闭视频总结"
        onClick={onClose}><X aria-hidden="true" /></button>
    </header>
    <VideoSummaryPreview material={material} />
  </dialog>;
}
