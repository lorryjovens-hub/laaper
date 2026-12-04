// 订单与通知仓储。
//
// 所有幂等判断都落在数据库约束上，不靠内存、不靠「先查再写」——
// 后者在并发下必然漏（支付宝会并行重推同一条通知）。

import { nowSec } from "./db.js";
import { normalizeAmountText } from "./alipay.js";

export class OrderStore {
  constructor(db) {
    this.db = db;
  }

  create({ outTradeNo, appId, userId, productId, subject, totalAmount, channel }) {
    const amount = normalizeAmountText(totalAmount);
    if (amount === null) throw new Error(`非法金额: ${totalAmount}`);
    this.db
      .prepare(
        `INSERT INTO orders (out_trade_no, app_id, user_id, product_id, subject, total_amount, status, channel, created_at)
         VALUES (?, ?, ?, ?, ?, ?, 'CREATED', ?, ?)`
      )
      .run(
        outTradeNo,
        appId || "default",
        userId || null,
        productId,
        subject,
        amount,
        channel || "alipay",
        nowSec()
      );
    return this.findByOutTradeNo(outTradeNo);
  }

  findByOutTradeNo(outTradeNo) {
    return this.db
      .prepare("SELECT * FROM orders WHERE out_trade_no = ?")
      .get(outTradeNo);
  }

  /** 按支付宝交易号反查（通知里可能只给 trade_no 时用）。 */
  findByTradeNo(tradeNo) {
    return this.db.prepare("SELECT * FROM orders WHERE trade_no = ?").get(tradeNo);
  }

  /**
   * 记录通知事件。返回 true 表示首次收到，false 表示重复。
   *
   * INSERT OR IGNORE + 主键冲突是唯一的正确做法：
   * 支付宝会重推，重推时必须「不重复发货」而不是「再发一次」。
   */
  insertNotifyEventOnce({ notifyId, outTradeNo, tradeNo, tradeStatus }) {
    const info = this.db
      .prepare(
        `INSERT OR IGNORE INTO notify_events
           (notify_id, out_trade_no, trade_no, trade_status, received_at)
         VALUES (?, ?, ?, ?, ?)`
      )
      .run(notifyId, outTradeNo, tradeNo || null, tradeStatus, nowSec());
    return info.changes === 1;
  }

  markEventApplied(notifyId) {
    this.db.prepare("UPDATE notify_events SET applied = 1 WHERE notify_id = ?").run(notifyId);
  }

  /**
   * 幂等标记已支付。
   *
   * 条件带 status != 'PAID'：重复通知进来时不会把 paid_at 刷新成新时间，
   * 也不会覆盖第一次的 trade_no。
   */
  markPaidIdempotently({ outTradeNo, tradeNo, buyerId, rawNotify }) {
    const info = this.db
      .prepare(
        `UPDATE orders
            SET status = 'PAID',
                trade_no = COALESCE(trade_no, ?),
                buyer_id = COALESCE(buyer_id, ?),
                paid_at = COALESCE(paid_at, ?),
                raw_notify = ?
          WHERE out_trade_no = ? AND status != 'PAID'`
      )
      .run(tradeNo || null, buyerId || null, nowSec(), rawNotify || null, outTradeNo);
    return info.changes === 1;
  }

  recordNonPaidEvent({ outTradeNo, tradeStatus, rawNotify }) {
    this.db
      .prepare("UPDATE orders SET raw_notify = ? WHERE out_trade_no = ?")
      .run(rawNotify || null, outTradeNo);
    return tradeStatus;
  }

  close({ outTradeNo }) {
    const info = this.db
      .prepare(
        `UPDATE orders SET status = 'CLOSED', closed_at = ?
          WHERE out_trade_no = ? AND status = 'CREATED'`
      )
      .run(nowSec(), outTradeNo);
    return info.changes === 1;
  }

  /** 未决订单：已创建但还没付、也没关的。后台补偿查询就扫这批。 */
  listUnsettled(olderThanSec = 0, limit = 50) {
    return this.db
      .prepare(
        `SELECT * FROM orders
          WHERE status = 'CREATED' AND created_at <= ?
          ORDER BY created_at ASC LIMIT ?`
      )
      .all(nowSec() - olderThanSec, limit);
  }

