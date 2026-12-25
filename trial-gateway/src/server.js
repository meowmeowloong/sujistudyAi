import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { fileURLToPath } from 'node:url';
import { loadConfig, resolveConfig } from './config.js';
import { GatewayError, TrialStore } from './store.js';

export const FREE_KEY_GUIDES = [
  {
    provider: 'siliconflow',
    name: '硅基流动 SiliconFlow',
    url: 'https://cloud.siliconflow.cn',
    description: '注册并登录控制台，在「API 密钥」中创建个人 Key，可领取平台提供的免费模型额度。',
  },
  {
    provider: 'zhipu',
    name: '智谱 AI 开放平台',
    url: 'https://open.bigmodel.cn',
    description: '注册并完成个人认证，在控制台「API 密钥」中创建个人 Key，可使用个人免费额度。',
  },
];

export const ROUTES = {
  '/v1/chat/completions': { capability: 'chat', upstreamPath: '/chat/completions', cost: 'chat' },
  '/v1/audio/transcriptions': { capability: 'asr', upstreamPath: '/audio/transcriptions', cost: 'asr' },
  '/v1/embeddings': { capability: 'embedding', upstreamPath: '/embeddings', cost: 'embedding' },
};

const MACHINE_HASH_PATTERN = /^[A-Za-z0-9_-]{16,128}$/;
const MAX_CLAIM_BODY_BYTES = 16 * 1024;
const HOP_BY_HOP_HEADERS = new Set([
  'connection',
  'keep-alive',
  'proxy-authenticate',
  'proxy-authorization',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade',
]);

function dayKey(nowMs = Date.now()) {
  return new Date(nowMs).toISOString().slice(0, 10);
}

function tokenIdFor(token) {
  return crypto.createHash('sha256').update(token).digest('hex');
}

function signTrialToken({ machineHash, secret, ttlSeconds, nowMs = Date.now() }) {
  const iat = Math.floor(nowMs / 1000);
  const exp = iat + ttlSeconds;
  const payload = {
    mid: machineHash,
    jti: crypto.randomBytes(12).toString('base64url'),
    iat,
    exp,
  };
  const payloadB64 = Buffer.from(JSON.stringify(payload), 'utf8').toString('base64url');
  const signature = crypto.createHmac('sha256', secret).update(payloadB64).digest('base64url');
  return {
    token: `${payloadB64}.${signature}`,
    expiresAt: new Date(exp * 1000).toISOString(),
    payload,
  };
}

function verifyTrialToken(token, secret, nowMs = Date.now()) {
  if (typeof token !== 'string') return null;
  const parts = token.split('.');
  if (parts.length !== 2) return null;
  const [payloadB64, signatureB64] = parts;
  if (!payloadB64 || !signatureB64) return null;

  const expected = crypto.createHmac('sha256', secret).update(payloadB64).digest();
  let provided;
  try {
    provided = Buffer.from(signatureB64, 'base64url');
  } catch {
    return null;
  }
  if (provided.length !== expected.length || !crypto.timingSafeEqual(provided, expected)) {
    return null;
  }

  let payload;
  try {
    payload = JSON.parse(Buffer.from(payloadB64, 'base64url').toString('utf8'));
  } catch {
    return null;
  }
  if (!payload || typeof payload.mid !== 'string' || typeof payload.exp !== 'number') return null;
  if (payload.exp * 1000 <= nowMs) return null;
  return payload;
}

function extractBearerToken(req) {
  const raw = req.headers.authorization;
  if (typeof raw !== 'string') return null;
  const match = /^Bearer\s+(\S+)$/i.exec(raw.trim());
  return match ? match[1] : null;
}

function normalizeIp(ip) {
  if (typeof ip !== 'string') return '';
  return ip.startsWith('::ffff:') ? ip.slice('::ffff:'.length) : ip;
}

function getClientIp(req, trustProxy) {
  const remoteIp = normalizeIp(req.socket?.remoteAddress ?? '');
  if (!trustProxy) return remoteIp;
  const forwarded = req.headers['x-forwarded-for'];
  if (typeof forwarded === 'string' && forwarded.trim()) {
    const first = forwarded.split(',')[0].trim();
    if (first) return normalizeIp(first);
  }
  return remoteIp;
}

function collectSecrets(config) {
  const values = new Set();
  for (const capability of Object.values(config.upstreams)) {
    if (capability?.apiKey) values.add(capability.apiKey);
  }
  if (config.tokenSecret) values.add(config.tokenSecret);
  return [...values].filter((value) => typeof value === 'string' && value.length > 0);
}

