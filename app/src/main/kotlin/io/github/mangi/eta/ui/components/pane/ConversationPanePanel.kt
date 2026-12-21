package io.github.mangi.eta.ui.components.pane

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.model.ConversationPaneUiState
import io.github.mangi.eta.ui.model.ConversationSummaryUi
import io.github.mangi.eta.ui.model.ProjectSummaryUi
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassPopup
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.BookOutline
import top.yukonga.miuix.kmp.icon.glass.ChevronForward
import top.yukonga.miuix.kmp.icon.glass.ClockOutline
import top.yukonga.miuix.kmp.icon.glass.Contacts
import top.yukonga.miuix.kmp.icon.glass.Delete
import top.yukonga.miuix.kmp.icon.glass.Download
import top.yukonga.miuix.kmp.icon.glass.Edit
import top.yukonga.miuix.kmp.icon.glass.GridView
import top.yukonga.miuix.kmp.icon.glass.More
import top.yukonga.miuix.kmp.icon.glass.Pin
import top.yukonga.miuix.kmp.icon.glass.Processor
import top.yukonga.miuix.kmp.icon.glass.Search
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import io.github.mangi.eta.ui.components.CharacterAvatar
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.captureGlassBackdrop
import io.github.mangi.eta.ui.components.chat.shell.ChatShellMode
import io.github.mangi.eta.ui.components.chat.shell.LocalChatShellMode
import io.github.mangi.eta.ui.components.chat.shell.rememberFlatChatPalette
import io.github.mangi.eta.ui.components.color
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.label
import io.github.mangi.eta.ui.components.rememberGlassBackdrop
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Stable
private class PaneBarInsets {
    var top by mutableStateOf(0.dp)
    var bottom by mutableStateOf(0.dp)
}

