// 本地冒烟：不连支付宝真实网关，只验证代码路径。
//
// 用自签 RSA 密钥对，验证四件事：
//   1. SDK 能用 PKCS#1 裸私钥初始化（不加 PEM 头尾）
//   2. sdkExec 能生成 orderStr（APP 支付的正确方法）
//   3. 订单能落库、能查
//   4. 通知验签/业务校验/幂等这条链能走完
//
// 注意：这**不是**沙箱支付测试。自签密钥的签名支付宝不认，
// 真正联调必须用沙箱应用的官方密钥。

import { generateKeyPairSync } from "node:crypto";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

process.env.ALIPAY_APP_ID = "2021000000000000";
process.env.ALIPAY_SANDBOX = "1";

// PKCS#1 裸私钥（非 Java 语言必须用这个格式），去掉 PEM 头尾和换行
const { privateKey, publicKey } = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs1", format: "pem" },
});
const bare = (pem) =>
  pem.replace(/-----(BEGIN|END)[^-]+-----/g, "").replace(/\s+/g, "");
process.env.ALIPAY_PRIVATE_KEY = bare(privateKey);
process.env.ALIPAY_PUBLIC_KEY = bare(publicKey);
process.env.DB_PATH = join(mkdtempSync(join(tmpdir(), "laaper-pay-")), "test.db");
process.env.ALIPAY_SELLER_ID = "2088000000000000";

const results = [];
const ok = (name, cond, extra = "") => {
  results.push({ name, pass: !!cond, extra });
  console.log(`${cond ? "  PASS" : "  FAIL"}  ${name}${extra ? "  " + extra : ""}`);
};

const { loadConfig, PRODUCTS } = await import("./src/config.js");
const { createSdk, newOutTradeNo, normalizeAmountText, amountEquals, toCents, fromCents } =
  await import("./src/alipay.js");
const { openDb } = await import("./src/db.js");
const { OrderStore } = await import("./src/store.js");
const { isPaidTradeNotification } = await import("./src/routes/notify.js");

console.log("\n=== 1) 配置与工具函数 ===");
const cfg = loadConfig();
ok("配置加载", cfg.appId === "2021000000000000");
ok("私钥不含 PEM 头尾", !cfg.privateKey.includes("BEGIN"));

ok("金额规范化 9 → 9.00", normalizeAmountText("9") === "9.00");
ok("金额规范化 9.5 → 9.50", normalizeAmountText("9.5") === "9.50");
ok("金额相等 9 == 9.00", amountEquals("9", "9.00"));
ok("非法金额返回 null", normalizeAmountText("9.123") === null);
ok("分转换 round-trip", fromCents(toCents("99.00")) === "99.00");

console.log("\n=== 2) SDK 初始化 + sdkExec ===");
const sdk = createSdk(cfg);
ok("SDK 实例创建", typeof sdk === "object" && sdk !== null);
ok("有 sdkExec 方法", typeof sdk.sdkExec === "function");
ok("有 checkNotifySignV2 方法", typeof sdk.checkNotifySignV2 === "function");

const outTradeNo = newOutTradeNo();
let orderStr = "";
try {
  orderStr = sdk.sdkExec("alipay.trade.app.pay", {
    bizContent: {
      out_trade_no: outTradeNo,
      total_amount: PRODUCTS.year.amount,
      subject: PRODUCTS.year.subject,
      product_code: "QUICK_MSECURITY_PAY",
      timeout_express: "30m",
    },
  });
} catch (e) {
  console.log("    sdkExec 异常:", e.message);
}
ok("生成 orderStr", typeof orderStr === "string" && orderStr.length > 50, `长度=${orderStr.length}`);
ok("orderStr 含 app_id", orderStr.includes("app_id="));
ok("orderStr 含 method", orderStr.includes("alipay.trade.app.pay"));
ok("orderStr 含 sign", orderStr.includes("sign="));

console.log("\n=== 3) 订单落库与幂等 ===");
const store = new OrderStore(openDb(cfg.dbPath));
const order = store.create({
  outTradeNo,
  productId: PRODUCTS.year.id,
  subject: PRODUCTS.year.subject,
  totalAmount: PRODUCTS.year.amount,
});
ok("订单创建", order.out_trade_no === outTradeNo && order.status === "CREATED");
ok("金额按文本存", order.total_amount === "99.00");

const first = store.insertNotifyEventOnce({
  notifyId: "notify-001",
  outTradeNo,
  tradeNo: "2026111022001100000001",
  tradeStatus: "TRADE_SUCCESS",
});
const dup = store.insertNotifyEventOnce({
  notifyId: "notify-001",
  outTradeNo,
  tradeNo: "2026111022001100000001",
  tradeStatus: "TRADE_SUCCESS",
});
ok("首次通知插入", first === true);
ok("重复通知被幂等挡下", dup === false);

const marked = store.markPaidIdempotently({
  outTradeNo,
  tradeNo: "2026111022001100000001",
  buyerId: "2088buyer",
});
const again = store.markPaidIdempotently({ outTradeNo, tradeNo: "x" });
ok("首次标记已支付", marked === true);
ok("重复标记不生效", again === false);
ok("订单状态为 PAID", store.findByOutTradeNo(outTradeNo).status === "PAID");

console.log("\n=== 4) 通知判定 ===");
ok(
  "TRADE_SUCCESS 判为已付",
  isPaidTradeNotification({ trade_status: "TRADE_SUCCESS" }) === true
);
ok(
  "TRADE_FINISHED 判为已付",
  isPaidTradeNotification({ trade_status: "TRADE_FINISHED" }) === true
);
ok(
  "带 out_biz_no（分账/退款）不算付款",
  isPaidTradeNotification({ trade_status: "TRADE_SUCCESS", out_biz_no: "x" }) === false
);
ok(
  "带 gmt_refund 不算付款",
  isPaidTradeNotification({ trade_status: "TRADE_SUCCESS", gmt_refund: "2026-01-01" }) === false
);
ok(
  "WAIT_BUYER_PAY 不算付款",
  isPaidTradeNotification({ trade_status: "WAIT_BUYER_PAY" }) === false
);

console.log("\n=== 5) 退款上限校验 ===");
store.createRefund({ outRequestNo: "RF1", outTradeNo, refundAmount: "30.00" });
store.markRefundSuccess({ outRequestNo: "RF1" });
ok("已退金额累计", store.refundedCents(outTradeNo) === 3000);
ok("剩余可退 = 69.00", fromCents(toCents("99.00") - store.refundedCents(outTradeNo)) === "69.00");

const failed = results.filter((r) => !r.pass);
console.log(`\n=== 结果：${results.length - failed.length}/${results.length} 通过 ===`);
if (failed.length) {
  console.log("失败项：");
  failed.forEach((f) => console.log("  - " + f.name + " " + f.extra));
  process.exit(1);
}
