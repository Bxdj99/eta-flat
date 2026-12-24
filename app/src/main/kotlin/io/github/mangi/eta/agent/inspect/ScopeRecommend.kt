package io.github.mangi.eta.agent.inspect

import android.content.Context
import android.content.pm.ApplicationInfo
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.util.zip.ZipFile

/** LSPosed 作用域推荐：动态扫描已装应用，按 APK 特征(WebView/XWalk/Flutter/RN/Compose/H5/uniapp/小程序)
 *  + 已知应用库评分分级，与 Muse 模块同口径。一键勾选必加+推荐，敏感/不建议可手动勾选(风险确认)，
 *  一键不自动选敏感，面板确认写入，备份回滚。 */
internal object ScopeRecommend {
    enum class Tier { MUST, RECOMMENDED, OPTIONAL, NOT_RECOMMENDED }
    data class Entry(val pkg: String, val label: String, val tier: Tier, val reason: String, val enabled: Boolean, val sensitive: Boolean = false)

    private data class Known(val popularity: Int, val features: Set<String>, val tier: Tier?, val risk: String, val reason: String)

    private val KNOWN: Map<String, Known> = mapOf(
        "alook.browser" to Known(85, setOf("browser","webview","h5"), Tier.MUST, "", "浏览器 H5 页面多，真 DOM 收益最高（已验证）"),
        "com.quark.browser" to Known(80, setOf("browser","webview","h5"), Tier.MUST, "", "浏览器/搜索 H5 多，无障碍弱，真 DOM 收益高"),
        "com.UCMobile" to Known(70, setOf("browser","webview","h5"), Tier.RECOMMENDED, "", "浏览器 H5 多，真 DOM 收益高"),
        "com.kiwibrowser.browser" to Known(55, setOf("browser","webview","h5"), Tier.RECOMMENDED, "", "Chromium 浏览器，H5 真 DOM 有收益"),
        "com.android.chrome" to Known(75, setOf("browser","h5"), Tier.OPTIONAL, "caution", "Chrome 自带调试通道，内桥收益有限"),
        "org.mozilla.firefox" to Known(50, setOf("browser","h5"), Tier.OPTIONAL, "", "Gecko 内核非 WebView，内桥收益有限"),
        "com.microsoft.emmx" to Known(55, setOf("browser","webview","h5"), Tier.RECOMMENDED, "", "浏览器 H5 多，真 DOM 有收益"),
        "com.coolapk.market" to Known(85, setOf("webview","h5"), Tier.MUST, "", "H5 详情/活动页多（已启用，待真 DOM 验证）"),
        "com.tencent.mm" to Known(100, setOf("mini_program","x5_webview","h5"), Tier.OPTIONAL, "caution", "小程序/XWeb H5 多，但账号风控敏感，谨慎评估后再加"),
        "com.tencent.mobileqq" to Known(85, setOf("mini_program","x5_webview","h5"), Tier.OPTIONAL, "caution", "小程序/H5 多，账号风控敏感，谨慎"),
        "com.taobao.taobao" to Known(90, setOf("webview","h5","mini_program"), Tier.RECOMMENDED, "caution", "H5/会场页极多；支付页仍走敏感拦截，谨慎"),
        "com.tmall.wireless" to Known(70, setOf("webview","h5"), Tier.RECOMMENDED, "caution", "H5 会场页多；支付页谨慎"),
        "com.jingdong.app.mall" to Known(85, setOf("webview","h5"), Tier.RECOMMENDED, "caution", "H5 活动/详情多；支付页谨慎"),
        "com.xunmeng.pinduoduo" to Known(85, setOf("webview","h5"), Tier.RECOMMENDED, "caution", "H5 页面多、无障碍弱；支付页谨慎"),
        "com.taobao.idlefish" to Known(75, setOf("webview","h5","flutter"), Tier.RECOMMENDED, "caution", "H5/Flutter 混合，详情页真 DOM 有收益"),
        "com.sankuai.meituan" to Known(90, setOf("webview","h5","mini_program"), Tier.RECOMMENDED, "caution", "H5/小程序式页面多；支付页谨慎"),
        "me.ele" to Known(75, setOf("webview","h5"), Tier.RECOMMENDED, "caution", "H5 页面多；支付页谨慎"),
        "com.dianping.v1" to Known(70, setOf("webview","h5"), Tier.RECOMMENDED, "", "H5 详情/团购页多"),
        "com.xingin.xhs" to Known(90, setOf("webview","h5"), Tier.RECOMMENDED, "", "H5 活动/详情页多"),
        "tv.danmaku.bili" to Known(90, setOf("webview","h5"), Tier.RECOMMENDED, "", "H5 活动/专栏页多"),
        "com.ss.android.ugc.aweme" to Known(95, setOf("webview","h5","mini_program"), Tier.RECOMMENDED, "caution", "H5/小程序多；账号风控敏感，谨慎"),
        "com.smile.gifmaker" to Known(80, setOf("webview","h5","mini_program"), Tier.RECOMMENDED, "caution", "H5/小程序多；账号风控敏感，谨慎"),
        "com.zhihu.android" to Known(75, setOf("webview","h5"), Tier.RECOMMENDED, "", "H5 文章/活动页多"),
        "com.sina.weibo" to Known(80, setOf("webview","h5"), Tier.RECOMMENDED, "", "H5 页面多"),
        "com.baidu.tieba" to Known(60, setOf("webview","h5"), Tier.RECOMMENDED, "", "H5 页面多"),
        "com.baidu.netdisk" to Known(75, setOf("webview","h5"), Tier.RECOMMENDED, "", "H5 分享/活动页多"),
        "com.quark.browser.explorer" to Known(50, setOf("webview","h5"), Tier.OPTIONAL, "", "H5 页面有收益"),
        "ctrip.android.view" to Known(70, setOf("webview","h5"), Tier.RECOMMENDED, "caution", "H5 预订页多；支付页谨慎"),
        "com.Qunar" to Known(60, setOf("webview","h5"), Tier.RECOMMENDED, "caution", "H5 预订页多；支付页谨慎"),
        "com.tongcheng.android" to Known(55, setOf("webview","h5","mini_program"), Tier.RECOMMENDED, "caution", "小程序式 H5 多；支付页谨慎"),
        "com.autonavi.minimap" to Known(85, setOf("webview","h5"), Tier.OPTIONAL, "", "主体原生地图，H5 收益有限"),
        "com.tencent.wework" to Known(70, setOf("webview","h5","mini_program"), Tier.OPTIONAL, "caution", "工作应用，H5 有收益但谨慎"),
        "com.alibaba.android.rimet" to Known(70, setOf("webview","h5","mini_program"), Tier.OPTIONAL, "caution", "工作应用，H5 有收益但谨慎"),
        "com.ss.android.lark" to Known(65, setOf("webview","h5"), Tier.OPTIONAL, "caution", "工作应用，H5 有收益但谨慎"),
        "com.tencent.docs" to Known(60, setOf("webview","h5"), Tier.RECOMMENDED, "", "文档以 WebView 渲染，真 DOM 收益高"),
        "cn.wps.moffice_eng" to Known(70, setOf("webview","h5"), Tier.OPTIONAL, "", "主体原生渲染，H5 收益有限"),
        "com.dragon.read" to Known(85, setOf("native"), Tier.OPTIONAL, "", "原生列表+已有适配器，内桥收益低"),
        "com.xs.fm" to Known(80, setOf("native"), Tier.OPTIONAL, "", "原生列表+已有适配器，内桥收益低"),
        "com.netease.cloudmusic" to Known(75, setOf("webview","h5"), Tier.OPTIONAL, "", "部分 H5 活动页，收益中等"),
        "com.tencent.qqmusic" to Known(70, setOf("webview","h5"), Tier.OPTIONAL, "", "部分 H5 页，收益中等"),
        "com.spotify.music" to Known(60, setOf("native"), Tier.OPTIONAL, "", "主体原生，内桥收益低"),
        "com.hexin.plat.android" to Known(60, setOf("webview","h5"), Tier.OPTIONAL, "caution", "证券交易应用，谨慎；交易页不要依赖内桥"),
        "com.eg.android.AlipayGphone" to Known(95, setOf("webview","h5","mini_program"), Tier.NOT_RECOMMENDED, "high", "支付/金融应用，不建议加作用域"),
        "com.unionpay" to Known(70, setOf("webview","h5"), Tier.NOT_RECOMMENDED, "high", "支付应用，不建议加作用域"),
        "com.chinamworld.main" to Known(70, setOf("webview","h5"), Tier.NOT_RECOMMENDED, "high", "银行应用，不建议加作用域"),
        "com.google.android.apps.authenticator2" to Known(60, setOf("native"), Tier.NOT_RECOMMENDED, "high", "验证器应用，不建议加作用域"),
        "cn.gov.tax.its" to Known(50, setOf("webview","h5"), Tier.NOT_RECOMMENDED, "high", "政务/税务应用，不建议加作用域"),
        "cn.hsa.app" to Known(50, setOf("webview","h5"), Tier.NOT_RECOMMENDED, "high", "医保政务应用，不建议加作用域"),
        "com.bytedance.android.doubaoime" to Known(80, setOf("native"), Tier.NOT_RECOMMENDED, "caution", "输入法加作用域无收益且影响输入链路"),
        "com.Next" to Known(50, setOf("webview"), Tier.NOT_RECOMMENDED, "caution", "其它 Agent 应用，不加作用域"),
        "cn.xyner.nova" to Known(50, setOf("webview"), Tier.NOT_RECOMMENDED, "caution", "其它 Agent 应用，不加作用域"),
        "org.lsposed.manager" to Known(60, setOf("native"), Tier.NOT_RECOMMENDED, "high", "管理器本身不加作用域"),
        "com.resukisu.resukisu" to Known(60, setOf("native"), Tier.NOT_RECOMMENDED, "high", "Root 管理器不加作用域"),
        "com.topjohnwu.magisk" to Known(60, setOf("native"), Tier.NOT_RECOMMENDED, "high", "Root 管理器不加作用域"),
        "com.tencent.tmgp.sgame" to Known(80, setOf("game"), Tier.NOT_RECOMMENDED, "caution", "游戏无 WebView 收益且有反作弊风险"),
    )

