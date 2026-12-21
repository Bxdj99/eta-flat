package io.github.mangi.eta.ui.components.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.tasklist.TaskListSnapshot
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「工作过程」时间线里已归档的任务清单。
 *
 * 折叠时只占一行摘要：`任务清单 · 3/5`（有标题则补 ` · 标题`），
 * 展开后在一块紧凑浅底卡片里铺开全部步骤 —— 步骤行直接复用
 * [TaskListItemRow]，与底部实时进度条的清单视觉完全一致，不重复实现第二套。
 */
@Composable
internal fun ArchivedTaskListWorkRow(
    snapshot: TaskListSnapshot,
    running: Boolean,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(snapshot.title) { mutableStateOf(false) }
    val onExpandItem = LocalOnChatItemExpand.current
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val mutedInk = colors.onSurface.copy(alpha = if (isDark) 0.56f else 0.52f)
    val cardShape = RoundedCornerShape(12.dp)
    val cardSurface = if (isDark) {
        androidx.compose.ui.graphics.Color.White.copy(alpha = 0.045f)
    } else {
        androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.032f)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = WorkRowHeight)
                .clip(RoundedCornerShape(8.dp))
                .clickable {
                    val next = !expanded
                    if (next) onExpandItem()
                    expanded = next
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val summary = buildString {
                append(
                    stringResource(
                        R.string.task_list_archived_summary,
                        snapshot.completedCount,
                        snapshot.totalCount,
                    ),
                )
                val title = snapshot.title
                if (!title.isNullOrBlank()) {
                    append(" · ")
                    append(title)
                }
            }
            ShimmerText(
                text = summary,
                active = running,
                style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp),
                color = mutedInk,
                modifier = Modifier.weight(1f, fill = false),
            )
            ExpandChevron(
                expanded = expanded,
                contentDescription = stringResource(
                    if (expanded) R.string.task_list_collapse else R.string.task_list_expand,
                ),
                modifier = Modifier.padding(start = 4.dp, end = 4.dp),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = ExpandDownEnter,
            exit = CollapseUpExit,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, start = WorkGutterWidth + WorkGutterGap)
                    .clip(cardShape)
                    .background(cardSurface, cardShape)
                    .border(0.5.dp, colors.onSurface.copy(alpha = if (isDark) 0.10f else 0.07f), cardShape)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                snapshot.items.forEach { item ->
                    TaskListItemRow(item = item, isDark = isDark)
                }
            }
        }
    }
}
