package com.wangzan101.mika.about

import java.net.URLEncoder

/**
 * Laaper 对外的地址都在这里:仓库、问题、上游、检查更新来源。换地址只改这一处。
 *
 * 上游署名（Apache-2.0 第 4 条要求保留）:
 *   Mika — Copyright 2026 wangzan101 — https://github.com/wangzan101/Mika
 * 本应用是 Mika 的修改版，不是 Mika 官方发行版。
 */
object MikaLinks {
    /** 本应用自己的仓库。上线前按实际地址改这一行。 */
    const val REPO = "https://github.com/lorryjovens-hub/Laaper"
    const val REPO_LABEL = "github.com/lorryjovens-hub/Laaper"
    const val README = "$REPO#readme"
    const val RELEASES = "$REPO/releases"
    const val NEW_ISSUE = "$REPO/issues/new"

    /** 上游项目：只作署名与致谢，不参与更新检查。 */
    const val UPSTREAM_REPO = "https://github.com/wangzan101/Mika"
    const val UPSTREAM_LABEL = "github.com/wangzan101/Mika"
    const val UPSTREAM_AUTHOR = "wangzan101"

    /**
     * 检查更新只问本应用自己的发布页。
     * 注意：**绝不能指向上游 Mika 的 releases**——那会把 Mika 官方包当成本应用的更新装进来，
     * 覆盖 Laaper 并串到别人的签名与数据上。
     */
    const val LATEST_RELEASE_API = "https://api.github.com/repos/lorryjovens-hub/Laaper/releases/latest"

    /** 上游致谢页（关于页里显示，满足 Apache-2.0 的署名要求）。 */
    const val NOTICE_URL = "$UPSTREAM_REPO/blob/main/NOTICE"

    // --- 关注入口 ---
    // 常量名沿用上游的 X / X_HANDLE / X_GROUP（界面层已经引用），值改为 LAAP 自己的入口。
    // TODO(laaper): 后续把 AboutScreen 里这几处改成 FOLLOW_URL 一类的名字，这里再删掉旧的。
    const val X = "https://www.laap.cn"
    const val X_HANDLE = "laap.cn"
    /** 社区入口：原上游是 X 群聊，这里改到 LAAP 社区。 */
    const val X_GROUP = "https://www.laap.cn"

    /** 反馈时预先填进问题模板的设备与版本信息。 */
    data class Device(
        val manufacturer: String,
        val model: String,
        val androidRelease: String,
        val sdk: Int,
        val versionName: String,
        val build: String,
    )

    /** 问题模板 .github/ISSUE_TEMPLATE/bug_report.yml;仓库关了空白问题,反馈必须指向模板。 */
    const val BUG_TEMPLATE = "bug_report.yml"

    /** 预先填进问题模板的字段(键是模板里的字段 id):Mika 版本、机型、安卓版本。 */
    fun issueFields(d: Device): Map<String, String> {
        return linkedMapOf(
            "mika-version" to "${d.versionName} (${d.build})",
            "model" to com.wangzan101.mika.core.device.DeviceIdentity.modelName(d.manufacturer, d.model),
            "system" to "${d.androidRelease} (SDK ${d.sdk})",
        )
    }

    /** 新建问题的地址:打开问题模板并预填字段;参数按 URL 编码(空格写成 %20)。 */
    fun issueUrl(d: Device): String =
        "$NEW_ISSUE?template=$BUG_TEMPLATE&" + issueFields(d).entries.joinToString("&") { (k, v) -> "$k=${encode(v)}" }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
