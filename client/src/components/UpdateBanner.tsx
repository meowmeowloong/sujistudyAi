import { Download } from 'lucide-react';
import type { UpdateCheckResult } from '../api';

export function safeReleaseUrl(raw: string | null | undefined): string | null {
  if (!raw) return null;
  try {
    const parsed = new URL(raw);
    return parsed.protocol === 'https:' || parsed.protocol === 'http:' ? parsed.toString() : null;
  } catch {
    return null;
  }
}

export default function UpdateBanner({
  update,
  deployMode,
  onDismiss,
}: {
  update: UpdateCheckResult;
  deployMode?: 'local' | 'cloud' | 'desktop';
  onDismiss: () => void;
}) {
  if (!update.hasUpdate || !update.latestVersion) return null;
  const installerUrl = safeReleaseUrl(update.installerUrl);
  const portableUrl = safeReleaseUrl(update.portableUrl);
  const releaseUrl = safeReleaseUrl(update.releaseUrl);
  const primaryHref = deployMode === 'desktop'
    ? (installerUrl ?? releaseUrl ?? portableUrl)
    : (releaseUrl ?? installerUrl ?? portableUrl);
  const primaryLabel = deployMode === 'desktop' && installerUrl ? '下载安装包' : '查看新版本';

  return (
    <div className="model-banner update-banner" role="status">
      <div className="model-banner-text">
        <Download size={17} aria-hidden="true" />
        <span>
          发现新版本 <strong>v{update.latestVersion}</strong>（当前 v{update.currentVersion}）
        </span>
      </div>
      <div className="model-banner-actions">
        {primaryHref && (
          <a className="button-link primary button-small" href={primaryHref} target="_blank" rel="noreferrer">
            {primaryLabel}
          </a>
        )}
        {deployMode === 'desktop' && portableUrl && (
          <a className="button-link quiet button-small" href={portableUrl} target="_blank" rel="noreferrer">
            便携版
          </a>
        )}
        {deployMode === 'desktop' && installerUrl && releaseUrl && (
          <a className="button-link quiet button-small" href={releaseUrl} target="_blank" rel="noreferrer">
            更新日志
          </a>
        )}
        <button type="button" className="quiet button-small" aria-label="忽略新版本提示" onClick={onDismiss}>
          忽略
        </button>
      </div>
    </div>
  );
}
