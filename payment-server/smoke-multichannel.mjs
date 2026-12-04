// 双通道并存测试。
//
// 要证明的核心一件事：**订单有它自己的通道，不能拿当前默认通道去处理历史订单**。
//
// 为什么这条最重要：支付宝和微信的商户号、密钥、协议全不一样。
// 如果默认通道从支付宝改成微信，昨天的支付宝订单被拿去问微信，
// 结果是「查无此单」——用户付了钱却显示未付，这是最坏的故障。
//
// 测试策略：造两个可区分的假通道（A / B），各自记录自己被调用了什么。

import express from "express";
import { createServer } from "node:http";
import { createChannelPool } from "./src/channels/index.js";
import { createPayRouter } from "./src/routes/pay.js";
import { createTradeRouter } from "./src/routes/trade.js";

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

// ── 假通道：记录所有调用 ──────────────────────────────

function makeFakeChannel(name, { ready = true } = {}) {
  const calls = [];
  return {
    calls,
    get name() {
      return name;
    },
    get ready() {
      return ready;
    },
    async createOrder({ outTradeNo, amount }) {
      calls.push({ op: "createOrder", outTradeNo });
      return { orderStr: `${name.toUpperCase()}::${outTradeNo}::${amount}` };
    },
    async queryOrder(outTradeNo) {
      calls.push({ op: "queryOrder", outTradeNo });
      return { status: "CREATED", paid: false };
    },
    async refund({ outTradeNo, amount }) {
      calls.push({ op: "refund", outTradeNo, amount });
      return { success: true, tradeNo: `${name}-RF-1` };
    },
    async refundQuery({ outTradeNo }) {
      calls.push({ op: "refundQuery", outTradeNo });
      return { status: "REFUND_SUCCESS" };
    },
    async close(outTradeNo) {
      calls.push({ op: "close", outTradeNo });
      return { success: true };
    },
    verifyNotify() {
      return { ok: true };
    },
  };
}

const logger = { info() {}, warn() {}, error() {}, debug() {} };

// ── 假账本 ────────────────────────────────────────────

const orders = new Map();
const refunds = new Map();

const store = {
  create({ outTradeNo, channel, productId, subject, totalAmount }) {
    const o = {
      out_trade_no: outTradeNo,
      channel,
      product_id: productId,
      subject,
      total_amount: totalAmount,
      amount: totalAmount,
      status: "CREATED",
    };
    orders.set(outTradeNo, o);
    return o;
  },
  findByOutTradeNo: (n) => orders.get(n) || null,
  close({ outTradeNo }) {
    const o = orders.get(outTradeNo);
    if (o) o.status = "CLOSED";
  },
  markPaidIdempotently({ outTradeNo }) {
    const o = orders.get(outTradeNo);
    if (!o || o.status === "PAID") return false;
    o.status = "PAID";
    return true;
  },
  refundedCents: () => 0,
  createRefund({ outRequestNo, outTradeNo, refundAmount }) {
    refunds.set(outRequestNo, { outRequestNo, outTradeNo, refundAmount, status: "PENDING" });
  },
  markRefundSuccess({ outRequestNo }) {
    const r = refunds.get(outRequestNo);
    if (r) r.status = "SUCCESS";
  },
  findRefund: (n) => refunds.get(n) || null,
  listByUser: () => [],
  listRefunds: () => [],
  summarizeByApp: () => ({ totalCents: 0, paidCents: 0, refundedCents: 0, netCents: 0, count: 0 }),
  listByApp: () => [],
  listUnsettled: () => [],
};

const cfg = {
  appName: "laaper",
  orderPrefix: "LAAP",
  sandbox: false,
  notifyUrl: "https://x/notify",
  apiToken: "",
};

const PRODUCTS_STUB = {
  month: { id: "month", amount: "9.00", subject: "Laaper 月度会员" },
};

// ── 造池 ──────────────────────────────────────────────

const chA = makeFakeChannel("alipay");
const chB = makeFakeChannel("wechat");

// 用假工厂绕过 REGISTRY：这里测的是池的语义，不是真通道的连通性
const fakePool = {
  _map: new Map([
    ["alipay", chA],
    ["wechat", chB],
  ]),
  get(n) {
    return this._map.get(n) || null;
  },
  get default() {
    return this._map.get(this._default);
  },
  get defaultName() {
    return this._default;
  },
  _default: "alipay",
  get names() {
    return [...this._map.keys()];
  },
  get readyNames() {
    return [...this._map.values()].filter((c) => c.ready).map((c) => c.name);
  },
  failures: [],
  forOrder(order) {
    const n = order?.channel;
    if (n && this._map.has(n)) return this._map.get(n);
    return this.default;
  },
  setDefault(n) {
    this._default = n;
  },
};

