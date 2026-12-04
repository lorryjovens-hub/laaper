// 微信登录（OAuth2）。
//
// ## 两种模式，不能混用
//
// 微信的「扫码登录」和「公众号登录」是**两套东西**，很多人以为是一回事：
//
//   ① 开放平台「网站应用」扫码登录
//      - 入口：open.weixin.qq.com/connect/qrconnect
//      - 场景：**PC 网页**上弹出二维码，用户拿手机微信扫
//      - 需要：微信开放平台注册的「网站应用」APPID + AppSecret
//      - 拿到：openid、unionid、昵称、头像
//      - 注意：**需要企业资质**，个人主体不能申请网站应用
//
//   ② 公众号（服务号）网页授权
//      - 入口：open.weixin.qq.com/connect/oauth2/authorize
//      - 场景：用户**在微信内置浏览器**里打开页面，自动/半自动授权
//      - 需要：**认证服务号** APPID + AppSecret，且配置了授权回调域名
//      - 拿到：openid、unionid（snsapi_userinfo 还能拿昵称头像）
//      - 注意：**订阅号不支持**，必须是认证服务号
//
// Laaper 的对象是手机 App，两条路都可能有：App 里用开放平台 SDK 拉起微信授权，
// PC 网页上管理订阅时用扫码登录。所以这里两种都实现，由配置决定走哪条。
//
// ## unionid 为什么重要
//
// openid 是「用户 + 应用」维度的，换一个应用就变了。unionid 是「用户 + 同一个
// 开放平台账号下所有应用」维度的。如果将来 Laaper 还要出小程序或网页版，
// 只有 unionid 能把同一个人在多个入口认成一个人。
// 所以账号体系里**必须以 unionid 为主键**，openid 只作为某个入口的辅助标识。

import { randomBytes } from "node:crypto";

const AUTH_BASE = "https://open.weixin.qq.com/connect";
const API_BASE = "https://api.weixin.qq.com";

/** 生成防 CSRF 的 state，同时能带一段业务上下文（比如回跳路径）。 */
export function newState(payload = "") {
  const nonce = randomBytes(12).toString("hex");
  return payload ? `${nonce}.${Buffer.from(payload).toString("base64url")}` : nonce;
}

export class WechatLogin {
  /**
   * @param {object} opts
   * @param {"open"|"mp"} opts.mode  open = 开放平台网站应用扫码；mp = 服务号网页授权
   * @param {string} opts.appId
   * @param {string} opts.appSecret
   * @param {string} [opts.fetchImpl]
   */
  constructor(opts = {}) {
    this.mode = opts.mode === "mp" ? "mp" : "open";
    this.appId = opts.appId || "";
    this.appSecret = opts.appSecret || "";
    this.fetchImpl = opts.fetchImpl || globalThis.fetch;
  }

  get ready() {
    return Boolean(this.appId && this.appSecret);
  }

  /**
   * 拼授权页 URL。用户浏览器跳过去，微信会让 TA 扫码或点确认。
   *
   * scope：
   *   snsapi_login    开放平台扫码，只拿 openid（网站应用必须用这个）
   *   snsapi_base     服务号静默授权，只拿 openid
   *   snsapi_userinfo 服务号显式授权，能拿昵称头像（会弹确认页）
   */
  buildAuthUrl({ redirectUri, state, scope } = {}) {
    if (!this.ready) throw new Error("微信登录未配置 appId/appSecret");
    const s = scope || (this.mode === "mp" ? "snsapi_userinfo" : "snsapi_login");
    const qs = new URLSearchParams({
      appid: this.appId,
      redirect_uri: redirectUri,
      response_type: "code",
      scope: s,
      state: state || newState(),
    });
    const path = this.mode === "mp" ? "oauth2/authorize" : "qrconnect";
    // #wechat_redirect 必须带在最后，微信要求
    return `${AUTH_BASE}/${path}?${qs.toString()}#wechat_redirect`;
  }

  async _get(url) {
    const res = await this.fetchImpl(url);
    const text = await res.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }
    return { status: res.status, ok: res.ok, json, text };
  }

  /**
   * code 换 access_token + openid。
   *
   * 两种模式端点不同：网站应用用 /sns/oauth2/access_token，
   * 服务号用 /sns/oauth2/access_token（同一个端点，但 appid 不同）。
   */
  async exchangeCode(code) {
    if (!this.ready) throw new Error("微信登录未配置 appId/appSecret");
    if (!code) throw new Error("缺少 code");

    const url =
      `${API_BASE}/sns/oauth2/access_token?` +
      new URLSearchParams({
        appid: this.appId,
        secret: this.appSecret,
        code,
        grant_type: "authorization_code",
      }).toString();

    const r = await this._get(url);
    if (!r.json || r.json.errcode) {
      const msg = r.json ? `${r.json.errcode}: ${r.json.errmsg}` : r.text.slice(0, 120);
      throw new Error(`微信 code 换 token 失败: ${msg}`);
    }

    return {
      accessToken: r.json.access_token,
      refreshToken: r.json.refresh_token,
      openid: r.json.openid,
      unionid: r.json.unionid || null,
      scope: r.json.scope,
      expiresIn: r.json.expires_in,
    };
  }

  /**
   * 拉用户信息（昵称、头像）。
   *
   * 只有 snsapi_userinfo 或 snsapi_login 才有权限。snsapi_base 会报错——
   * 那种情况下账号体系里只能存一个「微信用户 + 头像占位」。
   */
  async getUserInfo(accessToken, openid) {
    const url =
      `${API_BASE}/sns/userinfo?` +
      new URLSearchParams({ access_token: accessToken, openid, lang: "zh_CN" }).toString();
    const r = await this._get(url);
    if (!r.json || r.json.errcode) {
      return null;
    }
    return {
      openid: r.json.openid,
      unionid: r.json.unionid || null,
      nickname: r.json.nickname,
      avatar: r.json.headimgurl,
      sex: r.json.sex,
      country: r.json.country,
      province: r.json.province,
      city: r.json.city,
    };
  }

  /** 刷 access_token（有效期 2 小时）。用户下次来不用重新授权。 */
  async refresh(refreshToken) {
    const url =
      `${API_BASE}/sns/oauth2/refresh_token?` +
      new URLSearchParams({
        appid: this.appId,
        grant_type: "refresh_token",
        refresh_token: refreshToken,
      }).toString();
    const r = await this._get(url);
    if (!r.json || r.json.errcode) {
      throw new Error(`刷新微信 token 失败: ${r.json?.errmsg || r.text.slice(0, 100)}`);
    }
    return {
      accessToken: r.json.access_token,
      refreshToken: r.json.refresh_token,
      openid: r.json.openid,
      expiresIn: r.json.expires_in,
    };
  }
}

export function wechatLoginFromEnv(env = process.env) {
  // 优先用「网站应用」（扫码登录，PC 场景），退回服务号（微信内 H5）
  const openAppId = env.WECHAT_OPEN_APP_ID || "";
  const openSecret = env.WECHAT_OPEN_APP_SECRET || "";
  if (openAppId && openSecret) {
    return new WechatLogin({ mode: "open", appId: openAppId, appSecret: openSecret });
  }
  return new WechatLogin({
    mode: "mp",
    appId: env.WECHAT_MP_APP_ID || "",
    appSecret: env.WECHAT_MP_APP_SECRET || "",
  });
}
