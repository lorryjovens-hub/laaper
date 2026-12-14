# 界面截图测试（不用手机）

改完 UI，想立刻看到长什么样 —— 不用装包、不用连手机、不用开模拟器。

```
.\tools\screenshot.ps1            # 重拍基准图
.\tools\screenshot.ps1 -Verify    # 检查界面有没有被改坏
```

跑完图在 `app/src/test/snapshots/images/`，直接打开看。

---

## 它是什么

底层是 [Paparazzi](https://github.com/cashapp/paparazzi)：把 Android 真实的渲染管线（layoutlib）搬到 JVM 上跑。

关键点是**它渲染的是真代码**，不是设计稿、不是手画的图。你写的 `AuthScreen()` 里那个 `Column`、那个 `padding(16.dp)`，被同一套布局引擎算出来，跟真机上逐像素一致。所以：

- 改了间距，图会跟着变
- 改了颜色，图会跟着变
- 写错了导致崩，测试直接失败，不用等装包到手机上才发现

代价是它只测"渲染出来的样子"，测不了点击、滑动、动画这些交互 —— 那些还得靠真机。

---

## 为什么版本卡在 alpha02

这是这个功能最花时间的地方，记下来免得下次重踩。

Paparazzi 的 jar 是 Kotlin 编译的，而 **Kotlin 编译器只能读不高于自己版本的元数据**。本项目在 Kotlin 2.1.20，所以可用窗口很窄：

| Paparazzi 版本 | 编译用 Kotlin | 本项目能用？ |
|---|---|---|
| 1.3.5 | — | ❌ 读不懂 AGP 8.7.3 的 build properties，报 `Array contains no element matching the predicate` |
| 2.0.0-alpha01 | 2.0.21 | 勉强（更老） |
| **2.0.0-alpha02** | **2.1.21** | ✅ **同一 minor，兼容** |
| 2.0.0-alpha03 ~ alpha05.1 | 2.3.0 | ❌ `Module was compiled with an incompatible version of Kotlin. The binary version of its metadata is 2.3.0, expected version is 2.1.0` |

想升到 alpha05.1，就得把**整个项目**的 Kotlin 升到 2.3.x，连带 Kotlin Compose 插件、serialization 插件一起动。为了截图这件事不值当。

真要升的话，路径是：`libs.versions.toml` 的 `kotlin = "2.3.x"` → 跑全量测试 → 确认 AGP 8.7.3 还认。

### 顺手澄清一个误判

之前以为"Paparazzi 2.x 必须 JDK 21"，还专门下了个 JDK 21。**实测是错的**：

```
Dragonwell 17.0.9  →  record 成功，30 秒出图
```

真正卡住的只有 Kotlin 元数据，跟 JVM 无关。脚本因此只要求 Java ≥ 17（AGP 8.7 的要求），不去硬找特定 JDK —— 用你本来就在用的那个就行。

---

## 为什么命令必须带 `--tests`

`recordPaparazziDebug` 默认会把 app 模块**全部**单元测试跑一遍。实测：

| 带过滤 | 耗时 | 结果 |
|---|---|---|
| 不带 | 4 分 44 秒 | 1400 个测试跑完，其中 78 个失败 → 任务判 FAILED（图其实拍出来了，但退出码是 1） |
| `--tests "*ScreenshotTest*"` | 22 秒 | 干净通过 |

那 78 个失败跟截图无关，是**改品牌名时没同步更新的老断言**：

```
ChatCopyTest > placeholderFollowsTheComposer
  expected:<回答 [Mika] 的问题> but was:<回答 [Laaper] 的问题>

StatusCopyTest > headsUpCopyForEachCombination
  expected:<系统设置 › 应用 › [Mika] › ...> but was:<... [Laaper] › ...>
```

代码从 Mika 改名成 Laaper 时，界面文案改了，测试里写死的期望值没改。这批测试目前是红的，属于项目自身的债，不影响截图 —— 但哪天要跑全量 CI，得先把它们收拾干净。

`tools/screenshot.ps1` 已经默认带好过滤，不用每次手敲。

---

## 现在覆盖了哪些界面

`app/src/test/java/com/wangzan101/mika/ui/auth/AuthScreenScreenshotTest.kt` —— 登录页两屏：

| 截图 | 场景 |
|---|---|
| `auth-1-password` | 密码登录（当前默认进来的那一屏，因为短信还是 mock 模式被关着） |
| `auth-2-phone` | 手机号 + 获取验证码（短信开通后用户看到的第一屏） |

**为什么截两屏而不是一屏**：`AuthScreen` 的初始阶段取决于后端能力 —— `supportsPhoneOtp` 为 false 直接进密码，为 true 才从手机号开始。只截一张会漏掉另一个真实分支。

测试里用了假的 `AuthBackend` 和 `SessionStore`，不碰网络、不碰 Keystore，所以能在纯 JVM 环境跑。

---

## 加一张新截图

在 `app/src/test/java/` 下任意位置建一个类名以 `ScreenshotTest` 结尾的测试：

```kotlin
class SettingsScreenshotTest {

    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(softButtons = false),
        theme = "android:Theme.Material.NoActionBar",
        showSystemUi = false,
    )

    @Test
    fun 设置首页() {
        paparazzi.snapshot(name = "settings-1-home") {
            SettingsScreen(/* 传假数据 */)
        }
    }
}
```

几点实际经验：

- **`name` 前缀自己排好序**（`settings-1-`、`settings-2-`），生成的文件名是 `<包名>_<类名>_<方法名>_<name>.png`，长了会很乱
- **依赖要能造**。Room / 网络 / Keystore 这些在 JVM 上都不存在，得像 `AuthScreenScreenshotTest` 那样用接口假实现顶掉。顶不掉的地方说明那个 Composable 耦合太重，本身值得改
- 设备用 `DeviceConfig.PIXEL_5`，想测小屏改 `PIXEL_3A`，想测折叠屏有 `FOLD`
- 想截深色/浅色两套，同一个方法里连调两次 `snapshot` 换 `theme` 即可

---

## 失败时看哪里

- **HTML 报告**：`app/build/reports/paparazzi/debug/index.html` —— 有基准图、新图、差异图的并排对比
- **Gradle 输出**：会直接写 `xxxTest > 某个用例 FAILED`
- **IDE**：Android Studio 里点 `recordPaparazziDebug` 也能跑，跑完在 Project 视图看 snapshots 目录

`-Verify` 失败的正常处理流程：

1. 打开报告看差异
2. 是想要的改动 → 跑 `.\tools\screenshot.ps1` 更新基准图，跟代码一起提交
3. 不是想要的 → 改代码，别改图

**别为了让测试变绿就直接重拍。** 基准图进版本库的意义就是让"界面悄悄变了"这件事在 diff 里现形。

---

## 基准图要不要进版本库

要。

`.gitignore` 里没有排除 `snapshots/`，这是故意的。基准图是**判定标准**，不是构建产物 —— 它必须跟着代码走，否则每个人机器上重拍一遍，`-Verify` 就永远绿，等于没有。

代价是仓库里多了两张 89 KB 的 PNG，值。

---

## 和真机测试的分工

| | Paparazzi | 真机 / androidTest |
|---|---|---|
| 布局、颜色、间距 | ✅ 快、准、无需设备 | ✅ |
| 点击、输入、导航 | ❌ | ✅ |
| 系统交互（通知、权限、Keystore） | ❌ | ✅ |
| 跑一次的成本 | 20~30 秒 | 装包 + 模拟操作，分钟级 |

用它当第一道门：改完 UI 先跑一次看长相，是对的再上真机验交互。
