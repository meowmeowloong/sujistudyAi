import { afterEach, describe, expect, it, vi } from 'vitest';
import { branchConversation, setToken } from './api';

function mockJsonResponse(body: unknown) {
  const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify(body), {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  }));
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}

afterEach(() => {
  setToken(null);
  vi.unstubAllGlobals();
});

describe('AI 助手分支 API', () => {
  it('绑定运行笔记时向分支接口提交消息编号并携带凭证', async () => {
    const fetchMock = mockJsonResponse({
      sessionId: 'child-1',
      parentSessionId: 'parent/1',
      branchUpToMsgId: 12,
      runId: 'run/1',
      messages: [],
    });
    setToken('branch-token');

    const result = await branchConversation('parent/1', 12, 'run/1');

    expect(result.sessionId).toBe('child-1');
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/harness/runs/run%2F1/assistant/sessions/parent%2F1/branch',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({ messageId: 12 }),
      }),
    );
    const headers = fetchMock.mock.calls[0][1].headers as Headers;
    expect(headers.get('Content-Type')).toBe('application/json');
    expect(headers.get('Authorization')).toBe('Bearer branch-token');
  });

  it('通用助手的空运行编号走全局分支接口', async () => {
    const fetchMock = mockJsonResponse({
      sessionId: 'child-2',
      parentSessionId: 'parent-2',
      branchUpToMsgId: 5,
      messages: [],
    });

    const result = await branchConversation('parent-2', 5, null);

    expect(result.sessionId).toBe('child-2');
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/assistant/sessions/parent-2/branch',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({ messageId: 5 }),
      }),
    );
  });
});