function redactSecrets(text, secrets) {
  let output = String(text ?? '');
  for (const secret of secrets) {
    if (secret && secret.length >= 4) {
      output = output.split(secret).join('[REDACTED]');
    }
  }
  return output;
}

function sendJson(res, status, payload) {
  if (res.headersSent) return;
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(body),
    'cache-control': 'no-store',
  });
  res.end(body);
}

function sendGatewayError(res, error, secrets) {
  const isGatewayError = error instanceof GatewayError;
  const status = isGatewayError ? error.status : 500;
  const code = isGatewayError ? error.code : 'INTERNAL_ERROR';
  const message = isGatewayError
    ? redactSecrets(error.message, secrets)
    : '网关内部错误，请稍后重试。';
  const body = { code, message };
  if ([429, 502, 503, 504].includes(status)) {
    body.guides = FREE_KEY_GUIDES;
  }
  sendJson(res, status, body);
}

async function readJsonBody(req, maxBytes) {
  const declaredLength = Number(req.headers['content-length']);
  if (Number.isFinite(declaredLength) && declaredLength > maxBytes) {
    throw new GatewayError('PAYLOAD_TOO_LARGE', 413, '请求体过大。');
  }
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      throw new GatewayError('PAYLOAD_TOO_LARGE', 413, '请求体过大。');
    }
    chunks.push(chunk);
  }
  if (total === 0) {
    throw new GatewayError('INVALID_REQUEST', 400, '请求体不能为空。');
  }
  let parsed;
  try {
    parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    throw new GatewayError('INVALID_REQUEST', 400, '请求体必须为合法 JSON。');
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new GatewayError('INVALID_REQUEST', 400, '请求体必须为 JSON 对象。');
  }
  return parsed;
}

function buildUpstreamUrl(baseUrl, upstreamPath) {
  if (typeof baseUrl !== 'string' || !baseUrl.trim()) {
    throw new GatewayError('UPSTREAM_NOT_CONFIGURED', 503, '网关尚未配置上游模型地址，请联系管理员或填写个人 API Key。');
  }
  const joined = `${baseUrl.trim().replace(/\/+$/, '')}${upstreamPath}`;
  let parsed;
  try {
    parsed = new URL(joined);
  } catch {
    throw new GatewayError('UPSTREAM_NOT_CONFIGURED', 503, '网关上游模型地址配置无效，请联系管理员或填写个人 API Key。');
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new GatewayError('UPSTREAM_NOT_CONFIGURED', 503, '网关上游模型地址仅支持 HTTP 或 HTTPS。');
  }
  return parsed.toString();
}

function buildUpstreamHeaders(req, apiKey) {
  const headers = {
    'user-agent': 'sujistudy-trial-gateway/1.0',
  };
  const contentType = req.headers['content-type'];
  if (typeof contentType === 'string' && contentType) {
    headers['content-type'] = contentType;
  }
  const accept = req.headers.accept;
  if (typeof accept === 'string' && accept) {
    headers.accept = accept;
  }
  const contentLength = req.headers['content-length'];
  if (typeof contentLength === 'string' && /^\d+$/.test(contentLength.trim())) {
    headers['content-length'] = contentLength.trim();
  }
  if (apiKey) {
    headers.authorization = `Bearer ${apiKey}`;
  }
  return headers;
}

function buildDownstreamHeaders(upstreamHeaders, secrets) {
  const headers = {};
  for (const [name, value] of upstreamHeaders) {
    const lower = name.toLowerCase();
    if (HOP_BY_HOP_HEADERS.has(lower)) continue;
    if (lower === 'content-length' || lower === 'content-encoding') continue;
    if (typeof value === 'string' && secrets.some((secret) => value.includes(secret))) continue;
    headers[lower] = value;
  }
  return headers;
}