@Composable
internal fun ConversationPanePanel(
    state: ConversationPaneUiState,
    width: Dp,
    listState: LazyListState,
    isRevealed: Boolean,
    activeModelLabel: String?,
    hasPermissionAttention: Boolean,
    hasUpdateAttention: Boolean = false,
    onSearchChange: (String) -> Unit,
    onNewConversation: () -> Unit,
    onConversationSelected: (String) -> Unit,
    onConversationTogglePin: (ConversationSummaryUi) -> Unit,
    onConversationRename: (ConversationSummaryUi) -> Unit,
    onConversationExport: (ConversationSummaryUi) -> Unit,
    onConversationDelete: (ConversationSummaryUi) -> Unit,
    onConversationsBatchDelete: (List<String>) -> Unit = {},
    onCreateProject: () -> Unit = {},
    onProjectNewConversation: (String) -> Unit = {},
    onProjectEdit: (String) -> Unit = {},
    onProjectDelete: (String) -> Unit = {},
    onConversationMoveToProject: (ConversationSummaryUi) -> Unit = {},
    onConversationRemoveFromProject: (ConversationSummaryUi) -> Unit = {},
    onConversationsMoveToProject: (List<ConversationSummaryUi>, () -> Unit) -> Unit = { _, _ -> },
    onOpenSettings: () -> Unit,
    onOpenModelProviders: () -> Unit,
    onOpenTools: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenScheduledTasks: () -> Unit = {},
    onOpenCharacters: () -> Unit,
    onOpenPermissions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // state.conversations 已由 AgentAppState 按标题、预览与消息内容过滤。
    val isFlatShell = LocalChatShellMode.current == ChatShellMode.FlatMinimal
    val flatPalette = rememberFlatChatPalette()
    val query = state.searchQuery.trim()
    val isSearching = query.isNotBlank()
    val historyConversations = remember(state.conversations, state.projects, isSearching) {
        if (isSearching || state.projects.isEmpty()) {
            state.conversations
        } else {
            // 非搜索模式下，未置顶且归属项目的对话收纳进可折叠「项目」树；置顶对话仍在顶部置顶区。
            state.conversations.filter { it.isPinned || it.projectId == null }
        }
    }
    val conversationsByProjectId = remember(state.conversations) {
        state.conversations.filter { it.projectId != null }.groupBy { it.projectId!! }
    }
    var projectsSectionExpanded by remember { mutableStateOf(true) }
    val expandedProjectIds = remember { mutableStateMapOf<String, Boolean>() }
    val shownAllProjectIds = remember { mutableStateMapOf<String, Boolean>() }
    LaunchedEffect(state.activeProjectId) {
        state.activeProjectId?.let { id -> expandedProjectIds[id] = true }
    }
    val groups = remember(historyConversations) { historyConversations.groupForDrawer() }
    val containerColor = if (isFlatShell) flatPalette.pageBackground else conversationPaneContainerColor()
    val paneBackdrop = if (isFlatShell) null else rememberGlassBackdrop(containerColor)
    val barInsets = remember { PaneBarInsets() }
    val keyboard = LocalSoftwareKeyboardController.current
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    val selectableIds = remember(state.conversations) {
        state.conversations.filterNot { it.isActiveRun }.map { it.id }
    }
    val selectableAllIds = remember(state.conversations) {
        state.conversations.map { it.id }
    }
    val unpinnedSelectableIds = remember(state.conversations) {
        state.conversations.filter { !it.isPinned && !it.isActiveRun }.map { it.id }
    }
    val effectiveSelectedIds = remember(selectedIds, selectableAllIds) {
        selectedIds.intersect(selectableAllIds.toSet())
    }
    val selectedConversations = remember(state.conversations, effectiveSelectedIds) {
        state.conversations.filter { it.id in effectiveSelectedIds }
    }
    val hasSelectedActiveRun = remember(selectedConversations) {
        selectedConversations.any { it.isActiveRun }
    }
    LaunchedEffect(isRevealed) {
        if (!isRevealed && selectionMode) {
            selectionMode = false
            selectedIds = emptySet()
            showBatchDeleteConfirm = false
        }
    }
    LaunchedEffect(state.conversations) {
        if (selectionMode && state.conversations.isEmpty()) {
            selectionMode = false
            selectedIds = emptySet()
            showBatchDeleteConfirm = false
        }
    }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) keyboard?.hide()
    }
    val bodyCaptureModifier = if (isRevealed && paneBackdrop != null) {
        Modifier.captureGlassBackdrop(paneBackdrop)
    } else {
        Modifier
    }
    val listScrollModifier = Modifier
        .scrollEndHaptic()
        .overScrollVertical()
    val flingBehavior = androidx.compose.foundation.gestures.ScrollableDefaults.flingBehavior()

    Box(
        modifier = modifier
            .width(width)
            .fillMaxHeight()
            .background(containerColor),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 测量顶栏与底栏真实高度（含安全区与 IME），同步给滚动画布的 contentPadding，
            // 使列表自然穿梭于顶底浮层之下并分别被各自 backdrop 采样，同时避免 Subcompose 重组开销。
            Layout(
                modifier = Modifier.fillMaxSize(),
                content = {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(containerColor)
                            .then(bodyCaptureModifier),
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .windowInsetsPadding(
                                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                                )
                                .then(listScrollModifier),
                            contentPadding = PaddingValues(
                                top = barInsets.top + 10.dp,
                                bottom = barInsets.bottom + 10.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(ConversationPanelMetrics.RowGap),
                            flingBehavior = flingBehavior,
                            overscrollEffect = null,
                        ) {
                            if (!isSearching) {
                                item(key = "pane_workbench") {
                                    if (isFlatShell) {
                                        val modelSummary = activeModelLabel?.takeIf { it.isNotBlank() }
                                            ?: stringResource(R.string.conversation_model_unconfigured)
                                        FlatPaneNavSection(
                                            entries = listOf(
                                                FlatPaneNavEntry(
                                                    icon = MiuixIcons.Glass.Processor,
                                                    title = stringResource(R.string.conversation_dock_models),
                                                    trailing = modelSummary,
                                                    onClick = onOpenModelProviders,
                                                ),
                                                FlatPaneNavEntry(
                                                    icon = MiuixIcons.Glass.Contacts,
                                                    title = stringResource(R.string.conversation_dock_characters),
                                                    onClick = onOpenCharacters,
                                                ),
                                                FlatPaneNavEntry(
                                                    icon = MiuixIcons.Glass.GridView,
                                                    title = stringResource(R.string.route_tools),
                                                    onClick = onOpenTools,
                                                ),
                                                FlatPaneNavEntry(
                                                    icon = MiuixIcons.Glass.BookOutline,
                                                    title = stringResource(R.string.route_skills),
                                                    onClick = onOpenSkills,
                                                ),
                                                FlatPaneNavEntry(
                                                    icon = MiuixIcons.Glass.ClockOutline,
                                                    title = stringResource(R.string.route_scheduled_tasks),
                                                    onClick = onOpenScheduledTasks,
                                                ),
                                            ),
                                        )
                                    } else {
                                        PaneWorkbenchSection(
                                            activeModelLabel = activeModelLabel,
                                            onOpenModelProviders = onOpenModelProviders,
                                            onOpenCharacters = onOpenCharacters,
                                            onOpenTools = onOpenTools,
                                            onOpenSkills = onOpenSkills,
                                            onOpenScheduledTasks = onOpenScheduledTasks,
                                        )
                                    }
                                }
                            }

                            if (!isSearching) {
                                item(key = "pane_projects_header") {
                                    PaneProjectsSectionHeader(
                                        expanded = projectsSectionExpanded,
                                        isFlatShell = isFlatShell,
                                        onToggleExpand = { projectsSectionExpanded = !projectsSectionExpanded },
                                        onCreateProject = onCreateProject,
                                    )
                                }
                                if (projectsSectionExpanded) {
                                    if (state.projects.isEmpty()) {
                                        item(key = "pane_create_project_empty") {
                                            PaneCreateProjectEmptyRow(
                                                isFlatShell = isFlatShell,
                                                onClick = onCreateProject,
                                            )
                                        }
                                    } else {
                                        state.projects.forEach { project ->
                                            val projectChats = conversationsByProjectId[project.id].orEmpty()
                                            val isProjectExpanded = expandedProjectIds[project.id]
                                                ?: (project.id == state.activeProjectId)
                                            val showAll = shownAllProjectIds[project.id] == true
                                            val visibleChats = if (showAll) {
                                                projectChats
                                            } else {
                                                projectChats.take(PROJECT_COLLAPSED_PREVIEW_LIMIT)
                                            }
                                            val hiddenCount = (projectChats.size - visibleChats.size).coerceAtLeast(0)

                                            item(key = "project-folder-${project.id}") {
                                                PaneProjectFolderRow(
                                                    project = project,
                                                    expanded = isProjectExpanded,
                                                    active = project.id == state.activeProjectId,
                                                    isFlatShell = isFlatShell,
                                                    backdrop = paneBackdrop,
                                                    onToggleExpand = {
                                                        expandedProjectIds[project.id] = !isProjectExpanded
                                                    },
                                                    onNewConversation = {
                                                        expandedProjectIds[project.id] = true
                                                        onProjectNewConversation(project.id)
                                                    },
                                                    onEditProject = { onProjectEdit(project.id) },
                                                    onDeleteProject = { onProjectDelete(project.id) },
                                                )
                                            }
                                            if (isProjectExpanded) {
                                                if (projectChats.isEmpty()) {
                                                    item(key = "project-empty-${project.id}") {
                                                        PaneProjectEmptyChatsHint(
                                                            isFlatShell = isFlatShell,
                                                            onClick = { onProjectNewConversation(project.id) },
                                                        )
                                                    }
                                                } else {
                                                    items(
                                                        items = visibleChats,
                                                        key = { "proj-${project.id}-${it.id}" },
                                                    ) { conversation ->
                                                        ConversationHistoryRow(
                                                            conversation = conversation,
                                                            selected = conversation.id == state.selectedConversationId,
                                                            backdrop = paneBackdrop,
                                                            isFlatShell = isFlatShell,
                                                            childIndent = 16.dp,
                                                            selectionMode = selectionMode,
                                                            checked = conversation.id in effectiveSelectedIds,
                                                            onClick = {
                                                                if (selectionMode) {
                                                                    selectedIds = if (conversation.id in effectiveSelectedIds) {
                                                                        effectiveSelectedIds - conversation.id
                                                                    } else {
                                                                        effectiveSelectedIds + conversation.id
                                                                    }
                                                                } else {
                                                                    onConversationSelected(conversation.id)
                                                                }
                                                            },
                                                            onEnterSelectionMode = {
                                                                selectionMode = true
                                                                selectedIds = setOf(conversation.id)
                                                            },
                                                            onTogglePin = { onConversationTogglePin(conversation) },
                                                            onRename = { onConversationRename(conversation) },
                                                            onMoveToProject = { onConversationMoveToProject(conversation) },
                                                            onRemoveFromProject = { onConversationRemoveFromProject(conversation) },
                                                            onExport = { onConversationExport(conversation) },
                                                            onDelete = { onConversationDelete(conversation) },
                                                        )
                                                    }
                                                    if (hiddenCount > 0 || (showAll && projectChats.size > PROJECT_COLLAPSED_PREVIEW_LIMIT)) {
                                                        item(key = "project-toggle-more-${project.id}") {
                                                            PaneProjectShowMoreRow(
                                                                hiddenCount = hiddenCount,
                                                                showingAll = showAll,
                                                                isFlatShell = isFlatShell,
                                                                onClick = {
                                                                    shownAllProjectIds[project.id] = !showAll
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (historyConversations.isEmpty()) {
                                if (isSearching || state.projects.isEmpty()) {
                                    item(key = "pane_empty_conversations") {
                                        EmptyConversations(
                                            isSearching = isSearching,
                                            isFlatShell = isFlatShell,
                                        )
                                    }
                                }
                            } else {
                                groups.forEachIndexed { groupIndex, group ->
                                    item(key = "section-${group.section}") {
                                        ConversationSectionHeader(
                                            group = group,
                                            isFirstSection = groupIndex == 0,
                                            hasWorkbenchAbove = !isSearching,
                                            isFlatShell = isFlatShell,
                                        )
                                    }
                                    items(
                                        items = group.items,
                                        key = { it.id },
                                    ) { conversation ->
                                        ConversationHistoryRow(
                                            conversation = conversation,
                                            selected = conversation.id == state.selectedConversationId,
                                            backdrop = paneBackdrop,
                                            isFlatShell = isFlatShell,
                                            showProjectSubtitle = isSearching,
                                            selectionMode = selectionMode,
                                            checked = conversation.id in effectiveSelectedIds,
                                            onClick = {
                                                if (selectionMode) {
                                                    selectedIds = if (conversation.id in effectiveSelectedIds) {
                                                        effectiveSelectedIds - conversation.id
                                                    } else {
                                                        effectiveSelectedIds + conversation.id
                                                    }
                                                } else {
                                                    onConversationSelected(conversation.id)
                                                }
                                            },
                                            onEnterSelectionMode = {
                                                selectionMode = true
                                                selectedIds = setOf(conversation.id)
                                            },
                                            onTogglePin = { onConversationTogglePin(conversation) },
                                            onRename = { onConversationRename(conversation) },
                                            onMoveToProject = { onConversationMoveToProject(conversation) },
                                            onRemoveFromProject = { onConversationRemoveFromProject(conversation) },
                                            onExport = { onConversationExport(conversation) },
                                            onDelete = { onConversationDelete(conversation) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (isFlatShell) {
                        FlatPaneHeader(
                            selectionMode = selectionMode,
                            selectedCount = effectiveSelectedIds.size,
                            allSelected = selectableAllIds.isNotEmpty() && effectiveSelectedIds.size == selectableAllIds.size,
                            hasUnpinnedSelectable = unpinnedSelectableIds.isNotEmpty(),
                            onToggleSelectAll = {
                                selectedIds = if (effectiveSelectedIds.size == selectableAllIds.size) {
                                    emptySet()
                                } else {
                                    selectableAllIds.toSet()
                                }
                            },
                            onSelectUnpinned = {
                                selectedIds = unpinnedSelectableIds.toSet()
                            },
                            onExitSelectionMode = {
                                selectionMode = false
                                selectedIds = emptySet()
                            },
                            modifier = Modifier.background(containerColor),
                        )
                        FlatPaneBottomBar(
                            query = state.searchQuery,
                            onSearchChange = onSearchChange,
                            hasPermissionAttention = hasPermissionAttention,
                            hasUpdateAttention = hasUpdateAttention,
                            onOpenPermissions = onOpenPermissions,
                            onOpenSettings = onOpenSettings,
                            selectionMode = selectionMode,
                            selectedCount = effectiveSelectedIds.size,
                            onRequestBatchMove = {
                                if (selectedConversations.isNotEmpty()) {
                                    onConversationsMoveToProject(selectedConversations) {
                                        selectionMode = false
                                        selectedIds = emptySet()
                                    }
                                }
                            },
                            onRequestBatchDelete = {
                                if (effectiveSelectedIds.isNotEmpty()) {
                                    showBatchDeleteConfirm = true
                                }
                            },
                            modifier = Modifier.background(containerColor.copy(alpha = 0.96f)),
                        )
                    } else {
                        ConversationPaneTopBar(
                            containerColor = containerColor,
                            backdrop = paneBackdrop,
                            onNewConversation = onNewConversation,
                        )
                        ConversationPaneBottomDock(
                            query = state.searchQuery,
                            isRevealed = isRevealed,
                            hasPermissionAttention = hasPermissionAttention,
                            hasUpdateAttention = hasUpdateAttention,
                            containerColor = containerColor,
                            backdrop = paneBackdrop,
                            onSearchChange = onSearchChange,
                            onOpenPermissions = onOpenPermissions,
                            onOpenSettings = onOpenSettings,
                        )
                    }
                },
            ) { measurables, constraints ->
                val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)
                val topBar = measurables[1].measure(looseConstraints)
                val bottomDock = measurables[2].measure(looseConstraints)
                val topDp = topBar.height.toDp()
                val bottomDp = bottomDock.height.toDp()
                if (barInsets.top != topDp) barInsets.top = topDp
                if (barInsets.bottom != bottomDp) barInsets.bottom = bottomDp
                val body = measurables[0].measure(constraints)
                layout(constraints.maxWidth, constraints.maxHeight) {
                    body.placeRelative(0, 0)
                    topBar.placeRelative(0, 0)
                    bottomDock.placeRelative(0, constraints.maxHeight - bottomDock.height)
                }
            }

            // 侧栏物理右侧细微收边，保证浅/深/纯黑模式下与右侧聊天舞台始终保持利落边界。
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(0.5.dp)
                    .background(if (isFlatShell) flatPalette.borderSubtle else conversationPaneEdgeBorderColor()),
            )
            GlassDialog(
                show = showBatchDeleteConfirm && effectiveSelectedIds.isNotEmpty(),
                backdrop = currentGlassOverlayBackdrop() ?: paneBackdrop,
                title = stringResource(R.string.conversation_batch_delete_confirm_title),
                summary = if (hasSelectedActiveRun) {
                    "${stringResource(R.string.conversation_batch_delete_confirm_summary, effectiveSelectedIds.size)}\n${stringResource(R.string.conversation_batch_running_protected)}"
                } else {
                    stringResource(R.string.conversation_batch_delete_confirm_summary, effectiveSelectedIds.size)
                },
                onDismissRequest = { showBatchDeleteConfirm = false },
            ) {
                DialogActions(
                    confirmText = stringResource(R.string.conversation_batch_delete_action, effectiveSelectedIds.size),
                    destructive = true,
                    onCancel = { showBatchDeleteConfirm = false },
                    onConfirm = {
                        val targets = selectableIds.filter { it in effectiveSelectedIds }
                        showBatchDeleteConfirm = false
                        selectionMode = false
                        selectedIds = emptySet()
                        onConversationsBatchDelete(targets)
                    },
                )
            }
        }
    }
}

private data class WorkbenchEntry(
    val icon: ImageVector,
    val title: String,
    val trailingValue: String? = null,
    val onClick: () -> Unit,
)

@Composable
private fun PaneWorkbenchSection(
    activeModelLabel: String?,
    onOpenModelProviders: () -> Unit,
    onOpenCharacters: () -> Unit,
    onOpenTools: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenScheduledTasks: () -> Unit = {},
) {
    val modelSummary = activeModelLabel?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.conversation_model_unconfigured)
    val entries = listOf(
        WorkbenchEntry(
            icon = MiuixIcons.Glass.Processor,
            title = stringResource(R.string.conversation_dock_models),
            trailingValue = modelSummary,
            onClick = onOpenModelProviders,
        ),
        WorkbenchEntry(
            icon = MiuixIcons.Glass.Contacts,
            title = stringResource(R.string.conversation_dock_characters),
            onClick = onOpenCharacters,
        ),
        WorkbenchEntry(
            icon = MiuixIcons.Glass.GridView,
            title = stringResource(R.string.route_tools),
            onClick = onOpenTools,
        ),
        WorkbenchEntry(
            icon = MiuixIcons.Glass.BookOutline,
            title = stringResource(R.string.route_skills),
            onClick = onOpenSkills,
        ),
        WorkbenchEntry(
            icon = MiuixIcons.Glass.ClockOutline,
            title = stringResource(R.string.route_scheduled_tasks),
            onClick = onOpenScheduledTasks,
        ),
    )

    val cardColor = conversationPaneCardColor()
    val dividerIndent = ConversationPanelMetrics.WorkbenchRowHorizontalPadding +
        ConversationPanelMetrics.WorkbenchIconSize +
        ConversationPanelMetrics.WorkbenchIconGap

    val colors = MiuixTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding),
        colors = CardDefaults.defaultColors(color = cardColor),
    ) {
        entries.forEachIndexed { index, entry ->
            WorkbenchRow(entry = entry)
            if (index < entries.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(
                        start = dividerIndent,
                        end = ConversationPanelMetrics.WorkbenchRowHorizontalPadding,
                    ),
                    thickness = 0.5.dp,
                    color = colors.dividerLine.copy(alpha = 0.45f),
                )
            }
        }
    }
}

@Composable
private fun WorkbenchRow(entry: WorkbenchEntry) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = ConversationPanelMetrics.WorkbenchRowMinHeight)
            .clickable(role = Role.Button, onClick = entry.onClick)
            .padding(
                horizontal = ConversationPanelMetrics.WorkbenchRowHorizontalPadding,
                vertical = 11.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = entry.icon,
            contentDescription = null,
            modifier = Modifier.size(ConversationPanelMetrics.WorkbenchIconSize),
            tint = colors.onSurface.copy(alpha = 0.85f),
        )
        Spacer(Modifier.width(ConversationPanelMetrics.WorkbenchIconGap))
        Text(
            text = entry.title,
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
            color = colors.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!entry.trailingValue.isNullOrEmpty()) {
            Text(
                text = entry.trailingValue,
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
                modifier = Modifier
                    .widthIn(max = 136.dp)
                    .padding(start = 8.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = MiuixIcons.Glass.ChevronForward,
            contentDescription = null,
            modifier = Modifier
                .padding(start = 4.dp)
                .size(15.dp),
            tint = colors.onSurfaceVariantActions,
        )
    }
}

@Composable
private fun ConversationSectionHeader(
    group: ConversationDrawerGroup,
    isFirstSection: Boolean,
    hasWorkbenchAbove: Boolean,
    isFlatShell: Boolean = false,
) {
    val label = group.localizedLabel()
    val flatPalette = rememberFlatChatPalette()
    val topPadding = when {
        isFirstSection && hasWorkbenchAbove -> if (isFlatShell) 18.dp else ConversationPanelMetrics.FirstSectionTopPadding
        isFirstSection -> 8.dp
        else -> ConversationPanelMetrics.SectionTopPadding
    }
    val horizontalInset = if (isFlatShell) {
        20.dp
    } else {
        ConversationPanelMetrics.PaneHorizontalPadding +
            ConversationPanelMetrics.RowHorizontalPadding
    }

    Text(
        text = label,
        style = MiuixTheme.textStyles.footnote1,
        fontWeight = FontWeight.Medium,
        color = if (isFlatShell) flatPalette.textSecondary else MiuixTheme.colorScheme.onBackgroundVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = horizontalInset,
                top = topPadding,
                end = horizontalInset,
                bottom = ConversationPanelMetrics.SectionBottomPadding,
            )
            .semantics { heading() },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationHistoryRow(
    conversation: ConversationSummaryUi,
    selected: Boolean,
    backdrop: Backdrop?,
    isFlatShell: Boolean = false,
    childIndent: Dp = 0.dp,
    showProjectSubtitle: Boolean = false,
    selectionMode: Boolean = false,
    checked: Boolean = false,
    onClick: () -> Unit,
    onEnterSelectionMode: () -> Unit = {},
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onMoveToProject: () -> Unit = {},
    onRemoveFromProject: () -> Unit = {},
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    var showActionMenu by remember { mutableStateOf(false) }
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    val hapticFeedback = LocalHapticFeedback.current
    val moreAnchor = rememberGlassPopupAnchor()
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f

    val rowBackground = if (selected) {
        colors.tertiaryContainer.copy(alpha = if (isDark) 0.72f else 0.90f)
    } else {
        Color.Transparent
    }
    val rowModifier = Modifier.squircleSurface(
        color = rowBackground,
        cornerRadius = ConversationPanelMetrics.RowCornerRadius,
    )

    val titleColor = colors.onSurface
    val summaryColor = colors.onSurfaceVariantSummary
    val accentColor = colors.primary
    val avatarBorderColor = if (isDark) {
        Color.White.copy(alpha = 0.14f)
    } else {
        Color.Black.copy(alpha = 0.08f)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isFlatShell) {
                    Modifier
                        .padding(start = childIndent)
                        .onGloballyPositioned { rowBounds = it.boundsInWindow() }
                } else {
                    Modifier
                        .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding)
                        .padding(start = childIndent)
                },
            ),
    ) {
        if (isFlatShell) {
            val title = conversation.title.ifBlank { conversation.preview }
            val subtitleParts = buildList {
                if (showProjectSubtitle) {
                    conversation.projectName?.takeIf { it.isNotBlank() }?.let(::add)
                }
                conversation.characterName?.takeIf { it != title }?.let(::add)
                    ?: conversation.timeLabel.takeIf { it.isNotBlank() }?.let(::add)
            }
            val subtitle = subtitleParts.joinToString(" · ").ifBlank { null }
            FlatConversationRow(
                title = title,
                subtitle = subtitle,
                statusText = conversation.runStatus,
                selected = selected,
                isPinned = conversation.isPinned,
                isActiveRun = conversation.isActiveRun,
                selectionMode = selectionMode,
                checked = checked,
                characterAvatar = conversation.characterName?.let { name ->
                    {
                        CharacterAvatar(
                            name = name,
                            avatarPath = conversation.characterAvatarPath,
                            size = 30.dp,
                            shape = CircleShape,
                            borderWidth = 0.5.dp,
                            borderColor = avatarBorderColor,
                        )
                    }
                },
                onClick = onClick,
                onLongClick = {
                    if (!selectionMode) {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        showActionMenu = true
                    }
                },
                onMoreClick = { showActionMenu = true },
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = ConversationPanelMetrics.RowMinHeight)
                    .onGloballyPositioned { rowBounds = it.boundsInWindow() }
                    .then(rowModifier)
                    .combinedClickable(
                        onClick = onClick,
                        onLongClick = {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                            showActionMenu = true
                        },
                    )
                    .padding(
                        start = ConversationPanelMetrics.RowHorizontalPadding,
                        end = if (selected) 8.dp else ConversationPanelMetrics.RowHorizontalPadding,
                        top = ConversationPanelMetrics.RowVerticalPadding,
                        bottom = ConversationPanelMetrics.RowVerticalPadding,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (conversation.characterName != null) {
                    CharacterAvatar(
                        name = conversation.characterName,
                        avatarPath = conversation.characterAvatarPath,
                        size = ConversationPanelMetrics.CharacterAvatarSize,
                        shape = CircleShape,
                        borderWidth = 0.5.dp,
                        borderColor = avatarBorderColor,
                    )
                    Spacer(Modifier.width(ConversationPanelMetrics.CharacterAvatarGap))
                }

                Column(modifier = Modifier.weight(1f)) {
                    val title = conversation.title.ifBlank { conversation.preview }
                    Text(
                        text = title,
                        color = titleColor,
                        style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 标题与角色名相同（如尚未发起首轮对话的角色会话）时不再重复第二行。
                    conversation.characterName?.takeIf { it != title }?.let { name ->
                        Text(
                            text = name,
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                            color = summaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    conversation.runStatus?.let { status ->
                        Text(
                            text = status,
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                            color = accentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }

                if (conversation.isActiveRun) {
                    Box(
                        modifier = Modifier
                            .padding(start = ConversationPanelMetrics.ActiveDotGap)
                            .size(ConversationPanelMetrics.ActiveDotSize)
                            .clip(CircleShape)
                            .background(accentColor),
                    )
                } else if (conversation.isPinned) {
                    Icon(
                        imageVector = MiuixIcons.Glass.Pin,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .size(16.dp),
                        tint = summaryColor.copy(alpha = 0.72f),
                    )
                }

                if (selected) {
                    val moreLabel = stringResource(R.string.action_more)
                    Box(
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .glassPopupAnchor(
                                anchor = moreAnchor,
                                cornerRadius = 14.dp,
                            )
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable(
                                role = Role.Button,
                                onClickLabel = moreLabel,
                            ) {
                                showActionMenu = true
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = MiuixIcons.Glass.More,
                            contentDescription = moreLabel,
                            modifier = Modifier
                                .size(20.dp)
                                .glassPopupAnchorContent(moreAnchor),
                            tint = summaryColor,
                        )
                    }
                }
            }

            // 将选中指示条放在左内边距留白区，普通与角色会话共用同一套选中反馈语言与左对齐节奏。
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 5.5.dp)
                        .width(2.5.dp)
                        .height(16.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
            }
        }

        val pinText = stringResource(
            if (conversation.isPinned) {
                R.string.action_unpin_conversation
            } else {
                R.string.action_pin_conversation
            },
        )
        val renameText = stringResource(R.string.action_rename)
        val moveProjectText = stringResource(R.string.project_move_action)
        val removeProjectText = stringResource(R.string.project_remove_action)
        val exportText = stringResource(R.string.action_export)
        val batchSelectText = stringResource(R.string.conversation_batch_select_action)
        val deleteText = stringResource(R.string.action_delete)
        val overlayBackdrop = currentGlassOverlayBackdrop() ?: backdrop
        val menuContent: @Composable ColumnScope.() -> Unit = {
            GlassPopupItem(
                text = pinText,
                icon = MiuixIcons.Glass.Pin,
                onClick = {
                    showActionMenu = false
                    onTogglePin()
                },
            )
            GlassPopupItem(
                text = renameText,
                icon = MiuixIcons.Glass.Edit,
                onClick = {
                    showActionMenu = false
                    onRename()
                },
            )
            GlassPopupItem(
                text = moveProjectText,
                icon = Icons.Rounded.DriveFileMove,
                onClick = {
                    showActionMenu = false
                    onMoveToProject()
                },
            )
            if (conversation.projectId != null) {
                GlassPopupItem(
                    text = removeProjectText,
                    icon = Icons.Rounded.RemoveCircleOutline,
                    onClick = {
                        showActionMenu = false
                        onRemoveFromProject()
                    },
                )
            }
            GlassPopupItem(
                text = exportText,
                icon = MiuixIcons.Glass.Download,
                onClick = {
                    showActionMenu = false
                    onExport()
                },
            )
            if (isFlatShell) {
                GlassPopupItem(
                    text = batchSelectText,
                    icon = Icons.Rounded.Checklist,
                    onClick = {
                        showActionMenu = false
                        onEnterSelectionMode()
                    },
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(
                    horizontal = GlassPopupDefaults.DividerPaddingHorizontal,
                    vertical = GlassPopupDefaults.DividerPaddingVertical,
                ),
                thickness = GlassPopupDefaults.DividerThickness,
            )
            GlassPopupItem(
                text = deleteText,
                icon = MiuixIcons.Glass.Delete,
                contentColor = MiuixTheme.colorScheme.error,
                onClick = {
                    showActionMenu = false
                    onDelete()
                },
            )
        }
        TopLayer {
            if (selected && !isFlatShell) {
                GlassTransformPopup(
                    show = showActionMenu,
                    onDismissRequest = { showActionMenu = false },
                    anchor = moreAnchor,
                    backdrop = overlayBackdrop,
                    anchorContent = {
                        Icon(
                            imageVector = MiuixIcons.Glass.More,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = summaryColor,
                        )
                    },
                    content = menuContent,
                )
            } else {
                GlassPopup(
                    show = showActionMenu,
                    onDismissRequest = { showActionMenu = false },
                    anchorBounds = rowBounds,
                    backdrop = overlayBackdrop,
                    content = menuContent,
                )
            }
        }
    }
}

@Composable
private fun EmptyConversations(
    isSearching: Boolean,
    isFlatShell: Boolean = false,
) {
    val flatPalette = rememberFlatChatPalette()
    val primaryTextColor = if (isFlatShell) flatPalette.textSecondary else MiuixTheme.colorScheme.onSurfaceVariantSummary
    val badgeBg = if (isFlatShell) flatPalette.surfaceMuted else conversationPaneCardColor()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = ConversationPanelMetrics.PaneHorizontalPadding + 12.dp,
                vertical = ConversationPanelMetrics.EmptyVerticalPadding,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .squircleSurface(color = badgeBg, cornerRadius = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isSearching) MiuixIcons.Glass.Search else ConversationPaneIcons.BrandEta,
                contentDescription = null,
                modifier = Modifier.size(if (isSearching) 24.dp else 20.dp),
                tint = primaryTextColor.copy(alpha = 0.72f),
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(
                if (isSearching) R.string.conversation_no_results else R.string.conversation_empty,
            ),
            color = primaryTextColor,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
        if (!isSearching) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.conversation_empty_hint),
                color = primaryTextColor.copy(alpha = 0.75f),
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                textAlign = TextAlign.Center,
            )
        }
    }
}

private data class ConversationDrawerGroup(
    val section: ConversationDrawerSection,
    val items: List<ConversationSummaryUi>,
)

private sealed interface ConversationDrawerSection {
    data object Pinned : ConversationDrawerSection
    data object Today : ConversationDrawerSection
    data class Dated(val label: String) : ConversationDrawerSection
}

@Composable
private fun ConversationDrawerGroup.localizedLabel(): String = when (val value = section) {
    ConversationDrawerSection.Pinned -> stringResource(R.string.conversation_section_pinned)
    ConversationDrawerSection.Today -> stringResource(R.string.conversation_section_today)
    is ConversationDrawerSection.Dated -> value.label
}

private fun List<ConversationSummaryUi>.groupForDrawer(): List<ConversationDrawerGroup> {
    if (isEmpty()) return emptyList()
    val groups = mutableListOf<ConversationDrawerGroup>()
    for (conversation in this) {
        val section = conversation.drawerSection()
        val last = groups.lastOrNull()
        if (last?.section == section) {
            groups[groups.lastIndex] = last.copy(items = last.items + conversation)
        } else {
            groups += ConversationDrawerGroup(section = section, items = listOf(conversation))
        }
    }
    return groups
}

private fun ConversationSummaryUi.drawerSection(): ConversationDrawerSection = when {
    isPinned -> ConversationDrawerSection.Pinned
    isActiveRun || isUpdatedToday(updatedAtMillis) -> ConversationDrawerSection.Today
    else -> ConversationDrawerSection.Dated(timeLabel)
}

private fun isUpdatedToday(timestampMillis: Long): Boolean {
    if (timestampMillis <= 0L) return true
    val now = java.util.Calendar.getInstance()
    val target = java.util.Calendar.getInstance().apply { timeInMillis = timestampMillis }
    return now.get(java.util.Calendar.ERA) == target.get(java.util.Calendar.ERA) &&
        now.get(java.util.Calendar.YEAR) == target.get(java.util.Calendar.YEAR) &&
        now.get(java.util.Calendar.DAY_OF_YEAR) == target.get(java.util.Calendar.DAY_OF_YEAR)
}

private const val PROJECT_COLLAPSED_PREVIEW_LIMIT = 5

@Composable
private fun PaneProjectsSectionHeader(
    expanded: Boolean,
    isFlatShell: Boolean,
    onToggleExpand: () -> Unit,
    onCreateProject: () -> Unit,
) {
    val flatPalette = rememberFlatChatPalette()
    val textColor = if (isFlatShell) flatPalette.textSecondary else MiuixTheme.colorScheme.onBackgroundVariant
    val horizontalInset = if (isFlatShell) {
        20.dp
    } else {
        ConversationPanelMetrics.PaneHorizontalPadding + ConversationPanelMetrics.RowHorizontalPadding
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 0f else -90f,
        animationSpec = spring(dampingRatio = 0.9f, stiffness = 460f),
        label = "ProjectsHeaderChevron",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = horizontalInset,
                top = if (isFlatShell) 18.dp else ConversationPanelMetrics.FirstSectionTopPadding,
                end = if (isFlatShell) 12.dp else ConversationPanelMetrics.PaneHorizontalPadding + 4.dp,
                bottom = 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = onToggleExpand,
                )
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.project_section_title),
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.Medium,
                color = textColor,
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = null,
                modifier = Modifier
                    .size(16.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
                tint = textColor.copy(alpha = 0.85f),
            )
        }
        Spacer(Modifier.weight(1f))
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onCreateProject),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.CreateNewFolder,
                contentDescription = stringResource(R.string.project_create),
                modifier = Modifier.size(17.dp),
                tint = textColor,
            )
        }
    }
}

