// 微信支付通道的单元测试。
//
// 测的是「密码学算得对不对」和「协议守不守规矩」，不发真实请求。
// 真正联调要等 Laaper 的微信 APPID 下来，那时再补端到端（会真扣钱，
// 用 0.01 元测）。

import { generateKeyPairSync, createVerify, createCipheriv, randomBytes } from "node:crypto";
import { WechatChannel, wechatFromEnv } from "./src/channels/wechat.js";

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

console.log("=== 微信支付通道 ===\n");

// 造一对假密钥当作"商户 API 证书"
const merchant = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs8", format: "pem" },
});

// 再造一对当作"微信平台证书"（用来验回调签名）
const platform = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs8", format: "pem" },
});

const APIV3_KEY = randomBytes(16).toString("hex"); // 32 字符 = 32 字节

const channel = new WechatChannel({
  mchId: "1900000000",
  appId: "wxtest0000000000",
  serialNo: "TESTSERIAL123",
  privateKey: merchant.privateKey,
  apiV3Key: APIV3_KEY,
  platformCert: platform.publicKey,
  notifyUrl: "https://pay.laap.cn/wechat/notify",
  fetchImpl: async () => {
    throw new Error("测试里不该发真实请求");
  },
});

// ── 就绪判定 ──────────────────────────────────────────

if (channel.ready) ok("配置齐全 → ready");
else bad("配置齐全却报未就绪");

const empty = wechatFromEnv({});
if (!empty.ready) ok("空配置 → 未就绪（不崩）");
else bad("空配置竟然就绪");

const noCert = new WechatChannel({
  mchId: "1", appId: "wx", serialNo: "s", privateKey: merchant.privateKey, apiV3Key: APIV3_KEY,
});
if (!noCert.ready && noCert.canCreateOrder) {
  ok("缺平台证书 → 不能验签，但可下单");
} else {
  bad("缺平台证书的降级判定不对");
}

// ── 请求签名 ──────────────────────────────────────────

console.log("\n--- 请求签名 ---");

const body = JSON.stringify({ a: 1, b: "中文" });
const signed = channel._signRequest("POST", "/v3/pay/transactions/app", body);

// 签名串必须是五行，每行末尾都有 \n
const lines = signed.message.split("\n");
if (lines.length === 6 && lines[5] === "") {
  ok("签名串正好五行（末尾带 \\n）", `实际 ${lines.length - 1} 行`);
} else {
  bad("签名串行数不对", JSON.stringify(lines));
}
if (lines[0] === "POST") ok("第 1 行是 HTTP 方法");
else bad("第 1 行不对", lines[0]);
if (lines[1] === "/v3/pay/transactions/app") ok("第 2 行是 URL 路径");
else bad("第 2 行不对", lines[1]);
if (/^\d{10}$/.test(lines[2])) ok("第 3 行是 10 位秒级时间戳");
else bad("第 3 行不是秒级时间戳", lines[2]);
if (lines[3] && lines[3].length === 32) ok("第 4 行是 32 位随机串");
else bad("第 4 行随机串长度不对", String(lines[3]?.length));
if (lines[4] === body) ok("第 5 行是原始报文体");
else bad("第 5 行不是原始报文体");

// 签名能不能被商户公钥验过
const verifier = createVerify("RSA-SHA256");
verifier.update(signed.message, "utf8");
if (verifier.verify(merchant.publicKey, signed.signature, "base64")) {
  ok("签名可被商户公钥验证");
} else {
  bad("签名验不过（严重）");
}

// Authorization 头格式
const auth = signed.authorization;
const need = ["WECHATPAY2-SHA256-RSA2048", 'mchid="', 'nonce_str="', 'signature="', 'timestamp="', 'serial_no="'];
const missAuth = need.filter((x) => !auth.includes(x));
if (missAuth.length === 0) ok("Authorization 头字段齐全");
else bad("Authorization 缺字段", missAuth.join(","));

// 空 body 也要有那个 \n
const signedGet = channel._signRequest("GET", "/v3/certificates", "");
if (signedGet.message.endsWith("\n\n")) {
  ok("空 body 时签名串仍是五行（末尾两个 \\n）");
} else {
  bad("空 body 的签名串不对", JSON.stringify(signedGet.message.slice(-10)));
}

// 两次签名的随机串必须不同（防重放）
const s1 = channel._signRequest("GET", "/x", "");
const s2 = channel._signRequest("GET", "/x", "");
if (s1.nonceStr !== s2.nonceStr) ok("每次签名用不同随机串");
else bad("随机串重复（可被重放）");