export function createGatewayServer(options = {}) {
  const config = resolveConfig(process.env, options);
  const store = new TrialStore(config.dbPath);
  const secrets = collectSecrets(config);
  const logger = config.logger ?? console;
  const logInfo = (message) => {
    if (typeof logger.info === 'function') logger.info(message);
  };
  const logError = (message) => {
    if (typeof logger.error === 'function') logger.error(message);
  };

  async function handleClaim(req, res) {
    const body = await readJsonBody(req, MAX_CLAIM_BODY_BYTES);
    const rawHash = body.machineCodeHash;
    if (typeof rawHash !== 'string') {
      throw new GatewayError('INVALID_MACHINE_CODE', 400, 'machineCodeHash 必须为 16~128 位字母、数字、短横线或下划线组成的字符串。');
    }
    const trimmed = rawHash.trim();
    if (!MACHINE_HASH_PATTERN.test(trimmed)) {
      throw new GatewayError('INVALID_MACHINE_CODE', 400, 'machineCodeHash 必须为 16~128 位字母、数字、短横线或下划线组成的字符串。');
    }
    const machineHash = trimmed.toLowerCase();
    const nowMs = Date.now();
    const now = new Date(nowMs).toISOString();
    const day = dayKey(nowMs);
    const ip = getClientIp(req, config.trustProxy);
    const signed = signTrialToken({
      machineHash,
      secret: config.tokenSecret,
      ttlSeconds: config.tokenTtlSeconds,
      nowMs,
    });
    const tokenId = tokenIdFor(signed.token);
    const account = store.claim({
      machineHash,
      tokenId,
      ip,
      day,
      limitUnits: config.machineLimitUnits,
      ipClaimLimit: config.ipDailyClaimLimit,
      now,
    });
    sendJson(res, 200, {
      token: signed.token,
      expiresAt: signed.expiresAt,
      remainingUnits: Math.max(0, account.limit_units - account.used_units),
      limitUnits: account.limit_units,
      guides: FREE_KEY_GUIDES,
    });
  }

  async function handleProxy(req, res, route) {
    const token = extractBearerToken(req);
    if (!token) {
      throw new GatewayError('UNAUTHORIZED', 401, '缺少体验 Bearer 令牌，请先调用 POST /trial/claim 领取。');
    }
    const payload = verifyTrialToken(token, config.tokenSecret);
    if (!payload) {
      throw new GatewayError('INVALID_TRIAL_TOKEN', 401, '体验令牌无效或已过期，请重新领取。');
    }

    const upstream = config.upstreams[route.capability];
    const targetUrl = buildUpstreamUrl(upstream.baseUrl, route.upstreamPath);
    const ip = getClientIp(req, config.trustProxy);
    const nowMs = Date.now();
    const day = dayKey(nowMs);
    const cost = config.costs[route.cost];
    store.reserveUsage({
      machineHash: payload.mid,
      tokenId: tokenIdFor(token),
      ip,
      day,
      cost,
      ipRequestLimit: config.ipDailyRequestLimit,
      globalBudget: config.globalDailyBudgetUnits,
      now: new Date(nowMs).toISOString(),
    });

    const abortController = new AbortController();
    const onResponseClose = () => {
      if (!res.writableEnded) abortController.abort();
    };
    res.on('close', onResponseClose);
    const signal =
      config.upstreamTimeoutMs > 0
        ? AbortSignal.any([abortController.signal, AbortSignal.timeout(config.upstreamTimeoutMs)])
        : abortController.signal;

    let upstreamResponse;
    try {
      upstreamResponse = await fetch(targetUrl, {
        method: 'POST',
        headers: buildUpstreamHeaders(req, upstream.apiKey),
        body: req,
        duplex: 'half',
        signal,
      });
    } catch (error) {
      res.off('close', onResponseClose);
      if (abortController.signal.aborted) {
        if (!res.destroyed) res.destroy();
        return;
      }
      const timedOut = error?.name === 'TimeoutError' || error?.cause?.name === 'TimeoutError';
      if (timedOut) {
        throw new GatewayError('UPSTREAM_TIMEOUT', 504, '上游模型响应超时，请稍后重试或填写个人 API Key。');
      }
      throw new GatewayError('UPSTREAM_UNAVAILABLE', 502, '上游模型服务暂不可用，请稍后重试或填写个人 API Key。');
    }

    if (res.destroyed) {
      try {
        await upstreamResponse.body?.cancel();
      } catch {
        // 客户端已断开时忽略取消异常
      }
      return;
    }

    const responseHeaders = buildDownstreamHeaders(upstreamResponse.headers, secrets);
    res.writeHead(upstreamResponse.status, responseHeaders);
    res.flushHeaders();

    if (!upstreamResponse.body) {
      res.end();
      return;
    }

    const upstreamStream = Readable.fromWeb(upstreamResponse.body);
    try {
      await pipeline(upstreamStream, res);
    } catch {
      if (!res.destroyed) res.destroy();
    }
  }

  async function routeRequest(req, res) {
    const parsedUrl = new URL(req.url || '/', 'http://trial-gateway.local');
    const pathname = parsedUrl.pathname;

    if (pathname === '/health') {
      if (req.method !== 'GET') {
        throw new GatewayError('METHOD_NOT_ALLOWED', 405, '健康检查仅支持 GET 请求。');
      }
      const day = dayKey();
      const usage = store.getGlobalUsage(day);
      sendJson(res, 200, {
        ok: true,
        dailyBudgetReached: usage.used_units >= config.globalDailyBudgetUnits,
        day,
      });
      return;
    }

    if (pathname === '/trial/claim') {
      if (req.method !== 'POST') {
        throw new GatewayError('METHOD_NOT_ALLOWED', 405, '体验令牌领取仅支持 POST 请求。');
      }
      await handleClaim(req, res);
      return;
    }

    const route = ROUTES[pathname];
    if (route) {
      if (req.method !== 'POST') {
        throw new GatewayError('METHOD_NOT_ALLOWED', 405, '模型转发接口仅支持 POST 请求。');
      }
      await handleProxy(req, res, route);
      return;
    }

    throw new GatewayError('NOT_FOUND', 404, '接口不存在。');
  }

  const server = http.createServer((req, res) => {
    const startedAt = Date.now();
    let logEmitted = false;
    const emitRequestLog = () => {
      if (logEmitted) return;
      logEmitted = true;
      let pathname = '/';
      try {
        pathname = new URL(req.url || '/', 'http://trial-gateway.local').pathname;
      } catch {
        pathname = '/';
      }
      logInfo(`[trial-gateway] ${req.method} ${pathname} ${res.statusCode || 0} ${Date.now() - startedAt}ms`);
    };
    res.once('finish', emitRequestLog);
    res.once('close', emitRequestLog);

    routeRequest(req, res).catch((error) => {
      if (res.headersSent) {
        if (!res.destroyed) res.destroy();
        return;
      }
      const code = error instanceof GatewayError ? error.code : 'INTERNAL_ERROR';
      if (!(error instanceof GatewayError)) {
        const safeMessage = redactSecrets(error?.message ?? error, secrets);
        logError(`[trial-gateway] 内部异常 ${safeMessage}`);
      } else if (error.status >= 500) {
        logError(`[trial-gateway] 处理失败 ${code}`);
      }
      sendGatewayError(res, error, secrets);
    });
  });

  // 不限制长录音上传耗时，也不因空闲连接提前中断长 SSE。
  server.requestTimeout = 0;
  server.headersTimeout = 60_000;
  server.keepAliveTimeout = 65_000;
  server.store = store;
  server.config = config;
  server.once('close', () => store.close());
  return server;
}

