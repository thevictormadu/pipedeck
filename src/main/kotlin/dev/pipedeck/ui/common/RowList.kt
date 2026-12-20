package dev.pipedeck.ui.common

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.EmptyIcon
import dev.pipedeck.application.presentation.TagKind
import dev.pipedeck.domain.model.BuildStatus
import java.awt.*
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*

object RowColors {
    val success = JBColor(0x369650, 0x5FAD65)
    val failure = JBColor(0xDB3B4B, 0xDB5860)
    /** Concourse colours: started is amber, pending (queued, not started) is grey. */
    val running = JBColor(0xC99A06, 0xF1C40F)
    val pending = JBColor(0x9B9B9B, 0x9B9B9B)
    val neutral = JBColor(0x8C8C8C, 0x8C8C8C)
    val warning = JBColor(0xC27D04, 0xE0A030)
    val unread: Color get() = JBColor.namedColor("Component.focusColor", JBColor(0x3574F0, 0x548AF7))
    val guide: Color get() = JBColor.namedColor("PipeDeck.groupGuide", JBColor(0xC9CCD6, 0x4E5157))
    val connector: Color get() = JBColor.namedColor("PipeDeck.stageConnector", JBColor(0x9AA0AF, 0x7A7E86))
    val separator: Color get() = JBColor.namedColor("Borders.color", JBColor(0xEBECF0, 0x393B40))
    val hover: Color get() = JBUI.CurrentTheme.List.Hover.background(true)
    /** Concourse shows paused pipelines in blue. */
    val paused = JBColor(0x2F7BD3, 0x5DA3F0)
    /** Faint background of paused rows; always paired with the "paused" tag. */
    val pausedRow = JBColor(Color(0xEEF4FC), Color(0x252C38))
}

fun statusTint(s: BuildStatus): Color = when (s) {
    BuildStatus.FAILED, BuildStatus.ERRORED -> RowColors.failure
    BuildStatus.RUNNING -> RowColors.running
    BuildStatus.PENDING -> RowColors.pending
    BuildStatus.SUCCEEDED -> RowColors.success
    else -> RowColors.neutral
}

fun statusBadge(s: BuildStatus): Badge = Badge(s.label, StatusUi.icon(s), statusTint(s))

/** Rounded status pill: icon plus text on a tinted, outlined background. Never colour alone. */
data class Badge(val text: String, val icon: Icon, val tint: Color)

fun smallFont(): Font = UIUtil.getLabelFont().deriveFont(UIUtil.getFontSize(UIUtil.FontSize.SMALL))

internal fun Graphics.smooth(): Graphics2D = (create() as Graphics2D).apply {
    setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
}

class BadgeComponent : JComponent() {
    private var badge: Badge? = null
    private var selected = false
    private var iconOnly = false

    /** Sizes the pill for its current content. */
    fun update(b: Badge?, isSelected: Boolean, compact: Boolean) {
        badge = b; selected = isSelected; iconOnly = compact
        val fm = getFontMetrics(smallFont())
        preferredSize = when {
            b == null -> Dimension(0, 0)
            compact -> Dimension(b.icon.iconWidth + JBUI.scale(8), b.icon.iconHeight + JBUI.scale(4))
            else -> Dimension(
                JBUI.scale(6) + b.icon.iconWidth + JBUI.scale(4) + fm.stringWidth(b.text) + JBUI.scale(9),
                maxOf(b.icon.iconHeight, fm.height) + JBUI.scale(4),
            )
        }
        // GridBagLayout falls back to the minimum size when its cell is a pixel short; keep it at the preferred size.
        minimumSize = preferredSize
        toolTipText = b?.text
        invalidate()
    }

    override fun paintComponent(g: Graphics) {
        val b = badge ?: return
        val g2 = g.smooth()
        try {
            g2.color = Color(b.tint.red, b.tint.green, b.tint.blue, if (selected) 80 else 48)
            g2.fillRoundRect(0, 0, width, height, height, height)
            g2.color = Color(b.tint.red, b.tint.green, b.tint.blue, 120)
            g2.drawRoundRect(0, 0, width - 1, height - 1, height, height)
            val ix = if (iconOnly) (width - b.icon.iconWidth) / 2 else JBUI.scale(6)
            b.icon.paintIcon(this, g2, ix, (height - b.icon.iconHeight) / 2)
            if (!iconOnly) {
                g2.font = smallFont(); g2.color = foreground
                val fm = g2.fontMetrics
                g2.drawString(b.text, ix + b.icon.iconWidth + JBUI.scale(4), (height - fm.height) / 2 + fm.ascent)
            }
        } finally { g2.dispose() }
    }
}

/** A small chip. [tint] null = quiet grey; a tint never carries meaning on its own (the text does). */
data class Tag(val text: String, val tint: Color? = null)

fun tagTint(kind: TagKind): Color? = when (kind) {
    // Instance chips are all quiet grey; colour is kept for status (decision 120). Kinds still drive order and case.
    TagKind.PHASE, TagKind.PR, TagKind.PRODUCTION, TagKind.ENVIRONMENT, TagKind.NEUTRAL -> null
}

