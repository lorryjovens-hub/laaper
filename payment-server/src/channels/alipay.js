// 支付宝通道实现。
//
// 这个文件里的每条"奇怪写法"都对应 SDK 文档里的硬要求，不是风格选择：
//   1. 导入是命名导出 { AlipaySdk }（4.14.0 的 .d.ts 验证过）
//   2. APP 支付用 sdkExec，绝不用 exec（exec 返回 JSON，不是可调起的签名串）
//   3. 私钥直接用裸 base64，不加 PEM 头尾、不做二次 Base64
//   4. 金额用文本 + BigInt 比较，不碰浮点
//
// 单号/金额工具已经移到 channels/base.js（所有通道共用），这里不再重复实现。

import { AlipaySdk } from "alipay-sdk";
import {
  PaymentChannel,
  amountEquals,
  normalizeAmountText,
} from "./base.js";

/** 支付宝要求的时间戳格式：yyyy-MM-dd HH:mm:ss（不是 ISO）。 */
function formatTimestamp(date = new Date()) {
  const p = (n) => String(n).padStart(2, "0");
  return (
    `${date.getFullYear()}-${p(date.getMonth() + 1)}-${p(date.getDate())} ` +
    `${p(date.getHours())}:${p(date.getMinutes())}:${p(date.getSeconds())}`
  );
}

/**
 * 判断一条通知是不是「付款成功」。
 *
 * ⚠️ 这是整个文件里最容易写错的地方：
 * 退款、关单、分账通知**也会带 TRADE_SUCCESS**。不排除的话，
 * 退一次款会被当成又付了一次 —— 用户白拿一份权益。
 */
function isPaidNotification(params) {
  const status = params.trade_status;
  if (status !== "TRADE_SUCCESS" && status !== "TRADE_FINISHED") return false;

  // 退款/关单/分账的痕迹，有一个就说明这不是"新付款"
  if (params.out_biz_no) return false;      // 退款的商户请求号
  if (params.gmt_refund) return false;      // 退款时间
  if (params.refund_fee && params.refund_fee !== "0.00") return false;
  if (params.refund_status) return false;
  return true;
}

/** 建 SDK 实例。配置变了就重建，不要缓存跨环境实例。 */
export function createSdk(cfg) {
  return new AlipaySdk({
    appId: cfg.appId,
    privateKey: cfg.privateKey,
    alipayPublicKey: cfg.alipayPublicKey,
    gateway: cfg.gateway,
    signType: "RSA2",
  });
}

export class AlipayChannel extends PaymentChannel {
  constructor(cfg, logger) {
    super();
    this.cfg = cfg;
    this.logger = logger;
    this.sdk = cfg.appId && cfg.privateKey && cfg.alipayPublicKey
      ? createSdk(cfg)
      : null;
  }

  get name() {
    return "alipay";
  }

  get ready() {
    return Boolean(this.sdk);
  }

  async createOrder({ outTradeNo, subject, amount, notifyUrl }) {
    if (!this.sdk) throw new Error("支付宝通道未配置");

    const bizContent = {
      out_trade_no: outTradeNo,
      total_amount: normalizeAmountText(amount),
      subject,
      product_code: "QUICK_MSECURITY_PAY",
      timeout_express: "30m", // 未付款 30 分钟自动关单，避免长期挂着的未决订单
    };
    // notify_url 只在有值时传。
    //
    // 传 undefined 会让 SDK 内部的签名函数在 Array.map 上崩掉
    // （"Cannot convert undefined or null to object"）——
    // 报错位置在 node_modules 里，看上去完全不像参数问题。
    if (notifyUrl) bizContent.notify_url = notifyUrl;

    // sdkExec 返回的是可直接交给 PayTask.payV2 的签名字符串。
    // 用 exec 会拿到 JSON，客户端调不起来 —— 这个坑文档里写得很清楚。
    const opts = { bizContent };
    if (notifyUrl) opts.notifyUrl = notifyUrl;

    const orderStr = await this.sdk.sdkExec("alipay.trade.app.pay", opts);

    return { orderStr };
  }

