package io.github.mangi.eta.ui.markdown.rich

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.markdown.MarkdownStyle
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 任务状态与进度卡片（极简扁平风格）。
 */
@Composable
internal fun EtaTaskStatusCard(
    spec: TaskStatusSpec,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(14.dp)
    val accent = spec.status.accentColor(style)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(style.codeBackground, cardShape)
            .border(0.5.dp, style.subtleBorderColor, cardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = spec.status.icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = accent,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = spec.title,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = style.strongColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            TaskStateBadge(state = spec.status, accent = accent)
        }

        if (!spec.summary.isNullOrBlank()) {
            Text(
                text = spec.summary,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                ),
                color = style.secondaryColor,
            )
        }

        val progress = spec.progress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
        if (progress != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(style.subtleBorderColor),
                ) {
                    if (progress > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(accent),
                        )
                    }
                }
                Text(
                    text = "${(progress * 100f).roundToInt()}%",
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = style.strongColor,
                )
            }
        }

        if (spec.steps.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(style.quoteBackground)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                spec.steps.forEachIndexed { index, step ->
                    key(index, step.title) {
                        TaskStepRow(step = step, style = style)
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskStateBadge(
    state: TaskStepState,
    accent: Color,
) {
    val label = stringResource(state.labelRes)
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(accent.copy(alpha = 0.12f))
            .border(0.5.dp, accent.copy(alpha = 0.25f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2.copy(
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = accent,
            maxLines = 1,
        )
    }
}

@Composable
private fun TaskStepRow(
    step: TaskStepSpec,
    style: MarkdownStyle,
) {
    val accent = step.state.accentColor(style)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = step.state.icon,
            contentDescription = null,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(14.dp),
            tint = accent,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = step.title,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 12.5.sp,
                    fontWeight = if (step.state == TaskStepState.Running) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (step.state == TaskStepState.Pending) style.secondaryColor else style.textColor,
            )
            if (!step.detail.isNullOrBlank()) {
                Text(
                    text = step.detail,
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                    ),
                    color = style.secondaryColor,
                )
            }
        }
    }
}

private val TaskStepState.icon: ImageVector
    get() = when (this) {
        TaskStepState.Pending -> Icons.Rounded.Schedule
        TaskStepState.Running -> Icons.Rounded.Autorenew
        TaskStepState.Completed -> Icons.Rounded.CheckCircle
        TaskStepState.Failed -> Icons.Rounded.Error
    }

private val TaskStepState.labelRes: Int
    get() = when (this) {
        TaskStepState.Pending -> R.string.rich_task_status_pending
        TaskStepState.Running -> R.string.rich_task_status_running
        TaskStepState.Completed -> R.string.rich_task_status_completed
        TaskStepState.Failed -> R.string.rich_task_status_failed
    }

@Composable
private fun TaskStepState.accentColor(style: MarkdownStyle): Color = when (this) {
    TaskStepState.Pending -> style.secondaryColor
    TaskStepState.Running -> MiuixTheme.colorScheme.primary
    TaskStepState.Completed -> StatusSuccess
    TaskStepState.Failed -> StatusError
}
