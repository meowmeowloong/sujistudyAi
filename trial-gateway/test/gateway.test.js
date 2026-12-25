import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { mkdtempSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createGatewayServer } from '../src/server.js';

const GUIDE_URLS = ['https://cloud.siliconflow.cn', 'https://open.bigmodel.cn'];
const TEST_TOKEN_SECRET = 'trial-gateway-test-token-secret-0123456789';
const MACHINE_A = 'a'.repeat(32);
const MACHINE_B = 'b'.repeat(32);
const MACHINE_C = 'c'.repeat(32);

function withTimeout(promise, ms, message) {
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error(message)), ms);
  });
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
}

async function closeServer(server) {
  if (!server || !server.listening) return;
  await new Promise((resolve) => {
    server.close(() => resolve());
    server.closeAllConnections?.();
  });
}

async function listenLoopback(server) {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const { port } = server.address();
  return `http://127.0.0.1:${port}`;
}

async function startMock(t, handler) {
  const state = { requests: [] };
  const server = http.createServer((req, res) => {
    Promise.resolve(handler(req, res, state)).catch((error) => {
      state.handlerError = error;
      if (!res.headersSent) {
        res.writeHead(500, { 'content-type': 'application/json' });
      }
      res.end(JSON.stringify({ error: 'mock failure' }));
    });
  });
  const url = await listenLoopback(server);
  t.after(() => closeServer(server));
  return { server, url, state };
}

async function startGateway(t, overrides = {}) {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'trial-gateway-test-'));
  const logs = [];
  const logger = {
    info: (message) => logs.push(String(message)),
    warn: (message) => logs.push(String(message)),
    error: (message) => logs.push(String(message)),
  };
  const gateway = createGatewayServer({
    dbPath: path.join(dir, 'gateway.sqlite'),
    tokenSecret: TEST_TOKEN_SECRET,
    logger,
    ...overrides,
  });
  const url = await listenLoopback(gateway);
  t.after(async () => {
    await closeServer(gateway);
    rmSync(dir, { recursive: true, force: true });
  });
  return { server: gateway, store: gateway.store, url, logs, dir };
}

async function claimTrial(baseUrl, machineCodeHash) {
  const res = await fetch(`${baseUrl}/trial/claim`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ machineCodeHash }),
  });
  const text = await res.text();
  let body = null;
  try {
    body = JSON.parse(text);
  } catch {
    body = null;
  }
  return { status: res.status, headers: res.headers, text, body };
}

async function callModel(baseUrl, endpoint, token, payload) {
  const res = await fetch(`${baseUrl}${endpoint}`, {
    method: 'POST',
    headers: {
      authorization: `Bearer ${token}`,
      'content-type': 'application/json',
    },
    body: JSON.stringify(payload),
  });
  const text = await res.text();
  let body = null;
  try {
    body = JSON.parse(text);
  } catch {
    body = null;
  }
  return { status: res.status, headers: res.headers, text, body };
}

function assertGuides(body) {
  assert.ok(Array.isArray(body.guides), '错误响应应附带 guides 数组');
  const serialized = JSON.stringify(body.guides);
  for (const url of GUIDE_URLS) {
    assert.ok(serialized.includes(url), `guides 应包含 ${url}`);
  }
}

function okEmbeddingMock(t) {
  return startMock(t, async (req, res, state) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    state.requests.push({
      url: req.url,
      authorization: req.headers.authorization,
      contentType: req.headers['content-type'],
      body: Buffer.concat(chunks).toString('utf8'),
    });
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(
      JSON.stringify({
        object: 'list',
        data: [{ object: 'embedding', index: 0, embedding: [0.1, 0.2] }],
        usage: { prompt_tokens: 2, total_tokens: 2 },
      }),
    );
  });
}

test('GET /health 返回非敏感健康状态', async (t) => {
  const gw = await startGateway(t, {
    upstreamBaseUrl: 'http://127.0.0.1:1/v1',
    upstreamApiKey: 'sk-health-unused-key',
  });
  const res = await fetch(`${gw.url}/health`);
  assert.equal(res.status, 200);
  assert.match(res.headers.get('content-type'), /application\/json/);
  const body = await res.json();
  assert.deepEqual(Object.keys(body).sort(), ['dailyBudgetReached', 'day', 'ok']);
  assert.equal(body.ok, true);
  assert.equal(body.dailyBudgetReached, false);
  assert.match(body.day, /^\d{4}-\d{2}-\d{2}$/);
});