// ── 回调验签 ──────────────────────────────────────────

console.log("\n--- 回调验签 ---");

// 用平台私钥签一条通知
async function buildSignedNotify(payloadObj, opts = {}) {
  const { createSign } = await import("node:crypto");
  const bodyStr = JSON.stringify(payloadObj);
  const ts = String(opts.ts ?? Math.floor(Date.now() / 1000));
  const nonceStr = opts.nonceStr ?? "NOTICENONCE";
  const message = `${ts}\n${nonceStr}\n${bodyStr}\n`;
  const signer = createSign("RSA-SHA256");
  signer.update(message, "utf8");
  const signature = signer.sign(platform.privateKey, "base64");
  return {
    rawBody: bodyStr,
    headers: {
      "wechatpay-timestamp": ts,
      "wechatpay-nonce": nonceStr,
      "wechatpay-signature": signature,
      "wechatpay-serial": "PLATFORMSERIAL",
    },
  };
}

// 构造真实的加密 resource
function encryptResource(plainObj) {
  const key = Buffer.from(APIV3_KEY, "utf8");
  const iv = randomBytes(12).toString("hex").slice(0, 12); // 12 字节 nonce
  const aad = "transaction";
  const cipher = createCipheriv("aes-256-gcm", key, Buffer.from(iv, "utf8"));
  cipher.setAAD(Buffer.from(aad, "utf8"));
  const enc = Buffer.concat([cipher.update(JSON.stringify(plainObj), "utf8"), cipher.final()]);
  const tag = cipher.getAuthTag();
  return {
    original_type: "transaction",
    algorithm: "AEAD_AES_256_GCM",
    ciphertext: Buffer.concat([enc, tag]).toString("base64"),
    associated_data: aad,
    nonce: iv,
  };
}

// 1. 正常通知
{
  const trade = {
    out_trade_no: "LAAP20261112TEST001",
    transaction_id: "4200001234202611120000000001",
    trade_state: "SUCCESS",
    amount: { total: 9900, payer_total: 9900, currency: "CNY" },
    payer: { openid: "oTest123" },
  };
  const outer = { id: "evt1", event_type: "TRANSACTION.SUCCESS", resource: encryptResource(trade) };
  const raw = await buildSignedNotify(outer);
  const r = channel.verifyNotify(raw);
  if (r.ok && r.outTradeNo === trade.out_trade_no && r.isPaid) {
    ok("有效签名 + 有效密文 → 解析出已付", `${r.amount} 元`);
  } else {
    bad("有效通知处理失败", JSON.stringify(r).slice(0, 120));
  }
  if (r.amount === "99.00") ok("金额从分转成元正确（9900 → 99.00）");
  else bad("金额转换错", r.amount);
}

// 2. 伪造签名
{
  const trade = { out_trade_no: "FAKE001", trade_state: "SUCCESS", amount: { total: 100 } };
  const outer = { resource: encryptResource(trade) };
  const raw = await buildSignedNotify(outer);
  raw.headers["wechatpay-signature"] = "Zm9yZ2Vk"; // 改坏
  const r = channel.verifyNotify(raw);
  if (!r.ok && /签名/.test(r.reason || "")) ok("伪造签名 → 拒绝", r.reason);
  else bad("伪造签名竟然通过（严重）", JSON.stringify(r).slice(0, 80));
}

// 3. 过期时间戳（防重放）
{
  const trade = { out_trade_no: "OLD001", trade_state: "SUCCESS", amount: { total: 100 } };
  const outer = { resource: encryptResource(trade) };
  const raw = await buildSignedNotify(outer, { ts: Math.floor(Date.now() / 1000) - 3600 });
  const r = channel.verifyNotify(raw);
  if (!r.ok && /时间戳/.test(r.reason || "")) ok("过期通知 → 拒绝（防重放）", r.reason);
  else bad("过期通知竟然通过", JSON.stringify(r).slice(0, 80));
}

// 4. 外层报文体被改一个字段
{
  const trade = { out_trade_no: "TAMPER001", trade_state: "SUCCESS", amount: { total: 100 } };
  const outer = { id: "evt-tamper", event_type: "TRANSACTION.SUCCESS", resource: encryptResource(trade) };
  const raw = await buildSignedNotify(outer);
  // 改外层字段（能被签名覆盖到的部分）。
  // 注意不能改 resource 里的内容——那是密文，改了只是解密失败，测不到验签。
  raw.rawBody = raw.rawBody.replace("evt-tamper", "evt-tampered");
  const r = channel.verifyNotify(raw);
  if (!r.ok) ok("外层报文体被改 → 验签失败");
  else bad("报文体被改仍通过（严重）");
}