fun instanceChips(vars: Map<String, dev.pipedeck.domain.model.JsonScalar>): List<Tag> =
    dev.pipedeck.application.presentation.PipelinePresentation.instanceTags(vars).map { Tag(it.text, tagTint(it.kind)) }

private object TagPainter {
    fun pad() = JBUI.scale(5)
    fun width(fm: FontMetrics, t: Tag) = fm.stringWidth(t.text) + pad() * 2

    /** Paints [t] with its left edge at [x], vertically centred in [h]; returns its width. */
    fun paint(g2: Graphics2D, fm: FontMetrics, t: Tag, x: Int, h: Int, selectedFg: Color?): Int {
        val w = width(fm, t)
        val th = fm.height
        val ty = (h - th) / 2
        // Untinted chips (phase, environment, PR) are monochrome but readable: list foreground fill, outline and text.
        val c = selectedFg ?: t.tint ?: UIUtil.getListForeground()
        val arc = JBUI.scale(6)
        g2.color = Color(c.red, c.green, c.blue, if (t.tint != null && selectedFg == null) 46 else 28)
        g2.fillRoundRect(x, ty, w, th, arc, arc)
        g2.color = Color(c.red, c.green, c.blue, if (t.tint != null) 120 else 90)
        g2.drawRoundRect(x, ty, w - 1, th - 1, arc, arc)
        g2.color = c
        g2.drawString(t.text, x + pad(), ty + fm.ascent)
        return w
    }
}

/** A row of chips, e.g. a pipeline's instance variables under its title. */
class TagStrip : JComponent() {
    var tags: List<Tag> = emptyList()
        set(v) { field = v; isVisible = v.isNotEmpty(); revalidate(); repaint() }

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(smallFont())
        val gap = JBUI.scale(6)
        return Dimension(tags.sumOf { TagPainter.width(fm, it) + gap }, fm.height + JBUI.scale(2))
    }

    override fun getAccessibleContext(): javax.accessibility.AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
            override fun getAccessibleRole() = javax.accessibility.AccessibleRole.LABEL
            override fun getAccessibleName() = tags.joinToString(", ") { it.text }
        }
        return accessibleContext
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.smooth()
        try {
            g2.font = smallFont()
            val fm = g2.fontMetrics
            var x = 0
            for (t in tags) {
                if (x + TagPainter.width(fm, t) > width) break
                x += TagPainter.paint(g2, fm, t, x, height, null) + JBUI.scale(6)
            }
        } finally { g2.dispose() }
    }
}

/**
 * Pipeline name, then an unread dot, then chips (instance variables). When space runs out, chips are dropped
 * from the end first and then the name is shortened in the middle, so the start and the distinguishing end stay
 * visible. An empty name shows only the chips (rows inside a pipeline group).
 */
private class TitleComponent : JComponent() {
    var text = ""
    var tags: List<Tag> = emptyList()
    var bold = false
    var unread = false
    /** Star after the name: filled when the pipeline is a favourite. */
    var star = false
    /** Shows an outline star after the name (hover/selection on a row whose star is clickable). */
    var starHint = false
    var selectedFg: Color? = null

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(40), getFontMetrics(nameFont()).height)
    private fun nameFont(): Font = UIUtil.getLabelFont().let { if (bold) it.deriveFont(Font.BOLD) else it }

    private class Geometry(val name: String, val starX: Int?, val tags: List<Tag>)

    /** Name (shortened to fit), star position and the chips that fit; shared by painting and hit testing. */
    private fun geometry(fm: FontMetrics, tfm: FontMetrics): Geometry {
        val gap = JBUI.scale(6)
        val dot = JBUI.scale(7)
        val starIcon = AllIcons.Nodes.Favorite
        val starW = if ((star || starHint) && text.isNotEmpty()) JBUI.scale(4) + starIcon.iconWidth else 0
        val dotW = (if (unread) gap + dot else 0) + starW
        var shownTags = tags
        // Chips sit after the name with a gap; with no name the first chip starts at the left edge.
        fun tagsWidth() = shownTags.sumOf { gap + TagPainter.width(tfm, it) } - if (text.isEmpty() && !unread && shownTags.isNotEmpty()) gap else 0
        while (shownTags.isNotEmpty() && fm.stringWidth(text) + dotW + tagsWidth() > width) shownTags = shownTags.dropLast(1)
        val nameRoom = width - dotW - tagsWidth()
        val name = if (text.isEmpty()) "" else dev.pipedeck.application.presentation.PipelinePresentation.middleEllipsis(text) { fm.stringWidth(it) <= nameRoom }
        return Geometry(name, if (starW > 0) fm.stringWidth(name) + JBUI.scale(4) else null, shownTags)
    }

    /** The star's bounds in this component, when one is shown. */
    fun starBounds(): Rectangle? {
        val icon = AllIcons.Nodes.Favorite
        val x = geometry(getFontMetrics(nameFont()), getFontMetrics(smallFont())).starX ?: return null
        val pad = JBUI.scale(3)
        return Rectangle(x - pad, (height - icon.iconHeight) / 2 - pad, icon.iconWidth + 2 * pad, icon.iconHeight + 2 * pad)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.smooth()
        try {
            val font = nameFont(); val fm = g2.getFontMetrics(font)
            val tagFont = smallFont(); val tfm = g2.getFontMetrics(tagFont)
            val gap = JBUI.scale(6)
            val dot = JBUI.scale(7)
            val geo = geometry(fm, tfm)
            val name = geo.name
            val shownTags = geo.tags
            val starIcon = if (star) AllIcons.Nodes.Favorite else AllIcons.Nodes.NotFavoriteOnHover
            val base = (height - fm.height) / 2 + fm.ascent
            g2.font = font; g2.color = selectedFg ?: UIUtil.getListForeground()
            g2.drawString(name, 0, base)
            var x = fm.stringWidth(name)
            geo.starX?.let { sx ->
                starIcon.paintIcon(this, g2, sx, (height - starIcon.iconHeight) / 2)
                x = sx + starIcon.iconWidth
            }
            if (unread) {
                g2.color = RowColors.unread
                g2.fillOval(x + if (name.isEmpty()) 0 else gap, (height - dot) / 2, dot, dot)
                x += if (name.isEmpty()) dot else gap + dot
            }
            g2.font = tagFont
            for ((i, t) in shownTags.withIndex()) {
                if (i > 0 || x > 0) x += gap
                x += TagPainter.paint(g2, tfm, t, x, height, selectedFg)
            }
        } finally { g2.dispose() }
    }
}

