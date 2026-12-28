package io.github.mangi.eta.data.update

/**
 * Eta Flat 公开仓库、反馈通道、交流群与双网盘更新链接集中配置。
 */
internal object EtaFlatLinks {
    const val REPO_URL = "https://github.com/Bxdj99/eta-flat"
    const val ISSUES_URL = "https://github.com/Bxdj99/eta-flat/issues"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/Bxdj99/eta-flat/releases/latest"
    const val LATEST_RELEASE_WEB_URL = "https://github.com/Bxdj99/eta-flat/releases/latest"
    const val UPSTREAM_REPO_URL = "https://github.com/Bxdj99/eta-flat"

    const val FEEDBACK_FORM_URL = "https://txc.qq.com/products/802647"

    const val QQ_GROUP_NAME = "能工智人组"
    const val QQ_GROUP_NUMBER = "1125041506"
    const val QQ_GROUP_JOIN_URL = "https://qm.qq.com/q/GxQDD9qmqW"

    const val DEFAULT_QUARK_URL = "https://pan.quark.cn/s/402523643d68"
    const val DEFAULT_QUARK_PASSCODE = ""

    const val DEFAULT_BAIDU_URL = "https://pan.baidu.com/s/1zrte_j3EfO3IE7GxD2kMuQ?pwd=af50"
    const val DEFAULT_BAIDU_PASSCODE = "af50"

    const val UPDATE_MANIFEST_BRANCH = "feat/chat-flat-rich-ui"
    const val UPDATE_MANIFEST_RAW_URL =
        "https://raw.githubusercontent.com/Bxdj99/eta-flat/$UPDATE_MANIFEST_BRANCH/update.json"
    const val CHANGELOG_WEB_URL =
        "https://github.com/Bxdj99/eta-flat/blob/$UPDATE_MANIFEST_BRANCH/CHANGELOG.md"
    const val KNOWN_ISSUES_RAW_URL =
        "https://raw.githubusercontent.com/Bxdj99/eta-flat/$UPDATE_MANIFEST_BRANCH/docs/known-issues.md"

    /** 无缓存实时反代优先，避开 cdn.jsdelivr.net 的 12h 缓存与 301 回源问题，末位直连 raw 兜底。 */
    val UPDATE_MANIFEST_URLS: List<String> = listOf(
        "https://gh-proxy.com/$UPDATE_MANIFEST_RAW_URL",
        "https://ghfast.top/$UPDATE_MANIFEST_RAW_URL",
        "https://ghproxy.net/$UPDATE_MANIFEST_RAW_URL",
        UPDATE_MANIFEST_RAW_URL,
    )

    val KNOWN_ISSUES_URLS: List<String> = listOf(
        "https://gh-proxy.com/$KNOWN_ISSUES_RAW_URL",
        "https://ghfast.top/$KNOWN_ISSUES_RAW_URL",
        "https://ghproxy.net/$KNOWN_ISSUES_RAW_URL",
        KNOWN_ISSUES_RAW_URL,
    )
}
