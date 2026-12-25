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

export interface ModelProviderPreset {
  id: string;
  name: string;
  baseUrl: string;
  models: Partial<Record<ModelCapability, string>>;
  freeTierHint: string;
  keyUrl?: string;
}

export const modelProviderPresets: readonly ModelProviderPreset[] = [
  {
    id: 'siliconflow',
    name: '硅基流动（SiliconFlow）',
    baseUrl: 'https://api.siliconflow.cn/v1',
    models: {
      chat: 'Qwen/Qwen2.5-72B-Instruct',
      asr: 'XingChenAGI/XingChenASR-Diarize-V3.0',
      ocr: 'Qwen/Qwen2.5-VL-72B-Instruct',
      embedding: 'BAAI/bge-m3',
    },
    freeTierHint: '新用户注册并实名认证赠 14 元额度，部分开源小模型永久免费。',
    keyUrl: 'https://cloud.siliconflow.cn/i/HJEAkClz',
  },
  {
    id: 'bigmodel',
    name: '智谱 AI（BigModel）',
    baseUrl: 'https://open.bigmodel.cn/api/paas/v4',
    models: {
      chat: 'glm-4-flash',
      ocr: 'glm-4v-flash',
      embedding: 'embedding-3',
    },
    freeTierHint: '通过邀请链接注册智谱开放平台并完成实名认证，双方都能获得 2000 万 GLM-5.3-Flash Tokens 邀请奖励；glm-4-flash 与 glm-4v-flash 长期免费。',
    keyUrl: 'https://www.bigmodel.cn/invite?icode=aMyt%2BDprP9b1VdaQmZMFfJmwcr074zMJTpgMb8zZZvg%3D',
  },
  {
    id: 'bailian',
    name: '阿里云百炼',
    baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    models: {
      chat: 'qwen-plus',
      ocr: 'qwen-vl-plus',
      embedding: 'text-embedding-v3',
    },
    freeTierHint: '开通百炼后每个模型提供 100 万 Token 新人免费额度。',
    keyUrl: 'https://bailian.console.aliyun.com/?apiKey=1',
  },
  {
    id: 'deepseek',
    name: 'DeepSeek',
    baseUrl: 'https://api.deepseek.com/v1',
    models: {
      chat: 'deepseek-chat',
    },
    freeTierHint: '注册赠 10 元体验金，deepseek-chat 性价比极高。',
    keyUrl: 'https://platform.deepseek.com/api_keys',
  },
  {
    id: 'moonshot',
    name: 'Kimi（Moonshot）',
    baseUrl: 'https://api.moonshot.cn/v1',
    models: {
      chat: 'moonshot-v1-8k',
    },
    freeTierHint: '新用户注册赠 15 元体验额度，支持超长上下文。',
    keyUrl: 'https://platform.moonshot.cn/console/api-keys',
  },
  {
    id: 'ctyun-asr',
    name: '天翼云星辰（ASR）',
    baseUrl: 'https://wishub-x1.ctyun.cn/v1',
    models: {
      asr: 'whisper-large-v3',
    },
    freeTierHint: '天翼云星辰提供语音转写免费体验额度，适合长音频与视频字幕。',
    keyUrl: 'https://vip.ctyun.cn/',
  },
  {
    id: 'groq',
    name: 'Groq',
    baseUrl: 'https://api.groq.com/openai/v1',
    models: {
      chat: 'llama-3.3-70b-versatile',
      asr: 'whisper-large-v3-turbo',
    },
    freeTierHint: '提供慷慨的免费速率额度，Whisper 语音转写速度极快。',
    keyUrl: 'https://console.groq.com/keys',
  },
  {
    id: 'magpie',
    name: 'Magpie 本地反代',
    baseUrl: 'http://127.0.0.1:3425/v1',
    models: {
      chat: 'xiaomi/mimo-v2.6-flash',
      asr: 'siliconflow/XingChenAGI/XingChenASR-Diarize-V3.0',
      ocr: 'ai/xing-vl2.0',
      embedding: 'siliconflow/BAAI/bge-m3',
    },
    freeTierHint: '连接本机 Magpie 统一网关，聚合多平台模型（需先启动 Magpie 服务）。',
  },
  {
    id: 'custom',
    name: '自定义（OpenAI 兼容）',
    baseUrl: '',
    models: {},
    freeTierHint: '手动填写任意兼容 OpenAI 接口规范的模型地址、名称与 API Key。',
  },
];

export function findPresetByBaseUrl(baseUrl?: string | null): ModelProviderPreset {
  const normalized = baseUrl?.trim().replace(/\/+$/, '');
  if (normalized) {
    const matched = modelProviderPresets.find((preset) => preset.id !== 'custom' && preset.baseUrl === normalized);
    if (matched) return matched;
  }
  return modelProviderPresets[modelProviderPresets.length - 1];
}
