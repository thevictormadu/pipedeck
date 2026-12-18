package dev.pipedeck.ui.details

import dev.pipedeck.ui.common.*
import com.intellij.icons.AllIcons
import com.intellij.ui.CollectionListModel
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.workload.ReleaseRules
import dev.pipedeck.application.workload.ReleaseSnapshot
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.application.workload.WorkloadHealth
import dev.pipedeck.application.workload.WorkloadRules
import dev.pipedeck.application.workload.WorkloadSnapshot
import dev.pipedeck.ui.common.BadgeComponent
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.smallFont
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics
import java.awt.LayoutManager
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Instant
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel

/**
 * RUNTIME as Finder-style columns (decision 95): Workloads | Members | Details. When the pane is too narrow for all three,
 * it shows the deepest opened ones and a breadcrumb to go back. Lists repaint on polls; only the details column is
 * rebuilt, and only when what it shows changed.
 */
internal class RuntimeColumns(private val host: Host) {
    interface Host {
        val sharedName: String?
        val sharedContext: String?
        fun release(b: WorkloadBinding): ReleaseSnapshot?
        fun snapshot(b: WorkloadBinding): WorkloadSnapshot?
        fun loading(id: String): Boolean
        fun watched(id: String): Boolean
        fun linkMenu(b: WorkloadBinding, c: Component, x: Int, y: Int)
        /** Release-wide lines above the members (failures, unreadable resources, hidden Deployments). */
        fun releaseNotices(b: WorkloadBinding, s: ReleaseSnapshot): List<JComponent>
        /** The environment lock line for the workload row (text, warning), or null (decision 102). */
        fun lockLine(b: WorkloadBinding, now: Instant): Pair<String, Boolean>?
        fun detail(link: WorkloadBinding, member: RuntimeNav.Member, now: Instant): JComponent
        /** What the details column depends on; it is rebuilt only when this changes. */
        fun detailKey(link: WorkloadBinding, member: RuntimeNav.Member): Any?
    }

    private val links = CollectionListModel<WorkloadBinding>()
    private val members = CollectionListModel<RuntimeNav.Member>()
    private val linkList = fitted(links)
    private val memberList = fitted(members)
    private val releaseInfo = JPanel(VerticalLayout(0)).apply { isOpaque = false; border = JBUI.Borders.empty(0, 8, 4, 8) }
    private val detailHolder = object : JPanel(BorderLayout()), javax.swing.Scrollable {
        override fun getPreferredScrollableViewportSize() = preferredSize
        override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = JBUI.scale(16)
        override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = r.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }.apply { isOpaque = false; border = JBUI.Borders.empty(0, 10, 8, 8) }
    private val detailScroll = JBScrollPane(detailHolder).apply { border = JBUI.Borders.empty(); horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER }

    private var linkId: String? = null
    private var memberId: String? = null
    private val stubsOpen = HashSet<String>()
    /** Deepest opened column: 0 workloads, 1 members, 2 details; decides what a narrow pane shows. */
    private var depth = 0
    private var detailShown: Any? = NONE
    private var updating = false
    private var now = Instant.now()

