import fs from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';

export class GatewayError extends Error {
  constructor(code, status, message, extra = {}) {
    super(message);
    this.name = 'GatewayError';
    this.code = code;
    this.status = status;
    this.extra = extra;
  }
}

const QUOTA_MESSAGE = '本机公益体验额度已用尽，请前往硅基流动、智谱申请个人免费 API Key 后继续使用。';
const IP_LIMIT_MESSAGE = '当前网络今日体验请求次数已达上限，请明日再试或前往硅基流动、智谱申请个人免费 API Key。';
const BUDGET_MESSAGE = '公益体验网关今日总预算已用尽，请明日再试或前往硅基流动、智谱申请个人免费 API Key。';

export class TrialStore {
  constructor(dbPath) {
    this.dbPath = dbPath;
    if (dbPath !== ':memory:') {
      fs.mkdirSync(path.dirname(dbPath), { recursive: true });
    }
    this.db = new DatabaseSync(dbPath);
    this.closed = false;
    this.db.exec('PRAGMA journal_mode = WAL; PRAGMA busy_timeout = 5000;');
    this.db.exec(`
      CREATE TABLE IF NOT EXISTS trial_accounts (
        machine_hash TEXT PRIMARY KEY,
        token_id TEXT NOT NULL,
        used_units INTEGER NOT NULL DEFAULT 0,
        limit_units INTEGER NOT NULL,
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS ip_daily_usage (
        day TEXT NOT NULL,
        ip TEXT NOT NULL,
        claim_count INTEGER NOT NULL DEFAULT 0,
        request_count INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (day, ip)
      );
      CREATE TABLE IF NOT EXISTS global_daily_usage (
        day TEXT PRIMARY KEY,
        used_units INTEGER NOT NULL DEFAULT 0,
        request_count INTEGER NOT NULL DEFAULT 0
      );
    `);
  }

