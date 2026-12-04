import type { LlmConfig, ModelCapability, ModelSlotConfig, ModelSlotsConfig } from '../api';

export const emptyModelSlot: ModelSlotConfig = {
  configured: false,
  baseUrl: null,
  model: null,
  keyMask: null,
};

export const modelCapabilities: readonly {
  slot: ModelCapability;
  title: string;
  description: string;
}[] = [
  { slot: 'chat', title: '文本对话', description: '复习笔记、模拟卷与 AI 助手' },
  { slot: 'asr', title: '语音转写', description: '音频与视频字幕' },
  { slot: 'ocr', title: '视觉识别', description: '视频关键帧与图片理解' },
  { slot: 'embedding', title: '向量嵌入', description: '语义检索与追问召回（未配自动回退二元组检索）' },
];

export type NormalizedModelSlots = Record<ModelCapability, ModelSlotConfig>;

export function normalizeModelSlots(slots?: Partial<ModelSlotsConfig> | null): NormalizedModelSlots {
  return {
    chat: slots?.chat ?? emptyModelSlot,
    asr: slots?.asr ?? emptyModelSlot,
    ocr: slots?.ocr ?? emptyModelSlot,
    embedding: slots?.embedding ?? emptyModelSlot,
  };
}

export function readUserModelSlots(config: LlmConfig): NormalizedModelSlots {
  if (!config.slots) {
    return { chat: config, asr: emptyModelSlot, ocr: emptyModelSlot, embedding: emptyModelSlot };
  }
  return normalizeModelSlots(config.slots);
}
