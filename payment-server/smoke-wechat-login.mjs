// 微信登录的 HTTP 路由 + 单元测试。
//
// 登录流程：
//   1. 前端拿授权 URL → 跳微信
//   2. 用户扫码/确认 → 微信带 code 回跳 redirect_uri
//   3. 后端用 code 换 openid/unionid → 建/找账号 → 发会话
//
// 关键设计：**账号主键用 unionid**，不用 openid。
// openid 是「用户+应用」维度，换入口就变；unionid 才是「人」的标识。
// 如果只用 openid，用户从 App 换到网页就要重新注册一次。

import { WechatLogin, newState, wechatLoginFromEnv } from "./src/auth/wechat-login.js";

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

console.log("=== 微信登录 ===\n");

// ── 用假 fetch 模拟微信服务器 ─────────────────────────

let lastUrl = null;
let mockMode = "success";

const fakeFetch = async (url) => {
  lastUrl = url;
  const u = new URL(url);

  if (u.pathname.endsWith("/sns/oauth2/access_token")) {
    if (mockMode === "invalid_code") {
      return { status: 200, ok: true, text: async () => JSON.stringify({ errcode: 40029, errmsg: "invalid code" }) };
    }
    return {
      status: 200,
      ok: true,
      text: async () =>
        JSON.stringify({
          access_token: "ACCESS_TOKEN_ABC",
          refresh_token: "REFRESH_TOKEN_XYZ",
          openid: "OPENID_123",
          unionid: "UNIONID_456",
          scope: "snsapi_userinfo",
          expires_in: 7200,
        }),
    };
  }

  if (u.pathname.endsWith("/sns/userinfo")) {
    return {
      status: 200,
      ok: true,
      text: async () =>
        JSON.stringify({
          openid: "OPENID_123",
          unionid: "UNIONID_456",
          nickname: "俊华",
          headimgurl: "https://thirdwx.qlogo.cn/xxx/132",
          sex: 1,
          country: "中国",
          province: "广东",
          city: "深圳",
        }),
    };
  }

  if (u.pathname.endsWith("/sns/oauth2/refresh_token")) {
    return {
      status: 200,
      ok: true,
      text: async () =>
        JSON.stringify({
          access_token: "ACCESS_TOKEN_NEW",
          refresh_token: "REFRESH_TOKEN_NEW",
          openid: "OPENID_123",
          expires_in: 7200,
        }),
    };
  }

  return { status: 404, ok: false, text: async () => "{}" };
};

// ── 开放平台扫码模式 ──────────────────────────────────

{
  const login = new WechatLogin({
    mode: "open",
    appId: "wxopen123",
    appSecret: "secret123",
    fetchImpl: fakeFetch,
  });

  if (login.ready) ok("配置齐全 → ready");
  else bad("配置齐全却未就绪");

  const url = login.buildAuthUrl({ redirectUri: "https://pay.laap.cn/auth/wechat/cb", state: "st1" });
  if (url.startsWith("https://open.weixin.qq.com/connect/qrconnect?")) {
    ok("开放平台模式用 qrconnect 入口");
  } else {
    bad("入口路径不对", url.slice(0, 80));
  }
  if (url.includes("scope=snsapi_login")) ok("扫码模式 scope 默认 snsapi_login");
  else bad("scope 默认值不对");
  if (url.endsWith("#wechat_redirect")) ok("URL 以 #wechat_redirect 结尾（微信要求）");
  else bad("缺少 #wechat_redirect");
  if (url.includes("state=st1")) ok("state 透传正确");
  else bad("state 丢了");
  if (url.includes("redirect_uri=https%3A%2F%2Fpay.laap.cn")) ok("重定向地址已编码");
  else bad("重定向地址没编码");
}

// ── 服务号网页授权模式 ────────────────────────────────

{
  const login = new WechatLogin({
    mode: "mp",
    appId: "wxmp456",
    appSecret: "secret456",
    fetchImpl: fakeFetch,
  });

  const url = login.buildAuthUrl({ redirectUri: "https://pay.laap.cn/auth/wechat/cb" });
  if (url.includes("/connect/oauth2/authorize")) ok("服务号模式用 oauth2/authorize 入口");
  else bad("服务号入口不对", url.slice(0, 80));
  if (url.includes("scope=snsapi_userinfo")) ok("服务号默认 snsapi_userinfo（能拿昵称头像）");
  else bad("服务号 scope 不对");

  const baseUrl = login.buildAuthUrl({ redirectUri: "https://x/cb", scope: "snsapi_base" });
  if (baseUrl.includes("scope=snsapi_base")) ok("可以显式指定 snsapi_base（静默授权）");
  else bad("显式 scope 没生效");
}

// ── state 安全性 ──────────────────────────────────────