  transaction(fn) {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const result = fn();
      this.db.exec('COMMIT');
      return result;
    } catch (error) {
      try {
        this.db.exec('ROLLBACK');
      } catch {
        // 回滚失败时保留原始错误
      }
      throw error;
    }
  }

  getAccount(machineHash) {
    const row = this.db
      .prepare(
        'SELECT machine_hash, token_id, used_units, limit_units, created_at, updated_at FROM trial_accounts WHERE machine_hash = ?',
      )
      .get(machineHash);
    if (!row) return null;
    return {
      machine_hash: row.machine_hash,
      token_id: row.token_id,
      used_units: Number(row.used_units),
      limit_units: Number(row.limit_units),
      created_at: row.created_at,
      updated_at: row.updated_at,
    };
  }

  getGlobalUsage(day) {
    const row = this.db
      .prepare('SELECT day, used_units, request_count FROM global_daily_usage WHERE day = ?')
      .get(day);
    if (!row) return { day, used_units: 0, request_count: 0 };
    return {
      day: row.day,
      used_units: Number(row.used_units),
      request_count: Number(row.request_count),
    };
  }

  getIpUsage(day, ip) {
    const row = this.db
      .prepare('SELECT day, ip, claim_count, request_count FROM ip_daily_usage WHERE day = ? AND ip = ?')
      .get(day, ip);
    if (!row) return { day, ip, claim_count: 0, request_count: 0 };
    return {
      day: row.day,
      ip: row.ip,
      claim_count: Number(row.claim_count),
      request_count: Number(row.request_count),
    };
  }

  isDailyBudgetReached(day, budgetUnits) {
    return this.getGlobalUsage(day).used_units >= budgetUnits;
  }

  /**
   * 领取或重复领取体验令牌。重复领取保留已有 used_units 与 limit_units。
   */
  claim({ machineHash, tokenId, ip, day, limitUnits, ipClaimLimit, now }) {
    return this.transaction(() => {
      const ipRow = this.db
        .prepare('SELECT claim_count FROM ip_daily_usage WHERE day = ? AND ip = ?')
        .get(day, ip);
      const claimCount = ipRow ? Number(ipRow.claim_count) : 0;
      if (claimCount >= ipClaimLimit) {
        throw new GatewayError(
          'IP_LIMIT_REACHED',
          429,
          '同一网络今日领取体验令牌次数已达上限，请明日再试或前往硅基流动、智谱申请个人免费 API Key。',
        );
      }

      this.db
        .prepare(
          `INSERT INTO ip_daily_usage (day, ip, claim_count, request_count)
           VALUES (?, ?, 1, 0)
           ON CONFLICT(day, ip) DO UPDATE SET claim_count = claim_count + 1`,
        )
        .run(day, ip);

      const existing = this.getAccount(machineHash);
      if (existing) {
        this.db
          .prepare('UPDATE trial_accounts SET token_id = ?, updated_at = ? WHERE machine_hash = ?')
          .run(tokenId, now, machineHash);
        return { ...existing, token_id: tokenId, updated_at: now, created: false };
      }

      this.db
        .prepare(
          `INSERT INTO trial_accounts (machine_hash, token_id, used_units, limit_units, created_at, updated_at)
           VALUES (?, ?, 0, ?, ?, ?)`,
        )
        .run(machineHash, tokenId, limitUnits, now, now);
      return {
        machine_hash: machineHash,
        token_id: tokenId,
        used_units: 0,
        limit_units: limitUnits,
        created_at: now,
        updated_at: now,
        created: true,
      };
    });
  }

  /**
   * 原子预扣一次转发额度。全局日预算、IP 日请求数、单机总额度在同一事务内校验并条件更新。
   */
  reserveUsage({ machineHash, tokenId, ip, day, cost, ipRequestLimit, globalBudget, now }) {
    return this.transaction(() => {
      const account = this.getAccount(machineHash);
      if (!account) {
        throw new GatewayError('INVALID_TRIAL_TOKEN', 401, '体验令牌无效，请重新领取。');
      }
      if (account.token_id !== tokenId) {
        throw new GatewayError('TRIAL_TOKEN_REVOKED', 401, '体验令牌已失效，请重新领取最新令牌。');
      }

      const globalUsage = this.getGlobalUsage(day);
      if (globalUsage.used_units + cost > globalBudget) {
        throw new GatewayError('DAILY_BUDGET_REACHED', 503, BUDGET_MESSAGE, { day });
      }

      const ipUsage = this.getIpUsage(day, ip);
      if (ipUsage.request_count >= ipRequestLimit) {
        throw new GatewayError('IP_LIMIT_REACHED', 429, IP_LIMIT_MESSAGE);
      }

      if (account.used_units + cost > account.limit_units) {
        throw new GatewayError('TRIAL_QUOTA_EXHAUSTED', 429, QUOTA_MESSAGE);
      }

      const accountUpdate = this.db
        .prepare(
          `UPDATE trial_accounts
           SET used_units = used_units + ?, updated_at = ?
           WHERE machine_hash = ? AND token_id = ? AND used_units + ? <= limit_units`,
        )
        .run(cost, now, machineHash, tokenId, cost);
      if (Number(accountUpdate.changes) !== 1) {
        throw new GatewayError('TRIAL_QUOTA_EXHAUSTED', 429, QUOTA_MESSAGE);
      }

      const ipUpdate = this.db
        .prepare(
          `INSERT INTO ip_daily_usage (day, ip, claim_count, request_count)
           VALUES (?, ?, 0, 1)
           ON CONFLICT(day, ip) DO UPDATE SET request_count = request_count + 1
           WHERE ip_daily_usage.request_count < ?`,
        )
        .run(day, ip, ipRequestLimit);
      if (Number(ipUpdate.changes) !== 1) {
        throw new GatewayError('IP_LIMIT_REACHED', 429, IP_LIMIT_MESSAGE);
      }

      const globalUpdate = this.db
        .prepare(
          `INSERT INTO global_daily_usage (day, used_units, request_count)
           VALUES (?, ?, 1)
           ON CONFLICT(day) DO UPDATE SET
             used_units = used_units + excluded.used_units,
             request_count = request_count + 1
           WHERE global_daily_usage.used_units + excluded.used_units <= ?`,
        )
        .run(day, cost, globalBudget);
      if (Number(globalUpdate.changes) !== 1) {
        throw new GatewayError('DAILY_BUDGET_REACHED', 503, BUDGET_MESSAGE, { day });
      }

      return {
        usedUnits: account.used_units + cost,
        limitUnits: account.limit_units,
        remainingUnits: account.limit_units - account.used_units - cost,
        globalUsedUnits: globalUsage.used_units + cost,
      };
    });
  }

  close() {
    if (this.closed) return;
    this.closed = true;
    try {
      this.db.close();
    } catch {
      // 关闭失败不影响进程退出
    }
  }
}
