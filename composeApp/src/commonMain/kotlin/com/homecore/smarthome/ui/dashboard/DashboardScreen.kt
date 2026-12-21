package com.homecore.smarthome.ui.dashboard

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.homecore.smarthome.hub.TemplateRender
import com.homecore.smarthome.dashboard.CardSlot
import com.homecore.smarthome.dashboard.DashboardInfo
import com.homecore.smarthome.dashboard.EditorAction
import com.homecore.smarthome.dashboard.EditorDoc
import com.homecore.smarthome.dashboard.EditorView
import com.homecore.smarthome.dashboard.KeyedCard
import com.homecore.smarthome.dashboard.ViewTypes
import com.homecore.smarthome.history.Sample
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.PageHeader
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.components.SegmentedTabs
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p3
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.serialization.json.JsonObject

/**
 * Dashboards: the saved (or auto-generated) Lovelace config of the current hub as a responsive lazy grid, with an edit
 * mode (add / move / resize / configure cards, views, YAML, undo / redo).
 */
@Composable
fun DashboardScreen(
    model: DashboardModel,
    expanded: Boolean,
    cameraDevice: (String) -> SmartDevice? = { null },
    onMessage: (String) -> Unit = {},
) {
    val p3 = LocalStrings.current.p3
    val entitiesState = model.entities.collectAsState()
    val shown by model.shown.collectAsState()
    val editor by model.editor.collectAsState()
    val saved by model.saved.collectAsState()
    val dashboards by model.dashboards.collectAsState()
    val urlPath by model.urlPath.collectAsState()
    val admin by model.admin.collectAsState()
    val selectedView by model.selectedView.collectAsState()
    val history by model.history.samples.collectAsState()
    val historyState = rememberUpdatedState(history)
    LaunchedEffect(model) { model.messages.collect(onMessage) }

    val doc: EditorDoc = editor?.doc ?: shown
    val viewIndex = selectedView.coerceIn(0, (doc.views.size - 1).coerceAtLeast(0))
    val view = doc.views.getOrNull(viewIndex)
    val info = dashboards.firstOrNull { it.urlPath == urlPath }
    val canEdit = admin || (info?.userId != null)

    val actions = remember(model) {
        object : CardActions {
            override fun toggle(entityId: String) = model.toggle(entityId)
            override fun call(domain: String, service: String, data: JsonObject) = model.callService(domain, service, data)
            override fun navigate(path: String) {
                val i = model.shown.value.views.indexOfFirst { it.view.path == path }
                if (i >= 0) model.selectView(i)
            }
            override suspend fun renderTemplate(template: String): String = model.hub.value.renderTemplate(template)
            override suspend fun renderTemplateWithListeners(template: String): TemplateRender = model.hub.value.renderTemplateWithListeners(template)
            override fun history(entityId: String): List<Sample> = historyState.value[entityId].orEmpty()
            override fun cameraDevice(entityId: String): SmartDevice? = cameraDevice(entityId)
        }
    }

    var picker by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<KeyedCard?>(null) }
    var viewDialog by remember { mutableStateOf<Int?>(null) }
    var yaml by remember { mutableStateOf(false) }
    var newDashboard by remember { mutableStateOf(false) }

    CompositionLocalProvider(
        LocalEntities provides entitiesState,
        LocalCardActions provides actions,
        LocalEditing provides (editor != null),
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = if (expanded) 28.dp else 16.dp)) {
            PageHeader(
                doc.config.title ?: info?.title ?: p3.dashboard,
                subtitle = when {
                    editor?.dirty == true -> p3.unsavedChanges
                    editor != null -> p3.dragHint
                    saved == null -> p3.autoGenerated
                    else -> null
                },
                modifier = Modifier.padding(top = if (expanded) 24.dp else 12.dp),
            ) {
                if (editor == null) {
                    DashboardMenu(dashboards, urlPath, onSelect = model::selectDashboard, onNew = { newDashboard = true }, onDelete = model::deleteDashboard, canDelete = admin || info?.userId != null)
                    if (canEdit) PillButton(p3.edit, model::startEditing, icon = Lucide.Pencil, style = PillStyle.Outline, modifier = Modifier.testTag("dashboard-edit"))
                } else {
                    val ed = editor!!
                    IconButton({ model.dispatch(EditorAction.Undo) }, enabled = ed.canUndo, modifier = Modifier.testTag("undo")) { Icon(Lucide.Undo2, p3.undo) }
                    IconButton({ model.dispatch(EditorAction.Redo) }, enabled = ed.canRedo, modifier = Modifier.testTag("redo")) { Icon(Lucide.Redo2, p3.redo) }
                    IconButton({ yaml = true }) { Icon(Lucide.Braces, p3.codeEditor) }
                    PillButton(p3.addCard, { picker = true }, icon = Lucide.Plus, style = PillStyle.Outline, modifier = Modifier.testTag("add-card"))
                    if (ed.dirty) PillButton(p3.discard, model::cancelEditing, style = PillStyle.Ghost)
                    PillButton(if (ed.dirty) p3.save else p3.done, { if (ed.dirty) model.save() else model.cancelEditing() }, icon = if (ed.dirty) Lucide.Save else Lucide.Check, modifier = Modifier.testTag("dashboard-done"))
                }
            }
            if (doc.views.size > 1 || editor != null) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                SegmentedTabs(
                    doc.views.indices.toList(), viewIndex, { model.selectView(it) }, { doc.views[it].title },
                    modifier = Modifier.weight(1f, fill = false),
                    icon = { i -> doc.views[i].view.icon?.let { iconFor(it) } },
                )
                if (editor != null) {
                    IconButton({ viewDialog = viewIndex }, enabled = view != null) { Icon(Lucide.Settings, p3.editView) }
                    IconButton({ model.dispatch(EditorAction.AddView(p3.viewTitle + " ${doc.views.size + 1}")) }) { Icon(Lucide.Plus, p3.addView) }
                }
            }
            if (view == null) {
                Text(p3.noCards, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                ViewGrid(model, viewIndex, view, editing = editor != null, onEdit = { editing = it }, onAddSection = { model.dispatch(EditorAction.AddSection(viewIndex, p3.section)) })
            }
        }

        if (picker) CardPickerDialog(entitiesState.value, { picker = false }) { card ->
            picker = false
            val v = editor?.currentView
            val slot = if (v?.sections != null) {
                if (v.sections!!.isEmpty()) model.dispatch(EditorAction.AddSection(viewIndex, null))
                CardSlot(viewIndex, (model.editor.value?.currentView?.sections?.size ?: 1) - 1)
            } else CardSlot(viewIndex)
            model.dispatch(EditorAction.AddCard(slot, card))
        }
        editing?.let { kc ->
            CardEditorDialog(kc.config, entitiesState.value, { editing = null }) { cfg ->
                model.dispatch(EditorAction.UpdateCard(kc.key, cfg)); editing = null
            }
        }
        viewDialog?.let { i ->
            val v = doc.views.getOrNull(i)?.view
            if (v != null) ViewDialog(
                v.title, v.path, v.icon, v.effectiveType, canDelete = doc.views.size > 1,
                onDismiss = { viewDialog = null },
                onDelete = { model.dispatch(EditorAction.RemoveView(i)); viewDialog = null },
            ) { t, p, ic, ty -> model.dispatch(EditorAction.UpdateView(i, t, p, ic, ty)); viewDialog = null }
        }
        if (yaml) editor?.let { ed ->
            DashboardYamlDialog(ed.config, entitiesState.value.keys, { yaml = false }) { model.dispatch(EditorAction.ReplaceAll(it)); yaml = false }
        }
        if (newDashboard) NewDashboardDialog(model.hub.value.kind == "server", { newDashboard = false }) { p, t, i, personal ->
            newDashboard = false; model.createDashboard(p, t, i, personal)
        }
    }
}

