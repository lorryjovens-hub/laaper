import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // Laaper 新增：account 包的 @Serializable 会话模型需要序列化编译器插件
    // （上游 app 模块没有用到 @Serializable，只有 core 模块启用了该插件）
    alias(libs.plugins.kotlin.serialization)
    // 截图测试：把 Compose 界面在 JVM 上渲染成 PNG，不需要手机/模拟器。
    // 用 2.0.0-alpha02 而不是最新的 alpha05.1，原因是 Kotlin 元数据版本（详见 libs.versions.toml）。
    // JDK 17 实测可用，不强制 21。
    alias(libs.plugins.paparazzi)
}

// 关于页上的构建编号:当前提交的短哈希;没有 git(如从源码包编译)时写 dev
val gitHash: String = runCatching {
    providers.exec { commandLine("git", "rev-parse", "--short=7", "HEAD") }.standardOutput.asText.get().trim()
}.getOrNull()?.takeIf { it.isNotEmpty() } ?: "dev"

/**
 * 本地构建配置：Supabase 项目地址与 anon key 从 local.properties 读。
 *
 * 为什么不写死在代码里：anon key 虽然设计上可公开（配合 RLS 使用），
 * 但项目地址 + key 组合属于环境配置，写死会导致“开发环境构建出的包也能连生产库”。
 * local.properties 已在 .gitignore 里，不会被提交。
 */
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

/**
 * 构参：优先 local.properties，其次环境变量。
 *
 * CI（GitHub Actions）里没有 local.properties（它被 gitignore 了），只能靠环境变量注入。
 * 本地开发反过来：写 local.properties 更方便。两边都能用，不用在构建脚本里写 if (isCI)。
 */
fun configOf(propKey: String, envKey: String): String? =
    localProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }

/**
 * 版本号。
 *
 * 默认值是本地开发用的；发版时 CI 传 -PciVersionCode=N -PciVersionName=X.Y.Z 覆盖。
 * 为什么不在 CI 里 sed 改源码：改源码会让提交哈希与构建产物对不上，
 * 而且回写文件容易在并发构建时互相踩。
 */
val buildVersionCode: Int =
    providers.gradleProperty("ciVersionCode").orNull?.toIntOrNull() ?: 1
val buildVersionName: String =
    providers.gradleProperty("ciVersionName").orNull?.takeIf { it.isNotBlank() } ?: "0.1.0"

