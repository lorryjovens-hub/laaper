# LAAP 支付系统架构

> 2026-11-10 立稿。基于 Laaper 接入支付宝 AI 移动应用收款的真实实践。
> 所有"坑"都来自这一轮踩过的，不是推演。

---

## 一、先划清边界：我们不做什么

支付宝的 **Agent Pay** 已经做完了这些：

- 30+ 个 agent 平台接入（Claude Code、Codex CLI、Cursor、ChatGPT、WorkBuddy、Hermes…）
- 智能体身份认证、用户授权、支付意图校验、可信存证、权责判定
- 风控、反洗钱、资金安全、争议处理
- 收银台、退款、对账、发票

**LAAP 再做一遍这些没有任何意义**。那是一条投入巨大、监管门槛极高、且我们已经落后两年的赛道。

**LAAP 要做的是它上面那一层：**

> 支付宝解决「**这笔钱怎么从用户到商户**」。
> LAAP 要解决「**一个数字生命体怎么赚钱、怎么花钱、怎么记账、怎么和别的生命体交易**」。

这两件事完全不冲突，而且是上下层关系。

---

## 二、四层架构

```
┌─────────────────────────────────────────────────┐
│  L4  协议层   Agent-to-Agent 交易协议             │
│      一个 Agent 向另一个 Agent 购买能力            │
│      定价、交付、验收、争议、结算                   │
├─────────────────────────────────────────────────┤
│  L3  账本层   唯一账本（不管走哪条通道）           │
│      out_trade_no 全局唯一 · 幂等 · 不可篡改       │
│      收入 / 支出 / 退款 / 分账 / 余额              │
├─────────────────────────────────────────────────┤
│  L2  通道层   可替换的支付通道（适配器模式）       │
│      支付宝 / 微信 / 银行卡 / USDC / 内部转账      │
├─────────────────────────────────────────────────┤
│  L1  身份层   LAAPer 编号 + 账号                   │
│      LAAP-AGENT-00042 · Supabase Auth             │
└─────────────────────────────────────────────────┘
```

### L1 身份层（已有）

Laaper 已经落地：

- `LAAP-AGENT-00042` 编号由数据库触发器自动签发
- Supabase 匿名登录 → 手机验证码 → 绑定邮箱
- RLS 保证一个 LAAPer 只能看自己的数据

**这一层不重复造**。支付只需要问它一句「这笔钱归谁」。

### L2 通道层（✅ 2026-11-10 建成）

**核心设计：适配器模式，通道可换。**

```
src/channels/
  base.js     接口契约 + 金额/单号工具（所有通道共用）
  alipay.js   支付宝实现
  mock.js     测试用假通道（可指定失败，完全离线）
  index.js    工厂 + 完整性校验 + 危险组合拦截
```

所有通道实现同一组接口：

```javascript
class PaymentChannel {
  get name()                           // 通道标识
  get ready()                          // 是否配置完整
  async createOrder({outTradeNo, subject, amount, notifyUrl})
  async queryOrder(outTradeNo)         // → {status, paid, amount, tradeNo, buyerId}
  async refund({outTradeNo, amount, requestNo})
  async refundQuery({outTradeNo, requestNo})
  async close(outTradeNo)
  verifyNotify(raw)                    // → {ok, isPaid, outTradeNo, amount, ...}
}
```

**已实现：`alipay`（生产）+ `mock`（测试）。**

**为什么必须抽象**：如果每个应用都把支付宝写死，换通道 = 改遍所有应用。
而 kemo 已经在用另一套，微信商户号也在手上。

**路由层现在一行渠道代码都没有** —— 它只知道「向通道要一个能调起收银台的东西」，
不知道 `product_code=QUICK_MSECURITY_PAY` 这种东西存在。

验证方式（`smoke-channel.mjs` 里真跑了）：

```javascript
async function runFlow(channel) {   // 同一段业务代码
  await channel.createOrder(...)
  await channel.queryOrder(...)
  await channel.refund(...)
}
runFlow(mockChannel)    // 通
runFlow(alipayChannel)  // 通 —— 业务代码一字未改
```

**三条防呆**：

1. **生产环境拒绝 mock** —— 它的“验签”只认一个固定字段，任何人能伪造回调。
   想强行用必须显式设 `ALLOW_MOCK_CHANNEL=1`。
2. **完整性校验** —— 新通道少了 `name` 或写全方法，注册时直接报。
3. **基类方法抛 `CHANNEL_INCOMPLETE`**，而不是返回 `undefined` 让错误跑到更远的地方。