  async queryOrder(outTradeNo) {
    if (!this.sdk) throw new Error("支付宝通道未配置");

    const r = await this.sdk.exec("alipay.trade.query", {
      bizContent: { out_trade_no: outTradeNo },
    });

    // 10000 = 成功；40004 = 交易不存在（还没付款时会走到这里）
    if (r?.code === "40004") {
      return { status: "CREATED", paid: false };
    }
    if (r?.code && r.code !== "10000") {
      const err = new Error(`支付宝返回 ${r.code}: ${r.sub_msg || r.msg || "未知"}`);
      err.code = r.code;
      err.subCode = r.sub_code;
      throw err;
    }

    const status = r.trade_status;
    const paid = status === "TRADE_SUCCESS" || status === "TRADE_FINISHED";
    return {
      status: paid ? "PAID" : status === "TRADE_CLOSED" ? "CLOSED" : "CREATED",
      paid,
      amount: r.total_amount,
      tradeNo: r.trade_no,
      buyerId: r.buyer_user_id,
    };
  }

  async refund({ outTradeNo, amount, requestNo }) {
    if (!this.sdk) throw new Error("支付宝通道未配置");

    const r = await this.sdk.exec("alipay.trade.refund", {
      bizContent: {
        out_trade_no: outTradeNo,
        refund_amount: normalizeAmountText(amount),
        out_request_no: requestNo,
      },
    });

    if (r?.code && r.code !== "10000") {
      const err = new Error(`退款失败 ${r.code}: ${r.sub_msg || r.msg || "未知"}`);
      err.code = r.code;
      throw err;
    }

    // 退款成功的判据是 fund_change=Y 或 code=10000，不是"没报错"
    return { success: r.code === "10000" || r.fund_change === "Y", tradeNo: r.trade_no };
  }

  async refundQuery({ outTradeNo, requestNo }) {
    if (!this.sdk) throw new Error("支付宝通道未配置");

    const r = await this.sdk.exec("alipay.trade.fastpay.refund.query", {
      bizContent: { out_trade_no: outTradeNo, out_request_no: requestNo },
    });

    if (r?.code && r.code !== "10000") {
      const err = new Error(`退款查询失败 ${r.code}: ${r.sub_msg || r.msg || "未知"}`);
      err.code = r.code;
      throw err;
    }
    return { status: r.refund_status || "UNKNOWN", amount: r.refund_amount };
  }

  async close(outTradeNo) {
    if (!this.sdk) throw new Error("支付宝通道未配置");

    const r = await this.sdk.exec("alipay.trade.close", {
      bizContent: { out_trade_no: outTradeNo },
    });
    if (r?.code && r.code !== "10000") {
      const err = new Error(`关单失败 ${r.code}: ${r.sub_msg || r.msg || "未知"}`);
      err.code = r.code;
      throw err;
    }
    return { success: true };
  }

  verifyNotify(raw) {
    if (!this.sdk) return { ok: false, reason: "通道未配置" };

    // 1) 验签 —— 不通过一律拒，不看字段长什么样
    let verified = false;
    try {
      verified = this.sdk.checkNotifySignV2(raw);
    } catch (e) {
      return { ok: false, reason: `验签异常: ${e?.message || e}` };
    }
    if (!verified) return { ok: false, reason: "验签失败" };

    // 2) app_id 必须是我们自己的（防止别的应用的通知打进来）
    if (raw.app_id && this.cfg.appId && raw.app_id !== this.cfg.appId) {
      return { ok: false, reason: `app_id 不匹配: ${raw.app_id}` };
    }

    // 3) 收款方必须是我们
    if (this.cfg.sellerId && raw.seller_id && raw.seller_id !== this.cfg.sellerId) {
      return { ok: false, reason: `seller_id 不匹配: ${raw.seller_id}` };
    }

    return {
      ok: true,
      outTradeNo: raw.out_trade_no,
      tradeNo: raw.trade_no,
      amount: raw.total_amount,
      status: raw.trade_status,
      isPaid: isPaidNotification(raw),
      raw,
    };
  }
}

/**
 * 验签后的二次校验：金额是否与订单一致。
 *
 * 单独抽出来是因为它属于**账本**的职责而不是通道的 —— 换通道也得做，
 * 而且判据一样（用定点文本比，不用浮点）。
 */
export function amountMatchesOrder(orderAmount, notifyAmount) {
  return amountEquals(orderAmount, notifyAmount);
}

export { formatTimestamp };