/**
 * 发布签名。
 *
 * 找 keystore.properties（本地）或环境变量（CI）。都没有时退回 debug 签名——
 * 这样本地 `./gradlew assembleRelease` 仍能出一个能装的包。
 *
 * ⚠️ 两边签名必须一致，否则自动更新装不上去（Android 拒绝不同签名的覆盖安装）。
 */
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val releaseStoreFile: String? =
    keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
        ?: System.getenv("LAAPER_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val hasReleaseKeystore = releaseStoreFile != null && rootProject.file(releaseStoreFile).exists()

android {
    namespace = "com.wangzan101.mika"
    compileSdk = 36

    /**
     * 发布签名。
     *
     * 只有真存在 keystore 时才创建这个配置，不然 Gradle 会在配置阶段就去读
     * 一个不存在的文件而直接失败（本地没配密钥的人连 debug 都编不了）。
     */
    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = keystoreProps.getProperty("storePassword")
                    ?: System.getenv("LAAPER_KEYSTORE_PASSWORD")
                keyAlias = keystoreProps.getProperty("keyAlias")
                    ?: System.getenv("LAAPER_KEY_ALIAS")
                keyPassword = keystoreProps.getProperty("keyPassword")
                    ?: System.getenv("LAAPER_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        // Laaper 自己的安装身份。namespace(代码包名)保持上游值不动:
        // 改包名要动 1300+ 个文件路径与 package 声明，风险远大于收益，
        // 而 applicationId 才是安装身份（与 Mika 共存、独立签名与存储）。
        applicationId = "org.laap.laaper"
        minSdk = 30
        targetSdk = 35
        versionCode = buildVersionCode
        versionName = buildVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        buildConfigField("String", "UPSTREAM_NAME", "\"Mika\"")
        buildConfigField("String", "UPSTREAM_AUTHOR", "\"wangzan101\"")
        // Supabase 配置（本地读 local.properties，CI 读环境变量；都缺时为空串，App 退化为纯本地模式）
        buildConfigField("String", "SUPABASE_URL", "\"${configOf("supabase.url", "SUPABASE_URL") ?: ""}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${configOf("supabase.anonKey", "SUPABASE_ANON_KEY") ?: ""}\"")
        buildConfigField("String", "SUPABASE_PROJECT_REF", "\"${configOf("supabase.projectRef", "SUPABASE_PROJECT_REF") ?: ""}\"")

        // 账号后端选择：lcm（默认，小黄云）/ laap（主站 Convex）/ supabase（已失效，仅为兼容保留）
        // 默认切到 lcm 是因为：Supabase 项目域名已不存在，laap.cn 那套没有手机验证码。
        buildConfigField("String", "LAAP_ACCOUNT_BACKEND", "\"${configOf("laaper.auth.backend", "LAAP_ACCOUNT_BACKEND") ?: "lcm"}\"")
        buildConfigField("String", "LAAP_AUTH_API", "\"${configOf("laap.auth.api", "LAAP_AUTH_API") ?: "https://www.laap.cn/api/v1/auth"}\"")
        // 小黄云（Cloudflare Pages Functions + D1）上的账号服务。
        // 能力最全：手机验证码 + 密码 + 统一登录（用户名/邮箱/手机号都行）。
        buildConfigField("String", "LCM_AUTH_API", "\"${configOf("lcm.auth.api", "LCM_AUTH_API") ?: "https://www.mobile.laap.cn/api/auth"}\"")
        // 手机验证码登录开关。默认 false：服务端现在跑在 mock 短信模式，
        // 验证码会明文回显在响应里（debugCode），开了等于任何人知道手机号就能登别人账号。
        // 配好真短信（服务端 SMS_PROVIDER=aliyun）后把它改成 true 即可。
        buildConfigField("boolean", "LCM_PHONE_LOGIN_ENABLED", "${configOf("lcm.phoneLogin", "LCM_PHONE_LOGIN_ENABLED") ?: "false"}")  // 支付服务端地址（来自 local.properties，例如 http://192.168.10.167:8787）。
  // 为空时订阅页会提示「未配置支付服务」，不会假装能付款。
  buildConfigField("String", "PAYMENT_BASE", "\"${configOf("payment.baseUrl", "PAYMENT_BASE") ?: ""}\"")
  // 下单接口的 Bearer token（与服务端 PAY_API_TOKEN 一致）。
  // 注意：这不是密钥，它只防未授权调用；真正防伪的是服务端验签。
  buildConfigField("String", "PAYMENT_TOKEN", "\"${configOf("payment.token", "PAYMENT_TOKEN") ?: ""}\"")
        // 关于页版本号后的 Beta 标记;出正式版时改成 false
        buildConfigField("boolean", "BETA", "true")
    }

    // 沙箱程序只有 arm64 版本(jniLibs/arm64-v8a);APK 不限 ABI,别的设备照常安装、显示「此设备不支持沙箱」。
    // 沙箱程序要从 nativeLibraryDir 直接执行,安装时必须解到磁盘
    packaging { jniLibs { useLegacyPackaging = true } }

    // 发布用的包(perf、release)按架构再出一份:除了全架构包,另出只带 arm64-v8a 原生库的小包。
    // 两个包代码、资源、版本号、签名都一样,只差 lib/ 下的其他架构;各自是完整 APK,不是一起安装的拆分包。
    // 产物:app-universal-<类型>.apk、app-arm64-v8a-<类型>.apk。拆分对所有构建类型生效,
    // 所以只在这次构建要出 perf/release 包时打开,单独构建调试包时产物仍是 app-debug.apk。
    splits {
        abi {
            isEnable = gradle.startParameter.taskNames.any { Regex("(?i)(perf|release)").containsMatchIn(it) }
            reset()
            include("arm64-v8a")
            isUniversalApk = true
        }
    }
    // 自带的运行环境(assets/runtime/rootfs.tar.xz,tools/sandbox/build-runtime.py 生成)已是 xz,不再压一遍
    androidResources { noCompress += "xz" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 评测任务集(仓库根目录 eval/tasks)打进测试包的 assets,真机评测跑器从那里读题
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("eval/tasks"))

    buildTypes {
        // 发布版：有 keystore 就用真签名，没有就退回 debug。
        //
        // 为什么必须有签名：Android 拒绝用不同签名覆盖安装已装应用。
        // 自动更新靠的就是“同一个签名 + 更高 versionCode”，缺一样就装不上去。
        getByName("release") {
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }

        // 真机验收时并排安装,保留发行版和用户数据;默认构建标识不变。
        if (providers.gradleProperty("devInstall").isPresent) getByName("debug") {
            applicationIdSuffix = ".dev"
            resValue("string", "app_name", "Laaper Dev")
        }
        // 看流畅度用的包:和发布版一样不可调试(调试包不做预先编译,界面慢好几倍,手感不作数),
        // 用本机调试签名,能直接覆盖调试包、保留数据;可被性能工具采样。./gradlew :app:assemblePerf
        create("perf") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isProfileable = true
            matchingFallbacks += "release"
        }
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.protobuf.lite)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.xz)
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    // 两种识别模型都随 APK 安装；首次使用不依赖 Play 服务下载。
    implementation(libs.mlkit.text.recognition)
    implementation(libs.mlkit.text.recognition.chinese)
  // 支付宝 App 支付 SDK（官方 Maven Central 发布，含收银台调起与结果回调）
  implementation(libs.alipay.sdk)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Paparazzi 渲染 Compose 需要 tooling（它提供了 Preview/Composition 的运行时支撑）
    testImplementation(libs.compose.ui.tooling)
    // 沙箱路径契约(core 的 testFixtures):AndroidSandbox 在 JVM 与真机上都跑同一套
    testImplementation(testFixtures(project(":core")))
    androidTestImplementation(testFixtures(project(":core")))

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.junit)
}

// LicensesTest 读仓库的 licenses/THIRD_PARTY_NOTICES.md:让它参与测试的增量判断
tasks.withType<Test>().configureEach {
    inputs.file(rootProject.file("licenses/THIRD_PARTY_NOTICES.md")).withPropertyName("thirdPartyNotices")
}
