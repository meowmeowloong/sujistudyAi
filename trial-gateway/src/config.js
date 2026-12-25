import crypto from 'node:crypto';
import path from 'node:path';

const DEFAULTS = {
  host: '127.0.0.1',
  port: 8787,
  dbPath: path.join('data', 'trial-gateway.sqlite'),
  tokenTtlHours: 720,
  machineLimitUnits: 1000,
  ipDailyClaimLimit: 3,
  ipDailyRequestLimit: 60,
  globalDailyBudgetUnits: 20000,
  costChatUnits: 10,
  costAsrUnits: 20,
  costEmbeddingUnits: 5,
  trustProxy: false,
  upstreamTimeoutMs: 0,
};

function pick(overrideValue, envValue, fallback) {
  if (overrideValue !== undefined && overrideValue !== null) return overrideValue;
  if (envValue !== undefined && envValue !== '') return envValue;
  return fallback;
}

function parseBoolean(value, label) {
  if (typeof value === 'boolean') return value;
  const normalized = String(value).trim().toLowerCase();
  if (['1', 'true', 'yes', 'on'].includes(normalized)) return true;
  if (['0', 'false', 'no', 'off', ''].includes(normalized)) return false;
  throw new Error(`配置项 ${label} 必须为布尔值`);
}

function parseInteger(value, label, { min = 0, max = Number.MAX_SAFE_INTEGER } = {}) {
  const raw = typeof value === 'number' ? value : Number(String(value).trim());
  if (!Number.isInteger(raw) || raw < min || raw > max) {
    throw new Error(`配置项 ${label} 必须为不小于 ${min} 的整数`);
  }
  return raw;
}

/**
 * 解析网关配置。环境变量提供默认值，overrides 用于代码或测试显式覆盖。
 * 上游能力支持 `TRIAL_CHAT_*`、`TRIAL_ASR_*`、`TRIAL_EMBEDDING_*` 覆盖通用
 * `TRIAL_UPSTREAM_BASE_URL` 与 `TRIAL_UPSTREAM_API_KEY`。
 */
