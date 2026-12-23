package io.github.mangi.eta.agent.inspect

import android.content.Context
import android.content.pm.ApplicationInfo
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.core.AndroidAgentLogger

/** LSPosed 作用域推荐：一键勾选必加+推荐，敏感/不建议可手动勾选(风险确认)，一键不自动选，面板确认写入，备份回滚。 */
internal object ScopeRecommend {
    enum class Tier { MUST, RECOMMENDED, OPTIONAL, NOT_RECOMMENDED }
    data class Entry(val pkg: String, val label: String, val tier: Tier, val reason: String, val enabled: Boolean, val sensitive: Boolean = false)

    private val MUST = mapOf(
        "alook.browser" to "WebView 真 DOM", "com.coolapk.market" to "H5 真 DOM",
        "com.quark.browser" to "UC 内核真 DOM",
    )
    private val RECOMMENDED = setOf(
        "tv.danmaku.bili", "com.UCMobile", "com.baidu.netdisk", "com.dianping.v1",
        "com.ss.android.ugc.aweme", "com.tencent.mtt", "com.microsoft.emmx",
        "org.mozilla.firefox", "com.android.chrome", "com.taobao.taobao",
        "com.jingdong.app.mall", "com.xunmeng.pinduoduo", "com.sankuai.meituan",
        "com.zhihu.android", "com.sina.weibo", "com.xingin.xhs",
    )
    private val OPTIONAL = setOf(
        "com.tencent.mm", "com.tencent.mobileqq", "com.autonavi.minimap",
        "com.dragon.read", "com.xs.fm", "com.netease.cloudmusic",
    )
    private val SENSITIVE = listOf(
        "alipay", "unionpay", "bank", "icbc", "ccb", "abc", "boc", "cmb", "authenticator",
        "bitwarden", "onepassword", "keepass", "gov", "wallet", "pay",
    )

    fun isSensitive(pkg: String): Boolean {
        val p = pkg.lowercase()
        return SENSITIVE.any { p.contains(it) } || pkg in AppInspectPolicy.DEFAULT_SENSITIVE_PACKAGES
    }

    fun scan(context: Context, enabled: Set<String>): List<Entry> {
        val pm = context.packageManager
        return pm.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .map { info ->
                val pkg = info.packageName
                val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(pkg)
                val (tier, reason) = when {
                    isSensitive(pkg) -> Tier.NOT_RECOMMENDED to "敏感应用，可手动勾选，风险自担"
                    pkg in MUST -> Tier.MUST to MUST.getValue(pkg)
                    pkg in RECOMMENDED -> Tier.RECOMMENDED to "WebView/H5 内容多，内桥收益高"
                    pkg in OPTIONAL -> Tier.OPTIONAL to "可选，谨慎启用"
                    else -> Tier.NOT_RECOMMENDED to "无明显内桥收益"
                }
                Entry(pkg, label, tier, reason, pkg in enabled, isSensitive(pkg))
            }
            .sortedWith(compareBy({ it.tier.ordinal }, { it.label }))
    }

    private fun root(cmd: String): BoundedRootCommandExecutor.Result =
        BoundedRootCommandExecutor(AndroidAgentLogger).use { it.execute(cmd, 10_000L, 128 * 1024) }

    fun readEnabled(modulePkg: String): Set<String> {
        val res = root(
            "sqlite3 /data/adb/lspd/config/modules_config.db " +
                "\"SELECT app_pkg_name FROM scope WHERE module_pkg_name='$modulePkg';\"",
        )
        if (!res.ok) return emptySet()
        return res.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /** 面板确认后写入：备份、事务插入、读回确认，失败自动回滚。返回新增数或错误。 */
    fun writeScope(modulePkg: String, pkgs: List<String>): Result<Int> {
        val safe = pkgs.filter { it.matches(Regex("[A-Za-z0-9_.]+")) } // 敏感由用户手动勾选+风险确认后自由选择
        if (safe.isEmpty()) return Result.success(0)
        val backup = "/data/adb/lspd/config/modules_config.db.bak.eta-scope"
        val values = safe.joinToString(",") { "('$modulePkg','$it',0)" }
        val cmd = "cp /data/adb/lspd/config/modules_config.db $backup && " +
            "sqlite3 /data/adb/lspd/config/modules_config.db " +
            "\"INSERT OR IGNORE INTO scope(module_pkg_name,app_pkg_name,user_id) VALUES $values;\""
        val res = root(cmd)
        if (!res.ok) {
            root("cp $backup /data/adb/lspd/config/modules_config.db")
            return Result.failure(IllegalStateException(res.stderr.ifBlank { "写入失败已回滚" }))
        }
        val after = readEnabled(modulePkg)
        val added = safe.count { it in after }
        return Result.success(added)
    }

    fun rollback(): Boolean =
        root("cp /data/adb/lspd/config/modules_config.db.bak.eta-scope /data/adb/lspd/config/modules_config.db").ok
}
