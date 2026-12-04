export async function copyText(text: string) {
  try {
    if (navigator.clipboard) {
      await navigator.clipboard.writeText(text);
      return;
    }
  } catch {
    // The legacy copy path also works with the HTTP deployment.
  }

  const active = document.activeElement;
  const field = document.createElement('textarea');
  field.value = text;
  field.readOnly = true;
  field.className = 'visually-hidden';
  // A modal dialog makes elements outside it inert.
  (active?.closest('dialog[open]') ?? document.body).append(field);
  try {
    field.select();
    if (!document.execCommand?.('copy')) throw new Error('复制失败，请手动复制。');
  } finally {
    field.remove();
    if (active instanceof HTMLElement) active.focus({ preventScroll: true });
  }
}