export function resolveConfig(env = process.env, overrides = {}) {
  const host = String(pick(overrides.host, env.HOST, DEFAULTS.host));
  const port = parseInteger(pick(overrides.port, env.PORT, DEFAULTS.port), 'PORT', { min: 1, max: 65535 });
  const rawDbPath = String(pick(overrides.dbPath, env.TRIAL_DB_PATH, DEFAULTS.dbPath));
  const dbPath = rawDbPath === ':memory:' ? ':memory:' : path.resolve(rawDbPath);

  const tokenTtlHours = parseInteger(
    pick(overrides.tokenTtlHours, env.TRIAL_TOKEN_TTL_HOURS, DEFAULTS.tokenTtlHours),
    'TRIAL_TOKEN_TTL_HOURS',
    { min: 1 },
  );

  const machineLimitUnits = parseInteger(
    pick(overrides.machineLimitUnits, env.TRIAL_MACHINE_LIMIT_UNITS, DEFAULTS.machineLimitUnits),
    'TRIAL_MACHINE_LIMIT_UNITS',
    { min: 0 },
  );
  const ipDailyClaimLimit = parseInteger(
    pick(overrides.ipDailyClaimLimit, env.TRIAL_IP_DAILY_CLAIM_LIMIT, DEFAULTS.ipDailyClaimLimit),
    'TRIAL_IP_DAILY_CLAIM_LIMIT',
    { min: 0 },
  );
  const ipDailyRequestLimit = parseInteger(
    pick(overrides.ipDailyRequestLimit, env.TRIAL_IP_DAILY_REQUEST_LIMIT, DEFAULTS.ipDailyRequestLimit),
    'TRIAL_IP_DAILY_REQUEST_LIMIT',
    { min: 0 },
  );
  const globalDailyBudgetUnits = parseInteger(
    pick(overrides.globalDailyBudgetUnits, env.TRIAL_GLOBAL_DAILY_BUDGET_UNITS, DEFAULTS.globalDailyBudgetUnits),
    'TRIAL_GLOBAL_DAILY_BUDGET_UNITS',
    { min: 0 },
  );

  const costChatUnits = parseInteger(
    pick(overrides.costChatUnits ?? overrides.costs?.chat, env.TRIAL_CHAT_COST_UNITS, DEFAULTS.costChatUnits),
    'TRIAL_CHAT_COST_UNITS',
    { min: 1 },
  );
  const costAsrUnits = parseInteger(
    pick(overrides.costAsrUnits ?? overrides.costs?.asr, env.TRIAL_ASR_COST_UNITS, DEFAULTS.costAsrUnits),
    'TRIAL_ASR_COST_UNITS',
    { min: 1 },
  );
  const costEmbeddingUnits = parseInteger(
    pick(
      overrides.costEmbeddingUnits ?? overrides.costs?.embedding,
      env.TRIAL_EMBEDDING_COST_UNITS,
      DEFAULTS.costEmbeddingUnits,
    ),
    'TRIAL_EMBEDDING_COST_UNITS',
    { min: 1 },
  );

  const trustProxy = parseBoolean(
    pick(overrides.trustProxy, env.TRIAL_TRUST_PROXY, DEFAULTS.trustProxy),
    'TRIAL_TRUST_PROXY',
  );
  const upstreamTimeoutMs = parseInteger(
    pick(overrides.upstreamTimeoutMs, env.TRIAL_UPSTREAM_TIMEOUT_MS, DEFAULTS.upstreamTimeoutMs),
    'TRIAL_UPSTREAM_TIMEOUT_MS',
    { min: 0 },
  );

  const globalBaseUrl = String(pick(overrides.upstreamBaseUrl, env.TRIAL_UPSTREAM_BASE_URL, '')).trim();
  const globalApiKey = String(pick(overrides.upstreamApiKey, env.TRIAL_UPSTREAM_API_KEY, '')).trim();
  const capacity = (name, envPrefix) => ({
    baseUrl: String(
      pick(
        overrides[`${name}BaseUrl`] ?? overrides.upstreams?.[name]?.baseUrl,
        env[`${envPrefix}_BASE_URL`],
        globalBaseUrl,
      ),
    ).trim(),
    apiKey: String(
      pick(
        overrides[`${name}ApiKey`] ?? overrides.upstreams?.[name]?.apiKey,
        env[`${envPrefix}_API_KEY`],
        globalApiKey,
      ),
    ).trim(),
  });

  let tokenSecret = pick(overrides.tokenSecret, env.TRIAL_TOKEN_SECRET, '');
  tokenSecret = tokenSecret === null || tokenSecret === undefined ? '' : String(tokenSecret).trim();
  let tokenSecretEphemeral = false;
  if (!tokenSecret) {
    if (env.NODE_ENV === 'production') {
      throw new Error('生产环境必须配置 TRIAL_TOKEN_SECRET');
    }
    tokenSecret = crypto.randomBytes(32).toString('hex');
    tokenSecretEphemeral = true;
  } else if (tokenSecret.length < 16) {
    throw new Error('配置项 TRIAL_TOKEN_SECRET 长度不能少于 16 个字符');
  }

  return {
    host,
    port,
    dbPath,
    tokenSecret,
    tokenSecretEphemeral,
    tokenTtlSeconds: tokenTtlHours * 3600,
    machineLimitUnits,
    ipDailyClaimLimit,
    ipDailyRequestLimit,
    globalDailyBudgetUnits,
    costs: {
      chat: costChatUnits,
      asr: costAsrUnits,
      embedding: costEmbeddingUnits,
    },
    trustProxy,
    upstreamTimeoutMs,
    upstreams: {
      chat: capacity('chat', 'TRIAL_CHAT'),
      asr: capacity('asr', 'TRIAL_ASR'),
      embedding: capacity('embedding', 'TRIAL_EMBEDDING'),
    },
    logger: overrides.logger ?? null,
  };
}

export function loadConfig(env = process.env) {
  return resolveConfig(env, {});
}

export { DEFAULTS };
