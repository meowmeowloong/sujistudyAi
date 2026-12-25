import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ModelSlotConfig, ModelSlotsConfig } from '../api';
import ModelSettings from './ModelSettings';

const url = '/api/me/llm-config';
const defaultSlot: ModelSlotConfig = { configured: false, baseUrl: null, model: null, keyMask: null };
const chat: ModelSlotConfig = {
  configured: true, baseUrl: 'https://chat.example/v1', model: 'text-model', keyMask: '***',
};
const asr: ModelSlotConfig = {
  configured: true, baseUrl: 'https://asr.example', model: 'voice-model', keyMask: '***',
};
const ocr: ModelSlotConfig = {
  configured: true, baseUrl: 'https://ocr.example', model: 'vision-model', keyMask: '***',
};
const embedding: ModelSlotConfig = {
  configured: true, baseUrl: 'https://embed.example/v1', model: 'bge-m3', keyMask: '***',
};
const fetchMock = vi.fn<typeof fetch>();

function config(slots: ModelSlotsConfig = { chat, asr, ocr: defaultSlot, embedding: defaultSlot }) {
  return { ...slots.chat, slots };
}

function reply(body: unknown) {
  return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
}

function SettingsHarness({ quotaUnlimited, onConfigChanged }: {
  quotaUnlimited?: boolean;
  onConfigChanged: () => void;
}) {
  const [open, setOpen] = useState(false);
  return <>
    <button type="button" onClick={() => setOpen(true)}>打开设置</button>
    <ModelSettings open={open} quotaLimit={20} quotaUnlimited={quotaUnlimited}
      onDismiss={() => setOpen(false)} onConfigChanged={onConfigChanged} />
  </>;
}

function openSettings(quotaUnlimited?: boolean) {
  const onConfigChanged = vi.fn();
  render(<SettingsHarness quotaUnlimited={quotaUnlimited} onConfigChanged={onConfigChanged} />);
  const trigger = screen.getByRole('button', { name: '打开设置' });
  trigger.focus();
  fireEvent.click(trigger);
  return { trigger, onConfigChanged, dialog: screen.getByRole('dialog', { name: '模型设置' }) };
}

function tab(name: string) {
  return screen.getByRole('tab', { name });
}

function expandAdvanced() {
  fireEvent.click(screen.getByRole('button', { name: /高级能力/ }));
}