// ── 起服务 ────────────────────────────────────────────

const app = express();
app.use(express.json());
const deps = {
  cfg,
  channels: fakePool,
  channel: chA,
  store,
  logger,
  entitlement: { applyForOrder: async () => {}, revokeForOrder: async () => {} },
};
app.use(createPayRouter(deps));
app.use(createTradeRouter(deps));

const server = createServer(app);
await new Promise((r) => server.listen(0, "127.0.0.1", r));
const BASE = `http://127.0.0.1:${server.address().port}`;

async function post(path, body) {
  const r = await fetch(`${BASE}${path}`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body),
  });
  return { status: r.status, json: await r.json().catch(() => null) };
}

console.log("=== 双通道并存 ===\n");

// ── 1. 通道池基本语义 ─────────────────────────────────
console.log("--- 通道池 ---");
{
  if (fakePool.names.length === 2) ok("池里同时有两个通道", fakePool.names.join(" + "));
  else bad("池里通道数不对");

  if (fakePool.get("alipay") === chA && fakePool.get("wechat") === chB) {
    ok("按名字取到的是对应实例");
  } else {
    bad("按名字取通道错位");
  }

  if (fakePool.get("nonexist") === null) ok("取不存在的通道返回 null（不是抛异常）");
  else bad("取不存在通道行为不对");
}

// ── 2. 下单时指定通道 ─────────────────────────────────
console.log("\n--- 下单选通道 ---");
let orderWx;
{
  const r = await post("/api/pay/create", { productId: "month", channel: "wechat" });
  if (r.status === 200 && r.json?.channel === "wechat") {
    ok("指定 wechat → 走微信通道", r.json.outTradeNo);
  } else {
    bad("指定通道下单失败", JSON.stringify(r.json).slice(0, 100));
  }
  if (r.json?.orderStr?.startsWith("WECHAT::")) ok("orderStr 确实来自微信通道");
  else bad("orderStr 不是微信通道产生的", r.json?.orderStr);

  orderWx = r.json.outTradeNo;
  if (orders.get(orderWx)?.channel === "wechat") ok("订单里记下了 channel=wechat（关键：这是后续分流的依据）");
  else bad("订单没记通道", JSON.stringify(orders.get(orderWx)));
}

let orderAli;
{
  const r = await post("/api/pay/create", { productId: "month", channel: "alipay" });
  if (r.json?.orderStr?.startsWith("ALIPAY::")) ok("指定 alipay → 走支付宝通道");
  else bad("支付宝通道没被用上", r.json?.orderStr);
  orderAli = r.json.outTradeNo;
}

{
  const r = await post("/api/pay/create", { productId: "month" });
  if (r.json?.channel === "alipay") ok("不指定 → 用默认通道（alipay）");
  else bad("默认通道不对", r.json?.channel);
}

// ── 3. 选未启用的通道 ─────────────────────────────────
console.log("\n--- 异常通道 ---");
{
  const r = await post("/api/pay/create", { productId: "month", channel: "paypal" });
  if (r.status === 400 && r.json?.error === "invalid_channel") {
    ok("选未启用的通道 → 400 明确报错", r.json.message);
  } else {
    bad("未启用通道处理不对", `${r.status} ${JSON.stringify(r.json).slice(0, 80)}`);
  }
  // 关键：不能静默退回默认，否则用户在微信里点支付却弹出支付宝
  if (!r.json?.outTradeNo) ok("没有静默退回默认通道下单");
  else bad("静默用了默认通道（会让用户看到错的收银台）");
}

{
  const notReady = makeFakeChannel("wechat", { ready: false });
  fakePool._map.set("wechat", notReady);
  const r = await post("/api/pay/create", { productId: "month", channel: "wechat" });
  if (r.status === 400 && /未配置完整/.test(r.json?.message || "")) {
    ok("选未就绪的通道 → 400 说明缺密钥", r.json.message);
  } else {
    bad("未就绪通道处理不对", `${r.status} ${JSON.stringify(r.json).slice(0, 80)}`);
  }
  fakePool._map.set("wechat", chB); // 恢复
}

