// Laaper 支付服务端入口。
//
// 启动顺序有意为之：
//   0. 先把 .env 读进 process.env（Node 20.12+ 的 process.loadEnvFile）
//   1. 再校验配置（缺密钥直接退出，不带着半套配置上线）
//   2. 再开数据库（WAL 模式，幂等靠约束）
//   3. 最后挂路由
//
// 补偿查询是这个服务里最容易被忽略、但最该有的部分：
// 没配 notify_url 时，支付宝不会主动通知，未决订单只能靠这里主动查。

// 必须在任何模块读 process.env 之前执行，所以放在最前面。
// 文件不存在时不报错（生产环境通常用真正的环境变量，不落 .env 文件）。
//
// 不用 process.loadEnvFile() 的原因：它会**覆盖**已存在的环境变量。
// 那意味着 .env 里的一条 PAY_API_TOKEN 会把测试/CI 显式传入的配置干掉 ——
// 实测就因此让 8 个断言集体失败，而且报错看上去像业务 bug。
//
// 正确的优先级是 12-factor 的：**显式环境变量 > .env 文件**。
// 所以这里自己解析，只填还没设置过的键。
import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";

function loadEnvFileNoClobber(path) {
  if (!existsSync(path)) return;
  let text;
  try {
    text = readFileSync(path, "utf8");
  } catch (e) {
    console.error("[启动警告] 读取 .env 失败：" + (e?.message || e));
    return;
  }
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#")) continue;
    const eq = line.indexOf("=");
    if (eq <= 0) continue;
    const key = line.slice(0, eq).trim();
    let value = line.slice(eq + 1).trim();
    // 去掉成对的引号
    if (
      (value.startsWith('"') && value.endsWith('"')) ||
      (value.startsWith("'") && value.endsWith("'"))
    ) {
      value = value.slice(1, -1);
    }
    if (process.env[key] === undefined) process.env[key] = value;
  }
}

loadEnvFileNoClobber(resolve(process.cwd(), ".env"));

import express from "express";
import { loadConfig, mask } from "./config.js";
import { amountEquals } from "./channels/base.js";
import { createChannel, createChannelPool, AVAILABLE_CHANNELS } from "./channels/index.js";
import { openDb } from "./db.js";
import { OrderStore } from "./store.js";
import { createEntitlementService } from "./entitlement.js";
import { createPayRouter } from "./routes/pay.js";
import { createNotifyRouter } from "./routes/notify.js";
import { createTradeRouter } from "./routes/trade.js";
import { createWechatAuthRouter } from "./routes/wechat-auth.js";
import { createWechatNotifyRouter } from "./routes/wechat-notify.js";

/** 极简结构化日志（JSON 行，方便 grep 和采集）。 */
const logger = {
  info: (obj, msg) => console.log(JSON.stringify({ level: "info", msg, ...obj })),
  warn: (obj, msg) => console.warn(JSON.stringify({ level: "warn", msg, ...obj })),
  error: (obj, msg) => console.error(JSON.stringify({ level: "error", msg, ...obj })),
};

