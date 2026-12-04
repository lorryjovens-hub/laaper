// 微信支付回调的端到端测试。
//
// 和 smoke-notify.mjs（支付宝那套）对应，但协议完全不同：
//   支付宝：表单 + 字段排序验签
//   微信：JSON + 平台证书验外层 + AES-256-GCM 解密内层
//
// 这里自己生成一对 RSA 密钥冒充「微信平台」：用私钥签通知、用公钥验签。
// 验签逻辑真在跑，不是 mock 掉的。

import express from "express";
import { createServer } from "node:http";
import { generateKeyPairSync, createSign, createCipheriv, randomBytes } from "node:crypto";
import { createWechatNotifyRouter } from "./src/routes/wechat-notify.js";
import { WechatChannel } from "./src/channels/wechat.js";

let pass = 0;
let fail = 0;
function ok(m, e = "") {
  pass++;
  console.log(`  PASS  ${m}${e ? "  " + e : ""}`);
}
function bad(m, e = "") {
  fail++;
  console.log(`  FAIL  ${m}${e ? "  " + e : ""}`);
}

// ── 造密钥 ────────────────────────────────────────────
const merchant = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs8", format: "pem" },
});
const platform = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs8", format: "pem" },
});
const APIV3_KEY = randomBytes(16).toString("hex");

const channel = new WechatChannel({
  mchId: "1900000000",
  appId: "wxtest",
  serialNo: "S",
  privateKey: merchant.privateKey,
  apiV3Key: APIV3_KEY,
  platformCert: platform.publicKey,
  notifyUrl: "https://x/wechat/notify",
});

// ── 假的订单库 ────────────────────────────────────────
const orders = new Map();
const entitlements = [];

const store = {
  findByOutTradeNo: (no) => orders.get(no) || null,
  markPaidIdempotently: ({ outTradeNo, tradeNo, buyerId }) => {
    const o = orders.get(outTradeNo);
    if (!o) return false;
    if (o.status === "PAID") return false; // 幂等
    o.status = "PAID";
    o.tradeNo = tradeNo;
    o.buyerId = buyerId;
    return true;
  },
};

const entitlement = {
  applyForOrder: async (o) => {
    entitlements.push(o.out_trade_no);
    return { applied: true };
  },
};

const logger = { info() {}, warn() {}, error() {} };

function seedOrder(no, amount, status = "CREATED") {
  orders.set(no, { out_trade_no: no, total_amount: amount, status });
}

// ── 造通知 ────────────────────────────────────────────

function encryptResource(plainObj) {
  const key = Buffer.from(APIV3_KEY, "utf8");
  const iv = randomBytes(6).toString("hex"); // 12 字节
  const aad = "transaction";
  const cipher = createCipheriv("aes-256-gcm", key, Buffer.from(iv, "utf8"));
  cipher.setAAD(Buffer.from(aad, "utf8"));
  const enc = Buffer.concat([cipher.update(JSON.stringify(plainObj), "utf8"), cipher.final()]);
  return {
    original_type: "transaction",
    algorithm: "AEAD_AES_256_GCM",
    ciphertext: Buffer.concat([enc, cipher.getAuthTag()]).toString("base64"),
    associated_data: aad,
    nonce: iv,
  };
}

function buildNotify(trade, { ts, nonceStr = "N1", signedBy = platform.privateKey } = {}) {
  const outer = {
    id: "evt_" + randomBytes(4).toString("hex"),
    event_type: trade.trade_state === "SUCCESS" ? "TRANSACTION.SUCCESS" : "TRANSACTION.STATE",
    resource: encryptResource(trade),
  };
  const bodyStr = JSON.stringify(outer);
  const t = String(ts ?? Math.floor(Date.now() / 1000));
  const signer = createSign("RSA-SHA256");
  signer.update(`${t}\n${nonceStr}\n${bodyStr}\n`, "utf8");
  const signature = signer.sign(signedBy, "base64");
  return {
    body: bodyStr,
    headers: {
      "content-type": "application/json",
      "wechatpay-timestamp": t,
      "wechatpay-nonce": nonceStr,
      "wechatpay-signature": signature,
      "wechatpay-serial": "PLATFORMSERIAL",
    },
  };
}

// ── 起服务 ────────────────────────────────────────────

const app = express();
app.use(createWechatNotifyRouter({ channel, store, logger, entitlement }));
const server = createServer(app);
await new Promise((r) => server.listen(0, "127.0.0.1", r));
const BASE = `http://127.0.0.1:${server.address().port}`;

async function post(notify) {
  const r = await fetch(`${BASE}/wechat/notify`, {
    method: "POST",
    headers: notify.headers,
    body: notify.body,
  });
  const text = await r.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {
    json = null;
  }
  return { status: r.status, json, text };
}

console.log("=== 微信支付回调 ===\n");

// ── 1. 正常通知 ───────────────────────────────────────
{
  seedOrder("WX20261112000001", "99.00");
  const n = buildNotify({
    out_trade_no: "WX20261112000001",
    transaction_id: "4200001",
    trade_state: "SUCCESS",
    amount: { total: 9900, payer_total: 9900, currency: "CNY" },
    payer: { openid: "o1" },
  });
  const r = await post(n);
  if (r.status === 200 && r.json?.code === "SUCCESS") ok("有效通知 → 200 SUCCESS");
  else bad("有效通知处理失败", r.text.slice(0, 100));

  if (orders.get("WX20261112000001").status === "PAID") ok("订单变成 PAID（钱到账了）");
  else bad("订单状态没变", orders.get("WX20261112000001").status);

  if (entitlements.includes("WX20261112000001")) ok("权益已发放");
  else bad("权益没发放");
}

