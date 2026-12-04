# Laaper 支付服务端

Laaper 订阅付费的服务端。产品形态是**支付宝 AI 移动应用收款**（旧称 APP 支付）：服务端生成 `orderStr`，APP 客户端交给支付宝客户端 SDK 调起收银台。

## 为什么必须有服务端

Laaper 是 Android App，但支付签名**绝不能放客户端**：

- 应用私钥在客户端 = 谁反编译谁就能用你的账户收款
- 异步通知要有个稳定地址接
- 订单状态要有唯一真源

所以客户端只做一件事：拿着 `orderStr` 调起支付宝。其余全在服务端。

## 快速开始

```bash
cp .env.example .env      # 填 appId / 私钥 / 支付宝公钥
npm install
npm start                 # 默认 127.0.0.1:8787
```

没配密钥会**直接拒绝启动**并告诉你缺哪几项——不带着半套配置上线。

## 接口

| 方法 | 路径 | 鉴权 | 说明 |
|---|---|---|---|
| GET | `/health` | 无 | 存活 + 当前沙箱/生产身份 |
| GET | `/api/pay/products` | 无 | 价格表（前端展示用） |
| POST | `/api/pay/create` | ✓ | 下单 → 返回 `orderStr` |
| GET | `/api/pay/order/:outTradeNo` | ✓ | 本地订单详情（不调支付宝） |
| GET | `/api/pay/my-orders?userId=` | ✓ | 某用户的订单列表 |
| POST | `/api/pay/query` | ✓ | 主动查单（没配通知时的唯一兜底） |
| POST | `/api/pay/refund` | ✓ | 退款 |
| POST | `/api/pay/refund/query` | ✓ | 退款查询 |
| POST | `/api/pay/close` | ✓ | 关闭未付款订单 |
| POST | `/alipay/notify` | 验签 | 支付宝异步通知入口 |

`✓` = 需要 `Authorization: Bearer <PAY_API_TOKEN>`。
**没配 token 时只允许 127.0.0.1 调用**，其它地址一律 403 —— 没有鉴权的下单接口等于让人刷单。

### 下单

```bash
curl -X POST http://127.0.0.1:8787/api/pay/create \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <PAY_API_TOKEN>' \
  -d '{"productId":"year","userId":"<supabase-user-id>"}'
```

```json
{
  "outTradeNo": "LAAP2026111012193544E65830",
  "orderStr": "app_id=2021...&biz_content=%7B...&sign=...",
  "amount": "99.00",
  "subject": "Laaper 年度会员"
}
```

`orderStr` 直接交给支付宝 Android SDK 的 `PayTask.payV2()`。

## 账号与权益

下单时可以带 `userId`（Laaper 账号的 Supabase user id）。它决定**钱到账后权益发给谁**。

支付成功后的链路：

```
通知/查单确认已付
      ↓
applyForOrder(order)          ← 失败不影响「已付」这个事实
      ↓
Supabase laaper.subscriptions  ← 同一笔交易只能有一行（out_trade_no UNIQUE）
      ↓
客户端查 active_subscriptions  ← 读到自己的会员状态
```

三个必须说清的边界：

1. **没带 userId 也能付款**，但服务端不知道给谁开会员。这种情况会**标记为已处理并记日志**，不会无限重试——没人认领的订单重试一万次还是没人认领。
2. **发权益失败不回滚支付状态**。钱收到了是既成事实，权益失败就进待发名单（`entitlement_applied = 0`），后台每轮补一次。
3. **续费从原到期日叠加**，不从今天算。否则提前续费会白白吃掉剩余天数。

对应的配置（`.env`）：

```bash
SUPABASE_URL=https://xxxx.supabase.co
SUPABASE_SERVICE_KEY=<service_role key>
```

**必须用 service_role key**（要写别人的行），anon key 会被 RLS 拦住——这也是防「自己给自己开会员」的关键：权限在数据库层，不在应用层。

