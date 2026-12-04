// 持久化：订单表 + 通知事件表。
//
// 用 node:sqlite（Node 22+ 内置），不引第三方库 —— 这东西要长期跑，
// 少一个原生编译依赖就少一个上线当天挂掉的理由。
//
// 幂等靠数据库唯一约束，不靠内存：
//   orders.out_trade_no      PRIMARY KEY
//   notify_events.notify_id  UNIQUE   ← 同一条通知重复推送只生效一次
// 内存 Map 只能做 demo，进程一重启就重复发货。

import { DatabaseSync } from "node:sqlite";
import { mkdirSync } from "node:fs";
import { dirname } from "node:path";

export function openDb(dbPath) {
  mkdirSync(dirname(dbPath), { recursive: true });
  const db = new DatabaseSync(dbPath);
  db.exec("PRAGMA journal_mode = WAL");
  db.exec("PRAGMA foreign_keys = ON");

  db.exec(`
    CREATE TABLE IF NOT EXISTS orders (
      out_trade_no   TEXT PRIMARY KEY,
      app_id         TEXT NOT NULL DEFAULT 'default',  -- 哪个应用收的（laaper/kemo/…）
      user_id        TEXT,                   -- 下单用户（Supabase user id）
      product_id     TEXT NOT NULL,
      subject        TEXT NOT NULL,
      total_amount   TEXT NOT NULL,          -- 元，两位小数文本，不用浮点
      status         TEXT NOT NULL,          -- CREATED | PAID | CLOSED | REFUNDED | PARTIAL_REFUND
      channel        TEXT NOT NULL DEFAULT 'alipay',  -- 走哪条支付通道
      trade_no       TEXT,                   -- 通道交易号
      buyer_id       TEXT,
      created_at     INTEGER NOT NULL,
      paid_at        INTEGER,
      closed_at      INTEGER,
      refunded_amount TEXT NOT NULL DEFAULT '0.00',
      raw_notify     TEXT,                   -- 脱敏后的最后一次通知快照
      entitlement_applied INTEGER NOT NULL DEFAULT 0  -- 权益（订阅）是否已发到云端
    );
    CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status);
    CREATE INDEX IF NOT EXISTS idx_orders_trade_no ON orders(trade_no);

    -- 注意：idx_orders_app 不能在这里建。
    -- 旧库还没有 app_id 列，建索引会报 "no such column: app_id" 把服务直接弄挂。
    -- 索引必须在补列之后建（见下面）。
  `);

  // 兼容旧库：缺列就补（ALTER TABLE ADD COLUMN 重复执行会报错，所以先查）
  const cols = new Set(db.prepare("PRAGMA table_info(orders)").all().map((c) => c.name));
  const migrations = [
    ["user_id", "ALTER TABLE orders ADD COLUMN user_id TEXT"],
    ["entitlement_applied", "ALTER TABLE orders ADD COLUMN entitlement_applied INTEGER NOT NULL DEFAULT 0"],
    // 多应用维度：旧库补列时默认填 'default'，不影响已有数据
    ["app_id", "ALTER TABLE orders ADD COLUMN app_id TEXT NOT NULL DEFAULT 'default'"],
    ["channel", "ALTER TABLE orders ADD COLUMN channel TEXT NOT NULL DEFAULT 'alipay'"],
  ];
  for (const [name, sql] of migrations) {
    if (!cols.has(name)) db.exec(sql);
  }
  // 补列后索引才能建（旧库补列前没这一列）
  db.exec("CREATE INDEX IF NOT EXISTS idx_orders_app ON orders(app_id, created_at)");

  db.exec(`
    CREATE TABLE IF NOT EXISTS notify_events (
      notify_id      TEXT PRIMARY KEY,       -- 支付宝 notify_id，天然幂等键
      out_trade_no   TEXT NOT NULL,
      trade_no       TEXT,
      trade_status   TEXT NOT NULL,
      received_at    INTEGER NOT NULL,
      applied        INTEGER NOT NULL DEFAULT 0
    );

    CREATE TABLE IF NOT EXISTS refunds (
      out_request_no TEXT PRIMARY KEY,
      out_trade_no   TEXT NOT NULL,
      refund_amount  TEXT NOT NULL,
      status         TEXT NOT NULL,          -- PENDING | SUCCESS | FAILED
      trade_no       TEXT,
      created_at     INTEGER NOT NULL,
      confirmed_at   INTEGER
    );
    CREATE INDEX IF NOT EXISTS idx_refunds_order ON refunds(out_trade_no);
  `);

  return db;
}

export function nowSec() {
  return Math.floor(Date.now() / 1000);
}
