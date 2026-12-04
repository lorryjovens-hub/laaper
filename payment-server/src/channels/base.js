// 支付通道的接口契约 + 所有通道共用的工具。
//
// ## 为什么要这一层
//
// 今天 Laaper 用支付宝。但：
//   - kemo 已经在用另一套
//   - 微信商户号也在手上（产品权限待开通）
//   - 将来可能还有 USDC、银行卡
//
// 如果每个应用都把支付宝写死，换通道 = 改遍所有应用。
// 所以把「通道」抽成一个接口，应用只认接口，不认支付宝。
//
// ## 一个通道实现得对不对，只看三条
//
//   1. 回调必须验签 —— 不信任何没验签的通知
//   2. 金额必须定点 —— 全程不碰浮点，用整数分或字符串
//   3. 必须幂等     —— 同一个 out_trade_no 处理一万次结果一样
//
// 这三条是防资损的底线，缺一条就不配上生产。

import { randomBytes } from "node:crypto";

// ── 金额工具（所有通道共用）─────────────────────────────

/**
 * 把任意金额写法规范成「元，两位小数」文本，失败返回 null。
 *
 * 为什么不用 parseFloat 比较：0.1 + 0.2 !== 0.3 这种坑在钱上是事故。
 * 这里用 BigInt 处理整数部分，小数部分补零到两位，全程不碰浮点。
 */
export function normalizeAmountText(value) {
  if (value == null) return null;
  const text = String(value).trim();
  const m = text.match(/^(\d+)(?:\.(\d{1,2}))?$/);
  if (!m) return null;
  return `${BigInt(m[1]).toString()}.${(m[2] || "").padEnd(2, "0")}`;
}

/** 金额相等判断（都用规范化后的文本比）。 */
export function amountEquals(a, b) {
  const x = normalizeAmountText(a);
  const y = normalizeAmountText(b);
  return x !== null && y !== null && x === y;
}

/** 元 → 分（整数），用于累加退款额。 */
export function toCents(amountText) {
  const t = normalizeAmountText(amountText);
  if (t === null) throw new Error(`非法金额: ${amountText}`);
  const [yuan, fen] = t.split(".");
  return Number(BigInt(yuan) * 100n + BigInt(fen));
}

/** 分 → 元文本。 */
export function fromCents(cents) {
  const n = BigInt(Math.trunc(cents));
  const yuan = n / 100n;
  const fen = (n % 100n).toString().padStart(2, "0");
  return `${yuan}.${fen}`;
}

// ── 单号工具 ────────────────────────────────────────────

/**
 * 生成商户订单号。
 *
 * 格式：`<前缀><yyyyMMddHHmmss><8位随机十六进制>`
 *
 * 前缀区分应用（LAAP / KEMO / …）。用时间打头是为了运维时一眼看出是哪天
 * 的单；随机后缀防并发撞号。**跨通道唯一** —— 换通道也不该重复。
 */
export function newOutTradeNo({ prefix = "LAAP", now = new Date() } = {}) {
  const p = (n) => String(n).padStart(2, "0");
  const ts =
    `${now.getFullYear()}${p(now.getMonth() + 1)}${p(now.getDate())}` +
    `${p(now.getHours())}${p(now.getMinutes())}${p(now.getSeconds())}`;
  return `${prefix}${ts}${randomBytes(4).toString("hex").toUpperCase()}`;
}

// ── 接口契约 ────────────────────────────────────────────
//
// 这不是 TypeScript，所以契约写在文档里 + 由 channels/index.js 做运行时校验。
// 每个通道实现必须提供下面这些方法。

/**
 * @typedef {Object} CreateOrderInput
 * @property {string}  outTradeNo   商户订单号（调用方生成，全局唯一）
 * @property {string}  subject      商品标题（用户会在收银台看到）
 * @property {string}  amount       金额，两位小数文本
 * @property {string}  [userId]     下单用户（仅本地记账用，不发给通道）
 * @property {string}  [notifyUrl]  异步通知地址
 * @property {string}  [returnUrl]  同步回跳（网页通道用）
 *
 * @typedef {Object} CreateOrderOutput
 * @property {string} orderStr      交给客户端 SDK 的签名字符串
 *
 * @typedef {Object} QueryResult
 * @property {"CREATED"|"PAID"|"CLOSED"|"REFUNDED"|"UNKNOWN"} status
 * @property {boolean} paid         通道确认收到钱（唯一可信的付款判断）
 * @property {string}  [amount]     通道记录的金额
 * @property {string}  [tradeNo]    通道交易号
 * @property {string}  [buyerId]    付款方标识
 *
 * @typedef {Object} NotifyResult
 * @property {boolean} ok           验签通过且字段合法
 * @property {string}  [reason]     失败原因（写日志用，不回给通道）
 * @property {string}  [outTradeNo]
 * @property {string}  [tradeNo]
 * @property {string}  [amount]
 * @property {string}  [status]     通道原始状态
 * @property {boolean} [isPaid]     是否「付款成功」事件（已排除退款/关单）
 */

/**
 * 通道基类。子类必须覆盖所有方法，否则 CHANNEL_INCOMPLETE。
 */
export class PaymentChannel {
  /** 通道标识，写进账本的 channel 字段。 */
  get name() {
    throw new Error("CHANNEL_INCOMPLETE: name");
  }

  /** 这个通道是否已配置好（缺密钥时 false，路由层据此降级）。 */
  get ready() {
    throw new Error("CHANNEL_INCOMPLETE: ready");
  }

  /** @param {CreateOrderInput} input @returns {Promise<CreateOrderOutput>} */
  async createOrder(input) {
    throw new Error("CHANNEL_INCOMPLETE: createOrder");
  }

  /** @param {string} outTradeNo @returns {Promise<QueryResult>} */
  async queryOrder(outTradeNo) {
    throw new Error("CHANNEL_INCOMPLETE: queryOrder");
  }

  /** @returns {Promise<{success: boolean, tradeNo?: string}>} */
  async refund({ outTradeNo, amount, requestNo }) {
    throw new Error("CHANNEL_INCOMPLETE: refund");
  }

  /** @returns {Promise<{status: string, amount?: string}>} */
  async refundQuery({ outTradeNo, requestNo }) {
    throw new Error("CHANNEL_INCOMPLETE: refundQuery");
  }

  /** @returns {Promise<{success: boolean}>} */
  async close(outTradeNo) {
    throw new Error("CHANNEL_INCOMPLETE: close");
  }

  /**
   * 验签 + 解析异步通知。
   * **必须真的验签**，不能只看字段存在。
   * @param {Record<string,string>} raw
   * @returns {NotifyResult}
   */
  verifyNotify(raw) {
    throw new Error("CHANNEL_INCOMPLETE: verifyNotify");
  }
}

/** 运行时校验：通道实现是否完整。缺方法直接报，不等到线上才发现。 */
export function assertChannel(channel) {
  const required = [
    "createOrder",
    "queryOrder",
    "refund",
    "refundQuery",
    "close",
    "verifyNotify",
  ];
  const missing = required.filter((m) => typeof channel[m] !== "function");
  if (missing.length) {
    throw new Error(`通道 ${channel?.constructor?.name} 缺方法: ${missing.join(", ")}`);
  }
  if (!channel.name) throw new Error("通道缺 name 属性");
  return channel;
}
