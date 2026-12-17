package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.domain.model.StepSnapshot
import dev.pipedeck.domain.model.StepStatus
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.smallFont
import dev.pipedeck.ui.common.smooth
import java.awt.*
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Duration
import java.time.Instant
import javax.swing.*

data class StepRow(val step: StepSnapshot, val depth: Int, val hasChildren: Boolean, val expanded: Boolean)

/**
 * Build steps as a flat, indented list so each row can use the full width: status icon and name on the left,
 * a timeline bar (position and length relative to the whole build) and the duration on the right.
 * Groups (e.g. "runs in parallel") collapse with the chevron, Left/Right, or a click on the chevron.
 */
class StepList(
    private val onOpen: (StepSnapshot) -> Unit,
    private val menu: (StepSnapshot) -> DefaultActionGroup?,
) : JBList<StepRow>(CollectionListModel()) {
    private var steps: List<StepSnapshot> = emptyList()
    private val collapsed = HashSet<String>()

    /** Build start/end used to place timeline bars; null hides them. */
    var span: Pair<Instant, Instant>? = null
        set(v) { field = v; repaint() }

    private val listModel get() = model as CollectionListModel<StepRow>

    init {
        cellRenderer = StepRenderer()
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        getAccessibleContext().accessibleName = "Build steps"
        ListSpeedSearch.installOn(this) { it.step.displayName }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val i = rowAt(e) ?: return
                val r = listModel.getElementAt(i)
                if (e.button == MouseEvent.BUTTON1 && r.hasChildren && e.clickCount == 1 && inChevron(r, e.x)) toggle(r)
                else if (e.button == MouseEvent.BUTTON1 && e.clickCount == 2) onOpen(r.step)
            }

            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)
            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val i = rowAt(e) ?: return
                selectedIndex = i
                val g = menu(listModel.getElementAt(i).step) ?: return
                ActionManager.getInstance().createActionPopupMenu(ActionPlaces.POPUP, g).component.show(this@StepList, e.x, e.y)
            }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val r = selectedValue ?: return
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> { onOpen(r.step); e.consume() }
                    KeyEvent.VK_LEFT -> if (r.hasChildren && r.expanded) { toggle(r); e.consume() }
                    KeyEvent.VK_RIGHT -> if (r.hasChildren && !r.expanded) { toggle(r); e.consume() }
                }
            }
        })
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val i = rowAt(event) ?: return null
        val s = listModel.getElementAt(i).step
        return buildString {
            append("<html><b>").append(com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(s.displayName)).append("</b> (")
            append(kind(s)).append("): ").append(s.status.label)
            s.startedAt?.let { append("<br>Started ").append(StatusUi.absolute(it)) }
            s.finishedAt?.let { append("<br>Finished ").append(StatusUi.absolute(it)) }
            s.duration(Instant.now())?.let { append("<br>Duration ").append(StatusUi.duration(it)) }
            append("</html>")
        }
    }

    private fun rowAt(e: MouseEvent): Int? {
        val i = locationToIndex(e.point)
        return if (i >= 0 && getCellBounds(i, i).contains(e.point)) i else null
    }

    private fun inChevron(r: StepRow, x: Int): Boolean {
        val start = JBUI.scale(PAD + r.depth * INDENT)
        return x in start - JBUI.scale(4)..start + JBUI.scale(CHEVRON + 4)
    }

    private fun toggle(r: StepRow) {
        if (!collapsed.add(r.step.id)) collapsed.remove(r.step.id)
        rebuild(r.step.id)
    }

    /** Replaces the steps; [keepState] keeps collapsed groups (same build refreshed). */
    fun setSteps(newSteps: List<StepSnapshot>, keepState: Boolean) {
        if (!keepState) collapsed.clear()
        steps = newSteps
        rebuild(selectedValue?.step?.id)
    }

    private fun rebuild(selectId: String?) {
        val rows = ArrayList<StepRow>()
        fun add(s: StepSnapshot, depth: Int) {
            val open = s.id !in collapsed
            rows += StepRow(s, depth, s.children.isNotEmpty(), open)
            if (open) s.children.forEach { add(it, depth + 1) }
        }
        steps.forEach { add(it, 0) }
        listModel.replaceAll(rows)
        selectId?.let { id -> rows.indexOfFirst { it.step.id == id }.takeIf { it >= 0 }?.let { selectedIndex = it } }
    }

    /** Expands ancestors if needed and selects the first failed or errored step. */
    fun selectFirstFailed(): Boolean {
        fun path(s: StepSnapshot): List<StepSnapshot>? {
            for (c in s.children) path(c)?.let { return listOf(s) + it }
            return if (s.status.isProblem) listOf(s) else null
        }
        val p = steps.firstNotNullOfOrNull { path(it) } ?: return false
        p.dropLast(1).forEach { collapsed.remove(it.id) }
        rebuild(p.last().id)
        ensureIndexIsVisible(selectedIndex)
        return true
    }

    private inner class StepRenderer : JComponent(), ListCellRenderer<StepRow> {
        private var row: StepRow? = null
        private var selected = false
        private var listBg: Color = UIUtil.getListBackground()
        private var selBg: Color = UIUtil.getListSelectionBackground(true)
        private var selFg: Color = UIUtil.getListSelectionForeground(true)

        override fun getAccessibleContext(): javax.accessibility.AccessibleContext {
            if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
                override fun getAccessibleRole() = javax.accessibility.AccessibleRole.LABEL
            }
            return accessibleContext
        }

        override fun getListCellRendererComponent(list: JList<out StepRow>, value: StepRow, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
            row = value; selected = isSelected
            listBg = list.background; selBg = list.selectionBackground; selFg = list.selectionForeground
            preferredSize = Dimension(JBUI.scale(100), JBUI.scale(ROW_HEIGHT))
            val s = value.step
            val d = s.duration(Instant.now())
            getAccessibleContext().accessibleName = buildString {
                append(s.displayName).append(", ").append(kind(s)).append(", ").append(s.status.label)
                d?.let { append(", ").append(StatusUi.duration(it)) }
                if (value.hasChildren) append(if (value.expanded) ", expanded" else ", collapsed")
            }
            return this
        }

        override fun paintComponent(g: Graphics) {
            val r = row ?: return
            val s = r.step
            val g2 = g.smooth()
            try {
                g2.color = if (selected) selBg else listBg
                g2.fillRect(0, 0, width, height)
                if (s.status.isProblem) { g2.color = RowColors.failure; g2.fillRect(0, 0, JBUI.scale(3), height) }

                val fg = if (selected) selFg else UIUtil.getListForeground()
                val muted = if (selected) selFg else UIUtil.getContextHelpForeground()
                var x = JBUI.scale(PAD + r.depth * INDENT)
                if (r.hasChildren) {
                    val chevron = if (r.expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
                    chevron.paintIcon(this, g2, x, (height - chevron.iconHeight) / 2)
                }
                x += JBUI.scale(CHEVRON + 4)
                val icon = StatusUi.icon(s.status)
                icon.paintIcon(this, g2, x, (height - icon.iconHeight) / 2)
                x += icon.iconWidth + JBUI.scale(8)

                // Right side: duration column, then timeline bar to its left.
                val small = smallFont()
                val sfm = g2.getFontMetrics(small)
                val right = width - JBUI.scale(10)
                val durW = JBUI.scale(52)
                val dur = s.duration(Instant.now())
                g2.font = small
                g2.color = if (s.status.isProblem && !selected) RowColors.failure else muted
                val durText = when {
                    dur != null -> StatusUi.duration(dur)
                    s.status == StepStatus.SKIPPED -> "not run"
                    s.status == StepStatus.PENDING -> "pending"
                    else -> ""
                }
                g2.drawString(durText, right - sfm.stringWidth(durText), (height - sfm.height) / 2 + sfm.ascent)
                var textRight = right - durW
                val barW = JBUI.scale(64)
                val sp = span
                if (sp != null && width >= JBUI.scale(420) && s.startedAt != null && s.status != StepStatus.SKIPPED) {
                    val bx = textRight - barW
                    val total = Duration.between(sp.first, sp.second).toMillis().coerceAtLeast(1)
                    val from = Duration.between(sp.first, s.startedAt).toMillis().coerceIn(0, total)
                    val to = Duration.between(sp.first, s.finishedAt ?: Instant.now()).toMillis().coerceIn(from, total)
                    val by = (height - JBUI.scale(6)) / 2
                    g2.color = Color(muted.red, muted.green, muted.blue, 40)
                    g2.fillRoundRect(bx, by, barW, JBUI.scale(6), JBUI.scale(6), JBUI.scale(6))
                    g2.color = when {
                        s.status.isProblem -> RowColors.failure
                        s.status == StepStatus.RUNNING -> RowColors.running
                        s.status == StepStatus.SUCCEEDED -> RowColors.success
                        else -> RowColors.neutral
                    }
                    val x0 = bx + (barW * from / total).toInt()
                    val w = maxOf(JBUI.scale(3), (barW * (to - from) / total).toInt())
                    g2.fillRoundRect(x0, by, minOf(w, bx + barW - x0), JBUI.scale(6), JBUI.scale(6), JBUI.scale(6))
                    textRight = bx - JBUI.scale(10)
                }

                // Name, then the step kind as quiet text; the kind is dropped first when space runs out.
                val nameFont = UIUtil.getLabelFont().let { if (s.status.isProblem) it.deriveFont(Font.BOLD) else it }
                val fm = g2.getFontMetrics(nameFont)
                val room = textRight - x
                val name = dev.pipedeck.application.presentation.PipelinePresentation.middleEllipsis(s.displayName) { fm.stringWidth(it) <= room }
                g2.font = nameFont
                g2.color = if (s.status.isProblem && !selected) RowColors.failure else if (s.status == StepStatus.SKIPPED) muted else fg
                g2.drawString(name, x, (height - fm.height) / 2 + fm.ascent)
                val kindText = kind(s) + (s.attempt?.let { " · attempt $it" } ?: "")
                val kx = x + fm.stringWidth(name) + JBUI.scale(8)
                if (kx + sfm.stringWidth(kindText) <= textRight) {
                    g2.font = small; g2.color = muted
                    g2.drawString(kindText, kx, (height - sfm.height) / 2 + sfm.ascent)
                }
            } finally { g2.dispose() }
        }
    }

    companion object {
        private const val ROW_HEIGHT = 28
        private const val PAD = 8
        private const val INDENT = 18
        private const val CHEVRON = 16

        fun kind(s: StepSnapshot): String = when (s.type) {
            "in_parallel" -> "parallel"
            "do" -> "sequence"
            else -> s.type
        }
    }
}
