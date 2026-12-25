import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { DatabaseSync } from 'node:sqlite';
import { pathToFileURL } from 'node:url';

const DEFAULT_PROTOCOL_VERSION = '2024-11-05';
const SERVER_INFO = { name: 'sujistudy-local', version: '1.0.0' };

export function resolveDbPath(env = process.env) {
  const configured = env.SUJISTUDY_DB_PATH?.trim();
  if (configured) return configured;
  if (process.platform === 'win32' && env.LOCALAPPDATA?.trim()) {
    return path.join(env.LOCALAPPDATA.trim(), 'SujiStudyAI', 'sujistudy.db');
  }
  return path.join(os.homedir(), '.sujistudy', 'sujistudy.db');
}

export function openDatabase(dbPath) {
  if (!fs.existsSync(dbPath)) {
    throw new Error(`找不到数据库文件：${dbPath}`);
  }
  const db = new DatabaseSync(dbPath);
  db.exec('PRAGMA busy_timeout = 5000;');
  db.exec('PRAGMA foreign_keys = ON;');
  return db;
}

const TOOLS = [
  {
    name: 'list_notes',
    description: '列出本机桌面端所有复习笔记及其考点总数、待确定考点数。',
    inputSchema: {
      type: 'object',
      properties: {},
      additionalProperties: false,
    },
  },
  {
    name: 'get_note',
    description: '读取指定复习笔记的完整目录、考点正文、待确定状态、已有 AI 补充卡片与可选证据摘录。',
    inputSchema: {
      type: 'object',
      properties: {
        runId: { type: 'string', description: '复习笔记 runId' },
        includeEvidence: { type: 'boolean', description: '是否返回关联证据摘录，默认 false' },
        onlyPendingConfirm: { type: 'boolean', description: '是否只返回 PENDING_CONFIRM 待确定考点，默认 false' },
      },
      required: ['runId'],
      additionalProperties: false,
    },
  },
  {
    name: 'search_notes',
    description: '按关键词搜索复习笔记考点（标题、章节、结论）与证据摘录。',
    inputSchema: {
      type: 'object',
      properties: {
        query: { type: 'string', description: '搜索关键词' },
        runId: { type: 'string', description: '可选，限定某份复习笔记 runId' },
        limit: { type: 'integer', description: '最多返回条数（1-50，默认 20）' },
      },
      required: ['query'],
      additionalProperties: false,
    },
  },
  {
    name: 'list_materials',
    description: '列出本机材料库中的视频、讲义、课件与真题及其预处理状态。',
    inputSchema: {
      type: 'object',
      properties: {
        limit: { type: 'integer', description: '最多返回条数（1-200，默认 100）' },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'add_point_supplement',
    description: '为 PENDING_CONFIRM（待确定）考点新增一张 AI 补充卡片，保留原「待确定」标签不变。',
    inputSchema: {
      type: 'object',
      properties: {
        runId: { type: 'string', description: '复习笔记 runId' },
        pointId: { type: 'integer', description: '考点 ID（来自 get_note）' },
        content: { type: 'string', description: 'AI 补充正文（Markdown）' },
        mode: { type: 'string', enum: ['MODEL_KNOWLEDGE', 'WEB_SEARCH'], description: '补充来源类型，默认 MODEL_KNOWLEDGE' },
        model: { type: 'string', description: '生成补充内容的模型标识，默认 codex' },
      },
      required: ['runId', 'pointId', 'content'],
      additionalProperties: false,
    },
  },
  {
    name: 'reorder_note_outline',
    description: '按指定章节名称、考点名称和顺序重排复习笔记目录（保留原证据与状态）。',
    inputSchema: {
      type: 'object',
      properties: {
        runId: { type: 'string', description: '复习笔记 runId' },
        points: {
          type: 'array',
          description: '目标目录项列表',
          items: {
            type: 'object',
            properties: {
              pointId: { type: 'integer' },
              section: { type: 'string' },
              pointName: { type: 'string' },
              orderIndex: { type: 'integer' },
            },
            required: ['pointId', 'section', 'orderIndex'],
            additionalProperties: false,
          },
        },
      },
      required: ['runId', 'points'],
      additionalProperties: false,
    },
  },
  {
    name: 'update_note_title',
    description: '修改指定复习笔记的标题。',
    inputSchema: {
      type: 'object',
      properties: {
        runId: { type: 'string', description: '复习笔记 runId' },
        title: { type: 'string', description: '新标题（1-200 字符）' },
      },
      required: ['runId', 'title'],
      additionalProperties: false,
    },
  },
];

function asTextResult(data, isError = false) {
  return {
    content: [{ type: 'text', text: typeof data === 'string' ? data : JSON.stringify(data, null, 2) }],
    isError,
  };
}

function clampInt(value, fallback, min, max) {
  const n = Number(value);
  if (!Number.isInteger(n)) return fallback;
  return Math.max(min, Math.min(max, n));
}

function requireNonEmptyString(value, label, maxLen = 4000) {
  if (typeof value !== 'string' || !value.trim()) {
    throw new Error(`${label} 不能为空`);
  }
  const trimmed = value.trim();
  if (trimmed.length > maxLen) {
    throw new Error(`${label} 长度超出限制（最多 ${maxLen} 字符）`);
  }
  return trimmed;
}

function findPack(db, runId) {
  const pack = db.prepare('SELECT id, run_id, title, status, created_at FROM pack WHERE run_id = ? LIMIT 1').get(runId);
  if (!pack) {
    throw new Error(`找不到复习笔记：${runId}`);
  }
  return pack;
}

export function createMcpHandler(db) {
  function executeTool(name, args = {}) {
    switch (name) {
      case 'list_notes': {
        const rows = db.prepare(`
          SELECT p.run_id AS runId, p.title, p.status, p.created_at AS createdAt,
                 COUNT(pt.id) AS pointCount,
                 SUM(CASE WHEN pt.status = 'PENDING_CONFIRM'
                            OR COALESCE(pt.conclusion, '') LIKE '%待确认%'
                            OR COALESCE(pt.conclusion, '') LIKE '%待确定%' THEN 1 ELSE 0 END) AS pendingConfirmCount
          FROM pack p
          LEFT JOIN pack_point pt ON pt.pack_id = p.id
          GROUP BY p.id
          ORDER BY p.created_at DESC, p.id DESC
        `).all();
        return asTextResult(rows);
      }

      case 'get_note': {
        const runId = requireNonEmptyString(args.runId, 'runId', 64);
        const pack = findPack(db, runId);
        const includeEvidence = Boolean(args.includeEvidence);
        const onlyPending = Boolean(args.onlyPendingConfirm);
        const whereStatus = onlyPending
          ? "AND (status = 'PENDING_CONFIRM' OR COALESCE(conclusion, '') LIKE '%待确认%' OR COALESCE(conclusion, '') LIKE '%待确定%')"
          : '';
        const points = db.prepare(`
          SELECT id, section, point_name AS pointName, conclusion, status, order_index AS orderIndex,
                 exam_paper_hits AS examPaperHits, past_exam_hits AS pastExamHits, exam_heat_score AS examHeatScore
          FROM pack_point
          WHERE pack_id = ? ${whereStatus}
          ORDER BY order_index ASC, id ASC
        `).all(pack.id);
        const supplements = db.prepare(`
          SELECT id, point_id AS pointId, mode, content, model, created_at AS createdAt
          FROM point_supplement
          WHERE run_id = ?
          ORDER BY id ASC
        `).all(runId);
        const supByPoint = new Map();
        for (const s of supplements) {
          if (!supByPoint.has(s.pointId)) supByPoint.set(s.pointId, []);
          supByPoint.get(s.pointId).push(s);
        }
        let evByPoint = null;
        if (includeEvidence && points.length > 0) {
          evByPoint = new Map();
          const ids = points.map((p) => p.id);
          const placeholders = ids.map(() => '?').join(',');
          const evRows = db.prepare(`
            SELECT id, point_id AS pointId, ev_type AS evType, locator_json AS locatorJson, snippet, status
            FROM pack_evidence
            WHERE point_id IN (${placeholders})
            ORDER BY id ASC
          `).all(...ids);
          for (const ev of evRows) {
            if (!evByPoint.has(ev.pointId)) evByPoint.set(ev.pointId, []);
            evByPoint.get(ev.pointId).push(ev);
          }
        }
        return asTextResult({
          pack,
          points: points.map((p) => ({
            ...p,
            supplements: supByPoint.get(p.id) ?? [],
            ...(includeEvidence ? { evidence: evByPoint?.get(p.id) ?? [] } : {}),
          })),
        });
      }

      case 'search_notes': {
        const query = requireNonEmptyString(args.query, 'query', 500);
        const limit = clampInt(args.limit, 20, 1, 50);
        const like = `%${query}%`;
        if (args.runId) {
          const runId = requireNonEmptyString(args.runId, 'runId', 64);
          const pack = findPack(db, runId);
          const rows = db.prepare(`
            SELECT p.run_id AS runId, pt.id AS pointId, pt.section, pt.point_name AS pointName,
                   pt.status, substr(COALESCE(pt.conclusion, ''), 1, 400) AS conclusion
            FROM pack_point pt
            JOIN pack p ON p.id = pt.pack_id
            WHERE pt.pack_id = ?
              AND (pt.point_name LIKE ? OR COALESCE(pt.section, '') LIKE ? OR COALESCE(pt.conclusion, '') LIKE ?)
            ORDER BY pt.order_index ASC, pt.id ASC
            LIMIT ?
          `).all(pack.id, like, like, like, limit);
          return asTextResult(rows);
        }
        const rows = db.prepare(`
          SELECT p.run_id AS runId, pt.id AS pointId, pt.section, pt.point_name AS pointName,
                 pt.status, substr(COALESCE(pt.conclusion, ''), 1, 400) AS conclusion
          FROM pack_point pt
          JOIN pack p ON p.id = pt.pack_id
          WHERE pt.point_name LIKE ? OR COALESCE(pt.section, '') LIKE ? OR COALESCE(pt.conclusion, '') LIKE ?
          ORDER BY p.created_at DESC, pt.order_index ASC
          LIMIT ?
        `).all(like, like, like, limit);
        return asTextResult(rows);
      }

      case 'list_materials': {
        const limit = clampInt(args.limit, 100, 1, 200);
        const rows = db.prepare(`
          SELECT id, title, material_type AS materialType, status, page_count AS pageCount,
                 duration_sec AS durationSec, local_source_path AS localSourcePath, created_at AS createdAt
          FROM material
          ORDER BY id DESC
          LIMIT ?
        `).all(limit);
        return asTextResult(rows);
      }

      case 'add_point_supplement': {
        const runId = requireNonEmptyString(args.runId, 'runId', 64);
        const pointId = Number(args.pointId);
        if (!Number.isInteger(pointId) || pointId <= 0) {
          throw new Error('pointId 必须为正整数');
        }
        const content = requireNonEmptyString(args.content, 'content', 20000);
        const mode = args.mode === 'WEB_SEARCH' ? 'WEB_SEARCH' : 'MODEL_KNOWLEDGE';
        const model = typeof args.model === 'string' && args.model.trim() ? args.model.trim().slice(0, 200) : 'codex';
        const pack = findPack(db, runId);
        const point = db.prepare('SELECT id, pack_id, point_name, status, conclusion FROM pack_point WHERE id = ? LIMIT 1').get(pointId);
        if (!point || point.pack_id !== pack.id) {
          throw new Error(`复习笔记 ${runId} 中不存在考点 ${pointId}`);
        }
        const isPendingText = typeof point.conclusion === 'string'
          && (point.conclusion.includes('待确认') || point.conclusion.includes('待确定'));
        if (point.status !== 'PENDING_CONFIRM' && !isPendingText) {
          throw new Error('仅待确定（PENDING_CONFIRM 或正文含「待确认／待确定」）的考点允许新增 AI 补充卡片');
        }
        const run = db.prepare('SELECT user_id FROM harness_run WHERE run_id = ? LIMIT 1').get(runId);
        const userId = run?.user_id ?? 1;
        const createdAt = new Date().toISOString().replace('T', ' ').slice(0, 19);
        const info = db.prepare(`
          INSERT INTO point_supplement (run_id, point_id, user_id, mode, content, sources_json, model, created_at)
          VALUES (?, ?, ?, ?, ?, '[]', ?, ?)
        `).run(runId, pointId, userId, mode, content, model, createdAt);
        return asTextResult({
          id: Number(info.lastInsertRowid),
          runId,
          pointId,
          pointName: point.point_name,
          statusKept: point.status,
          mode,
          model,
          createdAt,
        });
      }

      case 'reorder_note_outline': {
        const runId = requireNonEmptyString(args.runId, 'runId', 64);
        if (!Array.isArray(args.points) || args.points.length === 0) {
          throw new Error('points 必须为非空数组');
        }
        const pack = findPack(db, runId);
        const updateWithName = db.prepare(
          'UPDATE pack_point SET section = ?, point_name = ?, order_index = ? WHERE id = ? AND pack_id = ?',
        );
        const updateSectionOnly = db.prepare(
          'UPDATE pack_point SET section = ?, order_index = ? WHERE id = ? AND pack_id = ?',
        );
        let updated = 0;
        db.exec('BEGIN IMMEDIATE;');
        try {
          for (const item of args.points) {
            const pointId = Number(item?.pointId);
            const orderIndex = Number(item?.orderIndex);
            const section = requireNonEmptyString(item?.section, 'section', 200);
            if (!Number.isInteger(pointId) || pointId <= 0 || !Number.isInteger(orderIndex) || orderIndex < 0) {
              throw new Error('points 项中的 pointId 须为正整数且 orderIndex 须为非负整数');
            }
            const res = typeof item?.pointName === 'string' && item.pointName.trim()
              ? updateWithName.run(section, item.pointName.trim().slice(0, 400), orderIndex, pointId, pack.id)
              : updateSectionOnly.run(section, orderIndex, pointId, pack.id);
            updated += Number(res.changes);
          }
          const ordered = db.prepare(
            'SELECT section, point_name AS point FROM pack_point WHERE pack_id = ? ORDER BY order_index ASC, id ASC',
          ).all(pack.id);
          db.prepare('UPDATE pack SET structure_json = ? WHERE id = ?').run(JSON.stringify(ordered), pack.id);
          db.exec('COMMIT;');
        } catch (err) {
          db.exec('ROLLBACK;');
          throw err;
        }
        return asTextResult({ runId, updatedCount: updated });
      }

      case 'update_note_title': {
        const runId = requireNonEmptyString(args.runId, 'runId', 64);
        const title = requireNonEmptyString(args.title, 'title', 200);
        const pack = findPack(db, runId);
        db.prepare('UPDATE pack SET title = ? WHERE id = ?').run(title, pack.id);
        return asTextResult({ runId, title });
      }

      default:
        throw new Error(`未知工具：${name}`);
    }
  }

  return function handleMessage(msg) {
    if (!msg || typeof msg !== 'object' || msg.jsonrpc !== '2.0' || typeof msg.method !== 'string') {
      return { jsonrpc: '2.0', id: msg?.id ?? null, error: { code: -32600, message: '无效 JSON-RPC 请求' } };
    }
    if (msg.method.startsWith('notifications/')) {
      return null;
    }
    const id = msg.id ?? null;
    const params = msg.params ?? {};
    try {
      switch (msg.method) {
        case 'initialize':
          return {
            jsonrpc: '2.0',
            id,
            result: {
              protocolVersion: typeof params.protocolVersion === 'string' && params.protocolVersion.trim()
                ? params.protocolVersion.trim()
                : DEFAULT_PROTOCOL_VERSION,
              capabilities: { tools: {} },
              serverInfo: SERVER_INFO,
            },
          };
        case 'ping':
          return { jsonrpc: '2.0', id, result: {} };
        case 'tools/list':
          return { jsonrpc: '2.0', id, result: { tools: TOOLS } };
        case 'tools/call': {
          if (typeof params.name !== 'string' || !params.name.trim()) {
            return { jsonrpc: '2.0', id, error: { code: -32602, message: '缺少工具名称' } };
          }
          const result = executeTool(params.name.trim(), params.arguments ?? {});
          return { jsonrpc: '2.0', id, result };
        }
        default:
          return { jsonrpc: '2.0', id, error: { code: -32601, message: `未知方法：${msg.method}` } };
      }
    } catch (error) {
      if (msg.method === 'tools/call') {
        return { jsonrpc: '2.0', id, result: asTextResult(error instanceof Error ? error.message : String(error), true) };
      }
      return { jsonrpc: '2.0', id, error: { code: -32603, message: error instanceof Error ? error.message : String(error) } };
    }
  };
}

function startStdioServer() {
  const dbPath = resolveDbPath();
  const db = openDatabase(dbPath);
  const handleMessage = createMcpHandler(db);

  const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
  rl.on('line', (line) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    let parsed;
    try {
      parsed = JSON.parse(trimmed);
    } catch {
      process.stdout.write(`${JSON.stringify({ jsonrpc: '2.0', id: null, error: { code: -32700, message: 'JSON 解析失败' } })}\n`);
      return;
    }
    const response = handleMessage(parsed);
    if (response !== null) {
      process.stdout.write(`${JSON.stringify(response)}\n`);
    }
  });
  rl.on('close', () => {
    db.close();
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  startStdioServer();
}