// ── 2. 重复通知 ───────────────────────────────────────
{
  const before = entitlements.length;
  const n = buildNotify({
    out_trade_no: "WX20261112000001",
    transaction_id: "4200001",
    trade_state: "SUCCESS",
    amount: { total: 9900 },
  });
  const r = await post(n);
  if (r.json?.code === "SUCCESS") ok("重复通知 → 仍返回 SUCCESS（微信不再重试）");
  else bad("重复通知返回失败");

  if (entitlements.length === before) ok("重复通知没有重复发放权益");
  else bad("重复发放了权益（严重）");
}

// ── 3. 伪造签名 ───────────────────────────────────────
{
  seedOrder("WX20261112000002", "99.00");
  const fake = generateKeyPairSync("rsa", {
    modulusLength: 2048,
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
    publicKeyEncoding: { type: "spki", format: "pem" },
  });
  const n = buildNotify(
    { out_trade_no: "WX20261112000002", trade_state: "SUCCESS", amount: { total: 9900 } },
    { signedBy: fake.privateKey }
  );
  const r = await post(n);
  if (r.json?.code === "FAIL") ok("伪造签名 → FAIL");
  else bad("伪造签名竟然被接受（严重）", r.text.slice(0, 80));

  if (orders.get("WX20261112000002").status === "CREATED") ok("伪造通知没有改变订单状态");
  else bad("伪造通知改了订单（严重）");
}

// ── 4. 金额不符 ───────────────────────────────────────
{
  seedOrder("WX20261112000003", "99.00");
  const n = buildNotify({
    out_trade_no: "WX20261112000003",
    trade_state: "SUCCESS",
    amount: { total: 1 }, // 付 0.01 想买年费
  });
  const r = await post(n);
  if (r.json?.code === "FAIL" && /金额/.test(r.json.message)) {
    ok("金额不符 → 拒绝（防 0.01 元买年费）", r.json.message);
  } else {
    bad("金额不符没拦住（严重）", r.text.slice(0, 100));
  }
  if (orders.get("WX20261112000003").status === "CREATED") ok("金额不符没改变订单状态");
  else bad("金额不符却改了状态");
}

// ── 5. 不存在的订单 ───────────────────────────────────
{
  const n = buildNotify({
    out_trade_no: "NOT_EXIST_999",
    trade_state: "SUCCESS",
    amount: { total: 100 },
  });
  const r = await post(n);
  if (r.json?.code === "FAIL" && /订单不存在/.test(r.json.message)) {
    ok("不存在的订单 → 拒绝");
  } else {
    bad("不存在的订单处理不对", r.text.slice(0, 100));
  }
}

// ── 6. 空 body ────────────────────────────────────────
{
  const r = await fetch(`${BASE}/wechat/notify`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: "",
  });
  const j = await r.json().catch(() => null);
  if (r.status === 200 && j?.code === "FAIL") ok("空 body → 200 FAIL（不是 500）");
  else bad("空 body 处理不对", `${r.status} ${JSON.stringify(j)}`);
}

// ── 7. 过期时间戳（防重放）────────────────────────────
{
  seedOrder("WX20261112000004", "99.00");
  const n = buildNotify(
    { out_trade_no: "WX20261112000004", trade_state: "SUCCESS", amount: { total: 9900 } },
    { ts: Math.floor(Date.now() / 1000) - 3600 }
  );
  const r = await post(n);
  if (r.json?.code === "FAIL" && /时间戳/.test(r.json.message)) {
    ok("过期通知 → 拒绝（防重放）");
  } else {
    bad("过期通知没拦住", r.text.slice(0, 100));
  }
}

// ── 8. 退款通知不算付款 ───────────────────────────────
{
  seedOrder("WX20261112000005", "99.00", "PAID");
  const n = buildNotify({
    out_trade_no: "WX20261112000005",
    trade_state: "REFUND",
    amount: { total: 9900 },
  });
  const r = await post(n);
  if (r.json?.code === "SUCCESS") ok("退款通知 → SUCCESS（收到了，但不改账本）");
  else bad("退款通知处理不对", r.text.slice(0, 80));

  // 状态仍是 PAID（退款要另走退款流程，不能靠一条通知就改）
  if (orders.get("WX20261112000005").status === "PAID") ok("退款通知没有误改订单状态");
  else bad("退款通知改了订单状态");
}

// ── 9. 通道不是微信时 ─────────────────────────────────
{
  const app2 = express();
  app2.use(
    createWechatNotifyRouter({
      channel: { name: "alipay" },
      store,
      logger,
      entitlement,
    })
  );
  const s2 = createServer(app2);
  await new Promise((r) => s2.listen(0, "127.0.0.1", r));
  const r = await fetch(`http://127.0.0.1:${s2.address().port}/wechat/notify`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: "{}",
  });
  const j = await r.json().catch(() => null);
  if (j?.code === "FAIL") ok("通道不是微信时 → 明确 FAIL 而不是崩");
  else bad("通道错位时行为不对", JSON.stringify(j));
  await new Promise((r) => s2.close(r));
}

await new Promise((r) => server.close(r));

console.log(`\n${fail === 0 ? "ALL PASS" : "有失败"}  ${pass} 通过 / ${fail} 失败`);
process.exitCode = fail === 0 ? 0 : 1;

