import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // Laaper 新增：account 包的 @Serializable 会话模型需要序列化编译器插件
    // （上游 app 模块没有用到 @Serializable，只有 core 模块启用了该插件）
    alias(libs.plugins.kotlin.serialization)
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

android {
    namespace = "com.wangzan101.mika"
    compileSdk = 36

    defaultConfig {
        // Laaper 自己的安装身份。namespace(代码包名)保持上游值不动:
        // 改包名要动 1300+ 个文件路径与 package 声明，风险远大于收益，
        // 而 applicationId 才是安装身份（与 Mika 共存、独立签名与存储）。
        applicationId = "org.laap.laaper"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        buildConfigField("String", "UPSTREAM_NAME", "\"Mika\"")
        buildConfigField("String", "UPSTREAM_AUTHOR", "\"wangzan101\"")
        // Supabase 配置（来自 local.properties；缺失时为空串，App 自动退化为纯本地模式）
        buildConfigField("String", "SUPABASE_URL", "\"${localProps.getProperty("supabase.url") ?: ""}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${localProps.getProperty("supabase.anonKey") ?: ""}\"")
        buildConfigField("String", "SUPABASE_PROJECT_REF", "\"${localProps.getProperty("supabase.projectRef") ?: ""}\"")

        // LAAP 统一身份（主站账号）。默认就走这条：一份账号通行官网 / 网关 / App。
        // 想切回旧的 Supabase 路径：local.properties 里写 laaper.auth.backend=supabase
        buildConfigField("String", "LAAP_ACCOUNT_BACKEND", "\"${localProps.getProperty("laaper.auth.backend") ?: "laap"}\"")
        buildConfigField("String", "LAAP_AUTH_API", "\"${localProps.getProperty("laap.auth.api") ?: "https://www.laap.cn/api/v1/auth"}\"")  // 支付服务端地址（来自 local.properties，例如 http://192.168.10.167:8787）。
  // 为空时订阅页会提示「未配置支付服务」，不会假装能付款。
  buildConfigField("String", "PAYMENT_BASE", "\"${localProps.getProperty("payment.baseUrl") ?: ""}\"")
  // 下单接口的 Bearer token（与服务端 PAY_API_TOKEN 一致）。
  // 注意：这不是密钥，它只防未授权调用；真正防伪的是服务端验签。
  buildConfigField("String", "PAYMENT_TOKEN", "\"${localProps.getProperty("payment.token") ?: ""}\"")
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