console.log("\n--- state（防 CSRF）---");
{
  const s1 = newState();
  const s2 = newState();
  if (s1 !== s2 && s1.length >= 24) ok("每次生成不同的随机 state");
  else bad("state 重复或太短");

  const withPayload = newState("/settings/subscription");
  if (withPayload.includes(".") && withPayload.length > s1.length) {
    ok("state 能携带业务上下文（回跳路径）");
  } else {
    bad("带 payload 的 state 格式不对");
  }
  // 能不能解回来
  const b64 = withPayload.split(".")[1];
  const decoded = Buffer.from(b64, "base64url").toString();
  if (decoded === "/settings/subscription") ok("state 里的上下文可还原");
  else bad("state 上下文还原失败", decoded);
}

// ── code 换 token ─────────────────────────────────────

console.log("\n--- code 换 token ---");
{
  const login = new WechatLogin({
    mode: "mp", appId: "wxmp456", appSecret: "secret456", fetchImpl: fakeFetch,
  });

  const t = await login.exchangeCode("CODE_FROM_WECHAT");
  if (t.openid === "OPENID_123" && t.accessToken === "ACCESS_TOKEN_ABC") {
    ok("换到 openid 和 access_token");
  } else {
    bad("换 token 失败", JSON.stringify(t).slice(0, 80));
  }
  if (t.unionid === "UNIONID_456") ok("拿到 unionid（账号主键）");
  else bad("没有 unionid —— 多入口无法识别同一个人");

  // 请求 URL 里不能泄露 secret 到日志（这里只验证拼对了）
  if (lastUrl.includes("appid=wxmp456") && lastUrl.includes("grant_type=authorization_code")) {
    ok("换 token 请求参数正确");
  } else {
    bad("换 token 请求参数不对", lastUrl?.slice(0, 100));
  }
}

// ── 错误处理 ──────────────────────────────────────────

console.log("\n--- 错误处理 ---");
{
  mockMode = "invalid_code";
  const login = new WechatLogin({
    mode: "mp", appId: "wxmp456", appSecret: "secret456", fetchImpl: fakeFetch,
  });
  try {
    await login.exchangeCode("BAD_CODE");
    bad("无效 code 竟然成功");
  } catch (e) {
    if (/40029/.test(e.message)) ok("无效 code → 抛出明确错误", e.message.slice(0, 50));
    else bad("错误信息不明确", e.message.slice(0, 60));
  }
  mockMode = "success";

  const noCfg = new WechatLogin({ mode: "mp", appId: "", appSecret: "", fetchImpl: fakeFetch });
  if (!noCfg.ready) ok("未配置 → ready=false");
  else bad("未配置却 ready");
  try {
    noCfg.buildAuthUrl({ redirectUri: "https://x" });
    bad("未配置竟然能拼出授权 URL");
  } catch (e) {
    ok("未配置时拼 URL 明确报错", e.message.slice(0, 30));
  }
}

// ── 用户信息 ──────────────────────────────────────────

console.log("\n--- 用户信息 ---");
{
  const login = new WechatLogin({
    mode: "mp", appId: "wxmp456", appSecret: "secret456", fetchImpl: fakeFetch,
  });
  const info = await login.getUserInfo("ACCESS_TOKEN_ABC", "OPENID_123");
  if (info?.nickname === "俊华" && info?.avatar?.startsWith("https://")) {
    ok("拿到昵称和头像", info.nickname);
  } else {
    bad("用户信息不完整", JSON.stringify(info).slice(0, 80));
  }
  if (info?.unionid === "UNIONID_456") ok("用户信息里也带 unionid");
  else bad("用户信息缺 unionid");
}

// ── 刷新 token ────────────────────────────────────────

console.log("\n--- 刷新 token ---");
{
  const login = new WechatLogin({
    mode: "mp", appId: "wxmp456", appSecret: "secret456", fetchImpl: fakeFetch,
  });
  const r = await login.refresh("REFRESH_TOKEN_XYZ");
  if (r.accessToken === "ACCESS_TOKEN_NEW") ok("能刷新 access_token（2 小时过期后不用重新授权）");
  else bad("刷新失败", JSON.stringify(r).slice(0, 60));
}

// ── 环境变量解析 ──────────────────────────────────────

console.log("\n--- 环境变量 ---");
{
  const openCfg = wechatLoginFromEnv({
    WECHAT_OPEN_APP_ID: "wxopen",
    WECHAT_OPEN_APP_SECRET: "s1",
    WECHAT_MP_APP_ID: "wxmp",
    WECHAT_MP_APP_SECRET: "s2",
  });
  if (openCfg.mode === "open" && openCfg.appId === "wxopen") {
    ok("同时配了两种时优先用网站应用（PC 扫码）");
  } else {
    bad("优先级不对", openCfg.mode);
  }

  const mpOnly = wechatLoginFromEnv({
    WECHAT_MP_APP_ID: "wxmp",
    WECHAT_MP_APP_SECRET: "s2",
  });
  if (mpOnly.mode === "mp" && mpOnly.appId === "wxmp") ok("只配服务号时自动退回 mp 模式");
  else bad("退回逻辑不对", mpOnly.mode);
}

console.log(`\n${fail === 0 ? "ALL PASS" : "有失败"}  ${pass} 通过 / ${fail} 失败`);
process.exit(fail === 0 ? 0 : 1);
