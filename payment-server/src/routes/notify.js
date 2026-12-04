// 支付宝异步通知。
//
// 这段是全项目最该小心的地方：它决定「钱到没到账」。
// 顺序不能乱 —— 验签 → 业务字段校验 → 幂等落库 → 才改订单状态。
// 任何一步不通过都返回纯文本 fail（支付宝会按策略重推）。
//
// 两条最容易写错的地方，这里都守住了：
//   1. 通知是 application/x-www-form-urlencoded 表单，不是 JSON
//   2. 退款/关单/分账通知也会带 TRADE_SUCCESS，必须靠 out_biz_no / gmt_refund / refund_fee 排除

import express from "express";
import { amountEquals, normalizeAmountText } from "../alipay.js";

/** 判断这条通知是不是「买家付款成功」。 */
export function isPaidTradeNotification(params) {
  const status = params.trade_status;
  const paid = status === "TRADE_SUCCESS" || status === "TRADE_FINISHED";
  if (!paid) return false;
  // 退款、关单、分账事件也会发通知，但绝不能被当成付款成功
  if (params.out_biz_no) return false;
  if (params.gmt_refund) return false;
  if (params.refund_fee) return false;
  return true;
}

/** 日志脱敏：签名和买家信息不进日志。 */
function sanitize(params) {
  const { sign, ...rest } = params;
  const out = { ...rest, sign: sign ? "(已省略)" : undefined };
  delete out.buyer_logon_id;
  delete out.buyer_id;
  return out;
}

/**
 * 构造通知路由。
 *
 * deps: { cfg, sdk, store, logger }
 */
export function createNotifyRouter(deps) {
  const { cfg, channel, store, logger, entitlement } = deps;
  const router = express.Router();

  // 支付宝发的是表单，不能挂 JSON parser
  router.use(express.urlencoded({ extended: false }));

  router.post("/alipay/notify", (req, res) => {
    const fail = (reason, params) => {
      try {
        logger.warn({ reason, params: sanitize(params || {}) }, "alipay 通知处理失败");
      } catch {
        // 日志失败也不能影响给支付宝回 fail
      }
      return res.status(200).type("text/plain").send("fail");
    };

    const params = { ...(req.body || {}) };

    try {
      // 2) 验签 + 通道级字段校验，全部交给通道自己做。
      //
      // 路由层不该知道“支付宝用 checkNotifySignV2”、“要排除 out_biz_no”
      // 这些细节 —— 那些是通道的知识。路由只需要一个结论：这条通知真的吗？
      const v = channel.verifyNotify(params);
      if (!v.ok) return fail(`通道验签失败: ${v.reason}`, params);

      // 3) 业务字段校验：订单必须存在，金额必须对得上
      const outTradeNo = v.outTradeNo;
      if (!outTradeNo) return fail("缺少 out_trade_no", params);

      const order = store.findByOutTradeNo(outTradeNo);
      if (!order) return fail("本地没有这笔订单", params);

      if (!amountEquals(order.total_amount, v.amount)) {
        return fail(`金额不一致 order=${order.total_amount} notify=${v.amount}`, params);
      }

      // 卖家校验保留在这里而不是通道里：因为它是“我们自己的配置对不对”，
      // 不是通道协议的一部分。
      const sellerOk =
        (cfg.sellerId && params.seller_id === cfg.sellerId) ||
        (cfg.sellerEmail && params.seller_email === cfg.sellerEmail) ||
        (!cfg.sellerId && !cfg.sellerEmail); // 未配置卖家时跳过（沙箱常见）
      if (!sellerOk) return fail("收款方与配置不一致", params);

      // 4) 幂等：同一条通知只处理一次
      const notifyId = params.notify_id || `${outTradeNo}:${params.trade_status}:${params.trade_no || ""}`;
      const first = store.insertNotifyEventOnce({
        notifyId,
        outTradeNo,
        tradeNo: params.trade_no,
        tradeStatus: params.trade_status,
      });
      if (!first) {
        // 重复推送：直接回 success，避免支付宝继续重试
        return res.type("text/plain").send("success");
      }

      // 5) 按状态改订单
      // “算不算付款成功”也由通道判定（v.isPaid）——
      // 因为“退款通知也带 TRADE_SUCCESS”这种细节是通道的特性，
      // 不是业务逻辑。路由用 isPaid 就够。
      if (v.isPaid) {
        const changed = store.markPaidIdempotently({
          outTradeNo,
          tradeNo: params.trade_no,
          buyerId: params.buyer_id,
          rawNotify: JSON.stringify(sanitize(params)),
        });
        // 发权益。失败不影响这次响应 —— 钱已经到账是事实，
        // 权益由后台任务重试补上（listPendingEntitlements）。
        if (changed && entitlement) {
          entitlement.applyForOrder(store.findByOutTradeNo(outTradeNo)).catch((e) => {
            logger.error({ outTradeNo, err: e?.message }, "发放权益异常（已排后台重试）");
          });
        }
      } else {
        store.recordNonPaidEvent({
          outTradeNo,
          tradeStatus: params.trade_status,
          rawNotify: JSON.stringify(sanitize(params)),
        });
      }

      store.markEventApplied(notifyId);
      return res.type("text/plain").send("success");
    } catch (e) {
      return fail(`未预期异常: ${e?.message || e}`, params);
    }
  });

  return router;
}
