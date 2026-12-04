// 权益发放：支付成功后把订阅写进 Supabase。
//
// 为什么单独一个模块，而不是塞在通知处理里：
//
//   支付成功 和 权益到账 是两件事。
//   钱收到了是既成事实，发权益只是后续动作 —— 它可能因为网络、限流、
//   Supabase 抖动失败。失败时绝不能回滚「已付」，只能记下来重试。
//   否则会出现「用户付了钱，系统却显示未支付」这种最伤信任的故障。
//
// 所以这里的契约是：**绝不抛异常到调用方**，失败就返回 {applied:false}，
// 由后台任务按 listPendingEntitlements 重试。

const PLAN_DURATION_DAYS = {
  month: 31,
  year: 366,
  lifetime: null, // 永久
};

/**
 * 算订阅到期时间。
 *
 * 续费叠加：如果用户已有未过期的订阅，从原到期时间往后加，不从今天加 ——
 * 否则提前续费会白白吃掉剩余天数。
 */
export function computeExpiry(plan, fromMs = Date.now(), currentExpiresAt = null) {
  const days = PLAN_DURATION_DAYS[plan];
  if (days === null || days === undefined) return null; // lifetime（或未知）→ 永不过期
  const base = currentExpiresAt && currentExpiresAt > fromMs ? currentExpiresAt : fromMs;
  return base + days * 24 * 60 * 60 * 1000;
}

export function createEntitlementService({ cfg, store, logger }) {
  const url = cfg.supabaseUrl;
  const key = cfg.supabaseServiceKey;
  const enabled = Boolean(url && key);

  if (!enabled) {
    logger.warn(
      {},
      "未配置 SUPABASE_URL / SUPABASE_SERVICE_KEY，订阅权益不会同步到云端（订单仍会记为本机已付）"
    );
  }

  async function supabaseRequest(path, { method = "GET", body, prefer } = {}) {
    const headers = {
      apikey: key,
      Authorization: `Bearer ${key}`,
      "Content-Type": "application/json",
    };
    if (prefer) headers.Prefer = prefer;
    const r = await fetch(`${url}${path}`, {
      method,
      headers,
      body: body ? JSON.stringify(body) : undefined,
    });
    const text = await r.text();
    if (!r.ok) {
      throw new Error(`supabase ${method} ${path} -> ${r.status}: ${text.slice(0, 300)}`);
    }
    return text ? JSON.parse(text) : null;
  }

  /**
   * 给一笔已付订单发权益。幂等：靠 subscriptions.out_trade_no 的唯一约束。
   * 返回 { applied, reason }，**永不抛异常**。
   */
  async function applyForOrder(order) {
    if (order.status !== "PAID") {
      return { applied: false, reason: `订单状态 ${order.status} 不是 PAID` };
    }
    if (order.entitlement_applied) {
      return { applied: true, reason: "已发过" };
    }

    // 顺序很重要：先判「永久性」问题，再判「临时性」问题。
    //
    //   userId 缺失 → 永久性：这个订单永远不会突然长出 userId，
    //                标记已处理，否则后台任务会无限重试同一条。
    //   Supabase 未配 → 临时性：配好就能发，所以**不标记**，
    //                保留在待发名单里等配置到位后自动补上。
    //
    // 反过来的话，「无 userId」永远走不到，待发名单被这类订单堵死。
    if (!order.user_id) {
      logger.warn(
        { outTradeNo: order.out_trade_no },
        "订单没有 user_id，无法发放权益（下单时未登录），已标记跳过"
      );
      store.markEntitlementApplied(order.out_trade_no);
      return { applied: true, reason: "无 user_id，已标记跳过" };
    }

    if (!enabled) {
      return { applied: false, reason: "未配置 Supabase，跳过云端同步" };
    }

    try {
      // 查现有订阅，用于续费叠加
      const existing = await supabaseRequest(
        `/rest/v1/subscriptions?user_id=eq.${encodeURIComponent(order.user_id)}&status=eq.active&select=plan,expires_at&order=expires_at.desc&limit=1`
      );
      const current = existing?.[0];
      const currentExpiryMs = current?.expires_at ? Date.parse(current.expires_at) : null;
      const expiresMs = computeExpiry(order.product_id, Date.now(), currentExpiryMs);
      const expiresAt = expiresMs === null ? null : new Date(expiresMs).toISOString();

      await supabaseRequest("/rest/v1/subscriptions", {
        method: "POST",
        body: {
          user_id: order.user_id,
          plan: order.product_id,
          status: "active",
          out_trade_no: order.out_trade_no,
          started_at: new Date().toISOString(),
          expires_at: expiresAt,
          amount: order.total_amount,
        },
        // 同一 out_trade_no 重复插入不报错（唯一约束 + merge）
        prefer: "resolution=merge-duplicates,return=minimal",
      });

      store.markEntitlementApplied(order.out_trade_no);
      logger.info(
        { outTradeNo: order.out_trade_no, userId: order.user_id, plan: order.product_id, expiresAt },
        "订阅权益已发放"
      );
      return { applied: true, reason: "ok" };
    } catch (e) {
      // 特别注意：这里不标记 applied，留给后台重试
      logger.error(
        { outTradeNo: order.out_trade_no, err: e?.message },
        "发放权益失败，将后台重试"
      );
      return { applied: false, reason: e?.message || String(e) };
    }
  }

  /** 退款后撤销权益。失败同样不阻塞退款本身。 */
  async function revokeForOrder(order, reason = "refunded") {
    if (!enabled || !order.user_id) return { revoked: false, reason: "未配置或无 user_id" };
    try {
      await supabaseRequest(
        `/rest/v1/subscriptions?out_trade_no=eq.${encodeURIComponent(order.out_trade_no)}`,
        {
          method: "PATCH",
          body: { status: reason, revoked_at: new Date().toISOString() },
          prefer: "return=minimal",
        }
      );
      logger.info({ outTradeNo: order.out_trade_no }, "订阅权益已撤销");
      return { revoked: true };
    } catch (e) {
      logger.error({ outTradeNo: order.out_trade_no, err: e?.message }, "撤销权益失败");
      return { revoked: false, reason: e?.message || String(e) };
    }
  }

  /** 后台重试：把已付但未发权益的订单补上。 */
  async function flushPending(limit = 20) {
    const rows = store.listPendingEntitlements(limit);
    if (!rows.length) return { tried: 0, applied: 0 };
    let applied = 0;
    for (const order of rows) {
      const r = await applyForOrder(order);
      if (r.applied) applied += 1;
    }
    logger.info({ tried: rows.length, applied }, "权益补发一轮结束");
    return { tried: rows.length, applied };
  }

  return { enabled, applyForOrder, revokeForOrder, flushPending };
}
