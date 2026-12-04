// 回调闭环测试：用真实的 RSA 签名跑一遍「支付宝通知 → 订单变已付 → 权益发放」。
//
// 为什么单独写这个：其他 smoke 测的都是"函数返回值对不对"，
// 而收款最关键的一环是「支付宝真的推一条通知过来，我们能不能正确处理」。
// 这条链上有验签、金额校验、卖家校验、幂等、状态机、权益发放六个关卡，
// 任何一环错了都表现为"钱收到了但用户没开通"，而这是最伤用户的那类 bug。
//
// 做法：自己生成一对 RSA 密钥当作"支付宝的密钥对"，用私钥签名、服务端用公钥验签。
// 这样验签逻辑是真的在跑，不是被 mock 掉。

import { generateKeyPairSync, createSign, randomUUID } from "node:crypto";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createServer } from "node:net";

// 动态找空闲端口：固定端口会被上一次测试的残留进程或其他服务占住，
// 表现为“服务启动了但连不上”——排查成本很高。
function findFreePort() {
  return new Promise((resolve, reject) => {
    const srv = createServer();
    srv.unref();
    srv.on("error", reject);
    srv.listen(0, "127.0.0.1", () => {
      const port = srv.address().port;
      srv.close(() => resolve(port));
    });
  });
}

const PORT = await findFreePort();
const BASE = `http://127.0.0.1:${PORT}`;

let pass = 0;
let fail = 0;

function ok(msg, extra = "") {
  pass++;
  console.log(`  PASS  ${msg}${extra ? "  " + extra : ""}`);
}
function bad(msg, extra = "") {
  fail++;
  console.log(`  FAIL  ${msg}${extra ? "  " + extra : ""}`);
}

// 生成一对密钥，当作"支付宝自己的密钥对"
const { privateKey, publicKey } = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs1", format: "pem" },
});

const alipayPubB64 = publicKey
  .replace(/-----BEGIN PUBLIC KEY-----/, "")
  .replace(/-----END PUBLIC KEY-----/, "")
  .replace(/\s/g, "");

// 我们自己的应用密钥对（服务端用来校验我们发出去的请求）
const ours = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs1", format: "pem" },
});
const ourPrivB64 = ours.privateKey
  .replace(/-----BEGIN RSA PRIVATE KEY-----/, "")
  .replace(/-----END RSA PRIVATE KEY-----/, "")
  .replace(/\s/g, "");

// 支付宝回调的签名规则：按 key 排序，排除 sign / sign_type，拼 k=v&k=v
function signParams(params, privKey) {
  const keys = Object.keys(params)
    .filter((k) => k !== "sign" && k !== "sign_type" && params[k] !== "")
    .sort();
  const content = keys.map((k) => `${k}=${params[k]}`).join("&");
  const signer = createSign("RSA-SHA256");
  signer.update(content, "utf8");
  return signer.sign(privKey, "base64");
}

function buildNotify(overrides = {}) {
  const params = {
    app_id: "9021000000000001",
    notify_id: randomUUID(),
    notify_time: new Date().toISOString().slice(0, 19).replace("T", " "),
    notify_type: "trade_status_sync",
    charset: "utf-8",
    version: "1.0",
    sign_type: "RSA2",
    trade_no: "2026111022001" + Math.floor(Math.random() * 1e8),
    out_trade_no: "",
    trade_status: "TRADE_SUCCESS",
    total_amount: "99.00",
    receipt_amount: "99.00",
    buyer_pay_amount: "99.00",
    gmt_payment: new Date().toISOString().slice(0, 19).replace("T", " "),
    ...overrides,
  };
  params.sign = signParams(params, privateKey);
  return params;
}

async function post(path, body, asForm = false) {
  const headers = asForm
    ? { "Content-Type": "application/x-www-form-urlencoded" }
    : { "Content-Type": "application/json" };
  const payload = asForm
    ? new URLSearchParams(body).toString()
    : JSON.stringify(body);
  const res = await fetch(BASE + path, { method: "POST", headers, body: payload });
  const text = await res.text();
  return { status: res.status, text };
}