### L3 账本层（本轮建成雏形）

**唯一账本，不管钱从哪条通道进来。**

```sql
orders (
  out_trade_no    TEXT PRIMARY KEY,   -- 全局唯一，跨通道不重复
  channel         TEXT,               -- alipay | wechat | usdc | internal
  user_id         UUID,               -- 归谁（LAAPer）
  product_id      TEXT,
  total_amount    TEXT,               -- 元，两位小数文本（不是 float）
  status          TEXT,               -- CREATED | PAID | REFUNDED | ...
  entitlement_applied INTEGER         -- 权益是否已发
)
```

三条硬规矩：

**① 钱的判断只认服务端。**
客户端说成功不算，通道回调说成功还要验签，最终以服务端查单为准。这一轮我在客户端踩过：把「查单失败」显示成「支付失败」，用户可能因此重复付款。

**② 发权益失败不回滚「已付」。**
钱收到了是既成事实。权益发不出去就进待发名单重试，绝不能把订单改回未支付。

**③ 续费从原到期日叠加。**
不从今天算。否则提前续费会白白吃掉剩余天数。

### 多应用共用账本（✅ 2026-11-10）

一个支付服务可以同时服务多个应用。隔离靠**数据库字段**，不靠调用方自觉：

```sql
orders (
  app_id   TEXT NOT NULL DEFAULT 'default',  -- laaper / kemo / website
  channel  TEXT NOT NULL DEFAULT 'alipay',   -- alipay / wechat / ...
  ...
)
CREATE INDEX idx_orders_app ON orders(app_id, created_at);
```

配置只需改一个环境变量：

```bash
APP_NAME=kemo          # 订单自动带上 kemo 的隔离维度
ORDER_PREFIX=KEMO      # 订单号前缀也跟着变
```

对账接口自动只读自己的：

```
GET /api/pay/app-stats      → { app, channel, totalOrders, paidYuan, refundedYuan, netYuan }
GET /api/pay/orders        → 本应用的订单列表（可按 status 筛）
```

**为什么不用“调用方传对 appId”来隔离**：那是靠自觉。隔离必须写在 SQL 条件里 ——
跟多租户的 RLS 是同一个道理：漏一处就是串号。

### L4 协议层（待建 · LAAP 真正的差异化）

**这是 LAAP 独有的，支付宝没有，也不该有。**

场景举例：

```
Laaper A（用户的手机 agent）想买一份会议纪要服务
     ↓
向 Laaper B（另一个数字生命体）下单
     ↓
B 交付结果 → A 验收 → 资金从 A 的账本转到 B 的账本
     ↓
争议时：谁说了算？
```

**为什么这层有价值**：当 agent 之间开始互相买卖（这就是 lorry 说的「agent TO agent 的产品交易与基础设施」），需要一个**可信的中间层**来回答：

- 这次交付算不算完成？（不能由买方或卖方单方面说了算）
- 钱什么时候放款？（交付验收后，不是下单时）
- 出了问题谁负责？

**LAAP 的认知引擎恰好适合做这件事**：它有记忆（能记住历史交付质量）、有因果推理（能判断交付与结果的关系）、有自我模型（能评估自己的能力边界）。

**这不是支付系统，这是数字生命体的信用系统。** 支付只是它的结算层。

---

## 三、接入一个新应用要做什么（清单）

这是本轮沉淀出的可复用清单。**任何一个 LAAP 应用要接入支付，照这个走**。

### 阶段 A：账号（不依赖任何支付渠道）

- [ ] Supabase 项目建好，跑 `0001_laaper_multitenant.sql`
- [ ] 开匿名登录，验证触发器自动签发 `LAAP-AGENT-xxxxx`
- [ ] 客户端接入登录，拿到 `user_id`
- [ ] 验证 RLS：另一个账号全表扫描也看不到数据

### 阶段 B：服务端

- [ ] 复制 `payment-server` 骨架（8 个接口已就绪）
- [ ] 在渠道后台创建应用，拿到 `appId`
- [ ] **本地生成密钥对**（私钥永不出机器），上传应用公钥
- [ ] 从渠道后台下载**对端公钥**（如支付宝公钥）
- [ ] 配置 `.env`，启动时自检（缺配置直接拒绝启动）
- [ ] 跑 `npm test`（63 项）

### 阶段 C：客户端

- [ ] 接渠道 SDK（支付宝是 `com.alipay.sdk:alipaysdk-android`）
- [ ] 下单 → 调起收银台 → **轮询服务端确认**（不信客户端回调）
- [ ] 支付地址做成**运行时可配**（写死在 APK 里换网就得重装）