    private val SENSITIVE = listOf(
        "alipay", "unionpay", "bank", "icbc", "ccb", "abc", "boc", "cmb", "authenticator",
        "bitwarden", "onepassword", "keepass", "gov", "wallet", "pay",
    )
    private val SYSTEM_PREFIXES = listOf(
        "com.coloros.", "com.oplus.", "com.heytap.", "com.oppo.", "com.realme.",
        "com.android.", "com.google.android.gms", "com.google.android.gsf", "android.",
        "com.qualcomm.", "com.mediatek.", "vendor.", "com.miui.", "com.xiaomi.system",
        "com.samsung.android.", "com.sec.android.",
    )
    private val GAME_HINTS = listOf(".tmgp.", ".game.", "games.", ".mgames", "com.tencent.tmgp", "com.miHoYo.", "com.netease.game", "com.hypergryph.")

    fun isSensitive(pkg: String): Boolean {
        val p = pkg.lowercase()
        return SENSITIVE.any { p.contains(it) } || pkg in AppInspectPolicy.DEFAULT_SENSITIVE_PACKAGES
    }

    private fun benefit(features: Set<String>): Int {
        var best = 22
        for (f in features) {
            val v = when (f) {
                "xwalk" -> 92; "browser" -> 88; "mini_program" -> 82; "h5" -> 80
                "uniapp" -> 78; "x5_webview" -> 70; "webview" -> 62
                "react_native" -> 38; "flutter" -> 26; "compose" -> 16; "game" -> 0
                else -> 22
            }
            if (v > best) best = v
        }
        return best
    }

