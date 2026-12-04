// 旧库升级测试。
//
// 为什么单独写这一套：所有其他测试都用**新建的库**，自带新表结构，
// 所以永远抓不到「升级已有库」这条路径的 bug。
//
// 今天真实踩到了一次：`CREATE INDEX ... ON orders(app_id)` 写在补列之前，
// 旧库一启动就 `no such column: app_id` 直接挂掉 —— 而 120 项测试全绿。

import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";

const results = [];
const ok = (name, cond, extra = "") => {
  results.push({ name, pass: !!cond });
  console.log(`${cond ? "  PASS" : "  FAIL"}  ${name}${extra ? "  " + extra : ""}`);
};

const { openDb } = await import("./src/db.js");
const { OrderStore } = await import("./src/store.js");

console.log("\n=== 造一个「老版本」的库 ===");
const dir = mkdtempSync(join(tmpdir(), "laaper-upgrade-"));
const dbPath = join(dir, "legacy.db");

// 手工建一张没有 app_id / channel 列的表 —— 模拟 P1 之前的版本
{
  const raw = new DatabaseSync(dbPath);
  raw.exec(`
    CREATE TABLE orders (
      out_trade_no   TEXT PRIMARY KEY,
      user_id        TEXT,
      product_id     TEXT NOT NULL,
      subject        TEXT NOT NULL,
      total_amount   TEXT NOT NULL,
      status         TEXT NOT NULL,
      trade_no       TEXT,
      buyer_id       TEXT,
      created_at     INTEGER NOT NULL,
      paid_at        INTEGER,
      closed_at      INTEGER,
      refunded_amount TEXT NOT NULL DEFAULT '0.00',
      raw_notify     TEXT,
      entitlement_applied INTEGER NOT NULL DEFAULT 0
    );
  `);
  raw
    .prepare(
      `INSERT INTO orders (out_trade_no, user_id, product_id, subject, total_amount, status, created_at)
       VALUES (?, ?, ?, ?, ?, 'PAID', ?)`
    )
    .run("LAAP20260101000000AAAA0001", "old-user", "year", "旧的年费单", "99.00", 1767225600);
  raw.close();
  ok("旧库创建成功（无 app_id 列）", true);
}

console.log("\n=== 用新代码打开旧库 ===");
let db;
let openError = null;
try {
  db = openDb(dbPath);
} catch (e) {
  openError = e;
}
ok("旧库能被打开（不崩）", !openError, openError ? String(openError.message) : "");

if (!openError) {
  const cols = db.prepare("PRAGMA table_info(orders)").all().map((c) => c.name);
  ok("app_id 列被补上", cols.includes("app_id"));
  ok("channel 列被补上", cols.includes("channel"));

  const idx = db
    .prepare("SELECT name FROM sqlite_master WHERE type='index' AND name='idx_orders_app'")
    .all();
  ok("app_id 索引建出来了", idx.length === 1);

  console.log("\n=== 旧数据还在吗 ===");
  const store = new OrderStore(db);
  const legacy = store.findByOutTradeNo("LAAP20260101000000AAAA0001");
  ok("旧订单还在", Boolean(legacy));
  ok("金额没变", legacy?.total_amount === "99.00");
  ok("状态没变", legacy?.status === "PAID");
  ok("user_id 没丢", legacy?.user_id === "old-user");
  // 补列给默认值，旧数据落到 default 桶里
  ok("旧订单的 app_id = default", legacy?.app_id === "default", legacy?.app_id);
  ok("旧订单的 channel = alipay", legacy?.channel === "alipay", legacy?.channel);

  console.log("\n=== 升级后能正常写新单 ===");
  const fresh = store.create({
    outTradeNo: "LAAP20261110000000BBBB0002",
    appId: "laaper",
    userId: "new-user",
    productId: "month",
    subject: "新的月付单",
    totalAmount: "9.00",
    channel: "alipay",
  });
  ok("新单写入成功", fresh.app_id === "laaper");

  // 新旧在同一个库里共存，隔离有效
  ok("按 laaper 查只有新单", store.listByApp("laaper").length === 1);
  ok("按 default 查只有旧单", store.listByApp("default").length === 1);

  const sum = store.summarizeByApp("default");
  ok("旧数据也能对账", sum.totalOrders === 1, JSON.stringify({ n: sum.totalOrders }));
}

console.log("\n=== 重复打开（幂等）===");
let reopenError = null;
try {
  const db2 = openDb(dbPath);
  const store2 = new OrderStore(db2);
  ok("二次打开不重复补列", store2.findByOutTradeNo("LAAP20260101000000AAAA0001") !== undefined);
  db2.close();
} catch (e) {
  reopenError = e;
}
ok("重复打开不报错", !reopenError, reopenError ? String(reopenError.message) : "");

const failed = results.filter((r) => !r.pass);
console.log(`\n=== 结果：${results.length - failed.length}/${results.length} 通过 ===`);
if (failed.length) {
  failed.forEach((f) => console.log("  失败: " + f.name));
  process.exit(1);
}
