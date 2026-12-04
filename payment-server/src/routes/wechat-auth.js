// 微信登录路由：把「微信身份」换成「可用的 Supabase 会话」。
//
// ## 为什么账号主键用 unionid
//
// openid 是「用户 × 应用」维度的——Laaper App 一个值，将来网页版又是另一个值。
// 用 openid 当主键，同一个人从 App 换到网页就会变成两个账号，记忆和订阅都断了。
// unionid 是「用户 × 同一个开放平台账号下所有应用」，才是人的标识。
//
// 所以：**unionid 存在就优先用它，没有才退回 openid**（服务号单独授权时可能没 unionid）。
//
// ## 会话怎么来的
//
// 微信不提供密码，而 Supabase 需要一个凭证才能签发 JWT。做法是：
//   1. 用 service_role 建一个「以 unionid 为前缀的合成邮箱」用户
//   2. 每次登录把它的密码重置成新的 24 字节随机值
//   3. 用这个密码走标准密码登录，拿到 access_token + refresh_token
//
// 密码是服务端生成、每次覆盖、从不外传的——它只是「服务端代持的登录票据」，
// 不是用户资产。用户永远不需要知道它，也不需要记它。

import express from "express";
import { randomBytes } from "node:crypto";
import { WechatLogin, newState, wechatLoginFromEnv } from "../auth/wechat-login.js";

/** 微信身份的合成邮箱前缀。用固定域，避免和真实邮箱冲突。 */
const WECHAT_EMAIL_DOMAIN = "wechat.laap.cn";

function syntheticEmail(unionid) {
  // unionid 里有 - 和 _，邮箱局部允许，但 . 和 + 容易出问题，先规整一下
  const safe = String(unionid).replace(/[^A-Za-z0-9_-]/g, "");
  return `wx_${safe}@${WECHAT_EMAIL_DOMAIN}`;
}

