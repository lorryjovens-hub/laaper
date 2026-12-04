// HTTP 层冒烟：起真服务，打真接口。
// 用临时密钥，验证路由装配、参数校验、错误处理都对。

import { generateKeyPairSync } from "node:crypto";
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const { privateKey, publicKey } = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs1", format: "pem" },
});
const bare = (pem) => pem.replace(/-----(BEGIN|END)[^-]+-----/g, "").replace(/\s+/g, "");

const PORT = Number(process.env.SMOKE_PORT || 0) || await pickPort();

/**
 * 找一个能绑的端口。
 *
 * 为什么不能写死：Windows 上端口会被 TIME_WAIT、Hyper-V 端口池、安全软件
 * 临时占住，表现为 `EACCES`。写死端口的测试就是锟得受 —— 上一次还跑得好好的，
 * 下一次就"服务没起来"，而代码一行没改。
 */
async function pickPort() {
  const net = await import("node:net");
  for (const p of [8791, 18791, 28791, 38791, 48791]) {
    const free = await new Promise((resolve) => {
      const srv = net.createServer();
      srv.once("error", () => resolve(false));
      srv.once("listening", () => srv.close(() => resolve(true)));
      srv.listen(p, "127.0.0.1");
    });
    if (free) return p;
  }
  throw new Error("找不到可用端口");
}
const env = {
  ...process.env,
  PORT: String(PORT),
  // 必须显式写死回环地址：开发机 .env 里通常是 HOST=0.0.0.0（方便手机连），
  // 那个值会盖掉这里的默认，于是一起触发安全守卫——
  // “监听非回环却没配 token，拒绝启动”，表现成“服务没起来”。
  HOST: "127.0.0.1",
  ALIPAY_APP_ID: "2021000000000000",
  ALIPAY_PRIVATE_KEY: bare(privateKey),
  ALIPAY_PUBLIC_KEY: bare(publicKey),
  ALIPAY_SANDBOX: "1",
  ALIPAY_SELLER_ID: "2088000000000000",
  DB_PATH: join(mkdtempSync(join(tmpdir(), "laaper-http-")), "t.db"),
  RECONCILE_EVERY_MS: "600000", // 测试时不要真的去查单
  // 显式置空：走「未配 token 则只允许回环」的免鉴权路径。
  // 不置空的话，开发机 .env 里的 PAY_API_TOKEN 会被读进来，
  // 测试的请求就全部 401 —— 而错误看上去完全不像配置问题。
  PAY_API_TOKEN: "",
  // 同理：开发机 .env 会带生产 notify 地址，会让「未配 notify_url」
  // 这条断言必失败。测试环境要自己控制这个值。
  ALIPAY_NOTIFY_URL: "",
};

const proc = spawn(process.execPath, ["--no-warnings", "src/index.js"], {
  env,
  cwd: import.meta.dirname,
  stdio: ["ignore", "pipe", "pipe"],
});
let serverOut = "";
proc.stdout.on("data", (d) => (serverOut += d.toString()));
proc.stderr.on("data", (d) => (serverOut += d.toString()));

const base = `http://127.0.0.1:${PORT}`;
const results = [];
const ok = (name, cond, extra = "") => {
  results.push({ name, pass: !!cond });
  console.log(`${cond ? "  PASS" : "  FAIL"}  ${name}${extra ? "  " + extra : ""}`);
};

async function waitReady(timeoutMs = 15000) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    try {
      const r = await fetch(`${base}/health`);
      if (r.ok) return true;
    } catch {
      /* 还没起来 */
    }
    await new Promise((r) => setTimeout(r, 300));
  }
  return false;
}

