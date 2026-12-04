// 微信登录路由的集成测试。
//
// 只测「接线对不对」——不真的连微信服务器（那需要真 APPID，等配置到位再联调）。
// 要验证的是：未配置时明确报缺什么、参数缺失时给可读错误、
// 用户取消授权不被当成异常。

import express from "express";
import { createServer } from "node:http";
import { createWechatAuthRouter } from "./src/routes/wechat-auth.js";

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

const logger = { info() {}, warn() {}, error() {} };

async function withServer(cfg, env, fn) {
  // 用真实环境变量的副本，避免测试之间互相污染
  const backup = {};
  for (const k of Object.keys(env)) {
    backup[k] = process.env[k];
    process.env[k] = env[k];
  }
  const app = express();
  app.use(express.json());
  app.use(createWechatAuthRouter({ cfg, logger }));
  const server = createServer(app);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const port = server.address().port;
  try {
    await fn(`http://127.0.0.1:${port}`);
  } finally {
    await new Promise((r) => server.close(r));
    for (const k of Object.keys(env)) {
      if (backup[k] === undefined) delete process.env[k];
      else process.env[k] = backup[k];
    }
  }
}

console.log("=== 微信登录路由 ===\n");

// ── 未配置 ────────────────────────────────────────────

console.log("--- 未配置时 ---");
await withServer(
  { supabaseUrl: "", supabaseServiceKey: "" },
  { WECHAT_OPEN_APP_ID: "", WECHAT_OPEN_APP_SECRET: "", WECHAT_MP_APP_ID: "", WECHAT_MP_APP_SECRET: "" },
  async (base) => {
    let r = await fetch(`${base}/auth/wechat/status`);
    const st = await r.json();
    if (r.status === 200 && st.ready === false) ok("status 返回 ready=false");
    else bad("status 行为不对", JSON.stringify(st));

    if (Array.isArray(st.missing) && st.missing.length === 2) {
      ok("status 明确列出缺什么", st.missing.join(" + "));
    } else {
      bad("status 没说明缺什么", JSON.stringify(st.missing));
    }

    r = await fetch(`${base}/auth/wechat/url`);
    const u = await r.json();
    if (r.status === 503 && u.error === "wechat_login_not_configured") {
      ok("未配置时拿授权地址 → 503（不是 200 给个坏链接）");
    } else {
      bad("未配置时行为不对", `${r.status} ${JSON.stringify(u).slice(0, 60)}`);
    }
  }
);

// ── 配了微信但没配 Supabase ───────────────────────────

console.log("\n--- 微信配了、Supabase 没配 ---");
await withServer(
  { supabaseUrl: "", supabaseServiceKey: "" },
  { WECHAT_OPEN_APP_ID: "wxopen123", WECHAT_OPEN_APP_SECRET: "s", WECHAT_MP_APP_ID: "", WECHAT_MP_APP_SECRET: "" },
  async (base) => {
    let r = await fetch(`${base}/auth/wechat/status`);
    const st = await r.json();
    if (st.ready === true && st.mode === "open") ok("status 认出用开放平台模式");
    else bad("mode 判定不对", JSON.stringify(st));

    if (st.supabaseReady === false && st.missing.includes("SUPABASE_URL/SUPABASE_SERVICE_KEY")) {
      ok("status 指出 Supabase 未配置");
    } else {
      bad("没识别出 Supabase 缺失", JSON.stringify(st));
    }

    // 授权地址能拼出来
    r = await fetch(`${base}/auth/wechat/url?next=/settings`);
    const u = await r.json();
    if (r.status === 200 && u.url?.includes("qrconnect")) ok("能拿到扫码授权地址");
    else bad("拿不到授权地址", JSON.stringify(u).slice(0, 80));
    if (u.url?.includes("state=")) ok("授权地址带 state（防 CSRF）");
    else bad("授权地址没带 state");
    if (u.mode === "open") ok("返回里标明模式");

    // 回调时缺 code
    r = await fetch(`${base}/auth/wechat/callback`);
    const c = await r.json();
    if (r.status === 400 && c.error === "missing_code") ok("回调缺 code → 400 明确报错");
    else bad("缺 code 的处理不对", `${r.status} ${JSON.stringify(c).slice(0, 60)}`);

    // 用户取消授权
    r = await fetch(`${base}/auth/wechat/callback?errcode=10003&errmsg=user%20cancel`);
    const d = await r.json();
    if (r.status === 400 && d.error === "wechat_denied") {
      ok("用户取消授权 → 明确说「取消」而不是「失败」", d.message);
    } else {
      bad("取消授权的处理不对", JSON.stringify(d).slice(0, 60));
    }

    // 有 code 但没有 Supabase
    r = await fetch(`${base}/auth/wechat/callback?code=SOMECODE`);
    const f = await r.json();
    if (r.status === 503 && f.error === "supabase_not_configured") {
      ok("有 code 但没 Supabase → 说明是后端没配好（不是用户的错）");
    } else if (r.status === 400) {
      // 允许：真去换了 code，微信拒绝（测试环境没有真 APPID）
      ok("有 code 但换 token 失败 → 400（说明走到了真链路）", f.message?.slice(0, 50));
    } else {
      bad("有 code 的处理不对", `${r.status} ${JSON.stringify(f).slice(0, 60)}`);
    }
  }
);

