package io.github.mangi.eta.data.model

import android.content.Context

internal enum class ExternalLinkConfirmMode(val wireValue: String) {
    ALWAYS_ASK("always_ask"),
    SNOOZE_24H("snooze_24h"),
    NEVER_ASK("never_ask"),
    ;

    companion object {
        fun fromWire(value: String?): ExternalLinkConfirmMode =
            entries.firstOrNull { it.wireValue == value } ?: ALWAYS_ASK
    }
}

/**
 * 外部自定义 Scheme 链接跳转的本地确认记忆策略。
 */
internal object ExternalLinkPreferences {
    private const val PREFS_NAME = "eta_external_link_prefs"
    private const val KEY_MODE = "confirm_mode"
    private const val KEY_SNOOZE_UNTIL = "snooze_until_ms"
    private const val SNOOZE_DURATION_MS = 24L * 60L * 60L * 1000L

    fun getMode(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): ExternalLinkConfirmMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = ExternalLinkConfirmMode.fromWire(prefs.getString(KEY_MODE, null))
        if (raw == ExternalLinkConfirmMode.SNOOZE_24H) {
            val until = prefs.getLong(KEY_SNOOZE_UNTIL, 0L)
            if (nowMs >= until) {
                return ExternalLinkConfirmMode.ALWAYS_ASK
            }
        }
        return raw
    }

    fun shouldConfirm(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = getMode(context, nowMs) == ExternalLinkConfirmMode.ALWAYS_ASK

    fun applyMode(
        context: Context,
        mode: ExternalLinkConfirmMode,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val editor = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.wireValue)
        if (mode == ExternalLinkConfirmMode.SNOOZE_24H) {
            editor.putLong(KEY_SNOOZE_UNTIL, nowMs + SNOOZE_DURATION_MS)
        } else {
            editor.remove(KEY_SNOOZE_UNTIL)
        }
        editor.apply()
    }
}
