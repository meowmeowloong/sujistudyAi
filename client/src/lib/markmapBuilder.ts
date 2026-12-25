import type { PackPoint, PackView } from '../api';

function escapeLabel(value: string) {
  return value
    .replace(/\\/g, '\\\\')
    .replace(/\[/g, '\\[')
    .replace(/\]/g, '\\]')
    .replace(/[ \t]*[\r\n]+[ \t]*/g, ' ')
    .trim();
}

function statusBadges(pack: PackView, point: PackPoint, masteredIds: ReadonlySet<number>) {
  const badges: string[] = [];
  const pointEmphases = (pack.emphases ?? []).filter((emphasis) => emphasis.pointId === point.id);
  if (pointEmphases.some((emphasis) => emphasis.category === 'MUST_TEST')) badges.push('★必考');
  else if (pointEmphases.length > 0) badges.push('⚡重点');

  const pastExamHits = point.pastExamHits ?? 0;
  if (pastExamHits > 0) badges.push(`🔥真题${pastExamHits}份`);
  else if ((point.examHeatScore ?? 0) > 0) badges.push(`🔥热度${point.examHeatScore}`);

  if (masteredIds.has(point.id)) badges.push('✓已掌握');
  else if (point.status === 'PENDING_CONFIRM') badges.push('待确认');

  return badges;
}

export function buildPackMindmapMarkdown(pack: PackView, masteredIds: ReadonlySet<number>): string {
  const lines = [`# ${escapeLabel(pack.pack.title || '复习知识导图')}`];
  const sections = new Map<string, PackPoint[]>();
  for (const { point } of pack.points) {
    const section = point.section || '未分章节';
    const points = sections.get(section);
    if (points) points.push(point);
    else sections.set(section, [point]);
  }

  for (const [section, points] of sections) {
    const mastered = points.filter((point) => masteredIds.has(point.id)).length;
    lines.push('', `## ${escapeLabel(section)}（${mastered}/${points.length}）`, '');
    for (const point of points) {
      const badges = statusBadges(pack, point, masteredIds);
      const suffix = badges.length ? ` ${badges.join(' ')}` : '';
      lines.push(`### [${escapeLabel(point.pointName)}${suffix}](#point-${point.id})`);
    }
  }

  return lines.join('\n');
}

export function parsePointAnchorId(href: string | null | undefined): number | null {
  if (!href) return null;
  const match = /^#point-(\d+)$/.exec(href.trim());
  if (!match) return null;
  const pointId = Number(match[1]);
  return Number.isSafeInteger(pointId) ? pointId : null;
}