@Composable
private fun PaneCreateProjectEmptyRow(
    isFlatShell: Boolean,
    onClick: () -> Unit,
) {
    val flatPalette = rememberFlatChatPalette()
    val colors = MiuixTheme.colorScheme
    val fg = if (isFlatShell) flatPalette.textSecondary else colors.onSurfaceVariantSummary
    val horizontalInset = if (isFlatShell) 10.dp else ConversationPanelMetrics.PaneHorizontalPadding
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalInset)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.CreateNewFolder,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = fg,
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = stringResource(R.string.project_create),
            style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp),
            color = fg,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PaneProjectFolderRow(
    project: ProjectSummaryUi,
    expanded: Boolean,
    active: Boolean,
    isFlatShell: Boolean,
    backdrop: Backdrop?,
    onToggleExpand: () -> Unit,
    onNewConversation: () -> Unit,
    onEditProject: () -> Unit,
    onDeleteProject: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    val hapticFeedback = LocalHapticFeedback.current
    val flatPalette = rememberFlatChatPalette()
    val colors = MiuixTheme.colorScheme
    val titleColor = if (isFlatShell) flatPalette.textPrimary else colors.onSurface
    val subtleColor = if (isFlatShell) flatPalette.textSecondary else colors.onSurfaceVariantSummary
    val rowBg = if (active && isFlatShell) flatPalette.surfaceMuted.copy(alpha = 0.65f) else if (active) colors.tertiaryContainer.copy(alpha = 0.45f) else Color.Transparent
    val rowPaddingH = if (isFlatShell) 10.dp else ConversationPanelMetrics.PaneHorizontalPadding
    val rowShape = RoundedCornerShape(12.dp)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = rowPaddingH)
            .onGloballyPositioned { rowBounds = it.boundsInWindow() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(rowShape)
                .then(if (rowBg != Color.Transparent) Modifier.background(rowBg, rowShape) else Modifier)
                .combinedClickable(
                    onClick = onToggleExpand,
                    onLongClick = {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        showMenu = true
                    },
                )
                .padding(start = 10.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                modifier = Modifier.size(19.dp),
                tint = if (expanded || active) colors.primary else titleColor.copy(alpha = 0.85f),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = project.name,
                    style = MiuixTheme.textStyles.body1.copy(
                        fontSize = 14.5.sp,
                        fontWeight = if (active || expanded) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                project.workingDirLabel?.let { dir ->
                    Text(
                        text = dir,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.5.sp),
                        color = subtleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { showMenu = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreHoriz,
                    contentDescription = stringResource(R.string.action_more),
                    modifier = Modifier.size(17.dp),
                    tint = subtleColor,
                )
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onNewConversation),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = stringResource(R.string.project_new_chat_desc, project.name),
                    modifier = Modifier.size(18.dp),
                    tint = subtleColor,
                )
            }
        }

        val overlayBackdrop = currentGlassOverlayBackdrop() ?: backdrop
        TopLayer {
            GlassPopup(
                show = showMenu,
                onDismissRequest = { showMenu = false },
                anchorBounds = rowBounds,
                backdrop = overlayBackdrop,
            ) {
                GlassPopupItem(
                    text = stringResource(R.string.project_edit),
                    icon = Icons.Rounded.Edit,
                    onClick = {
                        showMenu = false
                        onEditProject()
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(
                        horizontal = GlassPopupDefaults.DividerPaddingHorizontal,
                        vertical = GlassPopupDefaults.DividerPaddingVertical,
                    ),
                    thickness = GlassPopupDefaults.DividerThickness,
                )
                GlassPopupItem(
                    text = stringResource(R.string.project_delete),
                    icon = Icons.Rounded.DeleteOutline,
                    contentColor = MiuixTheme.colorScheme.error,
                    onClick = {
                        showMenu = false
                        onDeleteProject()
                    },
                )
            }
        }
    }
}