@Composable
private fun DashboardMenu(
    dashboards: List<DashboardInfo>, current: String?, canDelete: Boolean,
    onSelect: (String?) -> Unit, onNew: () -> Unit, onDelete: (DashboardInfo) -> Unit,
) {
    val p3 = LocalStrings.current.p3
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }, Modifier.testTag("dashboard-menu")) { Icon(Lucide.LayoutDashboard, p3.dashboards) }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(text = { Text(p3.dashboard + if (current == null) "  ✓" else "") }, onClick = { open = false; onSelect(null) })
            dashboards.forEach { d ->
                DropdownMenuItem(
                    text = { Text(d.title + (if (d.userId != null) " · ${p3.personal}" else "") + if (current == d.urlPath) "  ✓" else "") },
                    onClick = { open = false; onSelect(d.urlPath) },
                    leadingIcon = { Icon(iconFor(d.icon), null, Modifier.size(18.dp)) },
                )
            }
            DropdownMenuItem(text = { Text(p3.newDashboard) }, onClick = { open = false; onNew() }, leadingIcon = { Icon(Lucide.Plus, null, Modifier.size(18.dp)) })
            dashboards.firstOrNull { it.urlPath == current }?.takeIf { canDelete }?.let { d ->
                DropdownMenuItem(text = { Text(p3.deleteDashboard, color = MaterialTheme.colorScheme.error) }, onClick = { open = false; onDelete(d) }, leadingIcon = { Icon(Lucide.Trash2, null, Modifier.size(18.dp)) })
            }
        }
    }
}

