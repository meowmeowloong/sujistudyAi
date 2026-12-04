import { expect, it } from 'vitest';
import { inferMaterialType } from './materials';

it('根据最后一段扩展名识别视频和课件', () => {
  for (const filename of ['录屏.MP4', 'lecture.webm', 'A.b.mkv']) {
    expect(inferMaterialType(filename)).toBe('VIDEO');
  }
  for (const filename of ['课程.PPT', '课程.pptx']) {
    expect(inferMaterialType(filename)).toBe('SLIDE');
  }
  expect(inferMaterialType('无扩展名')).toBeUndefined();
  expect(inferMaterialType('资料.dat')).toBeUndefined();
});

it('按文档、压缩包和图片的文件名识别材料类型', () => {
  for (const filename of ['图文.pdf', '笔记.DOCX', '课堂笔记.md', '课程.markdown', '记录.txt', '课件.pptx.zip', '示意图.webp']) {
    expect(inferMaterialType(filename)).toBe('LECTURE_PDF');
  }
  for (const filename of ['期末真题.md', '期中试卷.ZIP', '试卷.png']) {
    expect(inferMaterialType(filename)).toBe('PAST_EXAM');
  }
  for (const filename of ['章节习题.txt', '课堂练习.jpg', '随堂测验.jpeg']) {
    expect(inferMaterialType(filename)).toBe('QUIZ');
  }
  expect(inferMaterialType('第四周作业.zip')).toBe('ASSIGNMENT');
});
