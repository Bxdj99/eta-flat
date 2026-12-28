package io.github.mangi.eta.ui.components.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.question.FormattedUserQuestionReply
import io.github.mangi.eta.agent.question.UserQuestionAnswerDraft
import io.github.mangi.eta.agent.question.UserQuestionItem
import io.github.mangi.eta.agent.question.UserQuestionPromptSpec
import io.github.mangi.eta.agent.question.formatUserQuestionAnswers
import io.github.mangi.eta.agent.question.optionLetterForIndex
import io.github.mangi.eta.ui.components.chat.shell.FlatChatPalette
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.markdown.rich.LocalRichMarkdownHost
import io.github.mangi.eta.ui.markdown.rich.SubmittedFormRecord
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 纯 ChatGPT 风格内联黑白多方案选择卡片：
 * - 无居中弹窗、无底部停靠框、无突兀蓝色外框；
 * - 未答时直接在消息流中展开清晰黑白单选/多选方案卡 + 柔和薄荷绿“推荐”标签 + 可展开自定义输入框；
 * - 已提交或已有后续对话时自动折叠为简洁摘要态，可点“重新选择”原地重填。
 */
@Composable
internal fun UserQuestionMessageCard(
    message: ToolActivityMessageUi,
    answeredLaterInChat: Boolean,
    onSubmitReply: (UserQuestionPromptSpec, FormattedUserQuestionReply) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spec = remember(message.command) { UserQuestionPromptSpec.decode(message.command) }
    val host = LocalRichMarkdownHost.current
    val submitted = spec?.let { host?.formStateStore?.getSubmitted(it.promptId) }
    val palette = rememberFlatChatPalette()
    val cardShape = RoundedCornerShape(18.dp)

    if (spec == null) {
        if (message.status == ToolActivityStatusUi.Running) {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(palette.surfaceElevated, cardShape)
                    .border(0.8.dp, palette.borderSubtle, cardShape)
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Text(
                    text = stringResource(R.string.user_question_preparing),
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp),
                    color = palette.textSecondary,
                )
            }
        }
        return
    }

    var reopenedForEdit by remember(spec.promptId) { mutableStateOf(false) }
    val isSettled = (submitted != null || answeredLaterInChat) && !reopenedForEdit

    if (isSettled) {
        SettledQuestionSummaryCard(
            spec = spec,
            summaryText = submitted?.summaryText,
            palette = palette,
            onReopen = { reopenedForEdit = true },
            modifier = modifier,
        )
        return
    }

    var activeIndex by remember(spec.promptId) { mutableIntStateOf(0) }
    val answers = remember(spec.promptId) { mutableStateMapOf<String, UserQuestionAnswerDraft>() }
    val currentQuestion = spec.questions[activeIndex.coerceIn(0, spec.questions.lastIndex)]
    val currentDraft = answers[currentQuestion.id] ?: UserQuestionAnswerDraft()
    val hasNext = activeIndex < spec.questions.lastIndex
    val allComplete = spec.questions.all { q -> (answers[q.id] ?: UserQuestionAnswerDraft()).isComplete() }
    val canAdvanceOrSubmit = if (hasNext) currentDraft.isComplete() else allComplete

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(palette.surfaceElevated, cardShape)
            .border(0.8.dp, palette.borderSubtle, cardShape)
            .padding(horizontal = 18.dp, vertical = 18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = currentQuestion.question,
                    style = MiuixTheme.textStyles.title4.copy(
                        fontSize = 16.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 23.sp,
                    ),
                    color = palette.textPrimary,
                )
                Text(
                    text = if (currentQuestion.multiSelect) {
                        "可选择多个方案，也可以自己填写。"
                    } else {
                        "选择一个方案，也可以自己填写。"
                    },
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp),
                    color = palette.textSecondary,
                )
            }
            if (spec.questions.size > 1) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.surfaceMuted)
                        .clickable(enabled = activeIndex > 0) {
                            if (activeIndex > 0) activeIndex -= 1
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "${activeIndex + 1} / ${spec.questions.size}",
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = palette.textSecondary,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            currentQuestion.options.forEachIndexed { optIdx, option ->
                val selected = optIdx in currentDraft.selectedIndices
                QuestionOptionRow(
                    title = "方案${optionLetterForIndex(optIdx)}：${option.label}",
                    description = option.description,
                    recommended = option.recommended,
                    multiSelect = currentQuestion.multiSelect,
                    selected = selected,
                    palette = palette,
                    onClick = {
                        answers[currentQuestion.id] = toggleOption(
                            current = currentDraft,
                            optionIndex = optIdx,
                            multiSelect = currentQuestion.multiSelect,
                        )
                    },
                )
            }

            val customLetter = optionLetterForIndex(currentQuestion.options.size)
            QuestionOptionRow(
                title = "方案$customLetter：自定义方案",
                description = "填写你自己的想法或补充要求。",
                recommended = false,
                multiSelect = currentQuestion.multiSelect,
                selected = currentDraft.otherSelected,
                palette = palette,
                onClick = {
                    answers[currentQuestion.id] = toggleOtherOption(
                        current = currentDraft,
                        multiSelect = currentQuestion.multiSelect,
                    )
                },
            )

            AnimatedVisibility(
                visible = currentDraft.otherSelected,
                enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
                exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top),
            ) {
                CustomAnswerTextBox(
                    value = currentDraft.otherText,
                    onValueChange = { text ->
                        answers[currentQuestion.id] = currentDraft.copy(
                            otherSelected = true,
                            otherText = text,
                        )
                    },
                    palette = palette,
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        HorizontalDivider(thickness = 0.5.dp, color = palette.borderSubtle)
        Spacer(Modifier.height(14.dp))

        val submitBg = if (canAdvanceOrSubmit) {
            if (palette.isDark) Color(0xFFF5F5F5) else Color(0xFF111111)
        } else {
            palette.surfaceMuted
        }
        val submitFg = if (canAdvanceOrSubmit) {
            if (palette.isDark) Color(0xFF111111) else Color(0xFFFFFFFF)
        } else {
            palette.textSecondary
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (activeIndex > 0) {
                Box(
                    modifier = Modifier
                        .height(46.dp)
                        .clip(CircleShape)
                        .background(palette.surfaceMuted, CircleShape)
                        .clickable { activeIndex -= 1 }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "上一题",
                        style = MiuixTheme.textStyles.body2.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = palette.textPrimary,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp)
                    .clip(CircleShape)
                    .background(submitBg, CircleShape)
                    .clickable(enabled = canAdvanceOrSubmit, role = Role.Button) {
                        if (hasNext) {
                            activeIndex += 1
                        } else {
                            val reply = formatUserQuestionAnswers(spec, answers)
                            host?.formStateStore?.markSubmitted(
                                formKey = spec.promptId,
                                record = SubmittedFormRecord(
                                    values = emptyMap(),
                                    summaryText = reply.summaryText,
                                ),
                            )
                            reopenedForEdit = false
                            onSubmitReply(spec, reply)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (hasNext) "下一题" else "确认选择",
                    style = MiuixTheme.textStyles.body1.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = submitFg,
                )
            }
        }
    }
}

@Composable
private fun QuestionOptionRow(
    title: String,
    description: String,
    recommended: Boolean,
    multiSelect: Boolean,
    selected: Boolean,
    palette: FlatChatPalette,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = if (multiSelect) Role.Checkbox else Role.RadioButton,
                onClick = onClick,
            ),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(modifier = Modifier.padding(top = 1.dp)) {
            MonochromeSelectorIndicator(
                multiSelect = multiSelect,
                selected = selected,
                palette = palette,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.body1.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 21.sp,
                    ),
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (recommended) {
                    val pillBg = if (palette.isDark) Color(0xFF1E3A2A) else Color(0xFFE6F4EA)
                    val pillFg = if (palette.isDark) Color(0xFF6DD58C) else Color(0xFF1E7E34)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(pillBg)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.user_question_recommended_badge),
                            style = MiuixTheme.textStyles.footnote2.copy(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = pillFg,
                        )
                    }
                }
            }
            if (description.isNotBlank()) {
                Text(
                    text = description,
                    style = MiuixTheme.textStyles.body2.copy(
                        fontSize = 13.5.sp,
                        lineHeight = 19.sp,
                    ),
                    color = palette.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun MonochromeSelectorIndicator(
    multiSelect: Boolean,
    selected: Boolean,
    palette: FlatChatPalette,
) {
    val activeMono = if (palette.isDark) Color(0xFFF5F5F5) else Color(0xFF111111)
    val checkTint = if (palette.isDark) Color(0xFF111111) else Color(0xFFFFFFFF)
    val idleBorder = palette.borderSubtle.copy(alpha = if (palette.isDark) 0.24f else 0.18f)

    if (!multiSelect) {
        if (selected) {
            // 粗黑圆环 + 内白芯，视觉对齐 ChatGPT 单选圆环
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .border(6.dp, activeMono, CircleShape),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .border(1.5.dp, idleBorder, CircleShape),
            )
        }
    } else {
        val boxShape = RoundedCornerShape(6.dp)
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(boxShape)
                .then(
                    if (selected) {
                        Modifier.background(activeMono, boxShape)
                    } else {
                        Modifier.border(1.5.dp, idleBorder, boxShape)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = checkTint,
                )
            }
        }
    }
}