    /** APK 条目名特征扫描（与模块 featuresFromEntryNames 同口径）+ nativeLibraryDir。 */
    private fun detectFeatures(info: ApplicationInfo): MutableSet<String> {
        val feats = mutableSetOf<String>()
        val names = mutableListOf<String>()
        runCatching {
            ZipFile(File(info.sourceDir)).use { zip ->
                val e = zip.entries(); var i = 0
                while (e.hasMoreElements() && i < 30000) { names.add(e.nextElement().name.lowercase()); i++ }
            }
        }
        runCatching {
            File(info.nativeLibraryDir).listFiles()?.forEach { names.add("lib/" + it.name.lowercase()) }
        }
        for (n in names) {
            when {
                n.contains("libflutter.so") || n.startsWith("assets/flutter_assets/") -> feats.add("flutter")
                n.contains("libxwalkcore") || n.contains("org.xwalk") -> { feats.add("xwalk"); feats.add("webview") }
                n.contains("libreactnative") || n.contains("libhermes.so") || n.endsWith("index.android.bundle") -> feats.add("react_native")
                n.startsWith("meta-inf/androidx.compose.") -> feats.add("compose")
                n.contains("__uni__") || n.contains("dcloud") -> { feats.add("uniapp"); feats.add("h5"); feats.add("webview") }
                n.contains("libx5") || n.contains("/tbs/") || n.contains("x5webview") -> { feats.add("x5_webview"); feats.add("webview") }
                n.startsWith("assets/www/") || n == "assets/index.html" || n.contains("cordova.js") -> { feats.add("h5"); feats.add("webview") }
                n.contains("mini_program") || n.contains("miniprogram") || n.contains("appservice") -> { feats.add("mini_program"); feats.add("webview") }
                n.contains("libuc") || n.contains("ucwebview") || n.contains("compasscontentwebview") -> { feats.add("webview"); feats.add("h5") }
            }
        }
        val lower = info.packageName.lowercase()
        if (lower.startsWith("uni.") || lower.contains(".uniapp")) { feats.addAll(listOf("uniapp", "h5", "webview")) }
        if (lower.contains("browser")) { feats.addAll(listOf("browser", "webview", "h5")) }
        if (GAME_HINTS.any { lower.contains(it.lowercase()) }) feats.add("game")
        return feats
    }