function main() {
  let cfg;
  try {
    cfg = loadConfig();
  } catch (e) {
    console.error(`\n[启动失败] ${e.message}\n`);
    process.exit(1);
  }

  const db = openDb(cfg.dbPath);
  const store = new OrderStore(db);

  // 通道层：可以同时启用多个（支付宝 + 微信并存，用户自己选）。
  //
  // PAY_CHANNELS 逗号分隔，如 "alipay,wechat"；没配时默认两个都试——
  // 微信没配密钥只会 warn 并跳过，不影响支付宝收款（这才是真实的上线节奏：
  // 微信资质往往比支付宝晚到）。
  // PAY_CHANNEL（单数，旧配置）仍然支持，当作默认通道名。
  const requestedChannels = (process.env.PAY_CHANNELS || process.env.PAY_CHANNEL || "alipay,wechat")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);

  let pool;
  try {
    pool = createChannelPool(requestedChannels, cfg, logger, process.env.PAY_CHANNEL);
  } catch (e) {
    logger.error(
      { err: e?.message, requested: requestedChannels, available: AVAILABLE_CHANNELS },
      "没有任何支付通道可用"
    );
    process.exit(1);
  }

  // channel（单数）保留为「默认通道」：存量代码（补偿查单、通知路由）还在用它。
  const channel = pool.default;
  const channelName = pool.defaultName;
  // sdk 留给存量代码（补偿查单那段还直接用了它）；新代码一律走 channel。
  const sdk = channel.sdk || null;

  logger.info(
    {
      enabled: pool.names,
      ready: pool.readyNames,
      default: pool.defaultName,
      failed: pool.failures,
    },
    "支付通道池已就绪"
  );

  const entitlement = createEntitlementService({ cfg, store, logger });
  const deps = { cfg, sdk, channel, channels: pool, store, logger, entitlement };

  const app = express();

  // 微信通知必须拿到**原始 body** 才能验签（微信签的是报文字节，不是解析后的对象）。
  // 所以它自带 express.raw，并且必须挂在全局 express.json() **之前**——
  // 否则 body 已经被解析成对象，再 stringify 回去键顺序一变，验签必失败。
  app.use(createWechatNotifyRouter(deps));

  app.use(express.json({ limit: "256kb" }));

  app.get("/health", (_req, res) => {
    res.json({
      status: "alive",
      role: "laaper-payment",
      sandbox: cfg.sandbox,
      gateway: cfg.gateway,
      appId: cfg.appId,
      notifyConfigured: Boolean(cfg.notifyUrl),
      entitlementSync: entitlement.enabled,
      channels: AVAILABLE_CHANNELS,
      enabledChannels: pool.names,
      readyChannels: pool.readyNames,
      defaultChannel: pool.defaultName,
      channelFailures: pool.failures,
    });
  });

  // 通知路由自己带 urlencoded 解析，要排在 json 之后但独立挂载
  app.use(createNotifyRouter(deps));
  app.use(createPayRouter(deps));
  app.use(createTradeRouter(deps));
  // 微信登录：不涉及支付，但和支付同一套用户体系，放同一个服务里省一个部署单元。
  app.use(createWechatAuthRouter(deps));

  app.use((err, _req, res, _next) => {
    logger.error({ err: err?.message }, "未处理异常");
    res.status(500).json({ error: "internal_error" });
  });

  // ── 后台：未决订单查单 + 未发权益的订单补发 ────────
  const RECONCILE_EVERY_MS = Number(process.env.RECONCILE_EVERY_MS || 120_000);
  const RECONCILE_OLDER_THAN_SEC = Number(process.env.RECONCILE_OLDER_THAN_SEC || 60);

  async function reconcileOnce() {
    // 第一件：未决订单主动查单（没配 notify_url 时的主路径）
    const rows = store.listUnsettled(RECONCILE_OLDER_THAN_SEC, 20);
    if (rows.length) {
      logger.info({ count: rows.length }, "开始补偿查询未决订单");
      for (const order of rows) {
        // 按订单自己的通道查 —— 一笔微信单不能用支付宝去查（商户号不同，必然查不到）
        const ch = pool.forOrder(order);
        try {
          const r = await ch.queryOrder(order.out_trade_no);
          if (!r?.paid) continue;
          // 金额必须对得上才改状态，否则宁可人工核对
          if (!amountEquals(order.total_amount, r.amount)) {
            logger.error(
              { outTradeNo: order.out_trade_no, local: order.total_amount, remote: r.amount },
              "补偿查单金额不符，跳过"
            );
            continue;
          }
          store.markPaidIdempotently({
            outTradeNo: order.out_trade_no,
            tradeNo: r.tradeNo,
            buyerId: r.buyerId,
            rawNotify: JSON.stringify({
              source: "reconcile",
              channel: ch.name,
              remoteStatus: r.status,
            }),
          });
          logger.info(
            { outTradeNo: order.out_trade_no, channel: ch.name },
            "补偿查询确认已支付"
          );
          await entitlement.applyForOrder(store.findByOutTradeNo(order.out_trade_no));
        } catch (e) {
          logger.warn(
            { outTradeNo: order.out_trade_no, channel: ch?.name, err: e?.message },
            "补偿查询失败（下次重试）"
          );
        }
      }
    }

    // 第二件：已付但权益没发出去的，补发
    await entitlement.flushPending(20);
  }

  const timer = setInterval(() => {
    reconcileOnce().catch((e) => logger.warn({ err: e?.message }, "补偿任务异常"));
  }, RECONCILE_EVERY_MS);
  timer.unref?.();

  // 监听地址。默认 127.0.0.1（只有本机能访问）；
  // 要让手机通过局域网访问，设 HOST=0.0.0.0。
  const host = process.env.HOST || "127.0.0.1";

  // 与 relay 同一个规矩：监听非回环地址就必须有令牌。
  // 宁可起不来被人看见，也不要静默开一扇没锁的门 —— 这个服务能下单、能退款。
  const loopbackHosts = new Set(["127.0.0.1", "::1", "localhost"]);
  if (!loopbackHosts.has(host) && !cfg.apiToken) {
    logger.error(
      { host },
      "拒绝启动：监听非回环地址时必须配置 PAY_API_TOKEN，否则任何人都能刷单和退款"
    );
    process.exit(1);
  }

  const server = app.listen(cfg.port, host, () => {
    logger.info(
      {
        port: cfg.port,
        sandbox: cfg.sandbox,
        gateway: cfg.gateway,
        appId: cfg.appId,
        privateKey: mask(cfg.privateKey),
        alipayPublicKey: mask(cfg.alipayPublicKey),
        notifyUrl: cfg.notifyUrl || "(未配置，靠主动查单)",
        db: cfg.dbPath,
      },
      "laaper-payment 已启动"
    );
  });

  const shutdown = (sig) => {
    logger.info({ sig }, "收到退出信号，正在关闭");
    clearInterval(timer);
    server.close(() => {
      try {
        db.close();
      } catch {
        /* ignore */
      }
      process.exit(0);
    });
    setTimeout(() => process.exit(0), 5000).unref();
  };
  process.on("SIGINT", () => shutdown("SIGINT"));
  process.on("SIGTERM", () => shutdown("SIGTERM"));
}

main();

