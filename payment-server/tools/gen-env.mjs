// 生成 .env（临时自签密钥，仅供链路验证）。
// 真实支付前必须换成支付宝沙箱/生产的 appId + 应用私钥（PKCS#1）+ 支付宝公钥。

import { generateKeyPairSync } from "node:crypto";
import { readFileSync, writeFileSync, existsSync } from "node:fs";

const { privateKey, publicKey } = generateKeyPairSync("rsa", {
  modulusLength: 2048,
  publicKeyEncoding: { type: "spki", format: "pem" },
  privateKeyEncoding: { type: "pkcs1", format: "pem" },
});
const bare = (p) => p.replace(/-----(BEGIN|END)[^-]+-----/g, "").replace(/\s+/g, "");

const statePath = "D:/LAAP/_state/laaper-payment.json";
if (!existsSync(statePath)) {
  console.error("找不到 " + statePath + "，先跑一次上面的 token 生成");
  process.exit(1);
}
const token = JSON.parse(readFileSync(statePath, "utf8")).payApiToken;

const lines = [
  "# ⚠️ 临时自签密钥 —— 仅供链路验证。",
  "# 真实支付前替换成支付宝沙箱/生产的 appId + 应用私钥(PKCS#1) + 支付宝公钥。",
  "PORT=8787",
  "ALIPAY_SANDBOX=1",
  "ALIPAY_APP_ID=2021000000000000",
  "ALIPAY_PRIVATE_KEY=" + bare(privateKey),
  "ALIPAY_PUBLIC_KEY=" + bare(publicKey),
  "ALIPAY_SELLER_ID=2088000000000000",
  "PAY_API_TOKEN=" + token,
  "",
];
writeFileSync(".env", lines.join("\n"), "utf8");
console.log("  ✓ .env 已写入（临时密钥 + 真实 token）");