function modelInput() {
  return screen.getByLabelText('模型名称');
}

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('模型设置', () => {
  it('按能力显示配置和状态，通过方向键切换并重新读取槽位的字段', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    const { dialog } = openSettings();
    expect(within(dialog).getByRole('button', { name: '关闭模型设置' })).toHaveFocus();
    expect(await within(dialog).findByLabelText('模型名称')).toHaveValue('text-model');
    expect(tab('文本对话')).toHaveTextContent('已自定义');
    expect(screen.queryByRole('tab', { name: '语音转写' })).not.toBeInTheDocument();
    expandAdvanced();
    expect(tab('语音转写')).toHaveTextContent('已自定义');
    expect(tab('视觉识别')).toHaveTextContent('系统默认');
    expect(tab('向量嵌入')).toHaveTextContent('系统默认');
    expect(within(dialog).getByText(/每日 20 次免费额度/)).toBeVisible();

    tab('文本对话').focus();
    fireEvent.keyDown(tab('文本对话'), { key: 'ArrowRight' });
    expect(tab('语音转写')).toHaveFocus();
    expect(tab('语音转写')).toHaveAttribute('aria-selected', 'true');
    expect(modelInput()).toHaveValue('voice-model');
    fireEvent.change(modelInput(), { target: { value: '未保存的模型' } });

    fireEvent.keyDown(tab('语音转写'), { key: 'End' });
    expect(tab('向量嵌入')).toHaveFocus();
    expect(modelInput()).toHaveValue('');
    fireEvent.keyDown(tab('向量嵌入'), { key: 'ArrowLeft' });
    expect(tab('视觉识别')).toHaveFocus();
    expect(modelInput()).toHaveValue('');
    fireEvent.keyDown(tab('视觉识别'), { key: 'ArrowLeft' });
    expect(modelInput()).toHaveValue('voice-model');
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('旧响应只填充文本对话槽位并显示本地免限额说明', async () => {
    fetchMock.mockResolvedValueOnce(reply(chat));
    openSettings(true);
    expect(await screen.findByLabelText('模型名称')).toHaveValue('text-model');
    expect(screen.getByText(/本地部署模式不限制每日使用次数/)).toBeVisible();
    expandAdvanced();
    expect(tab('语音转写')).toHaveTextContent('系统默认');
    fireEvent.click(tab('语音转写'));
    expect(modelInput()).toHaveValue('');
    expect(screen.getByLabelText('API Key')).toBeRequired();
    expect(tab('视觉识别')).toHaveTextContent('系统默认');
  });

  it('保存选中槽位，留空可复用密钥并用保存响应刷新表单', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    fetchMock.mockResolvedValueOnce(reply(config({ chat, asr: { ...asr, model: 'saved-model' }, ocr: defaultSlot })));
    const { onConfigChanged, dialog } = openSettings();
    await screen.findByLabelText('模型名称');
    expandAdvanced();
    fireEvent.click(tab('语音转写'));
    expect(screen.getByLabelText('API Key')).toHaveValue('');
    expect(screen.getByLabelText('API Key')).toHaveAccessibleDescription(/留空可保留/);
    fireEvent.change(modelInput(), { target: { value: '  voice-updated  ' } });
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));

    expect(await within(dialog).findByText('已保存模型设置。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(2, `${url}/asr`, expect.objectContaining({
      method: 'PUT', body: JSON.stringify({ baseUrl: asr.baseUrl, model: 'voice-updated', apiKey: '' }),
    }));
    expect(modelInput()).toHaveValue('saved-model');
    expect(onConfigChanged).toHaveBeenCalledOnce();
    fireEvent.click(tab('文本对话'));
    expect(modelInput()).toHaveValue('text-model');
  });

  it('恢复视觉识别的默认配置并刷新三个槽位，保留其他已配置的模型', async () => {
    fetchMock.mockResolvedValueOnce(reply(config({ chat, asr, ocr })));
    fetchMock.mockResolvedValueOnce(new Response(null, { status: 204 }));
    fetchMock.mockResolvedValueOnce(reply(config()));
    const { onConfigChanged } = openSettings();
    await screen.findByLabelText('模型名称');
    expandAdvanced();
    fireEvent.click(tab('视觉识别'));
    fireEvent.click(screen.getByRole('button', { name: '恢复默认' }));

    expect(await screen.findByText('已恢复系统默认。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(2, `${url}/ocr`, expect.objectContaining({ method: 'DELETE' }));
    expect(fetchMock).toHaveBeenNthCalledWith(3, url, expect.anything());
    expect(tab('视觉识别')).toHaveTextContent('系统默认');
    expect(modelInput()).toHaveValue('');
    expect(tab('文本对话')).toHaveTextContent('已自定义');
    expect(tab('语音转写')).toHaveTextContent('已自定义');
    expect(onConfigChanged).toHaveBeenCalledOnce();
  });

  it('在弹窗内显示连通状态和耗时，切换槽位后清空诊断', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    fetchMock.mockResolvedValueOnce(reply({ ok: true, latencyMs: 21, message: '转写接口可用' }));
    fetchMock.mockResolvedValueOnce(reply({ ok: false, latencyMs: 54, message: '模型响应无效' }));
    const { dialog, onConfigChanged } = openSettings();
    await screen.findByLabelText('模型名称');
    expandAdvanced();
    fireEvent.click(tab('语音转写'));
    fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
    expect(await within(dialog).findByRole('status')).toHaveTextContent(/连接成功.*21 ms.*转写接口可用/);
    expect(fetchMock).toHaveBeenNthCalledWith(2, `${url}/asr/test`, expect.objectContaining({
      method: 'POST', body: JSON.stringify({ baseUrl: asr.baseUrl, model: asr.model, apiKey: '' }),
    }));

    fireEvent.click(tab('文本对话'));
    expect(screen.queryByText(/转写接口可用/)).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(/连接失败.*54 ms.*模型响应无效/);
    expect(onConfigChanged).not.toHaveBeenCalled();
  });

  it('切换来回期间不显示迟到的测试结果', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    let resolveProbe!: (response: Response) => void;
    fetchMock.mockImplementationOnce(() => new Promise((resolve) => { resolveProbe = resolve; }));
    openSettings();
    await screen.findByLabelText('模型名称');
    expandAdvanced();
    fireEvent.click(tab('语音转写'));
    fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
    fireEvent.click(tab('文本对话'));
    expect(screen.getByRole('button', { name: '测试连接' })).toHaveAttribute('aria-disabled', 'true');
    fireEvent.click(tab('语音转写'));

    await act(async () => resolveProbe(reply({ ok: true, latencyMs: 42, message: '转写接口可用' })));
    expect(screen.queryByText(/转写接口可用/)).toBeNull();
    expect(screen.getByRole('button', { name: '测试连接' })).toHaveAttribute('aria-disabled', 'false');
  });

  it('拦截并发提交，保存期间仍可按 Esc 关闭并恢复焦点', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    let resolveSave!: (response: Response) => void;
    fetchMock.mockImplementationOnce(() => new Promise((resolve) => { resolveSave = resolve; }));
    const { dialog, trigger, onConfigChanged } = openSettings();
    await screen.findByLabelText('模型名称');
    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    fireEvent.click(screen.getByRole('button', { name: '恢复默认' }));
    fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
    expect(fetchMock).toHaveBeenCalledTimes(2);

    fireEvent(dialog, new Event('cancel', { cancelable: true }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(trigger).toHaveFocus();
    fireEvent.click(trigger);
    expect(screen.getByRole('button', { name: '测试连接' })).toHaveAttribute('aria-disabled', 'true');
    fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
    expect(fetchMock).toHaveBeenCalledTimes(2);

    await act(async () => resolveSave(reply(config({ chat: { ...chat, model: 'saved-chat' }, asr, ocr: defaultSlot }))));
    await waitFor(() => expect(modelInput()).toHaveValue('saved-chat'));
    expect(onConfigChanged).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByRole('button', { name: '关闭模型设置' }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(trigger).toHaveFocus();
  });

  it('支持向量嵌入第 4 槽位的探测、保存与旧响应兼容', async () => {
    fetchMock.mockResolvedValueOnce(reply({ ...chat, slots: { chat, asr, ocr: defaultSlot } }));
    fetchMock.mockResolvedValueOnce(reply({ ok: true, latencyMs: 18, message: '连接成功（/v1/embeddings，维度 1024）' }));
    fetchMock.mockResolvedValueOnce(reply(config({ chat, asr, ocr: defaultSlot, embedding })));
    const { dialog, onConfigChanged } = openSettings();
    await screen.findByLabelText('模型名称');

    expandAdvanced();
    fireEvent.click(tab('向量嵌入'));
    expect(tab('向量嵌入')).toHaveTextContent('系统默认');
    fireEvent.change(screen.getByLabelText('模型地址'), { target: { value: 'https://embed.example/v1' } });
    fireEvent.change(modelInput(), { target: { value: 'bge-m3' } });
    fireEvent.change(screen.getByLabelText('API Key'), { target: { value: 'sk-embed-test' } });

    fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
    expect(await within(dialog).findByRole('status')).toHaveTextContent(/连接成功.*18 ms.*维度 1024/);
    expect(fetchMock).toHaveBeenNthCalledWith(2, `${url}/embedding/test`, expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ baseUrl: 'https://embed.example/v1', model: 'bge-m3', apiKey: 'sk-embed-test' }),
    }));

    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    expect(await within(dialog).findByText('已保存模型设置。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(3, `${url}/embedding`, expect.objectContaining({ method: 'PUT' }));
    expect(tab('向量嵌入')).toHaveTextContent('已自定义');
    expect(onConfigChanged).toHaveBeenCalledOnce();
  });

  it('保存期间切换选项卡并输入草稿时，晚到的保存完成不会清空新选项卡草稿', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    let resolveSave!: (response: Response) => void;
    fetchMock.mockImplementationOnce(() => new Promise((resolve) => { resolveSave = resolve; }));
    openSettings();
    await screen.findByLabelText('模型名称');

    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    expandAdvanced();
    fireEvent.click(tab('视觉识别'));
    fireEvent.change(modelInput(), { target: { value: 'vision-draft' } });

    await act(async () => resolveSave(reply(config({ chat: { ...chat, model: 'chat-updated' }, asr, ocr: defaultSlot, embedding: defaultSlot }))));
    expect(tab('视觉识别')).toHaveAttribute('aria-selected', 'true');
    expect(modelInput()).toHaveValue('vision-draft');
    expect(screen.queryByText('已保存模型设置。')).toBeNull();
  });

  it('选择平台预设后自动填充地址与推荐模型，并支持一键应用到其他能力', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    fetchMock.mockImplementation(() => Promise.resolve(reply(config())));
    openSettings();
    await screen.findByLabelText('模型名称');

    fireEvent.click(screen.getByRole('button', { name: '平台预设' }));
    fireEvent.click(screen.getByRole('option', { name: '硅基流动（SiliconFlow）' }));
    expect(screen.getByLabelText('模型地址')).toHaveValue('https://api.siliconflow.cn/v1');
    expect(modelInput()).toHaveValue('Qwen/Qwen2.5-72B-Instruct');
    expect(screen.getByRole('link', { name: '获取 Key' })).toHaveAttribute('href', 'https://cloud.siliconflow.cn/i/HJEAkClz');

    const keyInput = screen.getByLabelText('API Key');
    expect(keyInput).toHaveAttribute('type', 'password');
    fireEvent.click(screen.getByRole('button', { name: '显示 API Key' }));
    expect(keyInput).toHaveAttribute('type', 'text');

    fireEvent.change(keyInput, { target: { value: 'sk-sf-test' } });
    fireEvent.click(screen.getByRole('button', { name: '将当前平台与 API Key 一键应用到其他支持的能力' }));

    await waitFor(() => {
      expect(screen.getByRole('status')).toHaveTextContent('已将 硅基流动（SiliconFlow） 一键应用到 4 个能力。');
    });
    expect(fetchMock).toHaveBeenCalledTimes(5);
  });

  it('拉取模型列表成功后切换为下拉选择并保留手动输入兜底，失败时回退手动输入', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    fetchMock.mockResolvedValueOnce(reply({ ok: true, models: ['gpt-4o-mini', 'gpt-4o'], message: 'ok' }));
    fetchMock.mockResolvedValueOnce(reply({ ok: false, models: [], message: '上游不支持 /v1/models' }));
    openSettings();
    await screen.findByLabelText('模型名称');

    fireEvent.click(screen.getByRole('button', { name: '拉取模型列表' }));
    await waitFor(() => {
      expect(screen.getByRole('status')).toHaveTextContent('已拉取 2 个可用模型。');
    });
    const selectEl = screen.getByRole('button', { name: '模型名称' });
    expect(selectEl).toHaveAttribute('aria-haspopup', 'listbox');
    fireEvent.click(selectEl);
    fireEvent.click(screen.getByRole('option', { name: 'gpt-4o' }));
    expect(selectEl).toHaveTextContent('gpt-4o');

    fireEvent.click(screen.getByRole('button', { name: '手动输入' }));
    expect(screen.getByLabelText('模型名称').tagName).toBe('INPUT');

    fireEvent.click(screen.getByRole('button', { name: '拉取模型列表' }));
    await waitFor(() => {
      expect(screen.getByRole('alert')).toHaveTextContent('上游不支持 /v1/models');
    });
    expect(screen.getByLabelText('模型名称').tagName).toBe('INPUT');
  });

  it('initialSlot 不是 chat 时默认展开高级能力', async () => {
    fetchMock.mockResolvedValueOnce(reply(config()));
    render(<ModelSettings open initialSlot="ocr" quotaLimit={20} onDismiss={() => {}} />);
    expect(await screen.findByRole('tab', { name: '视觉识别' })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('button', { name: /高级能力/ })).toHaveAttribute('aria-expanded', 'true');
  });

  it('desktop 模式展示桌面模型快捷配置与依赖，并支持领取体验与一键安装 FFmpeg', async () => {
    const baseStatus = {
      deployMode: 'desktop',
      dataDir: 'C:\\Users\\34321\\SujiStudyAI',
      onboardingCompleted: false,
      usingTrialGateway: false,
      trialGatewayConfigured: true,
      trialGatewayUrl: 'https://trial.example',
      trialRemainingUnits: 0,
      trialLimitUnits: 10,
      machineCodeHash: 'a'.repeat(64),
      modelsConfigured: false,
      ffmpeg: {
        available: false,
        installing: false,
        downloadConfigured: true,
        progressPercent: 0,
        downloadProgressPercent: 0,
        phase: 'IDLE',
        lastError: null,
        ffmpeg: { available: false, source: 'missing', path: null, version: null },
        ffprobe: { available: false, source: 'missing', path: null, version: null },
      },
    };
    const readyFfmpeg = {
      ...baseStatus.ffmpeg,
      available: true,
      phase: 'DONE',
      ffmpeg: { available: true, source: 'private-bin', path: 'C:\\bin\\ffmpeg.exe', version: 'ffmpeg 7.0' },
      ffprobe: { available: true, source: 'private-bin', path: 'C:\\bin\\ffprobe.exe', version: 'ffprobe 7.0' },
    };
    let trialClaimed = false;
    fetchMock.mockImplementation(async (input) => {
      const requestUrl = typeof input === 'string' ? input : input.toString();
      if (requestUrl === url) {
        return reply(trialClaimed ? config({ chat, asr, ocr, embedding }) : config());
      }
      if (requestUrl === '/api/desktop/status') return reply(baseStatus);
      if (requestUrl === '/api/desktop/trial/claim') {
        trialClaimed = true;
        return reply({
          claimed: true,
          remainingUnits: 8,
          limitUnits: 10,
          expiresAt: '2027-01-01T00:00:00Z',
          guides: [],
          usingTrialGateway: true,
          modelsConfigured: true,
          onboardingCompleted: false,
          status: { ...baseStatus, usingTrialGateway: true, modelsConfigured: true, trialRemainingUnits: 8 },
        });
      }
      if (requestUrl === '/api/desktop/ffmpeg/install') return reply(readyFfmpeg);
      return new Response(JSON.stringify({}), {
        status: 404,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    const onConfigChanged = vi.fn();
    render(<ModelSettings open deployMode="desktop" quotaLimit={20}
      onDismiss={vi.fn()} onConfigChanged={onConfigChanged} />);

    expect(await screen.findByText('桌面模型快捷配置与依赖')).toBeVisible();
    expect(await screen.findByText('FFmpeg 未就绪')).toBeVisible();
    const siliconLink = screen.getByRole('link', { name: '硅基流动免费额度' });
    expect(siliconLink).toHaveAttribute('href', 'https://cloud.siliconflow.cn/i/HJEAkClz');
    expect(siliconLink).toHaveAttribute('target', '_blank');
    const bigmodelLink = screen.getByRole('link', { name: '智谱 AI 免费额度' });
    expect(bigmodelLink).toHaveAttribute('href', 'https://www.bigmodel.cn/invite?icode=aMyt%2BDprP9b1VdaQmZMFfJmwcr074zMJTpgMb8zZZvg%3D');
    expect(bigmodelLink).toHaveAttribute('rel', 'noreferrer');
    fireEvent.click(screen.getByRole('button', { name: /高级能力/ }));
    expect(tab('视觉识别')).toHaveTextContent('系统默认');

    fireEvent.click(screen.getByRole('button', { name: '一键领取免费体验' }));
    expect(await screen.findByText(/已领取免费体验额度：剩余 8 ／ 10/)).toBeVisible();
    expect(screen.getByText(/当前使用公益体验网关 · 剩余 8 ／ 10/)).toBeVisible();
    await waitFor(() => expect(tab('视觉识别')).toHaveTextContent('已自定义'));
    expect(tab('文本对话')).toHaveTextContent('已自定义');
    expect(onConfigChanged).toHaveBeenCalledOnce();

    fireEvent.click(screen.getByRole('button', { name: '一键安装 FFmpeg' }));
    expect(await screen.findByText('FFmpeg 已就绪')).toBeVisible();
  });
});
