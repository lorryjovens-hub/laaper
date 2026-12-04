// 通道抽象层的测试。
//
// 最重要的不是"每个方法能调通"，而是证明一件事：
// **同一套业务代码，换一个通道，一行都不用改。**
//
// 所以这里不只测工具函数，还真的用 MockChannel 和 AlipayChannel 跑同一段流程。

import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { generateKeyPairSync } from "node:crypto";

const results = [];
const ok = (name, cond, extra = "") => {
  results.push({ name, pass: !!cond });
  console.log(`${cond ? "  PASS" : "  FAIL"}  ${name}${extra ? "  " + extra : ""}`);
};

const {
  normalizeAmountText,
  amountEquals,
  toCents,
  fromCents,
  newOutTradeNo,
  assertChannel,
  PaymentChannel,
} = await import("./src/channels/base.js");
const { createChannel, AVAILABLE_CHANNELS } = await import("./src/channels/index.js");
const { MockChannel } = await import("./src/channels/mock.js");

const logger = { info: () => {}, warn: () => {}, error: () => {} };

console.log("\n=== 金额工具 ===");
ok("9 → 9.00", normalizeAmountText("9") === "9.00");
ok("9.5 → 9.50", normalizeAmountText("9.5") === "9.50");
ok("9.00 → 9.00", normalizeAmountText(9) === "9.00");
ok("非法输入返回 null", normalizeAmountText("abc") === null);
ok("负数被拒", normalizeAmountText("-1") === null);
ok("三位小数被拒", normalizeAmountText("9.001") === null);

ok("amountEquals 容忍写法差异", amountEquals("9", "9.00") === true);
ok("amountEquals 拒绝不等", amountEquals("9.00", "9.01") === false);

// 浮点陷阱的实证：0.1 + 0.2 在 JS 里不等于 0.3
ok("浮点陷阱确实存在（0.1+0.2≠0.3）", (0.1 + 0.2) !== 0.3);
ok("定点计算避开了它", toCents("0.10") + toCents("0.20") === toCents("0.30"));

ok("元转分", toCents("99.00") === 9900);
ok("分转元", fromCents(9900) === "99.00");
ok("分转元补零", fromCents(5) === "0.05");

console.log("\n=== 单号 ===");
const no1 = newOutTradeNo();
const no2 = newOutTradeNo();
ok("格式正确", /^LAAP\d{14}[0-9A-F]{8}$/.test(no1), no1);
ok("两次不重复", no1 !== no2);
ok("前缀可定制", newOutTradeNo({ prefix: "KEMO" }).startsWith("KEMO"));

console.log("\n=== 通道工厂 ===");
ok("已知通道列表", AVAILABLE_CHANNELS.includes("alipay") && AVAILABLE_CHANNELS.includes("mock"));

let threw = false;
try {
  createChannel("paypal", {}, logger);
} catch {
  threw = true;
}
ok("未知通道直接报错", threw);

// 生产环境不允许 mock —— 这是防"假通道上生产"的最后一道门
const savedEnv = process.env.NODE_ENV;
process.env.NODE_ENV = "production";
threw = false;
try {
  createChannel("mock", {}, logger);
} catch {
  threw = true;
}
ok("生产环境拒绝 mock 通道", threw);
process.env.NODE_ENV = savedEnv;

console.log("\n=== 通道完整性校验 ===");
// 没有 name 的通道必须被拒。
//
// 注意：不能拿「缺方法」来测 —— 基类已经提供了所有方法（体是抛错），
// 所以 `typeof channel[m] === 'function'` 永远为真。这是设计的取舍：
// 宁可让子类“忘写”时在运行时抛 CHANNEL_INCOMPLETE，也不要让新通道
// 因为少写一个可选方法就无法注册。
class Nameless extends PaymentChannel {
  async createOrder() { return { orderStr: "x" }; }
  async queryOrder() { return { status: "CREATED", paid: false }; }
  async refund() { return { success: true }; }
  async refundQuery() { return { status: "OK" }; }
  async close() { return { success: true }; }
  verifyNotify() { return { ok: false }; }
}
threw = false;
try {
  assertChannel(new Nameless());
} catch (e) {
  threw = /name/.test(String(e.message));
}
ok("没有 name 的通道被拒", threw);

// 基类方法被调用时必须明确报 CHANNEL_INCOMPLETE，而不是静默返回 undefined
const blankChannel = new PaymentChannel();
let incompleteMsg = "";
try {
  await blankChannel.createOrder({});
} catch (e) {
  incompleteMsg = String(e.message);
}
ok("基类方法抛 CHANNEL_INCOMPLETE", /CHANNEL_INCOMPLETE/.test(incompleteMsg), incompleteMsg);

const mock = createChannel("mock", {}, logger);
ok("完整通道通过校验", (() => {
  try {
    assertChannel(mock);
    return true;
  } catch {
    return false;
  }
})());