// ── 4. ★ 最关键的：历史订单按自己的通道分流 ────────────
console.log("\n--- 历史订单分流（核心）---");
{
  // 把默认通道改成微信——模拟「后来主推微信」
  fakePool.setDefault("wechat");
  chA.calls.length = 0;
  chB.calls.length = 0;

  // 查一笔支付宝时期的订单
  const r = await post("/api/pay/query", { outTradeNo: orderAli });
  if (chA.calls.some((c) => c.op === "queryOrder")) {
    ok("默认改成微信后，查支付宝订单仍然走支付宝");
  } else {
    bad("查支付宝订单走了别的通道（严重，会显示查无此单）", JSON.stringify(chB.calls));
  }
  if (!chB.calls.some((c) => c.op === "queryOrder" && c.outTradeNo === orderAli)) {
    ok("支付宝订单没有被拿去问微信");
  } else {
    bad("支付宝订单被发给微信通道了（严重）");
  }

  // 再查一笔微信订单，应该走微信
  chA.calls.length = 0;
  chB.calls.length = 0;
  await post("/api/pay/query", { outTradeNo: orderWx });
  if (chB.calls.some((c) => c.op === "queryOrder" && c.outTradeNo === orderWx)) {
    ok("微信订单走微信通道");
  } else {
    bad("微信订单没走微信", JSON.stringify(chA.calls));
  }

  fakePool.setDefault("alipay"); // 恢复
}

// ── 5. 退款也按订单通道 ──────────────────────────────
console.log("\n--- 退款分流 ---");
{
  orders.get(orderAli).status = "PAID";
  chA.calls.length = 0;
  chB.calls.length = 0;

  const r = await post("/api/pay/refund", { outTradeNo: orderAli, amount: "9.00" });
  if (chA.calls.some((c) => c.op === "refund")) ok("支付宝订单退款走支付宝");
  else bad("支付宝订单退款走错通道（严重）", JSON.stringify(chB.calls));

  if (!chB.calls.some((c) => c.op === "refund")) ok("退款没有发错通道");
  else bad("退款发给了微信（严重）");
}

// ── 6. 关单也按订单通道 ──────────────────────────────
console.log("\n--- 关单分流 ---");
{
  const r = await post("/api/pay/create", { productId: "month", channel: "wechat" });
  const wxNo = r.json.outTradeNo;
  chA.calls.length = 0;
  chB.calls.length = 0;

  await post("/api/pay/close", { outTradeNo: wxNo });
  if (chB.calls.some((c) => c.op === "close")) ok("微信订单关单走微信");
  else bad("关单走错通道", JSON.stringify(chA.calls));
}

// ── 7. products 返回可用支付方式 ──────────────────────
console.log("\n--- 支付方式列表 ---");
{
  const r = await fetch(`${BASE}/api/pay/products`);
  const j = await r.json();
  if (Array.isArray(j.methods) && j.methods.length === 2) {
    ok("products 返回两个支付方式", j.methods.map((m) => m.id).join(" + "));
  } else {
    bad("methods 不对", JSON.stringify(j.methods));
  }
  const dflt = j.methods?.find((m) => m.default);
  if (dflt?.id === "alipay") ok("标出了默认通道");
  else bad("没标默认通道", JSON.stringify(dflt));
  if (j.methods?.every((m) => typeof m.available === "boolean")) {
    ok("每个方式都带 available 标记（前端可据此置灰）");
  } else {
    bad("缺 available 标记");
  }
}

// ── 8. 池：单个通道起不来不拖垮整体 ───────────────────
console.log("\n--- 容错 ---");
{
  // 只请求不存在的通道名 → 池内为空 → 必须抛（这才是真启动不起来的场景）
  let threw = false;
  try {
    createChannelPool(["paypal"], cfg, logger);
  } catch (e) {
    threw = true;
    if (/没有任何支付通道可用/.test(e.message)) ok("全部通道都失败 → 明确抛错（不静默启动）", e.message.slice(0, 40));
    else bad("错误信息不明确", e.message.slice(0, 60));
  }
  if (!threw) bad("全部失败竟然没抛错");
}

await new Promise((r) => server.close(r));

console.log(`\n${fail === 0 ? "ALL PASS" : "有失败"}  ${pass} 通过 / ${fail} 失败`);
process.exitCode = fail === 0 ? 0 : 1;