@Composable
private fun PaneProjectEmptyChatsHint(
    isFlatShell: Boolean,
    onClick: () -> Unit,
) {
    val flatPalette = rememberFlatChatPalette()
    val subtle = if (isFlatShell) flatPalette.textSecondary else MiuixTheme.colorScheme.onSurfaceVariantSummary
    val startInset = if (isFlatShell) 40.dp else ConversationPanelMetrics.PaneHorizontalPadding + 42.dp
    Text(
        text = stringResource(R.string.project_empty_chats),
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
        color = subtle.copy(alpha = 0.8f),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = startInset, end = 16.dp, top = 4.dp, bottom = 6.dp),
    )
}

@Composable
private fun PaneProjectShowMoreRow(
    hiddenCount: Int,
    showingAll: Boolean,
    isFlatShell: Boolean,
    onClick: () -> Unit,
) {
    val flatPalette = rememberFlatChatPalette()
    val subtle = if (isFlatShell) flatPalette.textSecondary else MiuixTheme.colorScheme.onSurfaceVariantSummary
    val startInset = if (isFlatShell) 40.dp else ConversationPanelMetrics.PaneHorizontalPadding + 42.dp
    Text(
        text = stringResource(
            if (showingAll) R.string.project_show_less else R.string.project_show_more,
            hiddenCount,
        ),
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
        color = subtle,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = startInset, end = 16.dp, top = 4.dp, bottom = 6.dp),
    )
}