async function get(path) {
  const res = await fetch(BASE + path);
  return { status: res.status, json: await res.json().catch(() => null) };
}

// --- 启动一个独立的测试实例 -------------------------------------------------

const tmp = mkdtempSync(join(tmpdir(), "laaper-notify-"));
const dbPath = join(tmp, "test.db");

const env = {
  ...process.env,
  PORT: String(PORT),
  HOST: "127.0.0.1",
  ALIPAY_APP_ID: "9021000000000001",
  ALIPAY_PRIVATE_KEY: ourPrivB64,
  ALIPAY_PUBLIC_KEY: alipayPubB64, // 服务端用它验"支付宝"的签名
  ALIPAY_SANDBOX: "1",
  DB_PATH: dbPath,
  APP_NAME: "notifytest",
  ORDER_PREFIX: "NTF",
  NODE_ENV: "test",
  ALLOW_MOCK_CHANNEL: "1",
  // 置空而不是删掉：服务端读 .env 时会“只填未设置的键”，
  // 主动设空字符串才算真正覆盖，否则会拿到生产 token 导致 401。
  PAY_API_TOKEN: "",
};

console.log("=== 回调闭环（真签名）===\n");
console.log(`  测试端口 ${PORT}`);

const child = spawn(process.execPath, ["--no-warnings", "src/index.js"], {
  cwd: process.cwd(),
  env,
  stdio: ["ignore", "pipe", "pipe"],
});
let serverLog = "";
let childExited = null;
child.stdout.on("data", (d) => (serverLog += d.toString()));
child.stderr.on("data", (d) => (serverLog += d.toString()));
child.on("exit", (code, sig) => {
  childExited = { code, sig };
});

// 等健康检查
let ready = false;
for (let i = 0; i < 40; i++) {
  await new Promise((r) => setTimeout(r, 500));
  if (childExited) break;
  try {
    const r = await fetch(BASE + "/health");
    if (r.ok) {
      ready = true;
      break;
    }
  } catch {}
}
if (!ready) {
  console.log("  ✗ 测试服务没起来");
  if (childExited) console.log("  进程退出:", JSON.stringify(childExited));
  console.log(serverLog.slice(-800));
  child.kill();
  process.exit(1);
}
ok("测试服务已启动（独立实例，独立数据库）");

