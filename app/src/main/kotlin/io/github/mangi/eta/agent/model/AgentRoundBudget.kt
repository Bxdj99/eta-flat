package io.github.mangi.eta.agent.model

import org.json.JSONObject

/**
 * 用户可配置的执行轮数预算：统一约束普通会话/子代理单轮上限、编排执行层单次上限与单轮最大派发次数。
 *
 * 软提醒轮次按硬上限约 65% 自动推导；连续失败/连续超时/重复失败签名等真死循环熔断始终锁定保留。
 */
internal data class AgentRoundBudget(
    val preset: Preset = Preset.UNLIMITED,
    val customNormalHardStop: Int = Preset.STANDARD.normalHardStop,
    val customExecutorHardStop: Int = Preset.STANDARD.executorHardStop,
    val customOrchestratorMaxCycles: Int = Preset.STANDARD.orchestratorMaxCycles,
) {
    enum class Preset(
        val wireValue: String,
        val normalHardStop: Int,
        val executorHardStop: Int,
        val orchestratorMaxCycles: Int,
    ) {
        LIGHT(
            wireValue = "light",
            normalHardStop = 12,
            executorHardStop = 18,
            orchestratorMaxCycles = 4,
        ),
        STANDARD(
            wireValue = "standard",
            normalHardStop = 18,
            executorHardStop = 28,
            orchestratorMaxCycles = 6,
        ),
        HEAVY(
            wireValue = "heavy",
            normalHardStop = 35,
            executorHardStop = 50,
            orchestratorMaxCycles = 10,
        ),
        UNLIMITED(
            wireValue = "unlimited",
            normalHardStop = 999,
            executorHardStop = 999,
            orchestratorMaxCycles = 99,
        ),
        CUSTOM(
            wireValue = "custom",
            normalHardStop = 18,
            executorHardStop = 28,
            orchestratorMaxCycles = 6,
        ),
        ;

        companion object {
            fun fromWireValue(raw: String?): Preset? {
                val normalized = raw?.trim()?.lowercase().orEmpty()
                if (normalized.isEmpty()) return null
                return entries.firstOrNull { it.wireValue == normalized }
            }
        }
    }

    val effectiveNormalHardStop: Int
        get() = if (preset == Preset.CUSTOM) {
            customNormalHardStop.coerceIn(MIN_NORMAL_ROUNDS, MAX_NORMAL_ROUNDS)
        } else {
            preset.normalHardStop
        }

    val effectiveExecutorHardStop: Int
        get() = if (preset == Preset.CUSTOM) {
            customExecutorHardStop.coerceIn(MIN_EXECUTOR_ROUNDS, MAX_EXECUTOR_ROUNDS)
        } else {
            preset.executorHardStop
        }

    val effectiveOrchestratorMaxCycles: Int
        get() = if (preset == Preset.CUSTOM) {
            customOrchestratorMaxCycles.coerceIn(MIN_ORCHESTRATOR_CYCLES, MAX_ORCHESTRATOR_CYCLES)
        } else {
            preset.orchestratorMaxCycles
        }

    val effectiveNormalSoftReminder: Int
        get() = deriveSoftReminderRound(effectiveNormalHardStop)

    val effectiveExecutorSoftReminder: Int
        get() = deriveSoftReminderRound(effectiveExecutorHardStop)

    fun toNormalLoopGuardConfig(): AgentLoopGuard.Config = AgentLoopGuard.Config(
        softReminderRound = effectiveNormalSoftReminder,
        hardStopRound = effectiveNormalHardStop,
    )

    fun toExecutorLoopGuardConfig(): AgentLoopGuard.Config = AgentLoopGuard.Config(
        softReminderRound = effectiveExecutorSoftReminder,
        hardStopRound = effectiveExecutorHardStop,
    )

    fun sanitized(): AgentRoundBudget = copy(
        customNormalHardStop = customNormalHardStop.coerceIn(MIN_NORMAL_ROUNDS, MAX_NORMAL_ROUNDS),
        customExecutorHardStop = customExecutorHardStop.coerceIn(MIN_EXECUTOR_ROUNDS, MAX_EXECUTOR_ROUNDS),
        customOrchestratorMaxCycles = customOrchestratorMaxCycles.coerceIn(
            MIN_ORCHESTRATOR_CYCLES,
            MAX_ORCHESTRATOR_CYCLES,
        ),
    )

    fun toJson(): String {
        val clean = sanitized()
        return JSONObject()
            .put(KEY_PRESET, clean.preset.wireValue)
            .put(KEY_NORMAL_HARD_STOP, clean.customNormalHardStop)
            .put(KEY_EXECUTOR_HARD_STOP, clean.customExecutorHardStop)
            .put(KEY_ORCHESTRATOR_MAX_CYCLES, clean.customOrchestratorMaxCycles)
            .toString()
    }

    companion object {
        const val MIN_NORMAL_ROUNDS = 6
        const val MAX_NORMAL_ROUNDS = 999
        const val MIN_EXECUTOR_ROUNDS = 8
        const val MAX_EXECUTOR_ROUNDS = 999
        const val MIN_ORCHESTRATOR_CYCLES = 1
        const val MAX_ORCHESTRATOR_CYCLES = 99

        val DEFAULT = AgentRoundBudget()

        private const val KEY_PRESET = "preset"
        private const val KEY_NORMAL_HARD_STOP = "normal_hard_stop"
        private const val KEY_EXECUTOR_HARD_STOP = "executor_hard_stop"
        private const val KEY_ORCHESTRATOR_MAX_CYCLES = "orchestrator_max_cycles"

        fun deriveSoftReminderRound(hardStop: Int): Int {
            val upper = (hardStop - 2).coerceAtLeast(3)
            return ((hardStop * 65) / 100).coerceIn(3, upper)
        }

        fun fromJson(raw: String?): AgentRoundBudget {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return DEFAULT
            return runCatching {
                val obj = JSONObject(trimmed)
                val preset = Preset.fromWireValue(obj.optString(KEY_PRESET, "")) ?: Preset.STANDARD
                val normal = if (obj.has(KEY_NORMAL_HARD_STOP) && !obj.isNull(KEY_NORMAL_HARD_STOP)) {
                    obj.optInt(KEY_NORMAL_HARD_STOP, Preset.STANDARD.normalHardStop)
                } else {
                    Preset.STANDARD.normalHardStop
                }
                val executor = if (obj.has(KEY_EXECUTOR_HARD_STOP) && !obj.isNull(KEY_EXECUTOR_HARD_STOP)) {
                    obj.optInt(KEY_EXECUTOR_HARD_STOP, Preset.STANDARD.executorHardStop)
                } else {
                    Preset.STANDARD.executorHardStop
                }
                val cycles = if (obj.has(KEY_ORCHESTRATOR_MAX_CYCLES) && !obj.isNull(KEY_ORCHESTRATOR_MAX_CYCLES)) {
                    obj.optInt(KEY_ORCHESTRATOR_MAX_CYCLES, Preset.STANDARD.orchestratorMaxCycles)
                } else {
                    Preset.STANDARD.orchestratorMaxCycles
                }
                AgentRoundBudget(
                    preset = preset,
                    customNormalHardStop = normal,
                    customExecutorHardStop = executor,
                    customOrchestratorMaxCycles = cycles,
                ).sanitized()
            }.getOrDefault(DEFAULT)
        }
    }
}
