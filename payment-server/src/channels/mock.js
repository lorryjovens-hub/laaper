// 假通道：给测试和本地开发用。
//
// 为什么值得单独写一个：真通道要联网、要密钥、要真钱。
// 有了这个，整条业务链路（下单 → 支付 → 回调 → 发权益 → 退款）
// 可以在完全离线的环境里跑完，而且可以在需要的地方故意"出错"。
//
// 它不是"简化版支付宝"，它是"可控的支付宝" —— 能力在于能指定
// 下一次调用返回什么，包括失败和超时。

import { PaymentChannel, normalizeAmountText } from "./base.js";

export class MockChannel extends PaymentChannel {
  constructor(options = {}) {
    super();
    this.opts = {
      /** 下一次 createOrder 是否抛错 */
      failCreate: false,
      /** 下一次 queryOrder 是否抛错 */
      failQuery: false,
      /** queryOrder 返回什么状态 */
      queryStatus: "CREATED",
      /** 记录所有调用，测试断言用 */
      calls: [],
      ...options,
    };
    this.orders = new Map();
  }

  get name() {
    return "mock";
  }

  get ready() {
    return true;
  }

  async createOrder({ outTradeNo, subject, amount, notifyUrl }) {
    this.opts.calls.push({ method: "createOrder", outTradeNo, subject, amount, notifyUrl });
    if (this.opts.failCreate) throw new Error("mock: createOrder 故意失败");

    this.orders.set(outTradeNo, {
      amount: normalizeAmountText(amount),
      status: "CREATED",
      paid: false,
    });
    // 假 orderStr：真客户端不会认，但足够验证「服务端给了东西」这条链路
    return { orderStr: `MOCK_ORDER_STR_${outTradeNo}` };
  }

  async queryOrder(outTradeNo) {
    this.opts.calls.push({ method: "queryOrder", outTradeNo });
    if (this.opts.failQuery) throw new Error("mock: queryOrder 故意失败");

    const rec = this.orders.get(outTradeNo);
    if (!rec) return { status: "UNKNOWN", paid: false };

    const paid = this.opts.queryStatus === "PAID";
    if (paid) rec.status = "PAID";
    return {
      status: paid ? "PAID" : this.opts.queryStatus,
      paid,
      amount: rec.amount,
      tradeNo: `MOCK_TRADE_${outTradeNo}`,
      buyerId: "mock-buyer",
    };
  }

  async refund({ outTradeNo, amount, requestNo }) {
    this.opts.calls.push({ method: "refund", outTradeNo, amount, requestNo });
    return { success: true, tradeNo: `MOCK_REFUND_${requestNo}` };
  }

  async refundQuery({ outTradeNo, requestNo }) {
    this.opts.calls.push({ method: "refundQuery", outTradeNo, requestNo });
    return { status: "REFUND_SUCCESS" };
  }

  async close(outTradeNo) {
    this.opts.calls.push({ method: "close", outTradeNo });
    const rec = this.orders.get(outTradeNo);
    if (rec) rec.status = "CLOSED";
    return { success: true };
  }

  /**
   * 假验签：只认 `__mock_sign` 字段等于 "ok"。
   *
   * 故意做得这么直白 —— 如果有人把 MockChannel 配到生产，
   * 任何人都能伪造回调。所以工厂里对 mock 有额外限制（见 index.js）。
   */
  verifyNotify(raw) {
    if (raw.__mock_sign !== "ok") {
      return { ok: false, reason: "mock: 缺少有效签名" };
    }
    const paid = raw.trade_status === "TRADE_SUCCESS" || raw.trade_status === "TRADE_FINISHED";
    return {
      ok: true,
      outTradeNo: raw.out_trade_no,
      tradeNo: raw.trade_no || `MOCK_TRADE_${raw.out_trade_no}`,
      amount: raw.total_amount,
      status: raw.trade_status,
      isPaid: paid && !raw.out_biz_no && !raw.gmt_refund,
      raw,
    };
  }

  /** 测试辅助：直接把某笔订单标成已付 */
  markPaid(outTradeNo) {
    const rec = this.orders.get(outTradeNo);
    if (rec) {
      rec.status = "PAID";
      rec.paid = true;
    }
  }
}
