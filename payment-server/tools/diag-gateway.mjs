// 排查：直接调支付宝网关，看 40002 的完整响应。
//
// 40002 = Invalid Arguments，但支付宝只给这一个通用码，
// 真正的线索在 sub_code / sub_msg 里。必须看完整响应才能判断是
// 参数不对、应用没开通产品、还是网关用错了。

import { readFileSync } from "node:fs";
import { AlipaySdk } from "alipay-sdk";

const env = {};
for (const line of readFileSync(".env", "utf8").split(/\r?\n/)) {
  const m = line.match(/^([A-Z_]+)=(.*)$/);
  if (m) env[m[1]] = m[2];
}

const SANDBOX = "https://openapi-sandbox.dl.alipaydev.com/gateway.do";
const PROD = "https://openapi.alipay.com/gateway.do";

function makeSdk(gateway) {
  return new AlipaySdk({
    appId: env.ALIPAY_APP_ID,
    privateKey: env.ALIPAY_PRIVATE_KEY,
    alipayPublicKey: env.ALIPAY_PUBLIC_KEY,
    gateway,
    signType: "RSA2",
  });
}

const outTradeNo = process.argv[2] || "LAAP20261110143656A410430D";

for (const [name, gateway] of [["沙箱网关", SANDBOX], ["生产网关", PROD]]) {
  console.log(`\n=== ${name} (${gateway}) ===`);
  const sdk = makeSdk(gateway);
  try {
    const r = await sdk.exec("alipay.trade.query", {
      bizContent: { out_trade_no: outTradeNo },
    });
    console.log("  响应:", JSON.stringify(r, null, 2).split("\n").join("\n  "));
  } catch (e) {
    console.log("  异常:", e.message);
    // SDK 抛错时可能带原始响应
    const raw = e.response || e.data || e;
    try {
      console.log("  详情:", JSON.stringify(raw, null, 2).split("\n").slice(0, 25).join("\n  "));
    } catch {
      console.log("  详情: (无法序列化)");
    }
  }
}

// 再看一下下单（本地签名，不联网）—— 确认签名本身没问题
console.log("\n=== 本地下单签名（不联网）===");
const sdk = makeSdk(SANDBOX);
const orderStr = await sdk.sdkExec("alipay.trade.app.pay", {
  bizContent: {
    out_trade_no: "LAAPSIGNTEST" + Date.now(),
    total_amount: "0.01",
    subject: "签名测试",
    product_code: "QUICK_MSECURITY_PAY",
  },
});
console.log("  签名成功，orderStr 长度:", orderStr.length);
console.log("  含 sign:", orderStr.includes("sign="));
console.log("  app_id 参数:", /app_id=([^&]+)/.exec(orderStr)?.[1]);