/** Grid columns for the available width: phone 2, small tablet 4, tablet 6, desktop 8 (cards span by their 12-column width). */
fun gridColumnsFor(widthDp: Float): Int = when {
    widthDp < 600 -> 2
    widthDp < 900 -> 4
    widthDp < 1300 -> 6
    else -> 8
}

private sealed interface GridItem {
    val key: Any
    data class Card(val card: KeyedCard, val slot: CardSlot, val index: Int, val count: Int) : GridItem { override val key: Any get() = card.key }
    data class Section(val sectionKey: Long, val title: String?, val section: Int) : GridItem { override val key: Any get() = "s$sectionKey" }
    data class AddSection(val view: Long) : GridItem { override val key: Any get() = "add-section-$view" }
}

private fun itemsOf(viewIndex: Int, v: EditorView, editing: Boolean): List<GridItem> = buildList {
    val sections = v.sections
    if (sections == null) {
        v.cards.forEachIndexed { i, c -> add(GridItem.Card(c, CardSlot(viewIndex), i, v.cards.size)) }
    } else {
        if (v.cards.isNotEmpty()) v.cards.forEachIndexed { i, c -> add(GridItem.Card(c, CardSlot(viewIndex), i, v.cards.size)) }
        sections.forEachIndexed { si, s ->
            if (editing || s.section.title != null) add(GridItem.Section(s.key, s.section.title, si))
            s.cards.forEachIndexed { i, c -> add(GridItem.Card(c, CardSlot(viewIndex, si), i, s.cards.size)) }
        }
        if (editing) add(GridItem.AddSection(v.key))
    }
}

@Composable
private fun ViewGrid(
    model: DashboardModel, viewIndex: Int, view: EditorView, editing: Boolean,
    onEdit: (KeyedCard) -> Unit, onAddSection: () -> Unit,
) {
    val p3 = LocalStrings.current.p3
    val items = remember(view, editing) { itemsOf(viewIndex, view, editing) }
    val itemsNow = rememberUpdatedState(items)
    val grid = rememberLazyGridState()
    var dragKey by remember { mutableStateOf<Long?>(null) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    val panel = view.view.effectiveType == ViewTypes.PANEL

    fun drop() {
        val key = dragKey ?: return
        val target = dropTarget(grid, key, dragOffset)
        dragKey = null; dragOffset = Offset.Zero
        val t = target?.let { k -> itemsNow.value.firstOrNull { it.key == k } } ?: return
        when (t) {
            is GridItem.Card -> model.dispatch(EditorAction.MoveCardTo(key, t.slot, t.index))
            is GridItem.Section -> model.dispatch(EditorAction.MoveCardTo(key, CardSlot(viewIndex, t.section), 0))
            else -> {}
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = if (panel) 1 else gridColumnsFor(maxWidth.value)
        LazyVerticalGrid(
            GridCells.Fixed(columns), Modifier.fillMaxSize().testTag("dashboard-grid"), state = grid,
            contentPadding = PaddingValues(bottom = 24.dp, top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items.size, key = { items[it].key }, span = { i ->
                when (val it = items[i]) {
                    is GridItem.Card -> GridItemSpan(if (panel) 1 else spanOf(it.card.config, columns))
                    else -> GridItemSpan(maxLineSpan)
                }
            }) { i ->
                when (val item = items[i]) {
                    is GridItem.Section -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                        SectionTitle(item.title ?: "${p3.section} ${item.section + 1}")
                        Spacer(Modifier.weight(1f))
                        if (editing) IconButton({ model.dispatch(EditorAction.RemoveSection(viewIndex, item.section)) }) { Icon(Lucide.Trash2, p3.delete) }
                    }
                    is GridItem.AddSection -> PillButton(p3.addSection, onAddSection, icon = Lucide.Plus, style = PillStyle.Ghost)
                    is GridItem.Card -> if (!editing) LovelaceCard(item.card.config, Modifier.fillMaxWidth()) else {
                        val dragging = dragKey == item.card.key
                        EditableCard(
                            item, columns,
                            modifier = Modifier
                                .zIndex(if (dragging) 1f else 0f)
                                .graphicsLayer {
                                    if (dragging) { translationX = dragOffset.x; translationY = dragOffset.y; scaleX = 1.03f; scaleY = 1.03f; alpha = 0.92f }
                                }
                                .pointerInput(item.card.key) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { dragKey = item.card.key; dragOffset = Offset.Zero },
                                        onDrag = { change, amount -> change.consume(); dragOffset += amount },
                                        onDragEnd = ::drop, onDragCancel = { dragKey = null; dragOffset = Offset.Zero },
                                    )
                                },
                            handle = Modifier.pointerInput(item.card.key) {
                                detectDragGestures(
                                    onDragStart = { dragKey = item.card.key; dragOffset = Offset.Zero },
                                    onDrag = { change, amount -> change.consume(); dragOffset += amount },
                                    onDragEnd = ::drop, onDragCancel = { dragKey = null; dragOffset = Offset.Zero },
                                )
                            },
                            onEdit = { onEdit(item.card) },
                            dispatch = model::dispatch,
                        )
                    }
                }
            }
        }
    }
}

