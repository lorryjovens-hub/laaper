// 微信支付异步通知路由。
//
// ## 和支付宝最大的不同
//
// 支付宝推的是**表单**（application/x-www-form-urlencoded），字段明文，
// 验签是对字段排序拼接后验。微信推的是**加密 JSON**：
//
//   外层（明文）：{ id, event_type, resource: { ciphertext, nonce, associated_data } }
//   内层（密文）：真正的交易数据，用 APIv3 密钥 AES-256-GCM 解密
//
// 验签验的是**外层的原始报文体**，所以必须保留 raw body——
// 一旦被 express.json() 解析再 stringify，键顺序变了签名必然不对。

import express from "express";

export function createWechatNotifyRouter({ channel, store, logger, entitlement }) {
  const router = express.Router();

  router.post(
    "/wechat/notify",
    // 微信要求返回 JSON，不是纯文本 "success"（那是支付宝的规矩）
    express.raw({ type: "*/*", limit: "256kb" }),
    async (req, res) => {
      const reply = (code, message) => res.status(200).json({ code, message });

      if (channel?.name !== "wechat") {
        // 通道没切到微信时收到微信通知，说明配置错位了，记下来但别崩
        logger.warn({}, "收到微信通知但当前通道不是 wechat");
        return reply("FAIL", "通道未启用");
      }

      const rawBody = Buffer.isBuffer(req.body) ? req.body.toString("utf8") : String(req.body || "");
      if (!rawBody) {
        logger.warn({}, "微信通知报文体为空");
        return reply("FAIL", "空报文体");
      }

      let result;
      try {
        result = channel.verifyNotify({ headers: req.headers, rawBody });
      } catch (e) {
        logger.error({ err: e?.message }, "微信通知验签异常");
        return reply("FAIL", "验签异常");
      }

      if (!result.ok) {
        // 验签失败一定要返回 FAIL，让微信重试——静默接受等于给伪造通知开门
        logger.warn({ reason: result.reason }, "微信通知验签失败");
        return reply("FAIL", result.reason || "验签失败");
      }

      const outTradeNo = result.outTradeNo;
      logger.info(
        { outTradeNo, status: result.status, amount: result.amount, isPaid: result.isPaid },
        "收到微信通知"
      );

      // 只有「付款成功」事件才动账本。退款/关单的通知只记录，不改状态。
      if (!result.isPaid) {
        return reply("SUCCESS", "已接收");
      }

      const order = store.findByOutTradeNo(outTradeNo);
      if (!order) {
        logger.warn({ outTradeNo }, "微信通知的订单在本机不存在");
        return reply("FAIL", "订单不存在");
      }

      // 金额必须一丝不差。少给一分钱就开通年费会员是最典型的资损口子。
      if (result.amount && String(order.total_amount).trim() !== String(result.amount).trim()) {
        logger.error(
          { outTradeNo, expect: order.total_amount, got: result.amount },
          "微信通知金额不符，拒绝"
        );
        return reply("FAIL", "金额不符");
      }

      try {
        // markPaidIdempotently 内部保证重复通知不会重复发放权益
        const changed = store.markPaidIdempotently({
          outTradeNo,
          tradeNo: result.tradeNo,
          buyerId: result.buyerId,
          rawNotify: JSON.stringify({
            source: "wechat_notify",
            status: result.status,
            rawStatus: result.rawStatus,
          }),
        });

        if (changed) {
          logger.info({ outTradeNo }, "微信订单已标记为已付");
          // 权益发放失败不能让通知失败（钱已经收了），交给后台补偿任务重试
          await entitlement.applyForOrder(store.findByOutTradeNo(outTradeNo));
        } else {
          logger.info({ outTradeNo }, "微信重复通知，幂等跳过");
        }
      } catch (e) {
        logger.error({ outTradeNo, err: e?.message }, "处理微信通知出错");
        return reply("FAIL", "处理失败");
      }

      return reply("SUCCESS", "成功");
    }
  );

  return router;
}
