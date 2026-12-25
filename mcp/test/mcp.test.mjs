import assert from 'node:assert/strict';
import test from 'node:test';
import { DatabaseSync } from 'node:sqlite';
import { createMcpHandler } from '../sujistudy-mcp.mjs';

function makeFixtureDb() {
  const db = new DatabaseSync(':memory:');
  db.exec(`
    CREATE TABLE harness_run (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id VARCHAR(64) NOT NULL UNIQUE,
      status VARCHAR(16) NOT NULL,
      user_id BIGINT NULL
    );
    CREATE TABLE pack (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id VARCHAR(64) NOT NULL UNIQUE,
      title VARCHAR(200) NULL,
      status VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
      structure_json TEXT NULL,
      created_at DATETIME DEFAULT CURRENT_TIMESTAMP
    );
    CREATE TABLE pack_point (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      pack_id BIGINT NOT NULL,
      section VARCHAR(200) NULL,
      point_name VARCHAR(400) NOT NULL,
      conclusion TEXT NULL,
      status VARCHAR(16) NOT NULL DEFAULT 'DONE',
      order_index INT NOT NULL,
      exam_paper_hits INT NOT NULL DEFAULT 0,
      past_exam_hits INT NOT NULL DEFAULT 0,
      total_question_hits INT NOT NULL DEFAULT 0,
      exam_heat_score DOUBLE NOT NULL DEFAULT 0
    );
    CREATE TABLE point_supplement (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id VARCHAR(64) NOT NULL,
      point_id BIGINT NOT NULL,
      user_id BIGINT NOT NULL,
      mode VARCHAR(20) NOT NULL,
      content TEXT NOT NULL,
      sources_json TEXT NOT NULL,
      model VARCHAR(255) NOT NULL,
      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
    );
    CREATE TABLE pack_evidence (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      point_id BIGINT NOT NULL,
      ev_type VARCHAR(32) NOT NULL,
      locator_json VARCHAR(512) NULL,
      snippet VARCHAR(1024) NULL,
      status VARCHAR(16) NOT NULL DEFAULT 'DONE'
    );
    CREATE TABLE material (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      title VARCHAR(200) NOT NULL,
      material_type VARCHAR(32) NOT NULL,
      status VARCHAR(32) NOT NULL,
      page_count INT NULL,
      duration_sec INT NULL,
      local_source_path VARCHAR(1024) NULL,
      created_at DATETIME DEFAULT CURRENT_TIMESTAMP
    );
    INSERT INTO harness_run (run_id, status, user_id) VALUES ('run-1', 'DONE', 1);
    INSERT INTO pack (run_id, title, status) VALUES ('run-1', '计网复习笔记', 'DONE');
    INSERT INTO pack_point (pack_id, section, point_name, conclusion, status, order_index)
      VALUES (1, '旧章节', '停止等待协议', '基本结论', 'PENDING_CONFIRM', 0),
             (1, '旧章节', 'CRC校验', '确定结论', 'DONE', 1);
    INSERT INTO material (title, material_type, status, page_count) VALUES ('期末真题.pdf', 'PAST_EXAM', 'READY', 8);
  `);
  return db;
}

test('handles initialize, notifications, ping and tool listing', () => {
  const db = makeFixtureDb();
  const handle = createMcpHandler(db);

  const init = handle({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2024-11-05' } });
  assert.equal(init.result.serverInfo.name, 'sujistudy-local');
  assert.equal(handle({ jsonrpc: '2.0', method: 'notifications/initialized' }), null);
  assert.deepEqual(handle({ jsonrpc: '2.0', id: 2, method: 'ping' }).result, {});

  const list = handle({ jsonrpc: '2.0', id: 3, method: 'tools/list' });
  const names = list.result.tools.map((t) => t.name);
  assert.deepEqual(names, [
    'list_notes',
    'get_note',
    'search_notes',
    'list_materials',
    'add_point_supplement',
    'reorder_note_outline',
    'update_note_title',
  ]);
  db.close();
});

test('supports reading notes, adding supplement card while keeping PENDING_CONFIRM, and reordering outline', () => {
  const db = makeFixtureDb();
  const handle = createMcpHandler(db);

  const notes = JSON.parse(handle({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'list_notes' } }).result.content[0].text);
  assert.equal(notes.length, 1);
  assert.equal(notes[0].pendingConfirmCount, 1);

  const badSup = handle({
    jsonrpc: '2.0', id: 2, method: 'tools/call',
    params: { name: 'add_point_supplement', arguments: { runId: 'run-1', pointId: 2, content: '不应写入' } },
  });
  assert.equal(badSup.result.isError, true);

  const okSup = handle({
    jsonrpc: '2.0', id: 3, method: 'tools/call',
    params: { name: 'add_point_supplement', arguments: { runId: 'run-1', pointId: 1, content: '补充说明' } },
  });
  assert.equal(okSup.result.isError, false);
  const supPayload = JSON.parse(okSup.result.content[0].text);
  assert.equal(supPayload.statusKept, 'PENDING_CONFIRM');

  const reorg = handle({
    jsonrpc: '2.0', id: 4, method: 'tools/call',
    params: {
      name: 'reorder_note_outline',
      arguments: {
        runId: 'run-1',
        points: [
          { pointId: 2, section: '第1章 差错控制', orderIndex: 0 },
          { pointId: 1, section: '第2章 流量控制', orderIndex: 1 },
        ],
      },
    },
  });
  assert.equal(JSON.parse(reorg.result.content[0].text).updatedCount, 2);

  const detail = JSON.parse(handle({
    jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'get_note', arguments: { runId: 'run-1' } },
  }).result.content[0].text);
  assert.equal(detail.points[0].pointName, 'CRC校验');
  assert.equal(detail.points[0].section, '第1章 差错控制');
  assert.equal(detail.points[1].status, 'PENDING_CONFIRM');
  assert.equal(detail.points[1].supplements.length, 1);
  assert.equal(detail.points[1].supplements[0].content, '补充说明');
  db.close();
});