    private val titles = listOf(heading("WORKLOADS"), heading("MEMBERS"), heading("DETAILS"))
    private val columns: List<JComponent> = listOf(
        column(titles[0], scroll(linkList)),
        column(titles[1], JPanel(BorderLayout()).apply { isOpaque = false; add(releaseInfo, BorderLayout.NORTH); add(scroll(memberList), BorderLayout.CENTER) }),
        column(titles[2], detailScroll),
    )
    private val back = ActionLink("") { goBack() }.apply { setIcon(AllIcons.Actions.Back, false); font = smallFont() }
    private val crumb = JBLabel().apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground() }
    private val breadcrumb = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        isOpaque = false; border = JBUI.Borders.empty(2, 0, 4, 0)
        add(back, BorderLayout.WEST); add(crumb, BorderLayout.CENTER)
    }
    private val grid = object : JPanel(null) {
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            g.color = JBColor.border()
            for (c in components) if (c.isVisible && c.x > 0) g.drawLine(c.x - 1, 0, c.x - 1, height)
        }
    }.apply { isOpaque = false; layout = Columns(); columns.forEach { add(it) } }

    val component = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(breadcrumb, BorderLayout.NORTH)
        add(grid, BorderLayout.CENTER)
    }

    init {
        linkList.cellRenderer = LinkRenderer()
        memberList.cellRenderer = MemberRenderer()
        for (l in listOf(linkList, memberList)) {
            l.selectionMode = ListSelectionModel.SINGLE_SELECTION
            l.isOpaque = false
            l.emptyText.clear()
        }
        linkList.emptyText.text = "No workloads linked"
        linkList.addListSelectionListener { if (!it.valueIsAdjusting && !updating) linkList.selectedValue?.let { b -> selectLink(b.id, open = true) } }
        memberList.addListSelectionListener { if (!it.valueIsAdjusting && !updating) memberList.selectedValue?.let { m -> selectMember(m) } }
        linkList.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = menuClick(e)
            override fun mouseReleased(e: MouseEvent) = menuClick(e)
            private fun menuClick(e: MouseEvent) {
                val i = linkList.locationToIndex(e.point).takeIf { it >= 0 && linkList.getCellBounds(it, it)?.contains(e.point) == true } ?: return
                val onMore = e.id == MouseEvent.MOUSE_PRESSED && e.x >= linkList.width - JBUI.scale(MORE_WIDTH)
                if (e.isPopupTrigger || onMore) { linkList.selectedIndex = i; host.linkMenu(links.getElementAt(i), linkList, e.x, e.y); e.consume() }
            }
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.x >= linkList.width - JBUI.scale(MORE_WIDTH)) return
                val i = linkList.locationToIndex(e.point).takeIf { it >= 0 && linkList.getCellBounds(it, it)?.contains(e.point) == true } ?: return
                if (links.getElementAt(i).id == linkId) selectLink(linkId!!, open = true)
            }
        })
        // The folded "scaled to 0" row opens and closes on click or Enter; arrow keys only move past it.
        memberList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (memberList.getCellBounds(memberList.selectedIndex, memberList.selectedIndex)?.contains(e.point) != true) return
                when (val m = memberList.selectedValue) {
                    is RuntimeNav.Stubs -> toggleStubs(m)
                    null -> {}
                    else -> if (depth < 2) selectMember(m)
                }
            }
        })
        keys(linkList, next = {
            when {
                link()?.isRelease == false -> { depth = 2; relayout() }
                members.size > 0 -> focus(memberList, 1)
            }
        }, prev = null)
        keys(memberList, next = {
            when (val m = memberList.selectedValue) {
                is RuntimeNav.Stubs -> toggleStubs(m)
                null -> {}
                else -> { depth = 2; relayout() }
            }
        }, prev = { focus(linkList, 0) })
        com.intellij.ui.ListSpeedSearch.installOn(linkList) { b: WorkloadBinding -> "${b.environment} ${b.name}" }
        com.intellij.ui.ListSpeedSearch.installOn(memberList) { m: RuntimeNav.Member -> memberText(m) }
        breadcrumb.isVisible = false
        // Resizing changes how many columns fit, and so whether the breadcrumb is needed.
        grid.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = updateBreadcrumb()
        })
    }

    /** Updates the columns for [bindings] (already in display order). */
    fun update(bindings: List<WorkloadBinding>, at: Instant, force: Boolean) {
        now = at
        updating = true
        try {
            if (links.items != bindings) links.replaceAll(bindings)
            val link = RuntimeNav.pickLink(bindings, linkId)
            linkId = link?.id
            linkList.setSelectedValue(link, false)
            fillMembers(link)
        } finally { updating = false }
        showDetail(force)
        relayout()
        linkList.repaint(); memberList.repaint()
    }

    /** Repaints lists (ages) without touching selection or rebuilding anything. */
    fun repaintAges(at: Instant) { now = at; linkList.repaint(); memberList.repaint() }

    val detailComponent: Container get() = detailHolder

    private fun link(): WorkloadBinding? = links.items.firstOrNull { it.id == linkId }

    private fun fillMembers(link: WorkloadBinding?) {
        val list = if (link == null) emptyList() else RuntimeNav.members(link, host.release(link), host.snapshot(link), link.id in stubsOpen)
        if (members.items != list) members.replaceAll(list)
        val m = link?.let { RuntimeNav.pick(it, list, memberId) }
        memberId = m?.id
        memberList.setSelectedValue(m, false)
        if (m == null) memberList.clearSelection()
        memberList.emptyText.text = when {
            link == null -> ""
            host.release(link) == null -> if (host.loading(link.id)) ListStates.loading("release") else "Not observed yet"
            else -> "Nothing to show"
        }
        releaseInfo.removeAll()
        if (link != null && link.isRelease) host.release(link)?.let { s -> host.releaseNotices(link, s).forEach { releaseInfo.add(it) } }
        releaseInfo.isVisible = releaseInfo.componentCount > 0
        titles[1].text = if (link?.isRelease == false) "DEPLOYMENT" else "MEMBERS"
    }

    private fun selectLink(id: String, open: Boolean) {
        if (id != linkId) { linkId = id; memberId = null }
        updating = true
        try { fillMembers(link()) } finally { updating = false }
        if (open) depth = if (memberId != null) 2 else 1
        showDetail(force = false)
        relayout()
    }

    private fun selectMember(m: RuntimeNav.Member) {
        if (m is RuntimeNav.Stubs) return
        memberId = m.id
        depth = 2
        showDetail(force = false)
        relayout()
    }

    private fun toggleStubs(m: RuntimeNav.Stubs) {
        if (!stubsOpen.remove(m.linkId)) stubsOpen += m.linkId
        updating = true
        try { fillMembers(link()); memberList.setSelectedValue(members.items.firstOrNull { it.id == m.id }, false) } finally { updating = false }
    }

    private fun showDetail(force: Boolean) {
        val link = link()
        val m = members.items.firstOrNull { it.id == memberId }
        val key = if (link == null || m == null) null else Triple(link, m.id, host.detailKey(link, m))
        if (!force && key == detailShown) return
        detailShown = key
        detailHolder.removeAll()
        if (link != null && m != null) detailHolder.add(host.detail(link, m, now), BorderLayout.NORTH)
        else detailHolder.add(JBLabel(if (link == null) "" else "Select a Deployment to see its details").apply {
            foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyTop(4)
        }, BorderLayout.NORTH)
        detailHolder.revalidate(); detailHolder.repaint()
    }

    private fun goBack() {
        val first = visibleRange().first
        if (first == 0) return
        depth = shown()[first - 1]
        relayout()
        val target = if (depth == 0) linkList else memberList
        target.requestFocusInWindow()
    }

    /** Moves focus to [list] and opens its column, without jumping past it (so Back really goes back). */
    private fun focus(list: JList<*>, level: Int) {
        depth = level
        if (list.selectedIndex < 0 && list.model.size > 0) { updating = true; try { list.selectedIndex = 0 } finally { updating = false } }
        relayout()
        list.requestFocusInWindow()
    }

    /** Column indices on show: a Deployment link has no members column (it is its only member). */
    private fun shown(): List<Int> = if (link()?.isRelease == false) listOf(0, 2) else listOf(0, 1, 2)

    /** Visible positions in [shown]. */
    private fun visibleRange(): IntRange {
        val cols = shown()
        val pos = cols.indexOfLast { it <= depth }.coerceAtLeast(0)
        return RuntimeNav.visible(grid.width, pos, JBUI.scale(WIDE), JBUI.scale(MEDIUM), cols.size)
    }

    private fun relayout() {
        updateBreadcrumb()
        grid.revalidate(); grid.repaint()
    }

    private fun updateBreadcrumb() {
        val range = visibleRange()
        val hidden = range.first > 0
        if (hidden) {
            val l = link()
            val m = members.items.firstOrNull { it.id == memberId }?.takeIf { l?.isRelease == true }
            crumb.text = listOfNotNull("Workloads", l?.let { "${it.environment} ${it.name}" }, m?.let { memberText(it) })
                .take(range.first + 1).joinToString("  ›  ")
            back.toolTipText = "Back"
        }
        if (breadcrumb.isVisible != hidden) { breadcrumb.isVisible = hidden; component.revalidate(); component.repaint() }
    }

    private fun memberText(m: RuntimeNav.Member) = when (m) {
        is RuntimeNav.Deployment -> m.binding.name
        is RuntimeNav.Stubs -> "${m.count} scaled to 0"
        is RuntimeNav.Tests -> "Helm tests"
    }

    private fun keys(list: JList<*>, next: (() -> Unit)?, prev: (() -> Unit)?) {
        fun bind(stroke: KeyStroke, name: String, run: () -> Unit) {
            list.getInputMap(JComponent.WHEN_FOCUSED).put(stroke, name)
            list.actionMap.put(name, object : AbstractAction() { override fun actionPerformed(e: java.awt.event.ActionEvent) = run() })
        }
        next?.let { n -> bind(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), "pipedeck.next", n); bind(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "pipedeck.open", n) }
        prev?.let { p -> bind(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), "pipedeck.prev", p) }
    }

    /** Lays out the visible columns: the first two at a readable fixed share, the last one takes the rest. */
    private inner class Columns : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component) {}
        override fun removeLayoutComponent(comp: Component) {}
        override fun preferredLayoutSize(parent: Container) = Dimension(JBUI.scale(300), JBUI.scale(200))
        override fun minimumLayoutSize(parent: Container) = Dimension(0, 0)
        override fun layoutContainer(parent: Container) {
            val range = visibleRange()
            val cols = shown()
            val w = parent.width
            val h = parent.height
            val n = range.last - range.first + 1
            val widths = when (n) {
                3 -> { val a = minOf(JBUI.scale(320), w / 4).coerceAtLeast(JBUI.scale(220)); val b = minOf(JBUI.scale(340), w / 4).coerceAtLeast(JBUI.scale(240)); listOf(a, b, w - a - b) }
                2 -> { val a = if (range.first == 0) minOf(JBUI.scale(320), w * 2 / 5) else minOf(JBUI.scale(340), w * 2 / 5); listOf(a, w - a) }
                else -> listOf(w)
            }
            var x = 0
            columns.forEachIndexed { i, c ->
                val pos = cols.indexOf(i)
                c.isVisible = pos in range
                if (pos in range) { val cw = widths[pos - range.first]; c.setBounds(x, 0, cw, h); x += cw }
            }
        }
    }

    // --- rendering --------------------------------------------------------------------------------------------------

    private fun heading(text: String) = JBLabel(text).apply {
        font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(2, 8, 4, 8)
    }

    private fun column(title: JComponent, body: JComponent) = JPanel(BorderLayout()).apply {
        isOpaque = false; add(title, BorderLayout.NORTH); add(body, BorderLayout.CENTER)
    }

    private fun scroll(list: JList<*>) = JBScrollPane(list).apply {
        border = JBUI.Borders.empty(); isOpaque = false; viewport.isOpaque = false
        horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
    }

    /** Rows take the column's width, so long text is shortened with … and the ⋮ stays visible. */
    private fun <T> fitted(model: CollectionListModel<T>) = object : JBList<T>(model) {
        override fun getScrollableTracksViewportWidth() = true
    }

    private fun muted(selected: Boolean, focused: Boolean) = if (selected && focused) UIUtil.getListSelectionForeground(true) else UIUtil.getContextHelpForeground()

    private fun cell(selected: Boolean, focused: Boolean) = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.empty(5, 8)
        background = UIUtil.getListBackground(selected, focused)
        isOpaque = selected
    }

    /** One line that is shortened with … rather than clipped. */
    private fun line(text: String, color: java.awt.Color, bold: Boolean = false, small: Boolean = false) = JBLabel(text).apply {
        foreground = color
        if (small) font = smallFont()
        if (bold) font = font.deriveFont(java.awt.Font.BOLD)
        minimumSize = Dimension(0, preferredSize.height)
    }

    /** Icon-only pill: the columns are narrow, and the summary line already says "3/3 ready" or "Scaled to 0". */
    private fun pill(h: WorkloadHealth?, selected: Boolean) = BadgeComponent().apply {
        update(WorkloadCard.badge(h ?: WorkloadHealth.UNKNOWN), selected, compact = true)
    }

    private inner class LinkRenderer : ListCellRenderer<WorkloadBinding> {
        override fun getListCellRendererComponent(list: JList<out WorkloadBinding>, b: WorkloadBinding, index: Int, selected: Boolean, focused: Boolean): Component {
            val focus = list.hasFocus()
            val fg = UIUtil.getListForeground(selected, focus)
            val release = if (b.isRelease) host.release(b)?.takeIf { it.binding == b } else null
            val snap = if (b.isRelease) null else host.snapshot(b)?.takeIf { it.binding == b }
            val health = release?.health ?: snap?.health
            val observed = release?.observedAt ?: snap?.observedAt
            val title = JPanel().apply {
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS); isOpaque = false
                add(line(b.environment, fg, bold = true).apply { minimumSize = Dimension(minOf(preferredSize.width, JBUI.scale(120)), preferredSize.height) })
                if (host.sharedName == null) { add(javax.swing.Box.createHorizontalStrut(JBUI.scale(6))); add(line(b.name, fg)) }
            }
            val summary = when {
                release != null -> ReleaseRules.summary(release)
                snap != null -> WorkloadRules.summary(snap)
                host.loading(b.id) -> "Reading…"
                else -> "Not observed yet"
            }
            val place = if (host.sharedContext == b.context) b.namespace else "${b.namespace} · ${b.context}"
            val text = JPanel(VerticalLayout(JBUI.scale(1))).apply {
                isOpaque = false
                add(title)
                add(line(summary, if (health == WorkloadHealth.DEGRADED && !selected) JBColor.namedColor("Label.errorForeground", RowColors.failure) else muted(selected, focus), small = true))
                val tag = listOfNotNull("Helm release".takeIf { b.isRelease }, "auto".takeIf { b.provenance == WorkloadBinding.PROVENANCE_AUTO }).joinToString(" · ")
                add(line(listOfNotNull(tag.ifEmpty { null }, place, b.job?.let { "job $it" }).joinToString("  ·  "), muted(selected, focus), small = true))
                host.lockLine(b, now)?.let { (t, warn) ->
                    add(line(t, if (warn && !selected) RowColors.warning else muted(selected, focus), small = true).apply { icon = EnvLockUi.ICON })
                }
            }
            val east = JPanel(VerticalLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(JBLabel(AllIcons.Actions.More).apply { toolTipText = "Actions" })
                if (host.watched(b.id)) add(JBLabel(StatusUi.bellFilled))
            }
            return cell(selected, focus).apply {
                add(JPanel(VerticalLayout(0)).apply { isOpaque = false; add(pill(health, selected)) }, BorderLayout.WEST)
                add(text, BorderLayout.CENTER)
                add(east, BorderLayout.EAST)
                toolTipText = observed?.let { "Observed ${StatusUi.relative(it, now)}" }
            }
        }
    }

    private inner class MemberRenderer : ListCellRenderer<RuntimeNav.Member> {
        override fun getListCellRendererComponent(list: JList<out RuntimeNav.Member>, m: RuntimeNav.Member, index: Int, selected: Boolean, focused: Boolean): Component {
            val focus = list.hasFocus()
            val fg = UIUtil.getListForeground(selected, focus)
            val c = cell(selected, focus)
            when (m) {
                is RuntimeNav.Deployment -> {
                    val s = m.snapshot
                    val d = s?.deployment
                    c.add(JPanel(VerticalLayout(0)).apply { isOpaque = false; add(pill(s?.health, selected)) }, BorderLayout.WEST)
                    c.add(JPanel(VerticalLayout(JBUI.scale(1))).apply {
                        isOpaque = false
                        add(line(m.binding.name, fg))
                        add(line(listOfNotNull(s?.let { WorkloadRules.summary(it) } ?: "Not observed yet", d?.revision?.let { "revision $it" }).joinToString("  ·  "), muted(selected, focus), small = true))
                    }, BorderLayout.CENTER)
                    if (m.stub) c.border = JBUI.Borders.empty(5, 22, 5, 8)
                }
                is RuntimeNav.Stubs -> {
                    c.add(JBLabel(if (m.expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight), BorderLayout.WEST)
                    c.add(JPanel(VerticalLayout(JBUI.scale(1))).apply {
                        isOpaque = false
                        add(line("${m.count} scaled to 0", fg))
                        add(line("e.g. stubs that only run during tests; not counted as unhealthy", muted(selected, focus), small = true))
                    }, BorderLayout.CENTER)
                }
                is RuntimeNav.Tests -> {
                    val icon = when {
                        m.failed > 0 -> AllIcons.General.Error
                        m.running > 0 -> StatusUi.icon(dev.pipedeck.domain.model.BuildStatus.RUNNING)
                        m.pods.isNotEmpty() -> StatusUi.icon(dev.pipedeck.domain.model.BuildStatus.SUCCEEDED)
                        else -> StatusUi.icon(dev.pipedeck.domain.model.BuildStatus.UNKNOWN)
                    }
                    c.add(JBLabel(icon), BorderLayout.WEST)
                    c.add(JPanel(VerticalLayout(JBUI.scale(1))).apply {
                        isOpaque = false
                        add(line("Helm tests", fg))
                        add(line(listOfNotNull(
                            "${m.pods.size} pod${if (m.pods.size == 1) "" else "s"}",
                            "${m.failed} failed".takeIf { m.failed > 0 },
                            "${m.running} running".takeIf { m.running > 0 },
                            "${m.gone} deleted by Helm".takeIf { m.gone > 0 },
                        ).joinToString(" · "), if (m.failed > 0 && !selected) JBColor.namedColor("Label.errorForeground", RowColors.failure) else muted(selected, focus), small = true))
                    }, BorderLayout.CENTER)
                }
            }
            return c
        }
    }

    private companion object {
        val NONE = Any()
        /** Pane widths (unscaled) for three and two columns; narrower shows one column with a breadcrumb. */
        const val WIDE = 860
        const val MEDIUM = 540
        const val MORE_WIDTH = 30
    }
}