### 阶段 D：权益

- [ ] 订单带 `user_id`
- [ ] 支付成功写订阅表（同一笔交易只能有一行）
- [ ] 无 `user_id` 的订单标记跳过（不无限重试）
- [ ] 发权益失败进待发名单

### 阶段 E：验收（缺一不可）

- [ ] 客户端改价无效（服务端只认 productId）
- [ ] 重复回调被幂等挡住
- [ ] 空回调不崩溃，返回 `fail` 而不是 500
- [ ] 退款事件不被当成付款
- [ ] 未支付订单拒绝退款
- [ ] 查单失败时不显示"支付失败"

---

## 四、本轮踩到的坑（每条都真实发生过）

| # | 坑 | 后果 | 修法 |
|---|---|---|---|
| 1 | `.env` 从来没被加载 | 服务启动即拒绝，但测试全过（测试直接注入环境变量） | `process.loadEnvFile()` |
| 2 | Gradle 缓存了配置阶段读的 `local.properties` | `BuildConfig.PAYMENT_BASE` 注入空串 | 删 buildConfig 生成目录 |
| 3 | 服务端绑死 127.0.0.1 | 手机是另一台设备，根本连不上 | `HOST` 可配 + 非回环必须有 token |
| 4 | 客户端 `connect()` 内部已拉过工具，界面又拉一次 | 第二次失败覆盖成功结果，显示 0 个 | 读缓存 |
| 5 | 把「查单失败」显示成「支付失败」 | **用户可能重复付款** | 改成「暂时无法确认，请勿重复支付」 |
| 6 | 权益判断顺序：`!enabled` 在 `!userId` 前 | 无 userId 的订单永远走不到，待发名单被堵死 | 先判永久性问题，再判临时性问题 |
| 7 | 复制按钮在受限环境写不进剪贴板 | 密钥拿不到 | 拦截页面的 `clipboard.writeText` 调用 |
| 8 | `createOrder` 传 `notifyUrl: undefined` | SDK 在 `Array.map` 上崩，报错指向 node_modules，不像参数问题 | 只在有值时传 |
| 9 | `process.loadEnvFile()` 会覆盖已有环境变量 | 测试配置被 `.env` 干掉 | 自己解析，只填未设置的键 |
| 10 | 端口写死 8791 | Windows 端口池临时占用 → `EACCES`，“上次还好好的” | 自动探测可用端口 |
| 11 | 查单失败被当成“支付失败”展示 | **用户会重复付款** | 拆出 `Unconfirmed` 状态，措辞带“请勿重复支付” |
| 12 | 结果未知时按钮还是“再买一次” | 点一下就生成第二笔订单 | 改成“重新查询”，只查单不下单 |

**第 5 条最贵** —— 它是会让人真花钱的错误，优先级高于所有功能。

---

## 五、和支付宝 Agent Pay 的关系

| | 支付宝 Agent Pay | LAAP 支付系统 |
|---|---|---|
| 解决什么 | 钱怎么从用户到商户 | 生命体怎么赚钱花钱记账 |
| 覆盖范围 | 收单、风控、退款、对账 | 账本、通道抽象、A2A 协议 |
| 监管 | 持牌金融机构 | 我们不是金融机构，不碰资金池 |
| 关系 | **底层通道** | **上层协议** |

**我们不碰资金池，也不做清算** —— 钱始终在支付宝/微信这些持牌机构里流，LAAP 只记账和协调。这条边界决定了我们不需要金融牌照，也是这套架构能长期跑下去的前提。

---

## 六、落地路线

| 阶段 | 内容 | 状态 |
|---|---|---|
| P0 | Laaper 接支付宝（单通道、单应用） | ✅ 代码完成，等密钥 |
| **P1** | **通道抽象层（`src/channels/`）** | **✅ 2026-11-10 建成** |
| **P2** | **多应用共用账本（`app_id` 维度）** | **✅ 2026-11-10 建成** |
| P3 | 账号打通（一个 LAAPer 在所有应用里是同一身份） | 部分完成 |
| P4 | A2A 交易协议（生命体之间买卖能力） | 设计阶段 |

**P1 是接下来最该做的** —— 它把这一轮的经验从「Laaper 专用」变成「所有应用可用」。

---

## 七、一句话总结

> 支付宝负责让钱能到，LAAP 负责让生命体知道自己有多少、花在哪、值不值。

前者是通道，后者是经济。我们做后者。