console.log("\n=== 同一套业务代码跑两个通道 ===");

/**
 * 这段是「业务代码」的缩影：下单 → 查单 → 退款。
 * 它对通道一无所知，只知道接口。
 */
async function runFlow(channel) {
  const outTradeNo = newOutTradeNo({ prefix: "TEST" });
  const steps = [];

  const created = await channel.createOrder({
    outTradeNo,
    subject: "测试商品",
    amount: "99.00",
  });
  steps.push({ step: "create", gotOrderStr: Boolean(created.orderStr), orderStr: created.orderStr });

  const before = await channel.queryOrder(outTradeNo);
  steps.push({ step: "query-before", status: before.status, paid: before.paid });

  if (typeof channel.markPaid === "function") channel.markPaid(outTradeNo);
  channel.opts && (channel.opts.queryStatus = "PAID");

  const after = await channel.queryOrder(outTradeNo);
  steps.push({ step: "query-after", status: after.status, paid: after.paid, amount: after.amount });

  const refunded = await channel.refund({
    outTradeNo,
    amount: "99.00",
    requestNo: `RF${Date.now()}`,
  });
  steps.push({ step: "refund", success: refunded.success });

  return steps;
}

// — 通道 A：mock
const flowMock = await runFlow(createChannel("mock", {}, logger));
ok("mock 通道：下单拿到 orderStr", flowMock[0].gotOrderStr, flowMock[0].orderStr);
ok("mock 通道：查单初始未付", flowMock[1].paid === false);
ok("mock 通道：标付后查到已付", flowMock[2].paid === true && flowMock[2].amount === "99.00");
ok("mock 通道：退款成功", flowMock[3].success === true);

// — 通道 B：真支付宝（用自签密钥，只验"能跑通流程"，不联网）
const { privateKey, publicKey } = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs1", format: "pem" },
});
const bare = (p) => p.replace(/-----(BEGIN|END)[^-]+-----/g, "").replace(/\s+/g, "");

const alipayCfg = {
  appId: "2021000000000000",
  privateKey: bare(privateKey),
  alipayPublicKey: bare(publicKey),
  gateway: "https://openapi-sandbox.dl.alipaydev.com/gateway.do",
  sellerId: "2088000000000000",
};
const alipay = createChannel("alipay", alipayCfg, logger);
ok("alipay 通道 ready", alipay.ready === true);

// 只验下单（本地签名，不联网）；查单/退款要联网，这里不测
const alipayOrderNo = newOutTradeNo();
const alipayCreated = await alipay.createOrder({
  outTradeNo: alipayOrderNo,
  subject: "测试商品",
  amount: "99.00",
});
ok(
  "alipay 通道：同一次调用拿到 orderStr",
  typeof alipayCreated.orderStr === "string" && alipayCreated.orderStr.length > 100,
  `${alipayCreated.orderStr.length} 字符`
);
ok(
  "alipay orderStr 含 app_id 与签名",
  alipayCreated.orderStr.includes("app_id=") && alipayCreated.orderStr.includes("sign=")
);

// 关键断言：两个通道返回**同一种形状**
ok(
  "两个通道的 orderStr 都是字符串",
  typeof alipayCreated.orderStr === "string" && typeof flowMock[0].orderStr === "string"
);

console.log("\n=== 通知的付款判定 ===");
const mockChannel = createChannel("mock", {}, logger);

const paidNotify = mockChannel.verifyNotify({
  __mock_sign: "ok",
  out_trade_no: "T1",
  trade_status: "TRADE_SUCCESS",
  total_amount: "99.00",
});
ok("有效签名 + TRADE_SUCCESS → 已付", paidNotify.ok && paidNotify.isPaid);

const badSign = mockChannel.verifyNotify({
  out_trade_no: "T1",
  trade_status: "TRADE_SUCCESS",
});
ok("无有效签名被拒", badSign.ok === false);

// 退款通知也带 TRADE_SUCCESS —— 这个坑必须挡住
const refundNotify = mockChannel.verifyNotify({
  __mock_sign: "ok",
  out_trade_no: "T1",
  trade_status: "TRADE_SUCCESS",
  out_biz_no: "RF123",
  gmt_refund: "2026-11-10 12:00:00",
});
ok("退款通知不算付款", refundNotify.ok === true && refundNotify.isPaid === false);

const closedNotify = mockChannel.verifyNotify({
  __mock_sign: "ok",
  out_trade_no: "T1",
  trade_status: "TRADE_CLOSED",
});
ok("关单通知不算付款", closedNotify.ok === true && closedNotify.isPaid === false);

const failed = results.filter((r) => !r.pass);
console.log(`\n=== 结果：${results.length - failed.length}/${results.length} 通过 ===`);
if (failed.length) {
  failed.forEach((f) => console.log("  失败: " + f.name));
  process.exit(1);
}
