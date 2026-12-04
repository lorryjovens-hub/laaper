// 微信支付通道（APIv3）。
//
// ## 为什么自己实现而不是用 SDK
//
// 微信官方只提供 Java / PHP / Go 的服务端 SDK，**没有 Node.js 版本**，
// 而且官方文档明确写着「服务端 SDK 已停止更新维护」。
// 社区有 wechatpay-axios-plugin 等包，但那是第三方在维护——
// 支付这种一旦出错就是钱的问题，不适合把关键路径押在没人担保的依赖上。
//
// v3 的密码学部分其实不复杂，三件事：
//   1. 请求签名：五行拼串 + RSA-SHA256
//   2. 回调验签：三行拼串 + 平台证书公钥验
//   3. 回调解密：AES-256-GCM
// 自己实现约 200 行，全可控，出错也好查。
//
// ## 三个最容易踩的坑（都写进代码里了）
//
//   1. 签名串的换行：五行末尾**都**要有 \n，包括最后一行和空 body
//   2. URL 必须带 query string：/v3/pay/transactions/app 是路径，?x=1 也算进签名
//   3. 回调解密的 key 是 **APIv3 密钥**，不是 API 证书私钥——这两个经常被搞混

import {
  createSign,
  createVerify,
  createDecipheriv,
  randomBytes,
  createPrivateKey,
  createPublicKey,
} from "node:crypto";
import { PaymentChannel, normalizeAmountText, toCents, fromCents, newOutTradeNo } from "./base.js";

const API_BASE = "https://api.mch.weixin.qq.com";

// 业务状态 → 我们账本的状态
function mapTradeState(state) {
  switch (state) {
    case "SUCCESS":
      return { status: "PAID", paid: true };
    case "REFUND":
      return { status: "REFUNDED", paid: true };
    case "NOTPAY":
    case "USERPAYING":
      return { status: "CREATED", paid: false };
    case "CLOSED":
    case "REVOKED":
    case "PAYERROR":
      return { status: "CLOSED", paid: false };
    default:
      return { status: "UNKNOWN", paid: false };
  }
}

function nonce() {
  return randomBytes(16).toString("hex").toUpperCase();
}

export class WechatChannel extends PaymentChannel {
  /**
   * @param {object} opts
   * @param {string} opts.mchId        商户号
   * @param {string} opts.appId        绑定了这个商户号的 APPID（Laaper 自己的）
   * @param {string} opts.serialNo     商户 API 证书序列号
   * @param {string} opts.privateKey   商户 API 证书私钥（PKCS8，可带可带 PEM 头）
   * @param {string} opts.apiV3Key     APIv3 密钥（32 字节），用于解密回调
   * @param {string} [opts.platformCert] 微信平台证书（PEM），用于验回调签名
   * @param {string} [opts.notifyUrl]  默认回调地址
   * @param {Function} [opts.fetchImpl] 注入 fetch（测试用）
   */
  constructor(opts = {}) {
    super();
    this.mchId = opts.mchId || "";
    this.appId = opts.appId || "";
    this.serialNo = opts.serialNo || "";
    this.privateKeyPem = opts.privateKey || "";
    this.apiV3Key = opts.apiV3Key || "";
    this.platformCertPem = opts.platformCert || "";
    this.notifyUrl = opts.notifyUrl || "";
    this.fetchImpl = opts.fetchImpl || globalThis.fetch;
  }

  get name() {
    return "wechat";
  }

  get ready() {
    // 平台证书也必须在：没有它验不了回调签名，等于别人可以伪造"已付款"。
    // 宁可显示未就绪，也不要让一个验不了签的通道跑起来。
    return Boolean(
      this.mchId &&
        this.appId &&
        this.serialNo &&
        this.privateKeyPem &&
        this.apiV3Key &&
        this.platformCertPem,
    );
  }

  /** 缺平台证书时能否只做下单（回调靠主动查单兜底）。 */
  get canCreateOrder() {
    return Boolean(this.mchId && this.appId && this.serialNo && this.privateKeyPem);
  }

  // ── 密码学三件 ────────────────────────────────────────

  _privateKey() {
    const raw = this.privateKeyPem.trim();
    const pem = raw.includes("BEGIN") ? raw : `-----BEGIN PRIVATE KEY-----\n${raw}\n-----END PRIVATE KEY-----`;
    return createPrivateKey(pem);
  }