// ── 服务号模式 ────────────────────────────────────────

console.log("\n--- 服务号模式 ---");
await withServer(
  { supabaseUrl: "https://x.supabase.co", supabaseServiceKey: "k" },
  { WECHAT_OPEN_APP_ID: "", WECHAT_OPEN_APP_SECRET: "", WECHAT_MP_APP_ID: "wxmp456", WECHAT_MP_APP_SECRET: "s2" },
  async (base) => {
    const r = await fetch(`${base}/auth/wechat/url`);
    const u = await r.json();
    if (u.mode === "mp" && u.url?.includes("oauth2/authorize")) {
      ok("只配服务号时走网页授权入口");
    } else {
      bad("服务号模式判定不对", JSON.stringify(u).slice(0, 80));
    }
    if (u.url?.includes("scope=snsapi_userinfo")) ok("默认 snsapi_userinfo（能拿昵称头像）");
    else bad("scope 不对");

    const r2 = await fetch(`${base}/auth/wechat/url?scope=snsapi_base`);
    const u2 = await r2.json();
    if (u2.url?.includes("scope=snsapi_base")) ok("可通过 query 覆盖 scope");
    else bad("scope 覆盖不生效");
  }
);

// ── 自定义回调地址 ────────────────────────────────────

console.log("\n--- 回调地址 ---");
await withServer(
  { supabaseUrl: "https://x.supabase.co", supabaseServiceKey: "k" },
  { WECHAT_OPEN_APP_ID: "wxopen", WECHAT_OPEN_APP_SECRET: "s", WECHAT_MP_APP_ID: "", WECHAT_MP_APP_SECRET: "" },
  async (base) => {
    const r = await fetch(`${base}/auth/wechat/url?redirect_uri=${encodeURIComponent("https://pay.laap.cn/auth/wechat/callback")}`);
    const u = await r.json();
    if (u.url?.includes(encodeURIComponent("https://pay.laap.cn/auth/wechat/callback"))) {
      ok("自定义回调地址被正确编码进 URL");
    } else {
      bad("回调地址没编码", u.url?.slice(0, 120));
    }
  }
);

console.log(`\n${fail === 0 ? "ALL PASS" : "有失败"}  ${pass} 通过 / ${fail} 失败`);
// 不用 process.exit()：这个测试起过 HTTP 服务器，
// 强制退出时 libuv 还有未完全关闭的 handle，Windows 上会报
// "Assertion failed: !(handle->flags & UV_HANDLE_CLOSING)" 并把退出码变成 1，
// 导致后面的测试链路断开。设 exitCode 让事件循环自然结束就行。
process.exitCode = fail === 0 ? 0 : 1;