test('POST /trial/claim 拒绝非法机器码', async (t) => {
  const gw = await startGateway(t, { ipDailyClaimLimit: 10 });
  const invalidValues = [
    'short',
    'x'.repeat(15),
    'x'.repeat(129),
    'bad hash with space',
    'bad!hash!0123456789',
    '',
    12345,
    null,
  ];
  for (const value of invalidValues) {
    const result = await claimTrial(gw.url, value);
    assert.equal(result.status, 400, `值 ${JSON.stringify(value)} 应被拒绝`);
    assert.equal(result.body.code, 'INVALID_MACHINE_CODE');
  }

  const missingField = await fetch(`${gw.url}/trial/claim`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: '{}',
  });
  assert.equal(missingField.status, 400);
  assert.equal((await missingField.json()).code, 'INVALID_MACHINE_CODE');
});

test('重复领取保留已用额度且不重置总额度', async (t) => {
  const mock = await okEmbeddingMock(t);
  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-repeat-test-key',
    costEmbeddingUnits: 5,
    machineLimitUnits: 20,
    ipDailyClaimLimit: 10,
    ipDailyRequestLimit: 10,
    globalDailyBudgetUnits: 1000,
  });

  const firstClaim = await claimTrial(gw.url, MACHINE_A);
  assert.equal(firstClaim.status, 200);
  assert.equal(typeof firstClaim.body.token, 'string');
  assert.ok(firstClaim.body.token.length > 20);
  assert.ok(new Date(firstClaim.body.expiresAt).getTime() > Date.now());
  assert.equal(firstClaim.body.remainingUnits, 20);
  assert.equal(firstClaim.body.limitUnits, 20);
  assertGuides(firstClaim.body);

  const firstCall = await callModel(gw.url, '/v1/embeddings', firstClaim.body.token, {
    model: 'bge-m3',
    input: ['第一次调用'],
  });
  assert.equal(firstCall.status, 200);
  assert.equal(mock.state.requests.length, 1);
  assert.equal(mock.state.requests[0].authorization, 'Bearer sk-repeat-test-key');
  assert.ok(!mock.state.requests[0].authorization.includes(firstClaim.body.token));
  assert.equal(JSON.parse(mock.state.requests[0].body).model, 'bge-m3');

  const accountAfterFirstCall = gw.store.getAccount(MACHINE_A);
  assert.equal(accountAfterFirstCall.used_units, 5);
  assert.equal(accountAfterFirstCall.limit_units, 20);

  const secondClaim = await claimTrial(gw.url, MACHINE_A);
  assert.equal(secondClaim.status, 200);
  assert.notEqual(secondClaim.body.token, firstClaim.body.token);
  assert.equal(secondClaim.body.remainingUnits, 15);
  assert.equal(secondClaim.body.limitUnits, 20);

  const accountAfterSecondClaim = gw.store.getAccount(MACHINE_A);
  assert.equal(accountAfterSecondClaim.used_units, 5);
  assert.equal(accountAfterSecondClaim.limit_units, 20);
  assert.equal(accountAfterSecondClaim.created_at, accountAfterFirstCall.created_at);
  assert.notEqual(accountAfterSecondClaim.token_id, accountAfterFirstCall.token_id);

  const oldTokenCall = await callModel(gw.url, '/v1/embeddings', firstClaim.body.token, {
    model: 'bge-m3',
    input: ['旧令牌'],
  });
  assert.equal(oldTokenCall.status, 401);
  assert.equal(oldTokenCall.body.code, 'TRIAL_TOKEN_REVOKED');
  assert.equal(mock.state.requests.length, 1);

  const secondCall = await callModel(gw.url, '/v1/embeddings', secondClaim.body.token, {
    model: 'bge-m3',
    input: ['第二次调用'],
  });
  assert.equal(secondCall.status, 200);
  assert.equal(gw.store.getAccount(MACHINE_A).used_units, 10);

  const thirdClaim = await claimTrial(gw.url, MACHINE_A);
  assert.equal(thirdClaim.status, 200);
  assert.equal(thirdClaim.body.remainingUnits, 10);
  assert.equal(thirdClaim.body.limitUnits, 20);
});