  _platformKey() {
    if (!this.platformCertPem) return null;
    try {
      // 平台"证书"实为 X.509 证书，从中取公钥
      return createPublicKey(this.platformCertPem);
    } catch {
      return null;
    }
  }

  /**
   * 请求签名。
   *
   * 签名串五行，每行末尾都要 \n（含最后一行）。body 为空时第五行就是空串 + \n。
   * 这条规则错了，微信会回 401 但不说哪里错——所以单独抽出来好测。
   */
  _signRequest(method, urlPath, body) {
    const ts = Math.floor(Date.now() / 1000).toString();
    const nonceStr = nonce();
    const message = `${method}\n${urlPath}\n${ts}\n${nonceStr}\n${body || ""}\n`;
    const signer = createSign("RSA-SHA256");
    signer.update(message, "utf8");
    const signature = signer.sign(this._privateKey(), "base64");
    const authorization =
      `WECHATPAY2-SHA256-RSA2048 mchid="${this.mchId}",` +
      `nonce_str="${nonceStr}",signature="${signature}",` +
      `timestamp="${ts}",serial_no="${this.serialNo}"`;
    return { authorization, ts, nonceStr, signature, message };
  }

  /**
   * 回调验签。
   *
   * 签名串三行：时间戳 \n 随机串 \n 报文体 \n
   * 注意报文体是**原始字符串**，不能先 JSON.parse 再 stringify——
   * 键顺序一变签名必然不对，这是最常见的验签失败原因。
   */
  _verifyNotifySignature({ timestamp, nonceStr, body, signature, serial }) {
    const key = this._platformKey();
    if (!key) return { ok: false, reason: "未配置微信平台证书，无法验签" };
    if (!timestamp || !nonceStr || !signature) {
      return { ok: false, reason: "缺少验签头" };
    }
    // 时间戳容忍 5 分钟，防重放
    const now = Math.floor(Date.now() / 1000);
    if (Math.abs(now - Number(timestamp)) > 300) {
      return { ok: false, reason: "通知时间戳超出容忍范围" };
    }
    const message = `${timestamp}\n${nonceStr}\n${body}\n`;
    try {
      const verifier = createVerify("RSA-SHA256");
      verifier.update(message, "utf8");
      const ok = verifier.verify(key, signature, "base64");
      return ok ? { ok: true } : { ok: false, reason: "签名不匹配" };
    } catch (e) {
      return { ok: false, reason: `验签异常: ${e.message}` };
    }
  }

  /**
   * 解密回调里的 resource。
   *
   * key 是 **APIv3 密钥**（商户平台自己设的 32 位串），不是 API 证书私钥。
   * 这两个东西放在同一个后台页面附近，非常容易拿错。
   */
  _decryptResource(resource) {
    if (!this.apiV3Key) throw new Error("缺少 APIv3 密钥，无法解密回调");
    const { ciphertext, nonce: iv, associated_data: aad } = resource || {};
    if (!ciphertext || !iv) throw new Error("回调 resource 字段不完整");
    const key = Buffer.from(this.apiV3Key, "utf8");
    if (key.length !== 32) throw new Error("APIv3 密钥必须是 32 字节");
    const buf = Buffer.from(ciphertext, "base64");
    // 微信的密文尾部 16 字节是 GCM auth tag
    const data = buf.subarray(0, buf.length - 16);
    const tag = buf.subarray(buf.length - 16);
    const decipher = createDecipheriv("aes-256-gcm", key, Buffer.from(iv, "utf8"));
    decipher.setAuthTag(tag);
    if (aad) decipher.setAAD(Buffer.from(aad, "utf8"));
    const plain = Buffer.concat([decipher.update(data), decipher.final()]);
    return JSON.parse(plain.toString("utf8"));
  }

  // ── HTTP ─────────────────────────────────────────────

