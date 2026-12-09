import type { MaterialType } from '../api';

export const materialTypes: Record<MaterialType, { label: string; description: string }> = {
  VIDEO: { label: '视频', description: '课堂录像、课程录屏。' },
  LECTURE_PDF: { label: '讲义与笔记', description: '课堂讲义、手写或电子笔记。' },
  SLIDE: { label: '课件', description: 'PPT 或演示文稿。' },
  QUIZ: { label: '习题与测验', description: '章节习题、随堂测验。' },
  PAST_EXAM: { label: '真题', description: '历年试卷。' },
  ASSIGNMENT: { label: '作业', description: '课后作业与提交材料。' },
};

export const stageLabels: Record<string, string> = {
  TRANSCODE: '转码中',
  TRANSCRIBE: '转写中',
  FRAMES: '抽帧识别中',
  SUMMARY: '总结生成中',
  EXTRACT: '文档解析中',
  QUESTIONS: '题目解析中',
  DONE: '预处理完成',
};

const videoExtensions = new Set(['mp4', 'webm', 'mov', 'm4v', 'mkv', 'avi', 'flv', 'wmv', 'mpeg', 'mpg', 'ts', 'm2ts', '3gp', 'ogv']);
const imageExtensions = new Set(['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp']);
const documentExtensions = new Set(['pdf', 'docx', 'md', 'markdown', 'txt', 'zip']);

export function isMarkdownTitle(title: string | null | undefined): boolean {
  return /\.(md|markdown)$/i.test((title ?? '').trim());
}

export function inferMaterialType(filename: string): MaterialType | undefined {
  const extension = filename.match(/\.([^.\\/]+)$/)?.[1].toLowerCase();
  if (!extension) return;
  if (videoExtensions.has(extension)) return 'VIDEO';
  if (extension === 'ppt' || extension === 'pptx') return 'SLIDE';
  // 单张图片由后端按对象头识别并走视觉模型转写题干，归到真题与练习分组，便于直接抽出题目。
  if (imageExtensions.has(extension)) return questionTypeOf(filename) ?? 'PAST_EXAM';
  if (!documentExtensions.has(extension)) return;
  return questionTypeOf(filename) ?? 'LECTURE_PDF';
}

function questionTypeOf(filename: string): MaterialType | undefined {
  if (/真题|试卷/.test(filename)) return 'PAST_EXAM';
  if (/习题|练习|测验/.test(filename)) return 'QUIZ';
  if (/作业/.test(filename)) return 'ASSIGNMENT';
  return undefined;
}