test('POST /v1/chat/completions 分块实时透传 SSE', async (t) => {
  let resolveClientGotFirst;
  const clientGotFirst = new Promise((resolve) => {
    resolveClientGotFirst = resolve;
  });

  const mock = await startMock(t, async (req, res, state) => {
    state.authorization = req.headers.authorization;
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    state.requestBody = Buffer.concat(chunks).toString('utf8');
    state.requestUrl = req.url;
    res.writeHead(200, {
      'content-type': 'text/event-stream; charset=utf-8',
      'cache-control': 'no-cache',
    });
    res.write('data: {"choices":[{"delta":{"content":"第一块"}}]}\n\n');
    try {
      await withTimeout(clientGotFirst, 4000, '等待客户端收到首块 SSE 事件超时');
    } catch (error) {
      state.timeoutError = error;
      res.end();
      return;
    }
    state.secondChunkSent = true;
    res.write('data: {"choices":[{"delta":{"content":"第二块"}}]}\n\n');
    res.write('data: [DONE]\n\n');
    res.end();
  });

  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-chat-test-key',
    costChatUnits: 10,
    machineLimitUnits: 100,
    ipDailyClaimLimit: 5,
    ipDailyRequestLimit: 5,
    globalDailyBudgetUnits: 1000,
  });
  const claimed = await claimTrial(gw.url, MACHINE_A);
  const token = claimed.body.token;

  const controller = new AbortController();
  const guard = setTimeout(() => controller.abort(), 6000);
  try {
    const response = await fetch(`${gw.url}/v1/chat/completions`, {
      method: 'POST',
      headers: {
        authorization: `Bearer ${token}`,
        'content-type': 'application/json',
        accept: 'text/event-stream',
      },
      body: JSON.stringify({ model: 'mock-chat', stream: true, messages: [{ role: 'user', content: '你好' }] }),
      signal: controller.signal,
    });
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /text\/event-stream/);

    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let text = '';
    while (!text.includes('第一块')) {
      const { value, done } = await reader.read();
      if (done) break;
      text += decoder.decode(value, { stream: true });
    }
    assert.ok(text.includes('第一块'), '客户端应已收到第一块 SSE 数据');
    assert.notEqual(mock.state.secondChunkSent, true, '客户端收到首块时上游尚未发送第二块');
    assert.equal(mock.state.timeoutError, undefined, '上游不应因等待客户端而超时');
    resolveClientGotFirst();

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      text += decoder.decode(value, { stream: true });
    }
    assert.equal(mock.state.secondChunkSent, true);
    assert.ok(text.includes('第二块'));
    assert.ok(text.includes('[DONE]'));
    assert.equal(mock.state.authorization, 'Bearer sk-chat-test-key');
    assert.equal(mock.state.requestUrl, '/v1/chat/completions');
    assert.equal(JSON.parse(mock.state.requestBody).stream, true);
  } finally {
    clearTimeout(guard);
  }
});