/**
 * One mark per job in Concourse colours: filled dot = succeeded (green) or failed/errored (red), ring = running
 * (amber) or pending (grey), hollow square = aborted, dash = unknown or never run. Row text and tooltips carry the
 * status for readers who can't tell the colours apart.
 */
private class JobDotsComponent : JComponent() {
    private var states: List<BuildStatus?> = emptyList()
    private val max = 10
    private val d get() = JBUI.scale(8)
    private val step get() = d + JBUI.scale(4)

    fun update(s: List<BuildStatus?>) {
        states = s
        val extra = if (s.size > max) getFontMetrics(smallFont()).stringWidth("+${s.size - max}") + JBUI.scale(4) else 0
        preferredSize = Dimension(if (s.isEmpty()) 0 else minOf(s.size, max) * step + extra, d + JBUI.scale(2))
        invalidate()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.smooth()
        try {
            g2.stroke = BasicStroke(JBUI.scale(1.6f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            val y = (height - d) / 2
            states.take(max).forEachIndexed { i, st ->
                val x = i * step
                when (st) {
                    BuildStatus.SUCCEEDED -> { g2.color = RowColors.success; g2.fillOval(x, y, d, d) }
                    BuildStatus.FAILED, BuildStatus.ERRORED -> { g2.color = RowColors.failure; g2.fillOval(x, y, d, d) }
                    BuildStatus.RUNNING -> { g2.color = RowColors.running; g2.drawOval(x + 1, y + 1, d - 2, d - 2) }
                    BuildStatus.PENDING -> { g2.color = RowColors.pending; g2.drawOval(x + 1, y + 1, d - 2, d - 2) }
                    BuildStatus.ABORTED -> { g2.color = RowColors.neutral; g2.drawRect(x + 1, y + 1, d - 2, d - 2) }
                    BuildStatus.UNKNOWN, null -> { g2.color = RowColors.neutral; g2.drawLine(x + 1, y + d / 2, x + d - 1, y + d / 2) }
                }
            }
            if (states.size > max) {
                g2.font = smallFont(); g2.color = UIUtil.getContextHelpForeground()
                val fm = g2.fontMetrics
                g2.drawString("+${states.size - max}", max * step, (height - fm.height) / 2 + fm.ascent)
            }
        } finally { g2.dispose() }
    }
}

/** Position of a group member, which draws a vertical guide under the group's chevron. */
enum class GroupGuide { MIDDLE, LAST }

/** x of the group guide: the centre of the collapsible header's chevron. */
private fun guideX() = JBUI.scale(16)

/**
 * Row background with an optional left accent strip (attention cue) and a bottom separator.
 * Group members draw the accent on their guide line instead of the list edge, and inset separators
 * except below the last member, which marks the end of the group.
 */
private class RowPanel : JPanel(BorderLayout()) {
    var accent: Color? = null
    var separator = true
    var guide: GroupGuide? = null
    var separatorInset = 0
    var block: Block? = null
    /** Fill of the block (status tint, hover or selection), set by the renderer. */
    var blockFill: Color? = null

    // A small preferred width keeps the list from growing wider than its viewport (which would push the
    // right-aligned time and star out of sight); content shrinks or truncates instead.
    override fun getPreferredSize(): Dimension = super.getPreferredSize().also { it.width = JBUI.scale(120) }

    override fun paintComponent(g: Graphics) {
        g.color = background
        g.fillRect(0, 0, width, height)
        block?.let { paintBlock(g, it); return }
        val guide = guide
        if (guide != null) {
            val bottom = if (guide == GroupGuide.LAST) height - JBUI.scale(10) else height
            g.color = RowColors.guide
            g.fillRect(guideX(), 0, JBUI.scale(1), bottom)
            accent?.let { g.color = it; g.fillRect(guideX() - JBUI.scale(1), 0, JBUI.scale(3), bottom) }
        } else {
            accent?.let { g.color = it; g.fillRect(0, 0, JBUI.scale(3), height) }
        }
        if (separator) {
            val x = if (guide == GroupGuide.MIDDLE) JBUI.scale(12) + separatorInset else JBUI.scale(12)
            g.color = RowColors.separator
            g.fillRect(x, height - 1, width - x, 1)
        }
    }

    /**
     * A status-tinted card; consecutive rows of one block share it (rounded only at its ends, thin lines between
     * rows). A block starts with a gap, crossed by a connector when it follows the block above.
     */
    private fun paintBlock(g0: Graphics, b: Block) {
        val g = g0.smooth()
        try {
            val x0 = JBUI.scale(BLOCK_INSET)
            val w = width - 2 * x0
            val top = if (b.pos.startsBlock) JBUI.scale(BLOCK_GAP) else 0
            val arc = JBUI.scale(8).toFloat()
            if (b.linkAbove) {
                g.color = RowColors.connector
                g.fillRect(x0 + w / 2 - JBUI.scale(1), 0, JBUI.scale(2), top)
            }
            val y0 = if (b.pos.startsBlock) top.toFloat() else -arc
            val y1 = if (b.pos.endsBlock) height - 1f else height + arc
            val shape = java.awt.geom.RoundRectangle2D.Float(x0.toFloat(), y0, w - 1f, y1 - y0, arc, arc)
            g.clipRect(0, top, width, height - top)
            val base = background
            g.color = blockFill ?: com.intellij.ui.ColorUtil.mix(base, b.status, 0.12)
            g.fill(shape)
            val clip = g.clip
            g.clip(shape)
            if (b.striped && blockFill == null) {
                g.color = com.intellij.ui.ColorUtil.withAlpha(b.status, 0.12)
                g.stroke = java.awt.BasicStroke(JBUI.scale(4).toFloat())
                val step = JBUI.scale(14)
                var x = x0 - height
                while (x < x0 + w) { g.drawLine(x, height, x + height, 0); x += step }
            }
            g.color = b.status
            g.fillRect(x0, 0, JBUI.scale(3), height)
            g.clip = clip
            g.stroke = java.awt.BasicStroke(1f)
            val outline = com.intellij.ui.ColorUtil.mix(base, b.status, 0.35)
            g.color = outline
            g.draw(shape)
            if (!b.pos.endsBlock) {
                g.color = com.intellij.ui.ColorUtil.mix(base, b.status, 0.2)
                g.drawLine(x0 + JBUI.scale(3), height - 1, x0 + w - 2, height - 1)
            }
        } finally {
            g.dispose()
        }
    }
}

/**
 * Pipeline row. Regular: [name · unread · tags ........ time ☆] over [badge  details ........ job marks].
 * Compact: [badge name · tags ........ time ☆] on one line. Headers render as small group titles.
 */
class RowRenderer<T>(private val describe: (T) -> RowContent) : ListCellRenderer<T> {
    private val panel = RowPanel()
    private val title = TitleComponent()
    private val line2 = SimpleColoredComponent()
    private val badge = BadgeComponent()
    private val dots = JobDotsComponent()
    private val time = JLabel()
    private val trailing = JLabel()
    private val titleRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply { isOpaque = false }
    private val detailRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply { isOpaque = false }
    private val badgeBox = JPanel(GridBagLayout()).apply { isOpaque = false; add(badge) }
    private val dotsBox = JPanel(GridBagLayout()).apply { isOpaque = false; add(dots) }
    private val text = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
    private val headerPanel = object : JPanel(BorderLayout()) {
        var guide = false
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            if (!guide) return
            // Starts just below the chevron and continues into the first member's guide.
            g.color = RowColors.guide
            val top = headerLabel.y + headerLabel.height / 2 + JBUI.scale(8)
            g.fillRect(guideX(), top, JBUI.scale(1), height - top)
        }
    }
    private val headerLabel = SimpleColoredComponent().apply { isOpaque = false; ipad = JBUI.emptyInsets() }
    private val headerTrailing = JLabel()
    private val actionStrip = ActionStrip()
    // Right padding lines the last icon's edge up with the trailing time on the title line.
    private val actionBox = JPanel(GridBagLayout()).apply { isOpaque = false; border = JBUI.Borders.emptyRight(ACTION_EDGE); add(actionStrip) }
    private val detailEast = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 0, 0)).apply { isOpaque = false }
    private val titleEast = JPanel(BorderLayout()).apply { isOpaque = false }
    private var layoutCompact: Boolean? = null

    init {
        val trailingBox = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { isOpaque = false; add(time); add(trailing) }
        titleRow.add(title, BorderLayout.CENTER)
        titleEast.add(trailingBox, BorderLayout.CENTER)
        titleRow.add(titleEast, BorderLayout.EAST)
        detailRow.add(line2, BorderLayout.CENTER)
        detailEast.add(dotsBox)
        detailRow.add(detailEast, BorderLayout.EAST)
        line2.isOpaque = false; line2.ipad = JBUI.emptyInsets()
        titleRow.alignmentX = 0f; detailRow.alignmentX = 0f
        panel.add(text, BorderLayout.CENTER)
        headerPanel.add(headerLabel, BorderLayout.CENTER)
        headerPanel.add(headerTrailing, BorderLayout.EAST)
        headerPanel.border = JBUI.Borders.empty(12, 12, 4, 12)
    }

    /** Whether [p] (list coordinates) is on the star after the name of the row at [index] in [cell]. */
    fun starAt(list: JList<out T>, value: T, index: Int, cell: Rectangle, p: Point): Boolean {
        val c = getListCellRendererComponent(list, value, index, false, false)
        // A click comes with hover, so the outline star counts even when this render would hide it.
        if (describe(value).starToggle) title.starHint = !title.star
        c.setBounds(0, 0, cell.width, cell.height)
        fun layoutAll(x: Component) { if (x is Container) { x.doLayout(); x.components.forEach(::layoutAll) } }
        layoutAll(c)
        if (!title.isShowingIn(c)) return false
        val r = title.starBounds() ?: return false
        return SwingUtilities.convertRectangle(title, r, c).contains(p.x - cell.x, p.y - cell.y)
    }

    private fun Component.isShowingIn(root: Component): Boolean {
        var x: Component? = this
        while (x != null && x !== root) { if (!x.isVisible) return false; x = x.parent }
        return x === root
    }

    private fun applyLayout(compact: Boolean) {
        if (layoutCompact == compact) return
        layoutCompact = compact
        text.removeAll()
        titleRow.remove(badgeBox); detailRow.remove(badgeBox)
        titleEast.remove(actionBox); detailEast.remove(actionBox)
        if (compact) {
            titleRow.add(badgeBox, BorderLayout.WEST)
            // One line: actions follow the trailing time at the row's right edge.
            actionBox.border = JBUI.Borders.empty()
            titleEast.add(actionBox, BorderLayout.EAST)
            text.add(titleRow)
        } else {
            actionBox.border = JBUI.Borders.emptyRight(ACTION_EDGE)
            detailEast.add(actionBox)
            detailRow.add(badgeBox, BorderLayout.WEST)
            text.add(titleRow); text.add(Box.createVerticalStrut(JBUI.scale(5))); text.add(detailRow)
        }
    }

    override fun getListCellRendererComponent(list: JList<out T>, value: T, index: Int, selected: Boolean, focused: Boolean): Component {
        val c = describe(value)
        if (c.header != null) {
            headerLabel.clear()
            val collapsible = c.headerCollapsed != null
            val fg = if (selected) list.selectionForeground else null
            if (collapsible) {
                headerLabel.icon = if (c.headerCollapsed == true) AllIcons.General.ArrowRight else AllIcons.General.ArrowDown
                headerLabel.iconTextGap = JBUI.scale(4)
                headerLabel.font = UIUtil.getLabelFont()
                headerLabel.append(c.header, SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, fg))
                c.headerDetail?.let { headerLabel.append("  $it", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, fg ?: UIUtil.getContextHelpForeground())) }
                c.headerAlert?.let { headerLabel.append("  ·  $it", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, fg ?: RowColors.failure)) }
                headerPanel.border = JBUI.Borders.empty(9, 8, 5, 12)
                headerPanel.guide = c.headerCollapsed == false
            } else {
                headerPanel.guide = false
                headerLabel.icon = null
                headerLabel.font = smallFont().deriveFont(Font.BOLD)
                headerLabel.append(c.header.uppercase(), SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, UIUtil.getContextHelpForeground()))
                headerPanel.border = JBUI.Borders.empty(12, 12, 4, 12)
            }
            val hovered = (list as? RowList<*>)?.hoverIndex == index
            headerTrailing.icon = when {
                !collapsible || c.trailingIcon == null -> null
                c.trailingAlwaysVisible || hovered || selected -> c.trailingIcon
                else -> EmptyIcon.create(c.trailingIcon)
            }
            headerPanel.background = when {
                selected && collapsible -> list.selectionBackground
                hovered && collapsible -> RowColors.hover
                else -> list.background
            }
            headerPanel.accessibleContext.accessibleName = listOfNotNull(
                "Group ${c.header}", c.headerDetail, c.headerAlert,
                c.headerCollapsed?.let { if (it) "collapsed" else "expanded" },
            ).joinToString(", ")
            return headerPanel
        }
        val rowList = list as? RowList<*>
        val compact = rowList?.compact == true
        val hovered = rowList?.hoverIndex == index
        applyLayout(compact)
        val fg = if (selected) list.selectionForeground else null

        title.text = c.title; title.tags = c.tags; title.bold = c.bold; title.unread = c.unread; title.star = c.starred; title.starHint = c.starToggle && !c.starred && (hovered || selected); title.selectedFg = fg
        badge.update(c.badge, selected, compact)
        badge.foreground = fg ?: UIUtil.getListForeground()
        badgeBox.isVisible = c.badge != null

        line2.clear()
        c.detailLead?.let {
            // Muted like the rest of the line: the status pill carries the emphasis.
            line2.append(it, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            if (c.detail.isNotEmpty()) line2.append("  ·  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        line2.append(c.detail, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        line2.foreground = fg ?: UIUtil.getListForeground()
        dots.update(c.jobDots)
        dotsBox.isVisible = c.jobDots.isNotEmpty()

        time.text = c.trailingText.orEmpty()
        time.font = smallFont()
        time.foreground = fg ?: UIUtil.getContextHelpForeground()
        val showPin = c.trailingIcon != null && (c.trailingAlwaysVisible || hovered || selected)
        trailing.icon = when {
            c.trailingIcon == null -> null
            showPin -> c.trailingIcon
            else -> EmptyIcon.create(c.trailingIcon)
        }
        actionStrip.actions = c.actions
        actionStrip.hovered = if (hovered) rowList?.hoverAction ?: -1 else -1
        actionBox.isVisible = c.actions.isNotEmpty()

        val v = JBUI.scale(if (compact) 5 else 9)
        val b = c.block
        panel.border = if (b == null) javax.swing.BorderFactory.createEmptyBorder(v, JBUI.scale(12) + c.indent, v, JBUI.scale(6))
        else javax.swing.BorderFactory.createEmptyBorder(v + if (b.pos.startsBlock) JBUI.scale(BLOCK_GAP) else 0,
            JBUI.scale(BLOCK_INSET + 9), v, JBUI.scale(BLOCK_INSET + 6))
        panel.accent = c.accent
        panel.guide = c.guide
        panel.block = c.block
        panel.blockFill = c.block?.let { b ->
            when {
                selected -> list.selectionBackground
                hovered -> com.intellij.ui.ColorUtil.mix(list.background, b.status, 0.22)
                else -> c.tint
            }
        }
        panel.separatorInset = c.indent
        panel.separator = !selected
        panel.background = if (b != null) list.background else when {
            selected -> list.selectionBackground
            hovered -> RowColors.hover
            else -> c.tint ?: list.background
        }
        panel.accessibleContext.accessibleName = c.accessibleName
        panel.invalidate()
        return panel
    }
}

data class RowContent(
    val title: String,
    val accessibleName: String,
    /** When set, the row is a group header and every field except the header ones is ignored. */
    val header: String? = null,
    /** Non-null makes the header interactive (selectable, toggled by click/Enter/Left/Right). */
    val headerCollapsed: Boolean? = null,
    /** Quiet text after the header title, e.g. the instance count. */
    val headerDetail: String? = null,
    /** Attention text after the header, e.g. "2 failing"; stays visible while collapsed. */
    val headerAlert: String? = null,
    val bold: Boolean = false,
    val unread: Boolean = false,
    val tags: List<Tag> = emptyList(),
    val badge: Badge? = null,
    /** Regular-weight first part of the detail line, e.g. the failing build. */
    val detailLead: String? = null,
    val detail: String = "",
    val jobDots: List<BuildStatus?> = emptyList(),
    /** Left strip colour for rows that need attention (always paired with a badge/text). */
    val accent: Color? = null,
    /** Row background when neither selected nor hovered, e.g. for paused pipelines (always paired with a tag). */
    val tint: Color? = null,
    val tooltip: String? = null,
    /** Right-aligned on the title line, e.g. relative time. */
    val trailingText: String? = null,
    val trailingIcon: Icon? = null,
    /** False: the trailing icon shows only on hover or selection (e.g. an unpinned star). */
    val trailingAlwaysVisible: Boolean = true,
    val trailingTooltip: String? = null,
    /** The row's pipeline is a favourite (shown as a small star after the name). */
    val starred: Boolean = false,
    /** The star after the name is clickable (RowList onStar); an outline star shows on hover/selection when not [starred]. */
    val starToggle: Boolean = false,
    /** Extra left inset in pixels (already scaled), e.g. for members of a group. */
    val indent: Int = 0,
    /** Non-null for members of an expanded group: draws the tree guide (and the accent on it). */
    val guide: GroupGuide? = null,
    /** Inline icon buttons at the row's right edge, spanning both lines (always visible). */
    val actions: List<RowAction> = emptyList(),
    /** Draws the row as a status card, e.g. a job in its pipeline stage (replaces the plain row look). */
    val block: Block? = null,
)

/**
 * A row drawn as part of a card tinted by [status]: rows of one block (e.g. jobs that run in parallel) share it;
 * [linkAbove] draws a connector from the block above; [striped] marks a running build.
 */
data class Block(val pos: BlockPos, val status: Color, val linkAbove: Boolean = false, val striped: Boolean = false)

enum class BlockPos {
    SINGLE, FIRST, MIDDLE, LAST;
    val startsBlock get() = this == SINGLE || this == FIRST
    val endsBlock get() = this == SINGLE || this == LAST
}

private const val BLOCK_INSET = 8
private const val BLOCK_GAP = 10

data class RowAction(val id: String, val icon: Icon, val tooltip: String)

/** Paints [RowAction] icons in fixed-width slots so [RowList] can hit-test them by x. */
private class ActionStrip : javax.swing.JComponent() {
    // The renderer is shared by rows with different action counts; invalidating marks the parents too,
    // so the next layout resizes the strip instead of reusing the previous row's width.
    var actions: List<RowAction> = emptyList()
        set(v) { if (v.size != field.size) invalidate(); field = v }
    var hovered = -1

    override fun getPreferredSize() = Dimension(JBUI.scale(ACTION_SLOT) * actions.size, JBUI.scale(ACTION_SLOT))

    override fun paintComponent(g: Graphics) {
        val slot = JBUI.scale(ACTION_SLOT)
        actions.forEachIndexed { i, a ->
            val x = i * slot
            if (i == hovered) {
                val g2 = g.create() as java.awt.Graphics2D
                g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
                g2.fillRoundRect(x + 1, 1, slot - 2, slot - 2, JBUI.scale(6), JBUI.scale(6))
                g2.dispose()
            }
            a.icon.paintIcon(this, g, x + (slot - a.icon.iconWidth) / 2, (slot - a.icon.iconHeight) / 2)
        }
    }
}

internal const val ACTION_SLOT = 22
/** Inset that, with the slot padding, puts the last icon's right edge under the trailing time's. */
internal const val ACTION_EDGE = 9
/** Matches the row panel's right border in [RowRenderer]. */
internal const val ROW_RIGHT_INSET = 6

/**
 * A list where a single click (or Enter) opens the row and right-click shows a context menu.
 * [onOpen] is invoked even when the clicked row was already selected.
 */
class RowList<T>(
    val model: CollectionListModel<T>,
    private val describe: (T) -> RowContent,
    private val speedText: (T) -> String,
    private val onOpen: (T) -> Unit,
    private val menu: (T) -> DefaultActionGroup?,
    private val onTrailing: ((T) -> Unit)? = null,
    private val onAction: ((T, String) -> Unit)? = null,
    /** Click on the star after the name (rows with [RowContent.starToggle]). */
    private val onStar: ((T) -> Unit)? = null,
) : JBList<T>(model) {
    var compact = false
        set(v) { if (field != v) { field = v; updateUI(); cellRenderer = RowRenderer(describe) } }
    var hoverIndex = -1
        private set
    /** Index of the row action under the mouse in [hoverIndex]'s row, or -1. */
    var hoverAction = -1
        private set

    /** Non-interactive headers only; collapsible headers behave like rows. */
    private fun isHeader(i: Int) = i in 0 until model.size && describe(model.getElementAt(i)).let { it.header != null && it.headerCollapsed == null }
    private fun collapsedAt(i: Int): Boolean? = if (i in 0 until model.size) describe(model.getElementAt(i)).headerCollapsed else null

    init {
        cellRenderer = RowRenderer(describe)
        addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val i = locationToIndex(e.point).takeIf { it >= 0 && getCellBounds(it, it).contains(e.point) && !isHeader(it) } ?: -1
                val a = if (i >= 0) actionIndexAt(i, e) else -1
                if (i != hoverIndex || a != hoverAction) { val old = hoverIndex; hoverIndex = i; hoverAction = a; repaintRow(old); repaintRow(i) }
            }
        })
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        var lastSelected = -1
        addListSelectionListener { e ->
            if (e.valueIsAdjusting) return@addListSelectionListener
            val i = selectedIndex
            if (i >= 0 && isHeader(i)) {
                // Headers are not selectable: keep moving in the direction of travel.
                val dir = if (i < lastSelected) -1 else 1
                val next = generateSequence(i + dir) { it + dir }.takeWhile { it in 0 until model.size }.firstOrNull { !isHeader(it) }
                    ?: generateSequence(i - dir) { it - dir }.takeWhile { it in 0 until model.size }.firstOrNull { !isHeader(it) }
                if (next != null) { selectedIndex = next; ensureIndexIsVisible(next) } else clearSelection()
                return@addListSelectionListener
            }
            lastSelected = i
        }
        ListSpeedSearch.installOn(this) { speedText(it as T) }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val i = locationToIndex(e.point)
                if (i < 0 || !getCellBounds(i, i).contains(e.point)) return
                if (isHeader(i)) return
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 1) {
                    selectedIndex = i
                    val item = model.getElementAt(i)
                    val a = actionIndexAt(i, e)
                    if (a >= 0 && onAction != null) {
                        onAction.invoke(item, describe(item).actions[a].id); return
                    }
                    if (onStar != null && describe(item).starToggle && onStarAt(i, e.point)) {
                        onStar.invoke(item); return
                    }
                    if (onTrailing != null && describe(item).trailingIcon != null &&
                        inPinZone(i, e)) {
                        onTrailing.invoke(item); return
                    }
                    onOpen(model.getElementAt(i))
                }
            }

            override fun mouseExited(e: MouseEvent) {
                val old = hoverIndex; hoverIndex = -1; hoverAction = -1; repaintRow(old)
            }

            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val i = locationToIndex(e.point)
                if (i < 0 || !getCellBounds(i, i).contains(e.point) || isHeader(i)) return
                selectedIndex = i
                val group = menu(model.getElementAt(i)) ?: return
                ActionManager.getInstance().createActionPopupMenu(ActionPlaces.POPUP, group).component.show(this@RowList, e.x, e.y)
            }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (selectedIndex >= 0 && isHeader(selectedIndex)) return
                val folded = collapsedAt(selectedIndex)
                if (folded != null && (e.keyCode == KeyEvent.VK_LEFT && !folded || e.keyCode == KeyEvent.VK_RIGHT && folded)) {
                    onOpen(model.getElementAt(selectedIndex)); e.consume(); return
                }
                if (folded == null && e.keyCode == KeyEvent.VK_LEFT && selectedIndex >= 0) {
                    // Like a tree: Left on a row moves to its group header.
                    val h = (selectedIndex - 1 downTo 0).firstOrNull { collapsedAt(it) != null }
                    if (h != null) { selectedIndex = h; ensureIndexIsVisible(h); e.consume(); return }
                }
                if (e.keyCode == KeyEvent.VK_ENTER && selectedIndex >= 0) {
                    onOpen(model.getElementAt(selectedIndex)); e.consume()
                } else if (e.keyCode == KeyEvent.VK_SPACE && selectedIndex >= 0 && onTrailing != null) {
                    onTrailing.invoke(model.getElementAt(selectedIndex)); e.consume()
                }
            }
        })
    }

    private fun repaintRow(i: Int) {
        if (i in 0 until model.size) getCellBounds(i, i)?.let { repaint(it) }
    }

    /** Row actions sit at the right end of the detail (second) line, or of the only line when compact; one [ACTION_SLOT] each. */
    private fun actionIndexAt(i: Int, e: MouseEvent): Int {
        val n = describe(model.getElementAt(i)).actions.size
        if (n == 0) return -1
        val b = getCellBounds(i, i)
        val slot = JBUI.scale(ACTION_SLOT)
        val right = b.maxX.toInt() - JBUI.scale(ROW_RIGHT_INSET + if (compact) 0 else ACTION_EDGE)
        val top = if (compact) b.y else b.y + b.height / 2 - JBUI.scale(2)
        if (e.x >= right || e.x < right - n * slot || e.y < top) return -1
        return (e.x - (right - n * slot)) / slot
    }

    /** The row renderer (JBList may wrap it for expandable items). */
    @Suppress("UNCHECKED_CAST")
    val rowRenderer: RowRenderer<T>?
        get() = ((cellRenderer as? com.intellij.ui.ExpandedItemListCellRendererWrapper<*>)?.wrappee ?: cellRenderer) as? RowRenderer<T>

    private fun onStarAt(i: Int, p: Point): Boolean {
        val r = rowRenderer ?: return false
        return r.starAt(this, model.getElementAt(i), i, getCellBounds(i, i), p)
    }

    /** The pin sits at the right end of the title line. */
    private fun inPinZone(i: Int, e: MouseEvent): Boolean {
        val b = getCellBounds(i, i)
        return e.x >= b.maxX - JBUI.scale(TRAILING_WIDTH) && e.y <= b.y + JBUI.scale(PIN_ZONE_HEIGHT)
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val i = locationToIndex(event.point)
        if (i < 0 || !getCellBounds(i, i).contains(event.point)) return null
        val c = describe(model.getElementAt(i))
        actionIndexAt(i, event).takeIf { it >= 0 }?.let { return c.actions[it].tooltip }
        if (c.trailingIcon != null && inPinZone(i, event)) return c.trailingTooltip
        if (c.starToggle && onStar != null && onStarAt(i, event.point)) return if (c.starred) "Remove from Favourites" else "Add to Favourites"
        if (c.header != null) return null
        return c.tooltip
    }

    /** Replaces content while keeping the selected element (by [keyOf]) selected. */
    fun replace(items: List<T>, keyOf: (T) -> Any) {
        val current = model.items
        if (current.size == items.size && current.indices.all { keyOf(current[it]) == keyOf(items[it]) }) {
            // Same rows: update changed ones in place so selection, hover and scroll are untouched (no flicker).
            items.forEachIndexed { i, v -> if (current[i] != v && v != null) model.setElementAt(v, i) }
            return
        }
        val selected = selectedValue?.let(keyOf)
        model.replaceAll(items)
        if (selected != null) {
            val idx = items.indexOfFirst { keyOf(it) == selected }
            if (idx >= 0) selectedIndex = idx
        }
    }

    private companion object {
        const val TRAILING_WIDTH = 28
        const val PIN_ZONE_HEIGHT = 34
    }
}