## 价格表在服务端

`src/config.js` 的 `PRODUCTS` 是唯一真源：

| productId | 价格 | 标题 |
|---|---|---|
| `month` | 9.00 | Laaper 月度会员 |
| `year` | 99.00 | Laaper 年度会员 |
| `lifetime` | 299.00 | Laaper 永久会员 |

**客户端传的 `amount` / `total_amount` 一律忽略**，只认 `productId`。这是防改价的最低要求——否则谁都能 0.01 元买年费。

## 钱怎么算

全程不碰浮点。金额以「元，两位小数」文本存储，比较用文本规范化，累加用整数分：

```js
normalizeAmountText("9")     // "9.00"
amountEquals("9", "9.00")    // true
toCents("99.00")             // 9900
```

`0.1 + 0.2 !== 0.3` 在钱上就是事故，所以这条是硬规则。

## 异步通知的六道关

`src/routes/notify.js` 的顺序不能改动：

1. **app_id 匹配** —— 用通知里的 app_id 选本地配置（为选公钥，不是信任内容）
2. **验签** —— `sdk.checkNotifySignV2(params)`，失败回 `fail`
3. **业务校验** —— 订单存在、金额一致、收款方一致
4. **幂等** —— `notify_events.notify_id` 主键冲突即重复，直接回 `success`
5. **状态判定** —— 只认 `TRADE_SUCCESS` / `TRADE_FINISHED`，且必须**排除** `out_biz_no`、`gmt_refund`、`refund_fee`
6. **返回纯文本** —— 成功 `success`，失败 `fail`（支付宝按策略重推）

第 5 条最关键：退款、关单、分账通知**也会带 `TRADE_SUCCESS`**，不排除的话退一次款会被当成又付了一次。

## 没配通知也能用

`notify_url` 是可选的。不配时：

- 下单省略该字段，不发通知
- 服务端每 2 分钟扫一次未决订单，调 `alipay.trade.query` 主动确认
- 客户端也可以调 `/api/pay/query` 手动触发查单

两条路都通向同一个结论：**支付结果以支付宝的交易状态为准，不以客户端回跳为准**。

## 测试

```bash
node --no-warnings smoke.mjs             # 28 项：SDK/金额/幂等/通知判定/退款上限
node --no-warnings smoke-http.mjs        # 20 项：真起服务打真接口
node --no-warnings smoke-entitlement.mjs # 15 项：到期计算/账号绑定/权益发放
```

或 `npm test` 一次跑完三套（63 项）。

用临时自签密钥，**不需要支付宝账号**。但注意：这只证明代码路径通，不证明能和支付宝联通——真实联调必须用沙箱应用的官方密钥。

## 部署到生产前必须做的

- [ ] `.env` 里换成一套**生产应用**的 appId + 应用私钥（PKCS#1）+ 支付宝公钥
- [ ] `ALIPAY_SANDBOX=0`
- [ ] 配公网 HTTPS 的 `ALIPAY_NOTIFY_URL`，并验证支付宝服务器确实能打进来
- [ ] `ALIPAY_SELLER_ID` 填你的 PID（2088 开头）
- [ ] 用沙箱先跑通真实的一笔支付 + 一笔退款
- [ ] 给 `/api/pay/*` 加鉴权（当前只监听 127.0.0.1，走反代时必须补）

## 已知边界

- **只做一次性收款**。支付宝的自动续费属于「周期扣款」产品，与本次接入的产品不是一回事，没做。
- **不做对账**。官方目录里的 `alipay.data.dataservice.bill.downloadurl.query` 不在本次范围内。
- **通知入口没有额外鉴权**。它靠验签识别来源，这是支付宝通知的正确做法；但如果你在前面挂了反代，别让反代把它拦掉。
- **客户端不解析支付宝返回的 `result`**。那是一段带签名的原文，客户端既无法验证也不应信任；判断付款成功只认服务端查单/通知结果。