  /**
   * 已付但权益还没发到云端的订单。
   *
   * 为什么需要这张“待发”名单：支付成功和发权益是两件事。
   * 发权益要调 Supabase，可能因为网络/限流失败；失败了不能回滚“已付”
   * 这个事实，只能记下来重试 —— 钱已经收了，权益必须补上。
   */
  listPendingEntitlements(limit = 50) {
    return this.db
      .prepare(
        `SELECT * FROM orders
          WHERE status = 'PAID' AND entitlement_applied = 0
          ORDER BY paid_at ASC LIMIT ?`
      )
      .all(limit);
  }

  markEntitlementApplied(outTradeNo) {
    this.db
      .prepare("UPDATE orders SET entitlement_applied = 1 WHERE out_trade_no = ?")
      .run(outTradeNo);
  }

  /** 某个用户的已付订单（账号页面展示用）。 */
  listByUser(userId, limit = 50) {
    if (!userId) return [];
    return this.db
      .prepare(
        `SELECT * FROM orders WHERE user_id = ? ORDER BY created_at DESC LIMIT ?`
      )
      .all(userId, limit);
  }

  /**
   * 某个应用的订单（按应用隔离看）。
   *
   * 为什么需要：多个应用共用一套账本时，kemo 的对账人不该看到 Laaper 的订单。
   * 隔离靠 SQL 条件而不是靠调用方自觉。
   */
  listByApp(appId, { limit = 100, status = null } = {}) {
    if (status) {
      return this.db
        .prepare(
          `SELECT * FROM orders WHERE app_id = ? AND status = ? ORDER BY created_at DESC LIMIT ?`
        )
        .all(appId, status, limit);
    }
    return this.db
      .prepare(
        `SELECT * FROM orders WHERE app_id = ? ORDER BY created_at DESC LIMIT ?`
      )
      .all(appId, limit);
  }

  /** 按应用统计（对账用）：单量、已付金额、退款金额。 */
  summarizeByApp(appId) {
    const row = this.db
      .prepare(
        `SELECT
           COUNT(*) AS total_orders,
           COALESCE(SUM(CASE WHEN status IN ('PAID','PARTIAL_REFUND','REFUNDED') THEN CAST(ROUND(total_amount*100) AS INTEGER) ELSE 0 END), 0) AS paid_cents,
           COALESCE(SUM(CAST(ROUND(refunded_amount*100) AS INTEGER)), 0) AS refunded_cents
         FROM orders WHERE app_id = ?`
      )
      .get(appId);
    return {
      appId,
      totalOrders: row?.total_orders ?? 0,
      paidCents: row?.paid_cents ?? 0,
      refundedCents: row?.refunded_cents ?? 0,
      netCents: (row?.paid_cents ?? 0) - (row?.refunded_cents ?? 0),
    };
  }

  // ── 退款 ────────────────────────────────────────────
  createRefund({ outRequestNo, outTradeNo, refundAmount }) {
    const amount = normalizeAmountText(refundAmount);
    if (amount === null) throw new Error(`非法退款金额: ${refundAmount}`);
    this.db
      .prepare(
        `INSERT INTO refunds (out_request_no, out_trade_no, refund_amount, status, created_at)
         VALUES (?, ?, ?, 'PENDING', ?)`
      )
      .run(outRequestNo, outTradeNo, amount, nowSec());
    return this.findRefund(outRequestNo);
  }

  findRefund(outRequestNo) {
    return this.db
      .prepare("SELECT * FROM refunds WHERE out_request_no = ?")
      .get(outRequestNo);
  }

  listRefunds(outTradeNo) {
    return this.db
      .prepare("SELECT * FROM refunds WHERE out_trade_no = ? ORDER BY created_at ASC")
      .all(outTradeNo);
  }

  markRefundSuccess({ outRequestNo, tradeNo }) {
    this.db
      .prepare(
        `UPDATE refunds SET status = 'SUCCESS', trade_no = ?, confirmed_at = ?
          WHERE out_request_no = ? AND status != 'SUCCESS'`
      )
      .run(tradeNo || null, nowSec(), outRequestNo);
  }

  markRefundFailed({ outRequestNo }) {
    this.db
      .prepare("UPDATE refunds SET status = 'FAILED' WHERE out_request_no = ? AND status = 'PENDING'")
      .run(outRequestNo);
  }

  /** 累计已退金额（分）。调用退款前必须用它做上限校验。 */
  refundedCents(outTradeNo) {
    const row = this.db
      .prepare(
        `SELECT COALESCE(SUM(CAST(ROUND(CAST(refund_amount AS REAL) * 100) AS INTEGER)), 0) AS cents
           FROM refunds WHERE out_trade_no = ? AND status = 'SUCCESS'`
      )
      .get(outTradeNo);
    return Number(row?.cents ?? 0);
  }
}
