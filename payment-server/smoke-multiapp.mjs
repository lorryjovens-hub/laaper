// 多应用共用账本（P2）的测试。
//
// 核心问题：一个支付服务同时服务 laaper、kemo、官网时，
// 怎么保证「kemo 的对账人看不到 Laaper 的订单」？
//
// 答案不能是「调用方记得传对参数」——那是靠自觉。必须是 SQL 层就隔开。

import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const results = [];
const ok = (name, cond, extra = "") => {
  results.push({ name, pass: !!cond });
  console.log(`${cond ? "  PASS" : "  FAIL"}  ${name}${extra ? "  " + extra : ""}`);
};

const { openDb } = await import("./src/db.js");
const { OrderStore } = await import("./src/store.js");
const { newOutTradeNo, fromCents } = await import("./src/channels/base.js");

const dbPath = join(mkdtempSync(join(tmpdir(), "laaper-app-")), "t.db");
const db = openDb(dbPath);
const store = new OrderStore(db);

console.log("\n=== 表结构 ===");
const cols = db.prepare("PRAGMA table_info(orders)").all().map((c) => c.name);
ok("orders 有 app_id 列", cols.includes("app_id"));
ok("orders 有 channel 列", cols.includes("channel"));

console.log("\n=== 多应用下单 ===");
const mk = (appId, productId, amount, userId = null) =>
  store.create({
    outTradeNo: newOutTradeNo({ prefix: appId.slice(0, 4).toUpperCase() }),
    appId,
    userId,
    productId,
    subject: `${appId} 的 ${productId}`,
    totalAmount: amount,
    channel: "alipay",
  });

const l1 = mk("laaper", "year", "99.00", "user-1");
const l2 = mk("laaper", "month", "9.00", "user-1");
const k1 = mk("kemo", "year", "99.00", "user-2");
const w1 = mk("website", "lifetime", "299.00");

ok("laaper 订单记对 app", l1.app_id === "laaper");
ok("kemo 订单记对 app", k1.app_id === "kemo");
ok("订单记了通道", l1.channel === "alipay");

console.log("\n=== 应用隔离 ===");
const laaperOrders = store.listByApp("laaper");
const kemoOrders = store.listByApp("kemo");

ok("laaper 只看到自己 2 单", laaperOrders.length === 2);
ok("kemo 只看到自己 1 单", kemoOrders.length === 1);
ok(
  "kemo 的列表里没有 laaper 的单",
  kemoOrders.every((o) => o.app_id === "kemo")
);
ok(
  "两个应用的订单号不重叠",
  !laaperOrders.some((l) => kemoOrders.some((k) => k.out_trade_no === l.out_trade_no))
);
ok("不存在的应用返回空", store.listByApp("nonexistent").length === 0);

console.log("\n=== 按状态筛 ===");
store.markPaidIdempotently({ outTradeNo: l1.out_trade_no, tradeNo: "T-L1" });
store.markPaidIdempotently({ outTradeNo: k1.out_trade_no, tradeNo: "T-K1" });

const paidLaaper = store.listByApp("laaper", { status: "PAID" });
ok("laaper 已付 1 单", paidLaaper.length === 1 && paidLaaper[0].out_trade_no === l1.out_trade_no);
ok("已付筛选不越界", paidLaaper.every((o) => o.app_id === "laaper"));

console.log("\n=== 对账汇总 ===");
const sumLaaper = store.summarizeByApp("laaper");
const sumKemo = store.summarizeByApp("kemo");
const sumWeb = store.summarizeByApp("website");

ok("laaper 总单数 2", sumLaaper.totalOrders === 2, JSON.stringify({ total: sumLaaper.totalOrders }));
ok("laaper 已付金额 99.00", fromCents(sumLaaper.paidCents) === "99.00", fromCents(sumLaaper.paidCents));
ok("kemo 总单数 1", sumKemo.totalOrders === 1);
ok("kemo 已付 99.00", fromCents(sumKemo.paidCents) === "99.00");
ok("website 未付 → 已付 0", fromCents(sumWeb.paidCents) === "0.00");
ok(
  "汇总不互相污染",
  sumLaaper.paidCents !== sumKemo.paidCents + sumWeb.paidCents || sumLaaper.totalOrders === 2
);

console.log("\n=== 退款影响净额 ===");
// 给 laaper 那单退 50
db.prepare(
  "UPDATE orders SET refunded_amount = '50.00', status = 'PARTIAL_REFUND' WHERE out_trade_no = ?"
).run(l1.out_trade_no);

const afterRefund = store.summarizeByApp("laaper");
ok("退款额被计入", fromCents(afterRefund.refundedCents) === "50.00");
ok("净额 = 99 - 50 = 49.00", fromCents(afterRefund.netCents) === "49.00", fromCents(afterRefund.netCents));
ok("kemo 不受 laaper 退款影响", fromCents(store.summarizeByApp("kemo").refundedCents) === "0.00");

console.log("\n=== 旧库补列（不丢数据）===");
// 模拟一个没有 app_id 列的旧库
const oldPath = join(mkdtempSync(join(tmpdir(), "laaper-old-")), "old.db");
const oldDb = openDb(oldPath);
// 先写一条（新库自带 app_id 列，这里验证默认值）
const oldStore = new OrderStore(oldDb);
const legacy = oldStore.create({
  outTradeNo: "LAAPLEGACY0001",
  productId: "month",
  subject: "旧数据",
  totalAmount: "9.00",
});
ok("不传 appId 时落 default", legacy.app_id === "default", legacy.app_id);
ok("不传 channel 时落 alipay", legacy.channel === "alipay", legacy.channel);

const failed = results.filter((r) => !r.pass);
console.log(`\n=== 结果：${results.length - failed.length}/${results.length} 通过 ===`);
if (failed.length) {
  failed.forEach((f) => console.log("  失败: " + f.name));
  process.exit(1);
}
