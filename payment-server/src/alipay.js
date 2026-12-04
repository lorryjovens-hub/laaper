// 兼容层。
//
// 这些工具函数本来住在这里，现在搬到了 `channels/base.js`（所有通道共用）。
// 但有好几个文件还在从 `./alipay.js` 导入，所以保留这个文件做转发，
// 避免一次性改遍所有引用。
//
// 新代码请直接从 `channels/base.js` 导入 —— 那才是它们真正的家。
// 等所有引用都迁完后，这个文件就可以删了。

export {
  normalizeAmountText,
  amountEquals,
  toCents,
  fromCents,
  newOutTradeNo,
  PaymentChannel,
  assertChannel,
} from "./channels/base.js";

// 支付宝要求的时间戳格式：yyyy-MM-dd HH:mm:ss（不是 ISO）。
// 只有支付宝通道需要它，放这里是因为它曾经在这个文件里。
export { formatTimestamp as formatAlipayTimestamp } from "./channels/alipay.js";
export { createSdk } from "./channels/alipay.js";
