// 下单：生成 APP 支付用的 orderStr。
//
// 三个不能忘的点：
//   1. alipay.trade.app.pay 是「客户端 SDK 调用类」接口，必须用 sdkExec，不是 exec
//   2. product_code 固定 QUICK_MSECURITY_PAY
//   3. 价格只从服务端 PRODUCTS 表取，客户端传的 amount 一律忽略（防改价）

import express from "express";
import { PRODUCTS } from "../config.js";
import { newOutTradeNo } from "../channels/base.js";

export function createPayRouter(deps) {
  // channels 是通道池（可能只有支付宝，也可能支付宝+微信并存）。
  // 保留 channel（单数）作兼容：存量测试与代码把 deps.channel 当「默认通道」用。
  const { cfg, channel, channels, store, logger } = deps;
  const pool = channels || null;
  const router = express.Router();

  /**
   * 下单前的鉴权。
   *
   * 两种模式：
   *   - 配了 PAY_API_TOKEN：要求 Authorization: Bearer <token>
   *   - 没配：只允许回环访问（本地开发），其它一律 403
   *
   * 为什么不默认放行：没有鉴权的下单接口 = 任何人都能刷单，
   * 把商户号刷到风控。生产必须配 token（或由反代做鉴权）。
   */
  function requireAuth(req, res, next) {
    if (cfg.apiToken) {
      const auth = String(req.headers.authorization || "");
      const given = auth.toLowerCase().startsWith("bearer ") ? auth.slice(7).trim() : "";
      if (given !== cfg.apiToken) {
        return res.status(401).json({ error: "unauthorized" });
      }
      return next();
    }
    const remote = req.socket?.remoteAddress || "";
    const loopback = remote === "127.0.0.1" || remote === "::1" || remote === "::ffff:127.0.0.1";
    if (!loopback) {
      return res.status(403).json({
        error: "auth_required",
        message: "未配置 PAY_API_TOKEN，只允许本机调用",
      });
    }
    return next();
  }

  /**
   * 选通道。
   *
   * 优先级：body.channel（用户选了）> 默认通道。
   * 用户选了未启用/未配好的通道时**明确报错**，不静默退回默认——
   * 否则用户在微信里点了微信支付，却弹出支付宝收银台，那是很诡异的体验。
   */
  function pickChannel(requested) {
    const want = String(requested || "").trim().toLowerCase();
    if (!want) {
      return { ch: pool ? pool.default : channel, name: (pool ? pool.defaultName : channel.name) };
    }
    if (!pool) {
      // 没建池（旧调用方）：只认当前那个通道
      if (want !== channel.name) {
        return { error: `当前只启用了 ${channel.name}，不支持 ${want}` };
      }
      return { ch: channel, name: channel.name };
    }
    const ch = pool.get(want);
    if (!ch) {
      return { error: `通道 ${want} 未启用，可选：${pool.names.join(" / ")}` };
    }
    if (!ch.ready) {
      return { error: `通道 ${want} 未配置完整（缺密钥），暂时不能下单` };
    }
    return { ch, name: want };
  }

  /**
   * POST /api/pay/create
   * headers: Authorization: Bearer <PAY_API_TOKEN>（生产）
   * body: { productId, userId, channel? }
   * 返回: { outTradeNo, orderStr, amount, subject, channel }
   */
  router.post("/api/pay/create", requireAuth, async (req, res) => {
    const productId = String(req.body?.productId || "").trim();
    // userId 是 Laaper 账号的 Supabase user id；允许为空（未登录也能买，
    // 但那样权益不知道该发给谁，会在 entitlement 里记日志并跳过云端同步）
    const userId = String(req.body?.userId || "").trim() || null;

    const product = PRODUCTS[productId];
    if (!product) {
      return res.status(400).json({
        error: "invalid_product",
        message: `未知商品：${productId || "(空)"}，可选：${Object.keys(PRODUCTS).join(" / ")}`,
      });
    }

    const picked = pickChannel(req.body?.channel);
    if (picked.error) {
      return res.status(400).json({ error: "invalid_channel", message: picked.error });
    }
    const ch = picked.ch;

    // 单号前缀带上应用标识，对账时一眼能分出是谁的单
    const outTradeNo = newOutTradeNo({ prefix: cfg.orderPrefix });
    let order;
    try {
      order = store.create({
        outTradeNo,
        appId: cfg.appName,
        userId,
        productId: product.id,
        subject: product.subject,
        totalAmount: product.amount,
        // 写死的通道名。之后所有操作都按这个字段分流，绝不看当前默认配置——
        // 否则默认通道一改，历史支付宝订单就用微信去退，必然失败。
        channel: picked.name,
      });
    } catch (e) {
      logger.error({ err: e?.message, outTradeNo }, "创建订单失败");
      return res.status(500).json({ error: "order_create_failed", message: e?.message });
    }

    // bizContent 的拼装下放到通道里了 —— 那是支付宝的特有格式，
    // 路由层不该知道「product_code=QUICK_MSECURITY_PAY」这种细节。
    // 路由只管「向通道要一个能调起收银台的东西」。

    // 把商品 id 带进回调，能对上（支付宝叫 passback_params，其他通道叫别的，
    // 但都属于通道自己的事 —— 所以这一段逻辑待在通道里，不在这里拼）。
    let orderStr;
    try {
      const built = await ch.createOrder({
        outTradeNo,
        subject: product.subject,
        amount: product.amount,
        notifyUrl: cfg.notifyUrl,
      });
      orderStr = built.orderStr;
    } catch (e) {
      logger.error({ err: e?.message, outTradeNo, channel: picked.name }, "生成 orderStr 失败");
      store.close({ outTradeNo }); // 生成失败就把订单关掉，别留悬单
      return res.status(502).json({ error: "channel_error", message: e?.message });
    }

    logger.info(
      { outTradeNo, productId: product.id, amount: product.amount, userId, channel: picked.name },
      "下单成功"
    );
    return res.json({
      outTradeNo,
      orderStr,
      amount: product.amount,
      subject: product.subject,
      channel: picked.name,
    });
  });

  /** GET /api/pay/my-orders?userId=xxx —— 某个用户的订单列表（账号页用） */
  router.get("/api/pay/my-orders", requireAuth, (req, res) => {
    const userId = String(req.query.userId || "").trim();
    if (!userId) return res.status(400).json({ error: "missing_user_id" });
    const rows = store.listByUser(userId, Number(req.query.limit) || 50);
    return res.json({
      orders: rows.map((o) => ({
        outTradeNo: o.out_trade_no,
        productId: o.product_id,
        subject: o.subject,
        amount: o.total_amount,
        status: o.status,
        paidAt: o.paid_at,
        createdAt: o.created_at,
      })),
    });
  });

  /** GET /api/pay/products —— 价格表 + 可用支付方式（前端展示用） */
  router.get("/api/pay/products", (_req, res) => {
    // 只告诉前端「能真下单」的通道。配了密钥但没就绪的也列出来，
    // 但用 available:false 标清楚，前端可以显示但置灰。
    const methods = pool
      ? pool.names.map((n) => {
          const c = pool.get(n);
          return {
            id: n,
            available: Boolean(c?.ready),
            default: n === pool.defaultName,
          };
        })
      : [{ id: channel.name, available: Boolean(channel.ready), default: true }];

    res.json({
      products: Object.values(PRODUCTS).map((p) => ({
        id: p.id,
        amount: p.amount,
        subject: p.subject,
      })),
      methods,
      sandbox: cfg.sandbox,
    });
  });

  return router;
}
