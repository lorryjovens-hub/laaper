-- Laaper 订阅表
--
-- 和 0001_laaper_multitenant.sql 是同一个 schema（laaper），共用 RLS。
--
-- 关键设计：
--   out_trade_no UNIQUE   ← 同一笔支付宝交易只能产生一条订阅，这是支付回调的幂等锚点
--   user_id 外键          ← 订阅必须属于某个账号；没有账号的订单不发权益
--   expires_at NULL       ← NULL 表示永久（买断），不是"未设置"
--
-- 客户端只读自己的行（RLS），写入只走服务端 service_role。

CREATE TABLE IF NOT EXISTS laaper.subscriptions (
  id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id        uuid NOT NULL REFERENCES laaper.identities(user_id) ON DELETE CASCADE,
  plan           text NOT NULL CHECK (plan IN ('month', 'year', 'lifetime')),
  status         text NOT NULL DEFAULT 'active'
                   CHECK (status IN ('active', 'expired', 'refunded', 'revoked')),
  out_trade_no   text NOT NULL UNIQUE,
  amount         text NOT NULL,              -- 元，两位小数文本
  started_at     timestamptz NOT NULL DEFAULT now(),
  expires_at     timestamptz,                -- NULL = 永久
  revoked_at     timestamptz,
  created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_subscriptions_user_active
  ON laaper.subscriptions (user_id, status, expires_at DESC);

ALTER TABLE laaper.subscriptions ENABLE ROW LEVEL SECURITY;

-- 用户只能看自己的订阅
DROP POLICY IF EXISTS subscriptions_select_own ON laaper.subscriptions;
CREATE POLICY subscriptions_select_own ON laaper.subscriptions
  FOR SELECT
  USING (user_id = auth.uid());

-- 客户端不允许直接写订阅 —— 只有服务端的 service_role 能写。
-- 这是防「自己给自己开会员」的关键：权限不在应用层，在数据库层。
DROP POLICY IF EXISTS subscriptions_no_client_write ON laaper.subscriptions;
CREATE POLICY subscriptions_no_client_write ON laaper.subscriptions
  FOR INSERT
  WITH CHECK (false);

DROP POLICY IF EXISTS subscriptions_no_client_update ON laaper.subscriptions;
CREATE POLICY subscriptions_no_client_update ON laaper.subscriptions
  FOR UPDATE
  USING (false);

-- service_role 绕过 RLS（Supabase 默认行为），所以服务端写入不受上面策略影响。


-- 便捷视图：当前有效订阅（给客户端查"我是不是会员"用）
CREATE OR REPLACE VIEW laaper.active_subscriptions AS
SELECT
  s.user_id,
  s.plan,
  s.expires_at,
  (s.expires_at IS NULL OR s.expires_at > now()) AS is_active
FROM laaper.subscriptions s
WHERE s.status = 'active'
  AND (s.expires_at IS NULL OR s.expires_at > now());

GRANT SELECT ON laaper.active_subscriptions TO authenticated;