// 5. 退款/非成功状态不算付款
{
  const trade = {
    out_trade_no: "REFUND001",
    trade_state: "REFUND",
    amount: { total: 9900 },
  };
  const outer = { resource: encryptResource(trade) };
  const raw = await buildSignedNotify(outer);
  const r = channel.verifyNotify(raw);
  if (r.ok && !r.isPaid) ok("REFUND 状态 → 不算付款");
  else bad("退款被当成付款（严重）", JSON.stringify(r).slice(0, 80));
}

// 6. 缺平台证书时必须拒绝而不是放行
{
  const noCertChannel = new WechatChannel({
    mchId: "1", appId: "wx", serialNo: "s",
    privateKey: merchant.privateKey, apiV3Key: APIV3_KEY,
    // 故意不给 platformCert
  });
  const trade = { out_trade_no: "X1", trade_state: "SUCCESS", amount: { total: 100 } };
  const outer = { resource: encryptResource(trade) };
  const raw = await buildSignedNotify(outer);
  const r = noCertChannel.verifyNotify(raw);
  if (!r.ok && /平台证书/.test(r.reason || "")) {
    ok("缺平台证书 → 明确拒绝（不是静默放行）", r.reason);
  } else {
    bad("缺平台证书时行为不对（严重）", JSON.stringify(r).slice(0, 80));
  }
}

// 7. 错误 APIv3 密钥解不开
{
  const wrongKeyChannel = new WechatChannel({
    mchId: "1", appId: "wx", serialNo: "s",
    privateKey: merchant.privateKey,
    apiV3Key: randomBytes(16).toString("hex"), // 换一把
    platformCert: platform.publicKey,
  });
  const trade = { out_trade_no: "X2", trade_state: "SUCCESS", amount: { total: 100 } };
  const outer = { resource: encryptResource(trade) };
  const raw = await buildSignedNotify(outer);
  const r = wrongKeyChannel.verifyNotify(raw);
  if (!r.ok && /解密/.test(r.reason || "")) {
    ok("错误的 APIv3 密钥 → 解不开（证明密钥真在起作用）", r.reason);
  } else {
    bad("换密钥还能解密（严重）", JSON.stringify(r).slice(0, 80));
  }
}

// ── 状态映射 ──────────────────────────────────────────

console.log("\n--- 状态映射 ---");

const cases = [
  // [微信状态, 账本状态, 是否算「这笔钱到账」]
  // REFUND 是 REFUNDED 但不是新付款——不能拿来开通权益，所以 isPaid=false。
  ["SUCCESS", "PAID", true],
  ["REFUND", "REFUNDED", false],
  ["NOTPAY", "CREATED", false],
  ["CLOSED", "CLOSED", false],
  ["PAYERROR", "CLOSED", false],
  ["SOMETHING_NEW", "UNKNOWN", false],
];
for (const [input, expectStatus, expectPaid] of cases) {
  const r = channel._parseDecrypted({ out_trade_no: "T", trade_state: input, amount: { total: 100 } });
  if (r.status === expectStatus && r.isPaid === expectPaid) {
    ok(`${input} → ${expectStatus}${expectPaid ? "（算付款）" : ""}`);
  } else {
    bad(`${input} 映射错`, `${r.status}/${r.isPaid}`);
  }
}

// ── 金额工具 ──────────────────────────────────────────

console.log("\n--- 金额（复用 base.js）---");
{
  const { toCents, fromCents, normalizeAmountText } = await import("./src/channels/base.js");
  if (toCents("99.00") === 9900) ok("99.00 → 9900 分");
  else bad("元转分错");
  if (fromCents(9900) === "99.00") ok("9900 分 → 99.00 元");
  else bad("分转元错");
  if (fromCents(1) === "0.01") ok("1 分 → 0.01 元（补零）");
  else bad("补零错");
  if (normalizeAmountText("9") === "9.00") ok("9 → 9.00");
  else bad("规范化错");
}

console.log(`\n${fail === 0 ? "ALL PASS" : "有失败"}  ${pass} 通过 / ${fail} 失败`);
process.exit(fail === 0 ? 0 : 1);