/** The grid item under the dragged card's centre. */
private fun dropTarget(grid: LazyGridState, key: Long, offset: Offset): Any? {
    val info = grid.layoutInfo.visibleItemsInfo
    val dragged = info.firstOrNull { it.key == key } ?: return null
    val cx = dragged.offset.x + dragged.size.width / 2f + offset.x
    val cy = dragged.offset.y + dragged.size.height / 2f + offset.y
    return info.firstOrNull { it.key != key && cx >= it.offset.x && cx <= it.offset.x + it.size.width && cy >= it.offset.y && cy <= it.offset.y + it.size.height }?.key
}

@Composable
private fun EditableCard(
    item: GridItem.Card, gridColumns: Int, modifier: Modifier, handle: Modifier,
    onEdit: () -> Unit, dispatch: (EditorAction) -> Unit,
) {
    val p3 = LocalStrings.current.p3
    val key = item.card.key
    val cols = item.card.columns
    val label = cardTypeLabel(item.card.type)
    Column(
        modifier.fillMaxWidth().testTag("card-$key").semantics {
            customActions = listOf(
                CustomAccessibilityAction(p3.moveUp) { dispatch(EditorAction.MoveCard(key, item.index - 1)); true },
                CustomAccessibilityAction(p3.moveDown) { dispatch(EditorAction.MoveCard(key, item.index + 1)); true },
                CustomAccessibilityAction(p3.edit) { onEdit(); true },
                CustomAccessibilityAction(p3.delete) { dispatch(EditorAction.RemoveCard(key)); true },
            )
        },
    ) {
        Box(Modifier.clip(RoundedCornerShape(16.dp))) { LovelaceCard(item.card.config, Modifier.fillMaxWidth()) }
        GlassPanel(Modifier.fillMaxWidth().padding(top = 4.dp), contentPadding = 2.dp, strong = true, shape = RoundedCornerShape(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Lucide.GripVertical, p3.dragHint, handle.padding(horizontal = 6.dp).size(18.dp).testTag("drag-$key"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (gridColumns > 1) {
                    IconButton({ dispatch(EditorAction.ResizeCard(key, (cols - 3).coerceAtLeast(3))) }, Modifier.size(32.dp), enabled = cols > 3) { Icon(Lucide.Minus, "${p3.width} −", Modifier.size(16.dp)) }
                    Text("$cols", style = MaterialTheme.typography.labelSmall)
                    IconButton({ dispatch(EditorAction.ResizeCard(key, (cols + 3).coerceAtMost(12))) }, Modifier.size(32.dp), enabled = cols < 12) { Icon(Lucide.Plus, "${p3.width} +", Modifier.size(16.dp)) }
                }
                IconButton({ dispatch(EditorAction.MoveCard(key, item.index - 1)) }, Modifier.size(32.dp).testTag("move-up-$key"), enabled = item.index > 0) { Icon(Lucide.ChevronLeft, p3.moveUp, Modifier.size(16.dp)) }
                IconButton({ dispatch(EditorAction.MoveCard(key, item.index + 1)) }, Modifier.size(32.dp).testTag("move-down-$key"), enabled = item.index < item.count - 1) { Icon(Lucide.ChevronRight, p3.moveDown, Modifier.size(16.dp)) }
                IconButton(onEdit, Modifier.size(32.dp).testTag("edit-$key")) { Icon(Lucide.Pencil, p3.edit, Modifier.size(16.dp)) }
                IconButton({ dispatch(EditorAction.DuplicateCard(key)) }, Modifier.size(32.dp)) { Icon(Lucide.Copy, p3.duplicate, Modifier.size(16.dp)) }
                IconButton({ dispatch(EditorAction.RemoveCard(key)) }, Modifier.size(32.dp).testTag("delete-$key")) { Icon(Lucide.Trash2, p3.delete, Modifier.size(16.dp), tint = HomeColors.Coral) }
            }
        }
    }
}