export function createWechatAuthRouter({ cfg, logger }) {
  const router = express.Router();
  const login = wechatLoginFromEnv(process.env);

  const supabaseUrl = cfg.supabaseUrl;
  const serviceKey = cfg.supabaseServiceKey;
  const supabaseReady = Boolean(supabaseUrl && serviceKey);

  async function sb(path, { method = "GET", body } = {}) {
    const r = await fetch(`${supabaseUrl}${path}`, {
      method,
      headers: {
        apikey: serviceKey,
        Authorization: `Bearer ${serviceKey}`,
        "Content-Type": "application/json",
      },
      body: body ? JSON.stringify(body) : undefined,
    });
    const text = await r.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }
    return { ok: r.ok, status: r.status, json, text };
  }

  /**
   * 按邮箱找用户。
   *
   * GoTrue 的 admin users 列表接口不支持精确邮箱过滤（filter 参数是模糊的），
   * 所以拉一页自己比对。用户量大了要换成「identities 表存映射」的做法，
   * 但那是优化，不影响正确性——这里加了明确注释，避免以后有人以为这是最优解。
   */
  async function findUserByEmail(email) {
    const r = await sb(`/auth/v1/admin/users?per_page=200`);
    if (!r.ok || !Array.isArray(r.json?.users)) return null;
    return r.json.users.find((u) => (u.email || "").toLowerCase() === email.toLowerCase()) || null;
  }

  async function ensureUser(email, profile) {
    let user = await findUserByEmail(email);
    if (user) return { user, created: false };

    const r = await sb(`/auth/v1/admin/users`, {
      method: "POST",
      body: {
        email,
        email_confirm: true,
        app_metadata: {
          provider: "wechat",
          unionid: profile.unionid || null,
          openid: profile.openid || null,
        },
        user_metadata: {
          nickname: profile.nickname || null,
          avatar: profile.avatar || null,
          source: "wechat",
        },
      },
    });

    // 并发下可能已被另一个请求建好，重新查一次而不是直接失败
    if (!r.ok) {
      const again = await findUserByEmail(email);
      if (again) return { user: again, created: false };
      throw new Error(`建用户失败: ${r.json?.msg || r.text.slice(0, 200)}`);
    }
    return { user: r.json, created: true };
  }

  async function signInAs(userId, email) {
    // 每次登录重置密码：旧值谁也拿不到，等于一次性票据
    const password = randomBytes(24).toString("base64url");
    const upd = await sb(`/auth/v1/admin/users/${userId}`, {
      method: "PUT",
      body: { password },
    });
    if (!upd.ok) throw new Error(`重置登录票据失败: ${upd.text.slice(0, 150)}`);

    const r = await sb(`/auth/v1/token?grant_type=password`, {
      method: "POST",
      body: { email, password },
    });
    if (!r.ok || !r.json?.access_token) {
      throw new Error(`签发会话失败: ${r.json?.error_description || r.text.slice(0, 150)}`);
    }
    return {
      accessToken: r.json.access_token,
      refreshToken: r.json.refresh_token,
      expiresIn: r.json.expires_in,
      userId: r.json.user?.id || userId,
    };
  }

  // ── 1. 拿授权地址 ────────────────────────────────────
  router.get("/auth/wechat/url", (req, res) => {
    if (!login.ready) {
      return res.status(503).json({
        error: "wechat_login_not_configured",
        message: "微信登录未配置（缺 WECHAT_OPEN_APP_ID/SECRET 或 WECHAT_MP_APP_ID/SECRET）",
      });
    }
    const redirect =
      req.query.redirect_uri ||
      process.env.WECHAT_LOGIN_CALLBACK ||
      "https://pay.laap.cn/auth/wechat/callback";
    const state = newState(String(req.query.next || ""));
    try {
      const url = login.buildAuthUrl({ redirectUri: redirect, state, scope: req.query.scope });
      res.json({ url, state, mode: login.mode });
    } catch (e) {
      res.status(500).json({ error: "build_url_failed", message: e.message });
    }
  });

  // ── 2. 回跳处理 ──────────────────────────────────────
  router.get("/auth/wechat/callback", async (req, res) => {
    const { code, state, errcode, errmsg } = req.query;

    if (errcode) {
      // 用户点了「取消」也会走到这里，不是错误，别当异常报
      logger.info({ errcode, errmsg }, "微信授权被拒绝或取消");
      return res.status(400).json({ error: "wechat_denied", message: errmsg || "用户取消授权" });
    }
    if (!code) {
      return res.status(400).json({ error: "missing_code", message: "缺少 code 参数" });
    }
    if (!supabaseReady) {
      return res.status(503).json({
        error: "supabase_not_configured",
        message: "后端未配置 Supabase，无法签发会话",
      });
    }

    try {
      const token = await login.exchangeCode(String(code));
      const unionid = token.unionid || token.openid; // 没有 unionid 时退回 openid
      if (!unionid) throw new Error("微信没返回 unionid 也没返回 openid");

      const info = await login.getUserInfo(token.accessToken, token.openid).catch(() => null);
      const profile = {
        unionid: token.unionid,
        openid: token.openid,
        nickname: info?.nickname || null,
        avatar: info?.avatar || null,
      };

      const email = syntheticEmail(unionid);
      const { user, created } = await ensureUser(email, profile);
      const session = await signInAs(user.id, email);

      logger.info(
        { userId: user.id, created, hasUnionid: Boolean(token.unionid) },
        "微信登录成功"
      );

      // 可还原的回跳路径（state 里带的那段 base64url）
      let next = "";
      if (state && String(state).includes(".")) {
        try {
          next = Buffer.from(String(state).split(".")[1], "base64url").toString();
        } catch {
          next = "";
        }
      }

      // App 场景：走 deep link 把会话交回去，用户看不到原始 token 落在地址栏里太久。
      // API 场景（App 直接调）：返回 JSON。
      if (req.query.format === "redirect" && process.env.LAAPER_DEEPLINK) {
        const qs = new URLSearchParams({
          access_token: session.accessToken,
          refresh_token: session.refreshToken,
          user_id: session.userId,
          ...(next ? { next } : {}),
        });
        return res.redirect(`${process.env.LAAPER_DEEPLINK}?${qs.toString()}`);
      }

      res.json({
        ok: true,
        created,
        userId: session.userId,
        accessToken: session.accessToken,
        refreshToken: session.refreshToken,
        expiresIn: session.expiresIn,
        profile: { nickname: profile.nickname, avatar: profile.avatar },
        next: next || null,
      });
    } catch (e) {
      logger.warn({ err: e?.message }, "微信登录失败");
      res.status(400).json({ error: "wechat_login_failed", message: e.message });
    }
  });

  // ── 3. 状态（给前端判断按钮该不该亮）────────────────
  router.get("/auth/wechat/status", (_req, res) => {
    res.json({
      ready: login.ready,
      mode: login.mode,
      supabaseReady,
      // 显式说明缺什么，比一个 false 有用得多
      missing: [
        !login.ready && "微信 APPID/SECRET",
        !supabaseReady && "SUPABASE_URL/SUPABASE_SERVICE_KEY",
      ].filter(Boolean),
    });
  });

  return router;
}