try {
  const up = await waitReady();
  ok("服务启动", up, up ? "" : serverOut.slice(-400));
  if (!up) throw new Error("服务没起来");

  console.log("\n=== /health ===");
  const h = await (await fetch(`${base}/health`)).json();
  ok("health 返回 sandbox 标记", h.sandbox === true);
  ok("health 返回 gateway", String(h.gateway).includes("sandbox"));
  ok("未配 notify_url 时标记为未配置", h.notifyConfigured === false);

  console.log("\n=== /api/pay/products ===");
  const p = await (await fetch(`${base}/api/pay/products`)).json();
  ok("返回三档价格", p.products?.length === 3, JSON.stringify(p.products?.map((x) => x.id)));
  ok("年付 99.00", p.products.find((x) => x.id === "year")?.amount === "99.00");
  ok("买断 299.00", p.products.find((x) => x.id === "lifetime")?.amount === "299.00");

  console.log("\n=== /api/pay/create ===");
  const c1 = await fetch(`${base}/api/pay/create`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "year" }),
  });
  const c1j = await c1.json();
  ok("下单返回 200", c1.status === 200);
  ok("返回 orderStr", typeof c1j.orderStr === "string" && c1j.orderStr.length > 100);
  ok("返回 outTradeNo", /^LAAP\d{14}[0-9A-F]{8}$/.test(c1j.outTradeNo || ""), c1j.outTradeNo);
  ok("金额取自服务端价格表", c1j.amount === "99.00");

  // 客户端传假价格必须被忽略
  const c2 = await fetch(`${base}/api/pay/create`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "month", amount: "0.01", total_amount: "0.01" }),
  });
  const c2j = await c2.json();
  ok("客户端改价无效（仍为 9.00）", c2j.amount === "9.00", `实际=${c2j.amount}`);

  const c3 = await fetch(`${base}/api/pay/create`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ productId: "nonexistent" }),
  });
  ok("未知商品返回 400", c3.status === 400);

  console.log("\n=== 订单查询 ===");
  const o = await fetch(`${base}/api/pay/order/${c1j.outTradeNo}`);
  const oj = await o.json();
  ok("能查到刚下的单", o.status === 200 && oj.out_trade_no === c1j.outTradeNo);
  ok("初始状态 CREATED", oj.status === "CREATED");

  const o404 = await fetch(`${base}/api/pay/order/LAAP00000000000000DEADBEEF`);
  ok("不存在的订单返回 404", o404.status === 404);

  console.log("\n=== 通知接口参数校验 ===");
  // 缺字段的表单应该被拒（返回 fail，不是 500）
  const n1 = await fetch(`${base}/alipay/notify`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ out_trade_no: c1j.outTradeNo }).toString(),
  });
  const n1t = await n1.text();
  ok("空通知返回 fail（不是崩溃）", n1.status === 200 && n1t.trim() === "fail", `body=${n1t}`);

  // app_id 不匹配应该被拒
  const n2 = await fetch(`${base}/alipay/notify`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      app_id: "9999999999999999",
      out_trade_no: c1j.outTradeNo,
      trade_status: "TRADE_SUCCESS",
      total_amount: "99.00",
    }).toString(),
  });
  const n2t = await n2.text();
  ok("app_id 不匹配返回 fail", n2t.trim() === "fail");

  console.log("\n=== 退款前置校验 ===");
  const r1 = await fetch(`${base}/api/pay/refund`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ outTradeNo: c1j.outTradeNo, amount: "99.00" }),
  });
  const r1j = await r1.json();
  ok("未支付订单拒绝退款", r1.status === 409 && r1j.error === "order_not_paid");

  console.log("\n=== 关闭未付订单 ===");
  const cl = await fetch(`${base}/api/pay/close`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ outTradeNo: c1j.outTradeNo }),
  });
  // 会尝试真的调支付宝关单（自签密钥会被拒），只要不是 500 就算路径通
  ok("关单接口存在且不是 500", cl.status !== 500, `status=${cl.status}`);
} finally {
  proc.kill();
  await new Promise((r) => setTimeout(r, 500));
}

const failed = results.filter((r) => !r.pass);
console.log(`\n=== 结果：${results.length - failed.length}/${results.length} 通过 ===`);
if (failed.length) {
  failed.forEach((f) => console.log("  失败: " + f.name));
  process.exit(1);
}