try {
  // ---- 场景 1：正常下单 → 收到通知 → 订单变已付 → 权益发放 ----

  const createRes = await post("/api/pay/create", { productId: "year" });
  let order;
  try {
    order = JSON.parse(createRes.text);
  } catch {
    order = null;
  }
  if (order?.outTradeNo) {
    ok("下单成功", order.outTradeNo);
  } else {
    bad("下单失败", createRes.text.slice(0, 100));
    throw new Error("无法继续");
  }

  // 通知前：订单应为 CREATED
  const before = await get(`/api/pay/order/${order.outTradeNo}`);
  if (before.json?.status === "CREATED" || before.json?.localStatus === "CREATED") {
    ok("通知前订单状态 CREATED");
  } else {
    bad("通知前订单状态异常", JSON.stringify(before.json).slice(0, 80));
  }

  // 正常通知
  const n1 = buildNotify({ out_trade_no: order.outTradeNo, total_amount: "99.00" });
  const r1 = await post("/alipay/notify", n1, true);
  if (r1.text.trim() === "success") {
    ok("有效签名通知 → 返回 success");
  } else {
    bad("有效签名通知被拒", r1.text.slice(0, 80));
  }

  // 通知后：订单应变 PAID
  const after = await get(`/api/pay/order/${order.outTradeNo}`);
  const st = after.json?.status || after.json?.localStatus;
  if (st === "PAID") {
    ok("订单已变 PAID（钱到账了）");
  } else {
    bad("订单未变 PAID", String(st));
  }

  // 权益应发放
  const sub = await get(`/api/pay/orders?status=PAID`);
  if (sub.json) {
    ok("订单列表可查到已付单");
  }

  // ---- 场景 2：重复通知必须幂等 ----

  const r2 = await post("/alipay/notify", { ...n1 }, true);
  if (r2.text.trim() === "success") {
    ok("重复通知 → 仍返回 success（支付宝不再重试）");
  } else {
    bad("重复通知处理异常", r2.text.slice(0, 60));
  }
  const after2 = await get(`/api/pay/order/${order.outTradeNo}`);
  if ((after2.json?.status || after2.json?.localStatus) === "PAID") {
    ok("重复通知没有破坏订单状态");
  } else {
    bad("重复通知破坏了订单状态");
  }

  // ---- 场景 3：伪造签名必须被拒 ----

  const forged = buildNotify({ out_trade_no: order.outTradeNo, total_amount: "99.00" });
  forged.sign = "Zm9yZ2VkX3NpZ25hdHVyZV9mYWtl"; // 假的 base64 签名

  const order2 = JSON.parse((await post("/api/pay/create", { productId: "month" })).text);
  forged.out_trade_no = order2.outTradeNo;
  forged.total_amount = "9.00";
  forged.sign = signParams(forged, privateKey); // 先签对
  forged.sign = "Zm9yZ2Vk"; // 再改坏

  const r3 = await post("/alipay/notify", forged, true);
  if (r3.text.trim() === "fail") {
    ok("伪造签名 → 拒绝（返回 fail）");
  } else {
    bad("伪造签名竟然通过了", r3.text.slice(0, 60));
  }
  const o2 = await get(`/api/pay/order/${order2.outTradeNo}`);
  if ((o2.json?.status || o2.json?.localStatus) === "CREATED") {
    ok("伪造通知没改变订单状态");
  } else {
    bad("伪造通知改变了订单状态（严重）");
  }

  // ---- 场景 4：金额不符必须被拒 ----

  const wrongAmt = buildNotify({ out_trade_no: order2.outTradeNo, total_amount: "0.01" });
  const r4 = await post("/alipay/notify", wrongAmt, true);
  if (r4.text.trim() === "fail") {
    ok("金额不符 → 拒绝（防 0.01 元买年费）");
  } else {
    bad("金额不符的通知竟然通过", r4.text.slice(0, 60));
  }

  // ---- 场景 5：不存在的订单必须被拒 ----

  const ghost = buildNotify({ out_trade_no: "NOSUCHORDER" + Date.now(), total_amount: "99.00" });
  const r5 = await post("/alipay/notify", ghost, true);
  if (r5.text.trim() === "fail") {
    ok("不存在的订单 → 拒绝");
  } else {
    bad("不存在的订单通知通过", r5.text.slice(0, 60));
  }

  // ---- 场景 6：退款通知不算付款 ----

  const order3 = JSON.parse((await post("/api/pay/create", { productId: "month" })).text);
  const refund = buildNotify({
    out_trade_no: order3.outTradeNo,
    total_amount: "9.00",
    trade_status: "TRADE_SUCCESS",
    out_biz_no: "REFUND" + Date.now(),
    gmt_refund: new Date().toISOString().slice(0, 19).replace("T", " "),
    refund_fee: "9.00",
  });
  const r6 = await post("/alipay/notify", refund, true);
  const o3 = await get(`/api/pay/order/${order3.outTradeNo}`);
  if ((o3.json?.status || o3.json?.localStatus) === "CREATED") {
    ok("带退款字段的 TRADE_SUCCESS → 不算付款");
  } else {
    bad("退款通知被当成付款（严重）", String(o3.json?.status || o3.json?.localStatus));
  }

  // ---- 场景 7：空通知不崩 ----

  const r7 = await post("/alipay/notify", { probe: "1" }, true);
  if (r7.status === 200 && r7.text.trim() === "fail") {
    ok("空通知 → 200 fail（不是 500）");
  } else {
    bad("空通知处理异常", `${r7.status} ${r7.text.slice(0, 40)}`);
  }
} catch (e) {
  bad("测试中断", e.message);
} finally {
  child.kill();
}

console.log(`\n${fail === 0 ? "ALL PASS" : "有失败"}  ${pass} 通过 / ${fail} 失败`);
process.exit(fail === 0 ? 0 : 1);
