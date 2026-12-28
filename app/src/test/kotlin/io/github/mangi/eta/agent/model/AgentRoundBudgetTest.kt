package io.github.mangi.eta.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRoundBudgetTest {
    @Test
    fun presetEffectiveValuesMatchDesign() {
        val light = AgentRoundBudget(preset = AgentRoundBudget.Preset.LIGHT)
        assertEquals(12, light.effectiveNormalHardStop)
        assertEquals(18, light.effectiveExecutorHardStop)
        assertEquals(4, light.effectiveOrchestratorMaxCycles)
        assertEquals(7, light.effectiveNormalSoftReminder)
        assertEquals(11, light.effectiveExecutorSoftReminder)

        val standard = AgentRoundBudget.DEFAULT
        assertEquals(AgentRoundBudget.Preset.STANDARD, standard.preset)
        assertEquals(18, standard.effectiveNormalHardStop)
        assertEquals(28, standard.effectiveExecutorHardStop)
        assertEquals(6, standard.effectiveOrchestratorMaxCycles)
        assertEquals(11, standard.effectiveNormalSoftReminder)
        assertEquals(18, standard.effectiveExecutorSoftReminder)

        val heavy = AgentRoundBudget(preset = AgentRoundBudget.Preset.HEAVY)
        assertEquals(35, heavy.effectiveNormalHardStop)
        assertEquals(50, heavy.effectiveExecutorHardStop)
        assertEquals(10, heavy.effectiveOrchestratorMaxCycles)
        assertEquals(22, heavy.effectiveNormalSoftReminder)
        assertEquals(32, heavy.effectiveExecutorSoftReminder)
    }

    @Test
    fun deriveSoftReminderRoundRespectsRatioAndBounds() {
        assertEquals(3, AgentRoundBudget.deriveSoftReminderRound(5))
        assertEquals(3, AgentRoundBudget.deriveSoftReminderRound(6))
        assertEquals(7, AgentRoundBudget.deriveSoftReminderRound(12))
        assertEquals(11, AgentRoundBudget.deriveSoftReminderRound(18))
        assertEquals(18, AgentRoundBudget.deriveSoftReminderRound(28))
        assertEquals(22, AgentRoundBudget.deriveSoftReminderRound(35))
        assertEquals(32, AgentRoundBudget.deriveSoftReminderRound(50))
        assertEquals(78, AgentRoundBudget.deriveSoftReminderRound(120))
    }

    @Test
    fun loopGuardConversionKeepsHardFailureGuardsLocked() {
        val custom = AgentRoundBudget(
            preset = AgentRoundBudget.Preset.CUSTOM,
            customNormalHardStop = 40,
            customExecutorHardStop = 60,
            customOrchestratorMaxCycles = 12,
        )
        val normalConfig = custom.toNormalLoopGuardConfig()
        assertEquals(26, normalConfig.softReminderRound)
        assertEquals(40, normalConfig.hardStopRound)
        assertEquals(2, normalConfig.softConsecutiveFailures)
        assertEquals(3, normalConfig.hardConsecutiveFailures)
        assertEquals(2, normalConfig.hardConsecutiveTimeouts)
        assertEquals(2, normalConfig.hardRepeatedFailureSignature)

        val executorConfig = custom.toExecutorLoopGuardConfig()
        assertEquals(39, executorConfig.softReminderRound)
        assertEquals(60, executorConfig.hardStopRound)
        assertEquals(2, executorConfig.softConsecutiveFailures)
        assertEquals(3, executorConfig.hardConsecutiveFailures)
        assertEquals(2, executorConfig.hardConsecutiveTimeouts)
        assertEquals(2, executorConfig.hardRepeatedFailureSignature)
    }

    @Test
    fun jsonRoundTripPreservesCustomValuesAcrossPresetSwitches() {
        val savedCustom = AgentRoundBudget(
            preset = AgentRoundBudget.Preset.CUSTOM,
            customNormalHardStop = 42,
            customExecutorHardStop = 70,
            customOrchestratorMaxCycles = 9,
        )
        val restoredCustom = AgentRoundBudget.fromJson(savedCustom.toJson())
        assertEquals(savedCustom, restoredCustom)
        assertEquals(42, restoredCustom.effectiveNormalHardStop)
        assertEquals(70, restoredCustom.effectiveExecutorHardStop)
        assertEquals(9, restoredCustom.effectiveOrchestratorMaxCycles)

        // 切回轻量预设后，仍保留上次自定义数值以便再次切回自定义。
        val switchedToLight = restoredCustom.copy(preset = AgentRoundBudget.Preset.LIGHT)
        val restoredLight = AgentRoundBudget.fromJson(switchedToLight.toJson())
        assertEquals(AgentRoundBudget.Preset.LIGHT, restoredLight.preset)
        assertEquals(12, restoredLight.effectiveNormalHardStop)
        assertEquals(18, restoredLight.effectiveExecutorHardStop)
        assertEquals(4, restoredLight.effectiveOrchestratorMaxCycles)
        assertEquals(42, restoredLight.customNormalHardStop)
        assertEquals(70, restoredLight.customExecutorHardStop)
        assertEquals(9, restoredLight.customOrchestratorMaxCycles)
    }

    @Test
    fun fromJsonHandlesBlankInvalidUnknownPresetAndOutOfRangeValues() {
        assertEquals(AgentRoundBudget.DEFAULT, AgentRoundBudget.fromJson(null))
        assertEquals(AgentRoundBudget.DEFAULT, AgentRoundBudget.fromJson("   "))
        assertEquals(AgentRoundBudget.DEFAULT, AgentRoundBudget.fromJson("{broken"))

        val unknownPreset = AgentRoundBudget.fromJson("""{"preset":"ultra","normal_hard_stop":25}""")
        assertEquals(AgentRoundBudget.Preset.STANDARD, unknownPreset.preset)
        assertEquals(18, unknownPreset.effectiveNormalHardStop)
        assertEquals(25, unknownPreset.customNormalHardStop)

        val clampedLow = AgentRoundBudget.fromJson(
            """{"preset":"custom","normal_hard_stop":1,"executor_hard_stop":2,"orchestrator_max_cycles":0}""",
        )
        assertEquals(AgentRoundBudget.MIN_NORMAL_ROUNDS, clampedLow.effectiveNormalHardStop)
        assertEquals(AgentRoundBudget.MIN_EXECUTOR_ROUNDS, clampedLow.effectiveExecutorHardStop)
        assertEquals(AgentRoundBudget.MIN_ORCHESTRATOR_CYCLES, clampedLow.effectiveOrchestratorMaxCycles)

        val clampedHigh = AgentRoundBudget.fromJson(
            """{"preset":"custom","normal_hard_stop":999,"executor_hard_stop":999,"orchestrator_max_cycles":99}""",
        )
        assertEquals(AgentRoundBudget.MAX_NORMAL_ROUNDS, clampedHigh.effectiveNormalHardStop)
        assertEquals(AgentRoundBudget.MAX_EXECUTOR_ROUNDS, clampedHigh.effectiveExecutorHardStop)
        assertEquals(AgentRoundBudget.MAX_ORCHESTRATOR_CYCLES, clampedHigh.effectiveOrchestratorMaxCycles)
    }
}