  async _request(method, urlPath, bodyObj) {
    const body = bodyObj ? JSON.stringify(bodyObj) : "";
    const { authorization } = this._signRequest(method, urlPath, body);
    const res = await this.fetchImpl(API_BASE + urlPath, {
      method,
      headers: {
        Authorization: authorization,
        Accept: "application/json",
        "Content-Type": "application/json",
        "User-Agent": "laaper-payment/1.0",
      },
      ...(body ? { body } : {}),
    });
    const text = await res.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }
    return { status: res.status, ok: res.ok, json, text };
  }

  // ── 接口实现 ──────────────────────────────────────────

  /**
   * 下单（APP 支付）。
   *
   * 返回的 orderStr 不是签名字符串，而是**客户端调起参数 JSON**——
   * 微信的 Android SDK 需要一串键值对，跟支付宝那种一整条串不一样。
   */
  async createOrder(input) {
    const amount = normalizeAmountText(input.amount);
    if (amount === null) throw new Error(`非法金额: ${input.amount}`);
    const notifyUrl = input.notifyUrl || this.notifyUrl;
    if (!notifyUrl) throw new Error("微信支付下单必须提供 notify_url");

    const payload = {
      appid: this.appId,
      mchid: this.mchId,
      description: String(input.subject || "商品").slice(0, 127),
      out_trade_no: input.outTradeNo,
      notify_url: notifyUrl,
      amount: { total: toCents(amount), currency: "CNY" },
    };

    const r = await this._request("POST", "/v3/pay/transactions/app", payload);
    if (!r.ok || !r.json?.prepay_id) {
      const msg = r.json?.message || r.text?.slice(0, 200) || `HTTP ${r.status}`;
      throw new Error(`微信下单失败: ${msg}`);
    }

    const prepayId = r.json.prepay_id;
    const ts = Math.floor(Date.now() / 1000).toString();
    const nonceStr = nonce();
    // 客户端调起签名：appid\n时间戳\n随机串\nprepayid\n
    const message = `${this.appId}\n${ts}\n${nonceStr}\n${prepayId}\n`;
    const signer = createSign("RSA-SHA256");
    signer.update(message, "utf8");
    const sign = signer.sign(this._privateKey(), "base64");

    const orderStr = JSON.stringify({
      appid: this.appId,
      partnerid: this.mchId,
      prepayid: prepayId,
      package: "Sign=WXPay",
      noncestr: nonceStr,
      timestamp: ts,
      sign,
    });

    return { orderStr, prepayId };
  }

  async queryOrder(outTradeNo) {
    const urlPath =
      `/v3/pay/transactions/out-trade-no/${encodeURIComponent(outTradeNo)}` +
      `?mchid=${encodeURIComponent(this.mchId)}`;
    const r = await this._request("GET", urlPath, null);

    if (r.status === 404 || r.json?.code === "ORDER_NOT_EXIST") {
      return { status: "CREATED", paid: false };
    }
    if (!r.ok) {
      throw new Error(`微信查单失败: ${r.json?.message || `HTTP ${r.status}`}`);
    }

    const mapped = mapTradeState(r.json?.trade_state);
    return {
      ...mapped,
      amount: r.json?.amount?.total != null ? fromCents(r.json.amount.total) : undefined,
      tradeNo: r.json?.transaction_id,
      buyerId: r.json?.payer?.openid,
    };
  }

  async refund({ outTradeNo, amount, requestNo }) {
    const amt = normalizeAmountText(amount);
    if (amt === null) throw new Error(`非法退款金额: ${amount}`);
    const payload = {
      out_trade_no: outTradeNo,
      out_refund_no: requestNo || newOutTradeNo({ prefix: "RF" }),
      amount: { refund: toCents(amt), total: undefined, currency: "CNY" },
    };
    // total 必须等于原单金额，微信要求传；这里让调用方通过 queryOrder 补
    const q = await this.queryOrder(outTradeNo).catch(() => null);
    if (q?.amount) payload.amount.total = toCents(q.amount);
    if (!payload.amount.total) {
      throw new Error("退款需要原单金额，但查单没拿到——请先确认订单存在");
    }

    const r = await this._request("POST", "/v3/refund/domestic/refunds", payload);
    if (!r.ok) {
      throw new Error(`微信退款失败: ${r.json?.message || `HTTP ${r.status}`}`);
    }
    return { success: r.json?.status === "SUCCESS" || r.json?.status === "PROCESSING", tradeNo: r.json?.refund_id };
  }

  async refundQuery({ outTradeNo, requestNo }) {
    const urlPath = `/v3/refund/domestic/refunds/${encodeURIComponent(requestNo)}`;
    const r = await this._request("GET", urlPath, null);
    if (!r.ok) return { status: "UNKNOWN" };
    return {
      status: r.json?.status || "UNKNOWN",
      amount: r.json?.amount?.refund != null ? fromCents(r.json.amount.refund) : undefined,
    };
  }

  async close(outTradeNo) {
    const r = await this._request(
      "POST",
      `/v3/pay/transactions/out-trade-no/${encodeURIComponent(outTradeNo)}/close`,
      { mchid: this.mchId },
    );
    return { success: r.status === 204 || r.ok };
  }

  /**
   * 验签 + 解析异步通知。
   *
   * 微信推的是 JSON（不是表单），外层有 resource 密文，业务字段在密文里。
   * 所以「验签」验的是外层原始 body，「解析」要再解密 resource。
   */
  verifyNotify(raw) {
    // raw 可能是 { headers, body }（HTTP 场景）或已解析的回调对象（测试场景）
    const headers = raw?.headers || {};
    const rawBody = raw?.rawBody ?? (typeof raw?.body === "string" ? raw.body : null);

    // 测试/内部场景：直接给了解密后的字段
    if (raw?.out_trade_no && raw?.trade_state) {
      return this._parseDecrypted(raw, { skipSignatureCheck: true });
    }

    if (!rawBody) return { ok: false, reason: "缺少原始报文体，无法验签" };

    const sig = this._verifyNotifySignature({
      timestamp: headers["wechatpay-timestamp"] || headers["Wechatpay-Timestamp"],
      nonceStr: headers["wechatpay-nonce"] || headers["Wechatpay-Nonce"],
      body: rawBody,
      signature: headers["wechatpay-signature"] || headers["Wechatpay-Signature"],
      serial: headers["wechatpay-serial"] || headers["Wechatpay-Serial"],
    });
    if (!sig.ok) return { ok: false, reason: sig.reason };

    let outer;
    try {
      outer = JSON.parse(rawBody);
    } catch {
      return { ok: false, reason: "报文体不是合法 JSON" };
    }

    if (!outer?.resource) return { ok: false, reason: "回调缺 resource" };

    let decrypted;
    try {
      decrypted = this._decryptResource(outer.resource);
    } catch (e) {
      return { ok: false, reason: `解密失败: ${e.message}` };
    }

    return this._parseDecrypted(decrypted);
  }

  _parseDecrypted(d, { skipSignatureCheck = false } = {}) {
    const outTradeNo = d.out_trade_no;
    if (!outTradeNo) return { ok: false, reason: "缺少 out_trade_no" };

    const amountFen = d.amount?.payer_total ?? d.amount?.total;
    const mapped = mapTradeState(d.trade_state);

    return {
      ok: true,
      outTradeNo,
      tradeNo: d.transaction_id,
      amount: amountFen != null ? fromCents(amountFen) : undefined,
      // status 用映射后的账本状态，不是微信的原始字符串。
      // 返回原始值会让上层拿到 “SUCCESS” 这种没归一化的词，
      // 每个调用方都得再写一遍 switch —— 那就是把归一化漏到各处。
      status: mapped.status,
      // 保留原始值：排障时要能看到微信到底说了什么
      rawStatus: d.trade_state,
      // isPaid 的语义是「这是不是一笔付款成功事件」。
      // REFUND 虽然也是钱动过，但它不是新的付款，不能拿来开通权益。
      isPaid: mapped.paid && d.trade_state === "SUCCESS",
      buyerId: d.payer?.openid,
      _skipSignatureCheck: skipSignatureCheck,
    };
  }
}

/** 从环境变量构造。缺配置时返回 ready=false 的实例（不抛，路由层据此降级）。 */
export function wechatFromEnv(env = process.env) {
  return new WechatChannel({
    mchId: env.WECHATPAY_MCH_ID || "",
    appId: env.WECHATPAY_APP_ID || "",
    serialNo: env.WECHATPAY_SERIAL_NO || "",
    privateKey: env.WECHATPAY_PRIVATE_KEY || "",
    apiV3Key: env.WECHATPAY_APIV3_KEY || "",
    platformCert: env.WECHATPAY_PLATFORM_CERT || "",
    notifyUrl: env.WECHATPAY_NOTIFY_URL || "",
  });
}
