// 交易管理：查询 / 退款 / 退款查询 / 关闭。
//
// 这四件事必须都在，缺一个就不算完整收单能力：
//   查询 —— 没收到异步通知时的唯一兜底
//   退款 —— 用户要退钱
//   退款查询 —— 退款超时后确认到底成没成
//   关闭 —— 未付款的悬单要能主动清掉

import express from "express";
import { amountEquals, normalizeAmountText, toCents, fromCents } from "../alipay.js";

// 交易状态映射以前在这里做。现在下放到通道层了：
// 通道自己知道「TRADE_SUCCESS」是什么，路由只知道「PAID」。
// 这是通道抽象的真正好处 —— 换一个通道时，路由一行不用改。

export function createTradeRouter(deps) {
  const { cfg, channel, channels, store, logger, entitlement } = deps;
  const pool = channels || null;
  const router = express.Router();

  /**
   * 按订单找通道。
   *
   * **这是双通道能成立的关键**：绝不用「当前默认通道」处理历史订单。
   * 今天的默认可能是微信，但上周用支付宝付的订单退款必须走支付宝——
   * 两个通道的商户号、密钥、协议全不一样，串了必然失败。
   */
  function channelFor(order) {
    if (pool) return pool.forOrder(order);
    return channel;
  }

  /**
   * 调通道并统一处理错误。
   *
   * 旧版这里是 `sdk.exec(method, {bizContent})`，把支付宝的响应形状
   * （`{code, msg, sub_code}`）泄到了路由层。现在路由不关心通道内部
   * 怎么拼请求、怎么解响应 —— 只关心「查到什么状态」。
   */
  async function callChannel(fn, label, ch) {
    try {
      return await fn();
    } catch (e) {
      logger.warn({ err: e?.message, label, channel: ch?.name || channel.name }, `${label} 失败`);
      throw e;
    }
  }

  /**
   * POST /api/pay/query { outTradeNo }
   * 主动查单 —— 没配 notify_url 时，这就是唯一可信的支付结果来源。
   */
  router.post("/api/pay/query", async (req, res) => {
    const outTradeNo = String(req.body?.outTradeNo || "").trim();
    if (!outTradeNo) return res.status(400).json({ error: "missing_out_trade_no" });

    const order = store.findByOutTradeNo(outTradeNo);
    if (!order) return res.status(404).json({ error: "order_not_found" });

    const ch = channelFor(order);
    let r;
    try {
      r = await callChannel(() => ch.queryOrder(outTradeNo), "查单", ch);
    } catch (e) {
      // 查询失败不等于没付 —— 明确告诉调用方「未知」，别让它当失败处理。
      // 这条很重要：客户端如果把它当「支付失败」展示，用户可能重复付款。
      return res.status(502).json({
        error: "query_failed",
        message: e?.message,
        localStatus: order.status,
        hint: "查询失败不等于未付款。若已在通道完成付款，请勿重复支付。",
      });
    }

    const mapped = r.status;
    let synced = false;

    // 只把「已支付」同步进本地；关闭/待付不动本地状态（可能有并发通知）
    if (mapped === "PAID" && order.status !== "PAID") {
      if (!amountEquals(order.amount, r.amount)) {
        logger.error(
          { outTradeNo, local: order.amount, remote: r.amount },
          "查单金额与本地不一致，拒绝同步"
        );
        return res.status(409).json({
          error: "amount_mismatch",
          message: "支付宝金额与本地订单不一致，已拒绝自动同步，请人工核对",
          local: order.amount,
          remote: r.amount,
        });
      }
      store.markPaidIdempotently({
        outTradeNo,
        tradeNo: r.tradeNo,
        buyerId: r.buyerId,
        rawNotify: JSON.stringify({ source: "trade.query", trade_status: r.status }),
      });
      synced = true;
      logger.info({ outTradeNo, tradeNo: r.tradeNo }, "通过主动查单确认支付成功");
      // 查单确认的支付同样要发权益 —— 没配 notify_url 时这就是主路径
      if (entitlement) {
        entitlement.applyForOrder(store.findByOutTradeNo(outTradeNo)).catch((e) => {
          logger.error({ outTradeNo, err: e?.message }, "查单后发权益异常（已排后台重试）");
        });
      }
    }

    return res.json({
      outTradeNo,
      localStatus: store.findByOutTradeNo(outTradeNo)?.status,
      remoteStatus: r.status,
      mapped,
      synced,
      tradeNo: r.tradeNo,
      totalAmount: r.amount,
      sendPayDate: r.send_pay_date,
    });
  });

  /**
   * POST /api/pay/refund { outTradeNo, amount, reason? }
   * 每次新退款都要新的 out_request_no；累计退款不能超过实付金额。
   */
  router.post("/api/pay/refund", async (req, res) => {
    const outTradeNo = String(req.body?.outTradeNo || "").trim();
    const amount = normalizeAmountText(req.body?.amount);
    const reason = String(req.body?.reason || "用户申请退款").slice(0, 200);

    if (!outTradeNo) return res.status(400).json({ error: "missing_out_trade_no" });
    if (amount === null) return res.status(400).json({ error: "invalid_amount" });

    const order = store.findByOutTradeNo(outTradeNo);
    if (!order) return res.status(404).json({ error: "order_not_found" });
    if (order.status !== "PAID") {
      return res.status(409).json({ error: "order_not_paid", status: order.status });
    }

    // 上限校验：已退 + 本次 <= 实付
    const already = store.refundedCents(outTradeNo);
    const want = toCents(amount);
    const paid = toCents(order.amount);
    if (already + want > paid) {
      return res.status(409).json({
        error: "refund_exceeds_paid",
        paid: order.amount,
        refunded: (already / 100).toFixed(2),
        requested: amount,
      });
    }

    const outRequestNo = `RF${Date.now()}${Math.floor(Math.random() * 1000)
      .toString()
      .padStart(3, "0")}`;
    store.createRefund({ outRequestNo, outTradeNo, refundAmount: amount });

    const ch = channelFor(order);
    let r;
    try {
      r = await callChannel(
        () => ch.refund({ outTradeNo, amount, requestNo: outRequestNo }),
        "退款",
        ch
      );
    } catch (e) {
      // 网络异常时退款可能已经受理 —— 保持 PENDING，让退款查询来定论
      logger.warn({ outTradeNo, outRequestNo, err: e?.message }, "退款调用异常，保持 PENDING");
      return res.status(502).json({
        error: "refund_call_failed",
        outRequestNo,
        message: "退款请求结果未知，请稍后用退款查询确认，不要重复发起",
        detail: e?.message,
      });
    }

    store.markRefundSuccess({ outRequestNo, tradeNo: r.tradeNo });
    logger.info({ outTradeNo, outRequestNo, amount }, "退款成功");

    // 退款后撑销权益。失败不阻塞退款（钱已经退了是事实）。
    if (entitlement) {
      const fresh = store.findByOutTradeNo(outTradeNo);
      const refundedAll = store.refundedCents(outTradeNo) >= toCents(fresh.total_amount);
      if (refundedAll) {
        entitlement.revokeForOrder(fresh, "refunded").catch((e) => {
          logger.error({ outTradeNo, err: e?.message }, "退款后撑销权益异常");
        });
      }
    }

    return res.json({
      outRequestNo,
      outTradeNo,
      amount,
      refundFee: r.refund_fee,
      tradeNo: r.tradeNo,
    });
  });

  /**
   * POST /api/pay/refund/query { outTradeNo, outRequestNo }
   * 文档建议：退款查询与退款请求至少间隔 10 秒。
   */
  router.post("/api/pay/refund/query", async (req, res) => {
    const outTradeNo = String(req.body?.outTradeNo || "").trim();
    const outRequestNo = String(req.body?.outRequestNo || "").trim();
    if (!outTradeNo || !outRequestNo) {
      return res.status(400).json({ error: "missing_params" });
    }

    const order = store.findByOutTradeNo(outTradeNo);
    // 退款查询也按订单通道走。订单找不到时退回默认——退款查询本身不带金额，
    // 用错通道只会查不到，不会造成资损，所以这里不必强硬报错。
    const ch = order ? channelFor(order) : channel;

    let r;
    try {
      r = await callChannel(
        () => ch.refundQuery({ outTradeNo, requestNo: outRequestNo }),
        "退款查询",
        ch
      );
    } catch (e) {
      return res.status(502).json({ error: "refund_query_failed", message: e?.message });
    }

    const refundOk = r.status === "REFUND_SUCCESS";
    if (refundOk) store.markRefundSuccess({ outRequestNo, tradeNo: r.tradeNo });

    return res.json({
      outRequestNo,
      refundStatus: r.status,
      success: refundOk,
      refundAmount: r.amount,
      local: store.findRefund(outRequestNo),
    });
  });

  /** POST /api/pay/close { outTradeNo } —— 只关未付款的单 */
  router.post("/api/pay/close", async (req, res) => {
    const outTradeNo = String(req.body?.outTradeNo || "").trim();
    if (!outTradeNo) return res.status(400).json({ error: "missing_out_trade_no" });

    const order = store.findByOutTradeNo(outTradeNo);
    if (!order) return res.status(404).json({ error: "order_not_found" });
    if (order.status !== "CREATED") {
      return res.status(409).json({ error: "order_not_closable", status: order.status });
    }

    const ch = channelFor(order);
    try {
      await callChannel(() => ch.close(outTradeNo), "关单", ch);
    } catch (e) {
      return res.status(502).json({ error: "close_failed", message: e?.message });
    }
    store.close({ outTradeNo });
    return res.json({ outTradeNo, status: "CLOSED" });
  });

  /** GET /api/pay/order/:outTradeNo —— 本地订单详情（不调通道） */
  router.get("/api/pay/order/:outTradeNo", (req, res) => {
    const order = store.findByOutTradeNo(req.params.outTradeNo);
    if (!order) return res.status(404).json({ error: "order_not_found" });
    return res.json({
      ...order,
      refunds: store.listRefunds(order.out_trade_no),
    });
  });

  /**
   * GET /api/pay/app-stats —— 本应用的对账汇总。
   *
   * 多应用共用一套账本时，每个应用只看得到自己的单量与金额。
   * 隔离靠 SQL 的 app_id 条件，不靠调用方自觉传对参数。
   */
  router.get("/api/pay/app-stats", (req, res) => {
    const summary = store.summarizeByApp(cfg.appName);
    return res.json({
      app: cfg.appName,
      channel: pool ? pool.defaultName : channel.name,
      channels: pool ? pool.names : [channel.name],
      ...summary,
      // 同时给一份元形态，避免调用方自己除 100 算错
      paidYuan: fromCents(summary.paidCents),
      refundedYuan: fromCents(summary.refundedCents),
      netYuan: fromCents(summary.netCents),
    });
  });

  /** GET /api/pay/orders?status=&limit= —— 本应用的订单列表（用于对账） */
  router.get("/api/pay/orders", (req, res) => {
    const limit = Math.min(Number(req.query.limit) || 100, 500);
    const status = req.query.status ? String(req.query.status) : null;
    const rows = store.listByApp(cfg.appName, { limit, status });
    return res.json({
      app: cfg.appName,
      count: rows.length,
      orders: rows.map((o) => ({
        outTradeNo: o.out_trade_no,
        productId: o.product_id,
        subject: o.subject,
        amount: o.total_amount,
        status: o.status,
        channel: o.channel,
        createdAt: o.created_at,
        paidAt: o.paid_at,
        refundedAmount: o.refunded_amount,
      })),
    });
  });

  return router;
}
