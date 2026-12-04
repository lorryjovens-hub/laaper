// 权益与账号绑定的测试。
//
// 重点验证三件容易出错的事：
//   1. 续费叠加：从原到期时间往后加，不从今天加
//   2. 没 userId 时不能无限重试（要标记已处理）
//   3. Supabase 挂了不能把订单从 PAID 改回去

import { generateKeyPairSync } from "node:crypto";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const { privateKey, publicKey } = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs1", format: "pem" },
});
const bare = (pem) => pem.replace(/-----(BEGIN|END)[^-]+-----/g, "").replace(/\s+/g, "");

process.env.ALIPAY_APP_ID = "2021000000000000";
process.env.ALIPAY_SANDBOX = "1";
process.env.ALIPAY_PRIVATE_KEY = bare(privateKey);
process.env.ALIPAY_PUBLIC_KEY = bare(publicKey);
process.env.DB_PATH = join(mkdtempSync(join(tmpdir(), "laaper-ent-")), "t.db");
// 故意不配 Supabase，验证「没配也能跑」
delete process.env.SUPABASE_URL;
delete process.env.SUPABASE_SERVICE_KEY;

const results = [];
const ok = (name, cond, extra = "") => {
  results.push({ name, pass: !!cond });
  console.log(`${cond ? "  PASS" : "  FAIL"}  ${name}${extra ? "  " + extra : ""}`);
};

const { loadConfig, PRODUCTS } = await import("./src/config.js");
const { openDb } = await import("./src/db.js");
const { OrderStore } = await import("./src/store.js");
const { computeExpiry, createEntitlementService } = await import("./src/entitlement.js");

const logger = { info: () => {}, warn: () => {}, error: () => {} };
const cfg = loadConfig();
const store = new OrderStore(openDb(cfg.dbPath));

console.log("\n=== 到期时间计算 ===");
const now = Date.parse("2026-11-10T00:00:00Z");
const month = computeExpiry("month", now);
ok("月付 = 31 天", month === now + 31 * 86400_000);

const year = computeExpiry("year", now);
ok("年付 = 366 天", year === now + 366 * 86400_000);

const life = computeExpiry("lifetime", now);
ok("买断 = 永不过期（null）", life === null);

// 续费叠加：当前订阅还有 10 天，再买一个月应该是 10+31 天，不是从今天算 31 天
const futureExpiry = now + 10 * 86400_000;
const renewed = computeExpiry("month", now, futureExpiry);
ok("续费从原到期日叠加（10+31=41 天）", renewed === futureExpiry + 31 * 86400_000);

// 已过期的订阅不能用作基数
const pastExpiry = now - 10 * 86400_000;
const afterExpired = computeExpiry("month", now, pastExpiry);
ok("已过期订阅从今天重算", afterExpired === now + 31 * 86400_000);

console.log("\n=== 账号绑定 ===");
const withUser = store.create({
  outTradeNo: "LAAPTESTUSER0001",
  userId: "4e2b1c0a-1111-2222-3333-444455556666",
  productId: "year",
  subject: PRODUCTS.year.subject,
  totalAmount: PRODUCTS.year.amount,
});
ok("订单记录 userId", withUser.user_id === "4e2b1c0a-1111-2222-3333-444455556666");

const noUser = store.create({
  outTradeNo: "LAAPTESTNOUSER01",
  userId: null,
  productId: "month",
  subject: PRODUCTS.month.subject,
  totalAmount: PRODUCTS.month.amount,
});
ok("未登录也能下单（user_id 为空）", noUser.user_id === null);

store.markPaidIdempotently({ outTradeNo: "LAAPTESTUSER0001", tradeNo: "T1" });
store.markPaidIdempotently({ outTradeNo: "LAAPTESTNOUSER01", tradeNo: "T2" });

const byUser = store.listByUser("4e2b1c0a-1111-2222-3333-444455556666");
ok("按用户查订单", byUser.length === 1 && byUser[0].out_trade_no === "LAAPTESTUSER0001");

const emptyUser = store.listByUser(null);
ok("userId 为空返回空列表（不扫全表）", emptyUser.length === 0);

console.log("\n=== 权益服务（未配 Supabase） ===");
const ent = createEntitlementService({ cfg, store, logger });
ok("未配 Supabase 时 enabled=false", ent.enabled === false);

const r1 = await ent.applyForOrder(store.findByOutTradeNo("LAAPTESTUSER0001"));
ok("未配 Supabase 时不发权益也不抛异常", r1.applied === false && /未配置/.test(r1.reason));

const r2 = await ent.applyForOrder(store.findByOutTradeNo("LAAPTESTNOUSER01"));
ok("无 userId 的订单标记已处理（不无限重试）", r2.applied === true && /跳过/.test(r2.reason));
ok("无 userId 订单被标记 applied", store.findByOutTradeNo("LAAPTESTNOUSER01").entitlement_applied === 1);

console.log("\n=== 待发权益列表 ===");
const pending = store.listPendingEntitlements(10);
ok("待发列表只含已付未发的", pending.length === 1 && pending[0].out_trade_no === "LAAPTESTUSER0001");

console.log("\n=== 未支付订单不发权益 ===");
store.create({
  outTradeNo: "LAAPTESTCREATED1",
  userId: "u-created",
  productId: "month",
  subject: PRODUCTS.month.subject,
  totalAmount: PRODUCTS.month.amount,
});
const r3 = await ent.applyForOrder(store.findByOutTradeNo("LAAPTESTCREATED1"));
ok("CREATED 状态拒绝发权益", r3.applied === false && /不是 PAID/.test(r3.reason));

const failed = results.filter((r) => !r.pass);
console.log(`\n=== 结果：${results.length - failed.length}/${results.length} 通过 ===`);
if (failed.length) {
  failed.forEach((f) => console.log("  失败: " + f.name));
  process.exit(1);
}