@Composable
private fun CustomAnswerTextBox(
    value: String,
    onValueChange: (String) -> Unit,
    palette: FlatChatPalette,
) {
    val boxShape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 84.dp)
            .clip(boxShape)
            .background(palette.surfaceElevated, boxShape)
            .border(1.dp, palette.borderSubtle, boxShape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        if (value.isEmpty()) {
            Text(
                text = "描述你希望采用的方案或其他想法...",
                style = MiuixTheme.textStyles.body2.copy(
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                ),
                color = palette.textSecondary.copy(alpha = 0.78f),
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = TextStyle(
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = palette.textPrimary,
            ),
            cursorBrush = SolidColor(palette.textPrimary),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SettledQuestionSummaryCard(
    spec: UserQuestionPromptSpec,
    summaryText: String?,
    palette: FlatChatPalette,
    onReopen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(16.dp)
    val activeMono = if (palette.isDark) Color(0xFFF5F5F5) else Color(0xFF111111)
    val iconTint = if (palette.isDark) Color(0xFF111111) else Color(0xFFFFFFFF)
    val title = if (spec.questions.size > 1) {
        stringResource(R.string.user_question_card_asking_count, spec.questions.size)
    } else {
        spec.title.ifBlank {
            spec.questions.firstOrNull()?.question ?: stringResource(R.string.user_question_dialog_default_title)
        }
    }
    val summary = summaryText?.takeIf { it.isNotBlank() } ?: "已回答该选择"

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(palette.surfaceMuted, cardShape)
            .border(0.8.dp, palette.borderSubtle, cardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(activeMono, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                tint = iconTint,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body2.copy(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = palette.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp),
                color = palette.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "重新选择",
            style = MiuixTheme.textStyles.footnote2.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = palette.textPrimary,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onReopen)
                .padding(horizontal = 6.dp, vertical = 4.dp),
        )
    }
}

private fun toggleOption(
    current: UserQuestionAnswerDraft,
    optionIndex: Int,
    multiSelect: Boolean,
): UserQuestionAnswerDraft {
    if (!multiSelect) {
        return current.copy(selectedIndices = setOf(optionIndex), otherSelected = false)
    }
    val next = if (optionIndex in current.selectedIndices) {
        current.selectedIndices - optionIndex
    } else {
        current.selectedIndices + optionIndex
    }
    return current.copy(selectedIndices = next)
}

private fun toggleOtherOption(
    current: UserQuestionAnswerDraft,
    multiSelect: Boolean,
): UserQuestionAnswerDraft {
    if (!multiSelect) {
        return current.copy(selectedIndices = emptySet(), otherSelected = true)
    }
    return current.copy(otherSelected = !current.otherSelected)
}
