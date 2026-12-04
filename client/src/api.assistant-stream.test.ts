import { afterEach, describe, expect, it, vi } from 'vitest';
import { askAssistantStream, setToken } from './api';
import type { AssistantReply } from './api';

const encoder = new TextEncoder();
const reply: AssistantReply = {
  sessionId: 'session-1',
  answer: '答🧪，第二段',
  citations: [{ pointId: 12, evidenceId: 4, pointName: '网络分层', snippet: null }],
};

function mockResponse(response: Response) {
  const fetchMock = vi.fn().mockResolvedValue(response);
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}

function mockStream(chunks: (string | Uint8Array)[], closed = false) {
  const cancel = vi.fn();
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(typeof chunk === 'string' ? encoder.encode(chunk) : chunk);
      if (closed) controller.close();
    },
    cancel,
  });
  const fetchMock = mockResponse(new Response(stream, { headers: { 'Content-Type': 'text/event-stream' } }));
  return { stream, cancel, fetchMock };
}

afterEach(() => {
  setToken(null);
  vi.unstubAllGlobals();
});

describe('AI 助手流式 API', () => {
  it('解析跨块事件和 UTF-8、多行数据及混合换行，在 done 后释放读取器', async () => {
    const unicode = encoder.encode('答🧪');
    const { stream, cancel, fetchMock } = mockStream([
      '\uFEFFev',
      'ent: delta\r',
      '\n: 心跳\r\ndata: {"text":\ndata: "',
      unicode.slice(0, 2),
      unicode.slice(2, 5),
      unicode.slice(5),
      '"}\r\n\r',
      '\nevent: custom\ndata: ignored\n\n',
      'event: delta\rdata: {"text":"，第二段"}\r\r',
      'event: done\r\ndata: ' + JSON.stringify(reply) + '\r\n\r\n',
      'event: delta\ndata: {"text":"过期增量"}\n\n',
    ]);
    const signal = new AbortController().signal;
    const onDelta = vi.fn();
    setToken('example-test-token');

    const result = await askAssistantStream('run/1', '问题？', 'session-1', { onDelta }, signal);

    expect(result).toEqual(reply);
    expect(onDelta.mock.calls).toEqual([['答🧪'], ['，第二段']]);
    expect(fetchMock).toHaveBeenCalledWith('/api/harness/runs/run%2F1/assistant/chat/stream', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ sessionId: 'session-1', message: '问题？' }),
      signal,
    }));
    const headers = fetchMock.mock.calls[0][1].headers as Headers;
    expect(headers.get('Accept')).toBe('text/event-stream');
    expect(headers.get('Content-Type')).toBe('application/json');
    expect(headers.get('Authorization')).toBe('Bearer example-test-token');
    expect(cancel).toHaveBeenCalledTimes(1);
    expect(stream.locked).toBe(false);
  });

  it('保留流式开始前的 HTTP JSON 错误', async () => {
    mockResponse(new Response(JSON.stringify({ error: '问题不能为空。' }), {
      status: 400, headers: { 'Content-Type': 'application/json' },
    }));

    await expect(askAssistantStream('run-1', '')).rejects.toMatchObject({
      name: 'ApiError', status: 400, message: '问题不能为空。',
    });
  });

  it('把 error 事件转为 API 错误并结束读取', async () => {
    const { stream, cancel } = mockStream(['event: error\ndata: {"error":"引用校验失败。"}\n\n']);

    await expect(askAssistantStream('run-1', '问题')).rejects.toMatchObject({
      name: 'ApiError', status: 500, message: '引用校验失败。',
    });
    expect(cancel).toHaveBeenCalledTimes(1);
    expect(stream.locked).toBe(false);
  });

  it('在关闭前没有完整的 done 事件时提示中断', async () => {
    const onDelta = vi.fn();
    const { stream } = mockStream([
      'event: delta\ndata: {"text":"未完成"}\n\n',
      'event: done\ndata: ' + JSON.stringify(reply) + '\n',
    ], true);

    await expect(askAssistantStream('run-1', '问题', undefined, { onDelta })).rejects.toThrow('回答流意外中断，请重试。');
    expect(onDelta).toHaveBeenCalledWith('未完成');
    expect(stream.locked).toBe(false);
  });

  it('读取失败时也提示中断并释放读取器', async () => {
    const stream = new ReadableStream<Uint8Array>({
      pull(controller) { controller.error(new Error('连接断开')); },
    });
    mockResponse(new Response(stream, { headers: { 'Content-Type': 'text/event-stream' } }));

    await expect(askAssistantStream('run-1', '问题')).rejects.toThrow('回答流意外中断，请重试。');
    expect(stream.locked).toBe(false);
  });

  it('用户中止时取消等待中的读取并保留 AbortError', async () => {
    const { stream, cancel } = mockStream(['event: delta\ndata: {"text":"未完成"}\n\n']);
    const controller = new AbortController();
    let receiveDelta!: (text: string) => void;
    const delta = new Promise<string>((resolve) => { receiveDelta = resolve; });
    const request = askAssistantStream('run-1', '问题', undefined, { onDelta: receiveDelta }, controller.signal);
    const rejected = expect(request).rejects.toMatchObject({ name: 'AbortError' });
    expect(await delta).toBe('未完成');

    controller.abort();

    await rejected;
    expect(cancel).toHaveBeenCalledTimes(1);
    expect(stream.locked).toBe(false);
  });
});
