// 配置：全部从环境变量读，启动时强校验。
//
// 为什么不在代码里给默认值：默认值会让「忘了配生产密钥」变成「静默用了沙箱」，
// 那是最危险的一类故障 —— 看起来能跑，钱收不到。所以缺关键项直接拒绝启动。

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, resolve } from "node:path";

const __dirname = dirname(fileURLToPath(import.meta.url));
export const PROJECT_ROOT = resolve(__dirname, "..");

/** 产品价格表 —— 服务端唯一真源。
 *
 * 客户端只传 productId，价格永远从这张表取。
 * 传 total_amount 进来的请求一律忽略，这是防「改价格」的最低要求。
 */
export const PRODUCTS = Object.freeze({
  month: { id: "month", amount: "9.00", subject: "Laaper 月度会员" },
  year: { id: "year", amount: "99.00", subject: "Laaper 年度会员" },
  lifetime: { id: "lifetime", amount: "299.00", subject: "Laaper 永久会员" },
});

function env(name, fallback = "") {
  const v = process.env[name];
  return (v == null ? fallback : String(v)).trim();
}

/** 读密钥：支持直接给值，也支持给文件路径（生产推荐路径，避免密钥进环境变量列表）。 */
function envSecret(valueName, fileEnvName) {
  const direct = env(valueName);
  if (direct) return direct;
  const file = env(fileEnvName);
  if (!file) return "";
  try {
    return readFileSync(file, "utf8").trim();
  } catch {
    return "";
  }
}

/**
 * 运行时配置。
 *
 * sandbox=true 时网关用沙箱地址；生产必须显式 ALIPAY_SANDBOX=0 且提供生产密钥。
 * 网关**不做默认值推导** —— 文档要求生产网关不能作为沙箱默认值，反之亦然。
 */
export function loadConfig({ requireKeys = true } = {}) {
  const sandbox = env("ALIPAY_SANDBOX", "1") !== "0";
  const cfg = {
    port: Number(env("PORT", "8787")),
    sandbox,
    // 沙箱与生产共用控制流，只切换配置
    gateway: env(
      "ALIPAY_GATEWAY",
      sandbox
        ? "https://openapi-sandbox.dl.alipaydev.com/gateway.do"
        : "https://openapi.alipay.com/gateway.do"
    ),
    appId: env("ALIPAY_APP_ID"),
    // 非 Java 语言用 PKCS#1（appPrivatePkcsKey），且**不加 PEM 头尾**
    privateKey: envSecret("ALIPAY_PRIVATE_KEY", "ALIPAY_PRIVATE_KEY_FILE"),
    alipayPublicKey: envSecret("ALIPAY_PUBLIC_KEY", "ALIPAY_PUBLIC_KEY_FILE"),
    sellerId: env("ALIPAY_SELLER_ID"),
    sellerEmail: env("ALIPAY_SELLER_EMAIL"),
    // notify_url 可选：没有公网 HTTPS 地址时省略，由服务端主动查单兜底
    notifyUrl: env("ALIPAY_NOTIFY_URL"),
    dbPath: env("DB_PATH", resolve(PROJECT_ROOT, "data", "laaper-payment.db")),

    // ── 应用标识（多应用共用一套账本时的隔离维度）─────
    // 一个支付服务可以服务多个应用。账本靠这个字段区分，
    // 对账时 kemo 看不到 Laaper 的订单。
    appName: env("APP_NAME", "laaper"),

    // 订单号前缀（避免不同应用的订单号看起来一样）
    orderPrefix: env("ORDER_PREFIX", (env("APP_NAME", "laaper") || "laaper").slice(0, 4).toUpperCase()),

    // ── Supabase（订阅权益同步）───────────────────────
    // 用 service_role key：要写别人的订阅行，anon key 会被 RLS 拦。
    // 没配也能跑 —— 只是权益不同步到云端，订单仍会记为本机已付。
    supabaseUrl: env("SUPABASE_URL").replace(/\/$/, ""),
    supabaseServiceKey: envSecret("SUPABASE_SERVICE_KEY", "SUPABASE_SERVICE_KEY_FILE"),

    // 下单接口的鉴权：没配时只监听回环、不校验（本地开发）；
    // 生产必须配，否则谁都能白下单。
    apiToken: env("PAY_API_TOKEN"),
  };

  if (requireKeys) {
    const missing = [];
    if (!cfg.appId) missing.push("ALIPAY_APP_ID");
    if (!cfg.privateKey) missing.push("ALIPAY_PRIVATE_KEY / ALIPAY_PRIVATE_KEY_FILE");
    if (!cfg.alipayPublicKey) missing.push("ALIPAY_PUBLIC_KEY / ALIPAY_PUBLIC_KEY_FILE");
    if (missing.length) {
      throw new Error(
        `缺少必要配置：${missing.join("、")}。\n` +
          `沙箱请用 .env 提供沙箱应用的 appId、应用私钥（PKCS#1）、支付宝公钥；` +
          `生产环境请确认这三项属于同一套生产应用。`
      );
    }
    if (!cfg.sandbox && !cfg.gateway.includes("openapi.alipay.com")) {
      throw new Error("ALIPAY_SANDBOX=0 但 ALIPAY_GATEWAY 不是生产网关，拒绝启动。");
    }
  }
  return cfg;
}

/** 脱敏：日志里永远不出现完整密钥。 */
export function mask(s) {
  if (!s) return "(空)";
  if (s.length <= 8) return "*".repeat(s.length);
  return `${s.slice(0, 4)}…${s.slice(-4)}（${s.length} 字符）`;
}