    private fun defaultReason(features: Set<String>, tier: Tier): String = when {
        "xwalk" in features -> "XWalk 内核，只有内桥能拿到真 DOM，收益最高"
        "browser" in features -> "浏览器 H5 多，真 DOM 收益高"
        "mini_program" in features -> "小程序/H5 多，真 DOM 收益高"
        "uniapp" in features -> "uni-app 以 WebView 渲染，真 DOM 收益高"
        "h5" in features -> "含 H5 页面，真 DOM 有收益"
        "webview" in features -> "含 WebView，真 DOM 有收益"
        "react_native" in features -> "React Native 主体原生渲染，内桥仅对内嵌 WebView 有收益"
        "flutter" in features -> "Flutter 画布渲染，内桥收益低（靠活堆/OCR）"
        "compose" in features -> "Compose 原生渲染，内桥收益低（靠 semantics/活堆）"
        tier == Tier.NOT_RECOMMENDED -> "未见 WebView/H5 特征，内桥收益低"
        else -> "原生应用，内桥收益有限，按需添加"
    }

    fun scan(context: Context, enabled: Set<String>): List<Entry> {
        val pm = context.packageManager
        return pm.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .map { info ->
                val pkg = info.packageName
                val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(pkg)
                val known = KNOWN[pkg]
                val features = detectFeatures(info)
                if (known != null) features.addAll(known.features)
                if (features.isEmpty()) features.add("native")
                val popularity = known?.popularity ?: 35
                val ben = benefit(features)
                var risk = known?.risk?.ifEmpty { "low" } ?: "low"
                var tier: Tier? = known?.tier
                var reason = known?.reason ?: ""
                val lower = pkg.lowercase()
                when {
                    pkg == context.packageName -> { tier = Tier.NOT_RECOMMENDED; risk = "high"; reason = "eta 本身不加作用域" }
                    isSensitive(pkg) -> {
                        tier = Tier.NOT_RECOMMENDED; risk = "high"
                        if (reason.isEmpty()) reason = "支付/银行/密码/验证类敏感应用，可手动勾选，风险自担"
                    }
                    tier == null && SYSTEM_PREFIXES.any { lower.startsWith(it) } -> {
                        tier = Tier.NOT_RECOMMENDED; risk = "caution"; reason = "系统/厂商应用，加作用域无收益且有风险"
                    }
                    tier == null && "game" in features -> {
                        tier = Tier.NOT_RECOMMENDED; risk = "caution"; reason = "游戏无 WebView 收益且有反作弊风险"
                    }
                }
                val penalty = when (risk) { "caution" -> 12; "high" -> 60; else -> 0 }
                val score = ((popularity * 45 + ben * 55) / 100 - penalty).coerceIn(0, 100)
                if (tier == null) {
                    tier = when {
                        ben >= 80 && popularity >= 70 && risk == "low" -> Tier.MUST
                        score >= 55 -> Tier.RECOMMENDED
                        score >= 30 -> Tier.OPTIONAL
                        else -> Tier.NOT_RECOMMENDED
                    }
                }
                if (reason.isEmpty()) reason = defaultReason(features, tier)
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