test('POST /v1/audio/transcriptions 流式转发 multipart 音频', async (t) => {
  let resolveFirstChunk;
  const firstChunkSeen = new Promise((resolve) => {
    resolveFirstChunk = resolve;
  });

  const mock = await startMock(t, async (req, res, state) => {
    state.contentType = req.headers['content-type'];
    state.authorization = req.headers.authorization;
    const chunks = [];
    let isFirst = true;
    for await (const chunk of req) {
      chunks.push(chunk);
      if (isFirst) {
        isFirst = false;
        state.secondPartSentBeforeFirstChunk = state.secondPartSent === true;
        resolveFirstChunk();
      }
    }
    state.body = Buffer.concat(chunks);
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ text: '转写结果：测试音频', bytes: state.body.length }));
  });

  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-asr-test-key',
    costAsrUnits: 20,
    machineLimitUnits: 100,
    ipDailyClaimLimit: 5,
    ipDailyRequestLimit: 5,
    globalDailyBudgetUnits: 1000,
  });
  const claimed = await claimTrial(gw.url, MACHINE_C);
  const token = claimed.body.token;

  const boundary = '----trial-gateway-test-boundary';
  const audioHead = Buffer.from([0xff, 0xfb, 0x90, 0x00, 0x01, 0x02, 0x03]);
  const audioTail = Buffer.from([0x04, 0x05, 0x06, 0x07, 0x08]);
  const part1 = Buffer.concat([
    Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="model"\r\n\r\nwhisper-1\r\n`),
    Buffer.from(
      `--${boundary}\r\nContent-Disposition: form-data; name="file"; filename="sample-long-audio.mp3"\r\nContent-Type: audio/mpeg\r\n\r\n`,
    ),
    audioHead,
  ]);
  const part2 = Buffer.concat([audioTail, Buffer.from(`\r\n--${boundary}--\r\n`)]);

  let releaseError = null;
  const bodyStream = new ReadableStream({
    async start(controller) {
      controller.enqueue(new Uint8Array(part1));
      try {
        await withTimeout(firstChunkSeen, 4000, '上游未在客户端发送后半段前收到首块音频数据');
      } catch (error) {
        releaseError = error;
        controller.error(error);
        return;
      }
      mock.state.secondPartSent = true;
      controller.enqueue(new Uint8Array(part2));
      controller.close();
    },
  });

  let response;
  try {
    response = await fetch(`${gw.url}/v1/audio/transcriptions`, {
      method: 'POST',
      headers: {
        authorization: `Bearer ${token}`,
        'content-type': `multipart/form-data; boundary=${boundary}`,
      },
      body: bodyStream,
      duplex: 'half',
    });
  } catch (error) {
    assert.fail(releaseError ? releaseError.message : `multipart 请求失败：${error.message}`);
  }

  const body = await response.json();
  assert.equal(response.status, 200);
  assert.equal(body.text, '转写结果：测试音频');
  assert.equal(mock.state.authorization, 'Bearer sk-asr-test-key');
  assert.equal(mock.state.contentType, `multipart/form-data; boundary=${boundary}`);
  assert.equal(mock.state.secondPartSentBeforeFirstChunk, false);
  assert.ok(mock.state.body.includes(audioHead));
  assert.ok(mock.state.body.includes(audioTail));
  assert.ok(mock.state.body.toString('utf8').includes('sample-long-audio.mp3'));
});

test('Embeddings 转发并扣减额度', async (t) => {
  const mock = await okEmbeddingMock(t);
  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-embedding-test-key',
    costEmbeddingUnits: 5,
    machineLimitUnits: 20,
    ipDailyClaimLimit: 5,
    ipDailyRequestLimit: 5,
    globalDailyBudgetUnits: 100,
  });
  const claimed = await claimTrial(gw.url, MACHINE_A);
  assert.equal(claimed.body.remainingUnits, 20);

  const payload = { model: 'bge-m3', input: ['第一段', '第二段'] };
  const first = await callModel(gw.url, '/v1/embeddings', claimed.body.token, payload);
  assert.equal(first.status, 200);
  assert.deepEqual(first.body.data[0].embedding, [0.1, 0.2]);
  assert.equal(mock.state.requests.length, 1);
  assert.equal(mock.state.requests[0].url, '/v1/embeddings');
  assert.equal(mock.state.requests[0].authorization, 'Bearer sk-embedding-test-key');
  assert.equal(mock.state.requests[0].contentType, 'application/json');
  assert.deepEqual(JSON.parse(mock.state.requests[0].body), payload);

  const afterFirst = await claimTrial(gw.url, MACHINE_A);
  assert.equal(afterFirst.body.remainingUnits, 15);
  assert.equal(afterFirst.body.limitUnits, 20);
  assert.equal(gw.store.getAccount(MACHINE_A).used_units, 5);

  const second = await callModel(gw.url, '/v1/embeddings', afterFirst.body.token, payload);
  assert.equal(second.status, 200);
  assert.equal(gw.store.getAccount(MACHINE_A).used_units, 10);
});

test('单机额度耗尽返回 429 TRIAL_QUOTA_EXHAUSTED', async (t) => {
  const mock = await okEmbeddingMock(t);
  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-quota-test-key',
    costEmbeddingUnits: 5,
    machineLimitUnits: 5,
    ipDailyClaimLimit: 10,
    ipDailyRequestLimit: 10,
    globalDailyBudgetUnits: 1000,
  });
  const claimed = await claimTrial(gw.url, MACHINE_A);
  assert.equal(claimed.body.remainingUnits, 5);

  const first = await callModel(gw.url, '/v1/embeddings', claimed.body.token, {
    model: 'bge-m3',
    input: ['用满额度'],
  });
  assert.equal(first.status, 200);
  assert.equal(mock.state.requests.length, 1);
  assert.equal(gw.store.getAccount(MACHINE_A).used_units, 5);

  const exhausted = await callModel(gw.url, '/v1/embeddings', claimed.body.token, {
    model: 'bge-m3',
    input: ['超额请求'],
  });
  assert.equal(exhausted.status, 429);
  assert.equal(exhausted.body.code, 'TRIAL_QUOTA_EXHAUSTED');
  assert.match(exhausted.body.message, /额度|体验/);
  assertGuides(exhausted.body);
  assert.equal(mock.state.requests.length, 1);
  assert.equal(gw.store.getAccount(MACHINE_A).used_units, 5);

  const claimedAgain = await claimTrial(gw.url, MACHINE_A);
  assert.equal(claimedAgain.body.remainingUnits, 0);
  assert.equal(claimedAgain.body.limitUnits, 5);
});

test('并发请求原子扣减不会超额', async (t) => {
  const mock = await okEmbeddingMock(t);
  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-concurrency-test-key',
    costEmbeddingUnits: 5,
    machineLimitUnits: 10,
    ipDailyClaimLimit: 5,
    ipDailyRequestLimit: 20,
    globalDailyBudgetUnits: 1000,
  });
  const claimed = await claimTrial(gw.url, MACHINE_A);
  const token = claimed.body.token;

  const results = await Promise.all(
    Array.from({ length: 5 }, (_, index) =>
      callModel(gw.url, '/v1/embeddings', token, {
        model: 'bge-m3',
        input: [`并发请求 ${index}`],
      }),
    ),
  );
  const succeeded = results.filter((result) => result.status === 200);
  const rejected = results.filter((result) => result.status === 429);
  assert.equal(succeeded.length, 2);
  assert.equal(rejected.length, 3);
  for (const result of rejected) {
    assert.equal(result.body.code, 'TRIAL_QUOTA_EXHAUSTED');
    assertGuides(result.body);
  }
  assert.equal(mock.state.requests.length, 2);
  assert.equal(gw.store.getAccount(MACHINE_A).used_units, 10);
});

test('IP 日上限拦截返回 429 IP_LIMIT_REACHED', async (t) => {
  const mock = await okEmbeddingMock(t);
  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-ip-limit-test-key',
    costEmbeddingUnits: 5,
    machineLimitUnits: 100,
    ipDailyClaimLimit: 1,
    ipDailyRequestLimit: 2,
    globalDailyBudgetUnits: 1000,
  });

  const claimed = await claimTrial(gw.url, MACHINE_A);
  assert.equal(claimed.status, 200);

  const secondMachine = await claimTrial(gw.url, MACHINE_B);
  assert.equal(secondMachine.status, 429);
  assert.equal(secondMachine.body.code, 'IP_LIMIT_REACHED');
  assertGuides(secondMachine.body);
  assert.equal(gw.store.getAccount(MACHINE_B), null);

  for (let index = 0; index < 2; index += 1) {
    const ok = await callModel(gw.url, '/v1/embeddings', claimed.body.token, {
      model: 'bge-m3',
      input: [`第 ${index + 1} 次`],
    });
    assert.equal(ok.status, 200);
  }
  assert.equal(mock.state.requests.length, 2);

  const limited = await callModel(gw.url, '/v1/embeddings', claimed.body.token, {
    model: 'bge-m3',
    input: ['超限请求'],
  });
  assert.equal(limited.status, 429);
  assert.equal(limited.body.code, 'IP_LIMIT_REACHED');
  assert.match(limited.body.message, /请求次数|上限/);
  assertGuides(limited.body);
  assert.equal(mock.state.requests.length, 2);
});

test('全局日预算熔断返回 503 DAILY_BUDGET_REACHED', async (t) => {
  const mock = await okEmbeddingMock(t);
  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: 'sk-budget-test-key',
    costEmbeddingUnits: 5,
    machineLimitUnits: 100,
    ipDailyClaimLimit: 10,
    ipDailyRequestLimit: 10,
    globalDailyBudgetUnits: 5,
  });

  const before = await (await fetch(`${gw.url}/health`)).json();
  assert.equal(before.dailyBudgetReached, false);

  const claimedA = await claimTrial(gw.url, MACHINE_A);
  const first = await callModel(gw.url, '/v1/embeddings', claimedA.body.token, {
    model: 'bge-m3',
    input: ['预算内请求'],
  });
  assert.equal(first.status, 200);
  assert.equal(mock.state.requests.length, 1);

  const after = await (await fetch(`${gw.url}/health`)).json();
  assert.equal(after.dailyBudgetReached, true);
  assert.equal(gw.store.getGlobalUsage(after.day).used_units, 5);

  const claimedB = await claimTrial(gw.url, MACHINE_B);
  const blocked = await callModel(gw.url, '/v1/embeddings', claimedB.body.token, {
    model: 'bge-m3',
    input: ['熔断后的请求'],
  });
  assert.equal(blocked.status, 503);
  assert.equal(blocked.body.code, 'DAILY_BUDGET_REACHED');
  assert.match(blocked.body.message, /总预算|预算/);
  assertGuides(blocked.body);
  assert.equal(mock.state.requests.length, 1);
});

test('上游密钥绝不出现在响应头、错误体与日志中', async (t) => {
  const upstreamKey = 'sk-trial-gateway-echo-key-9876543210';
  const mock = await startMock(t, async (req, res) => {
    for await (const chunk of req) {
      void chunk;
    }
    res.writeHead(200, {
      'content-type': 'application/json',
      'x-echo-authorization': `Bearer ${req.headers.authorization}`,
      'x-echo-raw': req.headers.authorization,
      'x-safe-header': 'kept',
    });
    res.end(JSON.stringify({ ok: true }));
  });
  const gw = await startGateway(t, {
    upstreamBaseUrl: `${mock.url}/v1`,
    upstreamApiKey: upstreamKey,
    costEmbeddingUnits: 5,
    machineLimitUnits: 100,
    ipDailyClaimLimit: 10,
    ipDailyRequestLimit: 10,
    globalDailyBudgetUnits: 1000,
  });
  const claimed = await claimTrial(gw.url, MACHINE_A);
  const token = claimed.body.token;
  const response = await fetch(`${gw.url}/v1/embeddings`, {
    method: 'POST',
    headers: {
      authorization: `Bearer ${token}`,
      'content-type': 'application/json',
    },
    body: JSON.stringify({ model: 'bge-m3', input: ['脱敏检查'] }),
  });
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('x-safe-header'), 'kept');
  assert.equal(response.headers.get('x-echo-authorization'), null);
  assert.equal(response.headers.get('x-echo-raw'), null);
  const responseText = await response.text();
  assert.ok(!responseText.includes(upstreamKey));
  const headerDump = JSON.stringify([...response.headers.entries()]);
  assert.ok(!headerDump.includes(upstreamKey));
  const logText = gw.logs.join('\n');
  assert.ok(!logText.includes(upstreamKey), '日志不得包含真实上游 API Key');
  assert.ok(!logText.includes(token), '日志不得包含体验令牌');
  assert.ok(!/authorization/i.test(logText), '日志不得记录认证头');

  const deadServer = http.createServer();
  const deadUrl = await listenLoopback(deadServer);
  await closeServer(deadServer);
  const failingGateway = await startGateway(t, {
    upstreamBaseUrl: `${deadUrl}/v1`,
    upstreamApiKey: upstreamKey,
    machineLimitUnits: 100,
    ipDailyClaimLimit: 10,
    ipDailyRequestLimit: 10,
    globalDailyBudgetUnits: 1000,
  });
  const failingClaim = await claimTrial(failingGateway.url, MACHINE_B);
  const failed = await callModel(failingGateway.url, '/v1/embeddings', failingClaim.body.token, {
    model: 'bge-m3',
    input: ['上游不可用'],
  });
  assert.equal(failed.status, 502);
  assert.equal(failed.body.code, 'UPSTREAM_UNAVAILABLE');
  assertGuides(failed.body);
  assert.ok(!failed.text.includes(upstreamKey));
  const failedHeaderDump = JSON.stringify([...failed.headers.entries()]);
  assert.ok(!failedHeaderDump.includes(upstreamKey));
  const failingLogs = failingGateway.logs.join('\n');
  assert.ok(!failingLogs.includes(upstreamKey), '错误日志不得包含真实上游 API Key');
  assert.ok(!failingLogs.includes(failingClaim.body.token), '错误日志不得包含体验令牌');
});