function startFromCli() {
  const envFile = path.resolve(process.cwd(), '.env');
  if (fs.existsSync(envFile) && typeof process.loadEnvFile === 'function') {
    try {
      process.loadEnvFile(envFile);
    } catch {
      console.error('[trial-gateway] 读取 .env 失败，继续使用进程环境变量。');
    }
  }

  let config;
  try {
    config = loadConfig(process.env);
  } catch (error) {
    console.error(`[trial-gateway] 配置无效：${error.message}`);
    process.exit(1);
  }

  const server = createGatewayServer();
  if (server.config.tokenSecretEphemeral) {
    console.warn('[trial-gateway] 未配置 TRIAL_TOKEN_SECRET，本进程使用临时随机密钥，重启后令牌会失效。');
  }
  server.listen(config.port, config.host, () => {
    console.log(`[trial-gateway] 监听 http://${config.host}:${config.port}`);
  });

  const shutdown = (signal) => {
    console.log(`[trial-gateway] 收到 ${signal}，正在关闭。`);
    const timer = setTimeout(() => {
      server.closeAllConnections?.();
      process.exit(1);
    }, 10_000);
    timer.unref();
    server.close(() => {
      clearTimeout(timer);
      process.exit(0);
    });
    server.closeIdleConnections?.();
  };
  process.once('SIGINT', () => shutdown('SIGINT'));
  process.once('SIGTERM', () => shutdown('SIGTERM'));
}

const isMainModule = (() => {
  if (!process.argv[1]) return false;
  try {
    return path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
  } catch {
    return false;
  }
})();

if (isMainModule) {
  startFromCli();
}
