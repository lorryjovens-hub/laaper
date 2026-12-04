// 通道工厂：按配置造出一个通道实例。
//
// 设计上只做三件事：
//   1. 按名字选实现
//   2. 校验选出来的实现是完整的（不缺方法）
//   3. 拦住危险组合（比如把 mock 用到非测试环境）

import { assertChannel } from "./base.js";
import { AlipayChannel } from "./alipay.js";
import { MockChannel } from "./mock.js";
import { WechatChannel, wechatFromEnv } from "./wechat.js";

/** 已注册的通道。加一个通道就在这里加一行。 */
const REGISTRY = {
  alipay: (cfg, logger) => new AlipayChannel(cfg, logger),
  // 微信支付：配置从环境变量读，因为参数比支付宝多（商户号/APPID/序列号/私钥/APIv3密钥/平台证书），
  // 往 cfg 里塞这么多字段会让 config.js 变得很长；直接用前缀统一管理更清楚。
  wechat: (cfg, logger) => wechatFromEnv(process.env),
  mock: (cfg, logger) => new MockChannel(),
};

export const AVAILABLE_CHANNELS = Object.keys(REGISTRY);

/**
 * 造通道。
 *
 * @param {string} name   通道名（alipay / mock）
 * @param {object} cfg    通道配置
 * @param {object} logger 日志器
 * @returns {import("./base.js").PaymentChannel}
 */
export function createChannel(name, cfg, logger) {
  const factory = REGISTRY[name];
  if (!factory) {
    throw new Error(
      `未知支付通道: ${name}，可选：${AVAILABLE_CHANNELS.join(" / ")}`
    );
  }

  // mock 通道的"验签"只认一个固定字段，任何人都能伪造回调。
  // 所以它只允许在显式声明非生产环境时使用 —— 宁可起不来，也不要静默上线。
  if (name === "mock" && process.env.NODE_ENV === "production" && !process.env.ALLOW_MOCK_CHANNEL) {
    throw new Error(
      "拒绝在生产环境使用 mock 支付通道。确需如此请显式设置 ALLOW_MOCK_CHANNEL=1"
    );
  }

  const channel = factory(cfg, logger);
  assertChannel(channel);

  if (!channel.ready) {
    logger.warn(
      { channel: name },
      `支付通道 ${name} 未配置完整，下单会失败（查单/退款仍可能可用）`
    );
  }

  return channel;
}

export { PaymentChannel } from "./base.js";
export {
  normalizeAmountText,
  amountEquals,
  toCents,
  fromCents,
  newOutTradeNo,
  assertChannel,
} from "./base.js";

/**
 * 通道池：同时持有多个通道实例，按名字取。
 *
 * ## 为什么需要这个
 *
 * 一开始只有一个通道（支付宝），`createChannel` 返回单例就够了。
 * 但真实产品里用户会选“用支付宝还是用微信付”，这就需要两个通道**同时活着**。
 *
 * ## 最关键的一条设计
 *
 * **订单的 channel 字段是唯一真相**。
 * 下单时写进账本，之后查单/退款/关单全都按它找通道，不看当前配置。
 * 理由：如果今天默认通道是支付宝、明天改成微信，昨天的支付宝定单
 * 也得能用支付宝退款 —— 否则历史订单全部变成孤儿。
 *
 * @param {string[]} names 要启用的通道名，如 ["alipay", "wechat"]
 * @param {object} cfg
 * @param {object} logger
 * @param {string} [defaultName] 不指定通道时用哪个；缺省用 names[0]
 */
export function createChannelPool(names, cfg, logger, defaultName) {
  const map = new Map();
  const failures = [];

  for (const name of names) {
    try {
      map.set(name, createChannel(name, cfg, logger));
    } catch (e) {
      // 单个通道起不来不能拖垮整个服务：
      // 比如微信还没配 APPID，支付宝应该照常能收款。
      failures.push({ name, error: e?.message });
      logger.warn({ channel: name, err: e?.message }, `通道 ${name} 初始化失败，已跳过`);
    }
  }

  if (map.size === 0) {
    throw new Error(
      `没有任何支付通道可用。尝试过：${names.join(", ")}。` +
        `失败原因：${failures.map((f) => `${f.name}=${f.error}`).join(" | ")}`
    );
  }

  const fallback = defaultName && map.has(defaultName) ? defaultName : map.keys().next().value;

  return {
    /** 按名字取通道；取不到返回 null（调用方自己决定报什么错）。 */
    get(name) {
      return map.get(name) || null;
    },

    /** 默认通道（下单时没指定用哪个就用它）。 */
    get default() {
      return map.get(fallback);
    },

    get defaultName() {
      return fallback;
    },

    /** 已启用的通道名。 */
    get names() {
      return [...map.keys()];
    },

    /** 已启用且配置完整（能真下单）的通道名。 */
    get readyNames() {
      return [...map.entries()].filter(([, c]) => c.ready).map(([n]) => n);
    },

    /** 初始化失败的通道（健康检查里能看到，方便排障）。 */
    get failures() {
      return failures;
    },

    /**
     * 按订单找通道。
     *
     * 订单里的 channel 为空（历史数据）时退回默认通道 —— 早期单子没这列，
     * 但那些单子都是支付宝时代下的，所以退回默认是安全的。
     */
    forOrder(order) {
      const name = order?.channel;
      if (name && map.has(name)) return map.get(name);
      return map.get(fallback);
    },
  };
}
