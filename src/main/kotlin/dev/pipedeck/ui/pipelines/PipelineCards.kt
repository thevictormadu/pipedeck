package dev.pipedeck.ui.pipelines

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.smallFont
import java.awt.*
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.ToolTipManager

/**
 * Pipelines as Concourse-dashboard cards (decision 114): a status bar, the name and instance variables, the job graph
 * (one column per stage, parallel jobs stacked) and a footer with the status and bell. Sections follow the list's
 * grouping; collapsible section titles toggle like the list's group headers. The favourite star sits where the list
 * has it (decision 121): at the right end of a pipeline group's section title, or after the name of a single pipeline.
 * Cards fill the width in as many columns as fit. Keyboard: arrows move, Enter opens, Space toggles the bell, the context-menu key opens the menu.
 */
class PipelineCards<T>(
    private val describe: (T) -> Card,
    private val header: (T) -> CardHeader,
    private val onOpen: (T) -> Unit,
    private val menu: (T) -> ActionGroup?,
    private val onStar: (T) -> Unit,
    private val onBell: (T) -> Unit,
    private val onSection: (String) -> Unit,
    /** Click on a section title's star (sections with a non-null [Section.starred]). */
    private val onSectionStar: (String) -> Unit = {},
) : javax.swing.JPanel(null), Scrollable {

    data class Section<T>(
        val id: String, val title: String?, val items: List<T>,
        val detail: String? = null, val alert: String? = null,
        /** Non-null: the title toggles this group key; true while collapsed. */
        val collapsed: Boolean? = null,
        /** Non-null: the title has a favourite star at its right end; true while a favourite. */
        val starred: Boolean? = null,
    )

    data class Cell(val color: Color, val striped: Boolean = false)

    data class CardHeader(val title: String?, val lines: List<String>) {
        val maxLines: Int get() = if (title == null) 3 else 2
    }

    data class Card(
        val header: CardHeader, val bar: Color, val columns: List<List<Cell>>,
        val footerIcon: Icon?, val footerText: String, val footerColor: Color?,
        val starred: Boolean, val subscribed: Boolean, val unread: Boolean,
        val tooltip: String?, val accessibleName: String,
        /** Shown instead of the graph when there are no columns. */
        val emptyText: String = "no jobs",
        /** The star after the title is clickable (a single pipeline); shown on hover/selection when not [starred]. */
        val starToggle: Boolean = false,
    )

    private sealed interface Box { val r: Rectangle }
    private class Head(val s: Section<*>, override val r: Rectangle) : Box
    private class Tile<T>(val item: T, override val r: Rectangle) : Box

    private var sections: List<Section<T>> = emptyList()
    private var boxes: List<Box> = emptyList()
    private var tiles: List<Tile<T>> = emptyList()
    private var laidOutFor = -1
    private var selected = -1
    private var hover: Any? = null

    init {
        isFocusable = true
        isOpaque = true
        ToolTipManager.sharedInstance().registerComponent(this)
        getAccessibleContext().accessibleName = "Pipelines"
        addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val h = hitTarget(e.point)
                if (h != hover) { hover = h; repaint() }
                cursor = if (h is Pair<*, *> || (h is Head && h.s.collapsed != null)) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            }
        })
        addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) { hover = null; repaint() }
            override fun mousePressed(e: MouseEvent) { requestFocusInWindow(); popup(e) }
            override fun mouseReleased(e: MouseEvent) = popup(e)
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.clickCount != 1) return
                when (val h = hitTarget(e.point)) {
                    is Head -> h.s.collapsed?.let { onSection(h.s.id) }
                    is Pair<*, *> -> {
                        (h.first as? Head)?.let { onSectionStar(it.s.id); return }
                        @Suppress("UNCHECKED_CAST") val t = h.first as Tile<T>
                        select(tiles.indexOf(t))
                        if (h.second == STAR) onStar(t.item) else onBell(t.item)
                    }
                    is Tile<*> -> { select(tiles.indexOf(h)); @Suppress("UNCHECKED_CAST") onOpen((h as Tile<T>).item) }
                }
            }

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val t = tileAt(e.point) ?: return
                select(tiles.indexOf(t))
                showMenu(t, e.x, e.y)
            }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val cur = tiles.getOrNull(selected)
                when (e.keyCode) {
                    KeyEvent.VK_LEFT -> move(-1)
                    KeyEvent.VK_RIGHT -> move(1)
                    KeyEvent.VK_UP -> vertical(-1)
                    KeyEvent.VK_DOWN -> vertical(1)
                    KeyEvent.VK_HOME -> select(0)
                    KeyEvent.VK_END -> select(tiles.lastIndex)
                    KeyEvent.VK_ENTER -> cur?.let { onOpen(it.item) }
                    KeyEvent.VK_SPACE -> cur?.let { onBell(it.item) }
                    KeyEvent.VK_CONTEXT_MENU -> cur?.let { showMenu(it, it.r.x + it.r.width / 2, it.r.y + it.r.height / 2) }
                    KeyEvent.VK_F10 -> if (e.isShiftDown) cur?.let { showMenu(it, it.r.x + it.r.width / 2, it.r.y + it.r.height / 2) } else return
                    else -> return
                }
                e.consume()
            }
        })
        addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) { if (selected < 0 && tiles.isNotEmpty()) select(0) else repaint() }
            override fun focusLost(e: java.awt.event.FocusEvent) = repaint()
        })
    }

    val selectedItem: T? get() = tiles.getOrNull(selected)?.item

    fun set(next: List<Section<T>>, id: (T) -> String) {
        val keep = selectedItem?.let(id)
        sections = next
        contentHeight = layoutBoxes()
        selected = keep?.let { k -> tiles.indexOfFirst { id(it.item) == k } } ?: -1
        updateAccessibleName()
        revalidate(); repaint()
    }

    private fun showMenu(t: Tile<T>, x: Int, y: Int) {
        val group = menu(t.item) ?: return
        ActionManager.getInstance().createActionPopupMenu(ActionPlaces.POPUP, group).component.show(this, x, y)
    }

    private fun select(i: Int) {
        if (i !in tiles.indices) return
        selected = i
        scrollRectToVisible(tiles[i].r)
        updateAccessibleName()
        repaint()
    }

    private fun updateAccessibleName() {
        getAccessibleContext().accessibleName = tiles.getOrNull(selected)?.let { describe(it.item).accessibleName } ?: "Pipelines"
    }

    private fun move(d: Int) { if (selected < 0) select(0) else select((selected + d).coerceIn(0, tiles.lastIndex)) }

    /** Up/Down: the nearest card (by centre) in the next row above or below. */
    private fun vertical(d: Int) {
        val cur = tiles.getOrNull(selected) ?: return select(0)
        val cx = cur.r.centerX
        val rows = tiles.map { it.r.y }.distinct().sorted()
        val row = rows.indexOf(cur.r.y) + d
        val y = rows.getOrNull(row) ?: return
        select(tiles.indices.filter { tiles[it].r.y == y }.minByOrNull { Math.abs(tiles[it].r.centerX - cx) } ?: return)
    }

    private fun tileAt(p: Point): Tile<T>? = tiles.firstOrNull { it.r.contains(p) }

    /** A [Head], a [Tile], or a (head/tile, STAR/BELL) pair for the clickable icons. */
    private fun hitTarget(p: Point): Any? {
        (boxes.firstOrNull { it is Head && it.r.contains(p) } as Head?)?.let { h ->
            return if (h.s.starred != null && headStarRect(h.r).contains(p)) h to STAR else h
        }
        val t = tileAt(p) ?: return null
        val c = describe(t.item)
        return when {
            bellRect(t.r).contains(p) -> t to BELL
            c.starToggle && titleLayout(t, c).star?.contains(p) == true -> t to STAR
            else -> t
        }
    }

    private fun iconSize() = JBUI.scale(22)

    private fun bellRect(r: Rectangle): Rectangle {
        val s = iconSize()
        return Rectangle(r.x + r.width - JBUI.scale(8) - s, r.y + r.height - JBUI.scale(FOOTER) + (JBUI.scale(FOOTER) - s) / 2, s, s)
    }

    private fun headStarRect(r: Rectangle): Rectangle {
        val s = iconSize()
        return Rectangle(r.x + r.width - s, r.y + r.height - JBUI.scale(3) - s, s, s)
    }

    private fun titleFont(c: Card): Font = UIUtil.getLabelFont().deriveFont(if (c.unread) Font.BOLD else Font.PLAIN)

    private class TitleLayout(val text: String, val star: Rectangle?)

    /** The title after the unread dot, shortened to leave room for its star (single pipelines only). */
    private fun titleLayout(t: Tile<T>, c: Card): TitleLayout {
        val r = t.r
        val inner = r.x + JBUI.scale(10)
        val innerW = r.width - JBUI.scale(20)
        val y = r.y + JBUI.scale(BAR) + JBUI.scale(8)
        val x = inner + if (c.unread) JBUI.scale(6) + JBUI.scale(5) else 0
        val fm = getFontMetrics(titleFont(c))
        val title = c.header.title ?: return TitleLayout("", null)
        val s = iconSize()
        val room = if (c.starToggle) s else 0
        val text = fit(title, fm, inner + innerW - x - room)
        val star = if (c.starToggle) Rectangle(x + fm.stringWidth(text), y + (fm.height - s) / 2, s, s) else null
        return TitleLayout(text, star)
    }

    // ---- layout

    private fun availableWidth() = (parent as? javax.swing.JViewport)?.width?.takeIf { it > 0 } ?: width.takeIf { it > 0 } ?: JBUI.scale(400)

    private fun layoutBoxes(): Int {
        val w = availableWidth()
        val pad = JBUI.scale(10)
        val gap = JBUI.scale(10)
        val minCard = JBUI.scale(MIN_CARD)
        val cols = maxOf(1, (w - 2 * pad + gap) / (minCard + gap))
        val cardW = (w - 2 * pad - gap * (cols - 1)) / cols
        val titleHeight = getFontMetrics(UIUtil.getLabelFont()).height
        val lineHeight = getFontMetrics(smallFont()).height
        val fixedHeight = JBUI.scale(BAR) + 2 * JBUI.scale(8) + JBUI.scale(GRAPH) + JBUI.scale(FOOTER)
        val out = ArrayList<Box>()
        var y = JBUI.scale(4)
        for (s in sections) {
            if (s.title != null) {
                out += Head(s, Rectangle(pad, y, w - 2 * pad, JBUI.scale(HEADER)))
                y += JBUI.scale(HEADER)
            }
            for (row in s.items.chunked(cols)) {
                // Measure only the labels, without building job graphs for offscreen cards.
                val textHeight = row.maxOf { item ->
                    val labels = header(item)
                    val title = if (labels.title != null) titleHeight else 0
                    val spacing = if (labels.title != null && labels.lines.isNotEmpty()) JBUI.scale(1) else 0
                    title + spacing + minOf(labels.lines.size, labels.maxLines) * lineHeight
                }
                val cardH = fixedHeight + textHeight
                row.forEachIndexed { column, item ->
                    out += Tile(item, Rectangle(pad + column * (cardW + gap), y, cardW, cardH))
                }
                y += cardH + gap
            }
        }
        boxes = out
        @Suppress("UNCHECKED_CAST")
        tiles = out.filterIsInstance<Tile<*>>() as List<Tile<T>>
        laidOutFor = w
        return y + pad
    }

    private var contentHeight = 0
    override fun doLayout() { if (laidOutFor != availableWidth()) contentHeight = layoutBoxes() }
    override fun getPreferredSize(): Dimension {
        if (laidOutFor != availableWidth()) contentHeight = layoutBoxes()
        return Dimension(availableWidth(), contentHeight)
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = JBUI.scale(24)
    override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = if (o == SwingConstants.VERTICAL) r.height else r.width
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false

    override fun getToolTipText(e: MouseEvent): String? = when (val h = hitTarget(e.point)) {
        is Pair<*, *> -> (h.first as? Head)?.let { if (it.s.starred == true) "Favourite pipeline (all instances). Click to remove" else "Add pipeline to Favourites" } ?: run {
            @Suppress("UNCHECKED_CAST") val c = describe((h.first as Tile<T>).item)
            if (h.second == STAR) (if (c.starred) "Remove from Favourites" else "Add to Favourites")
            else (if (c.subscribed) "Subscribed: click or Space to unsubscribe" else "Subscribe to notifications (Space)")
        }
        is Tile<*> -> { @Suppress("UNCHECKED_CAST") describe((h as Tile<T>).item).tooltip }
        is Head -> h.s.collapsed?.let { if (it) "Show this group" else "Hide this group" }
        else -> null
    }

    // ---- painting

    override fun paintComponent(g0: Graphics) {
        if (laidOutFor != availableWidth()) contentHeight = layoutBoxes()
        val g = g0.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            com.intellij.util.ui.GraphicsUtil.setupAntialiasing(g)
            g.color = UIUtil.getListBackground()
            g.fillRect(0, 0, width, height)
            val clip = g.clipBounds
            for (b in boxes) {
                if (clip != null && !clip.intersects(b.r)) continue
                when (b) {
                    is Head -> paintHead(g, b)
                    is Tile<*> -> @Suppress("UNCHECKED_CAST") paintCard(g, b as Tile<T>)
                }
            }
        } finally {
            g.dispose()
        }
    }

    private fun paintHead(g: Graphics2D, h: Head) {
        val r = h.r
        var x = r.x
        val base = r.y + r.height - JBUI.scale(8)
        h.s.collapsed?.let { c ->
            val icon = if (c) AllIcons.General.ArrowRight else AllIcons.General.ArrowDown
            icon.paintIcon(this, g, x - JBUI.scale(2), r.y + r.height - JBUI.scale(8) - icon.iconHeight + JBUI.scale(3))
            x += icon.iconWidth + JBUI.scale(2)
        }
        val collapsible = h.s.collapsed != null
        g.font = if (collapsible) UIUtil.getLabelFont().deriveFont(Font.BOLD) else smallFont().deriveFont(Font.BOLD)
        g.color = if (collapsible) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
        val title = if (collapsible) h.s.title!! else h.s.title!!.uppercase()
        g.drawString(title, x, base)
        x += g.fontMetrics.stringWidth(title)
        g.font = smallFont()
        h.s.detail?.let { g.color = UIUtil.getContextHelpForeground(); g.drawString("  $it", x, base); x += g.fontMetrics.stringWidth("  $it") }
        h.s.alert?.let { g.color = RowColors.failure; g.drawString("  ·  $it", x, base) }
        h.s.starred?.let { fav ->
            val onStar = (hover as? Pair<*, *>)?.first === h
            // Like the list's group header: always shown for a favourite, otherwise while hovering the title.
            if (fav || onStar || hover === h) paintIconButton(g, if (fav) AllIcons.Nodes.Favorite else AllIcons.Nodes.NotFavoriteOnHover, headStarRect(r), onStar)
        }
    }

    private fun paintCard(g: Graphics2D, t: Tile<T>) {
        val c = describe(t.item)
        val r = t.r
        val arc = JBUI.scale(6).toFloat()
        val shape = RoundRectangle2D.Float(r.x.toFloat(), r.y.toFloat(), r.width - 1f, r.height - 1f, arc, arc)
        val isSel = tiles.getOrNull(selected) === t
        val isHover = hover === t || (hover as? Pair<*, *>)?.first === t
        g.color = cardBackground
        g.fill(shape)
        val old = g.clip
        g.clip(shape)
        // status bar
        g.color = c.bar
        g.fillRect(r.x, r.y, r.width, JBUI.scale(BAR))
        val inner = r.x + JBUI.scale(10)
        val innerW = r.width - JBUI.scale(20)
        // title + instance lines
        var y = r.y + JBUI.scale(BAR) + JBUI.scale(8)
        val titleFont = titleFont(c)
        var lineX = inner
        if (c.unread) {
            g.color = RowColors.unread
            val d = JBUI.scale(6)
            g.fillOval(inner, y + JBUI.scale(5), d, d)
            lineX += d + JBUI.scale(5)
        }
        if (c.header.title != null) {
            g.font = titleFont
            g.color = UIUtil.getLabelForeground()
            val fm = g.fontMetrics
            val tl = titleLayout(t, c)
            g.drawString(tl.text, lineX, y + fm.ascent)
            tl.star?.takeIf { c.starred || isSel || isHover }?.let {
                paintIconButton(g, if (c.starred) AllIcons.Nodes.Favorite else AllIcons.Nodes.NotFavoriteOnHover, it, hover == (t to STAR))
            }
            y += fm.height + JBUI.scale(1)
            lineX = inner
        }
        g.font = smallFont()
        val sfm = g.fontMetrics
        val maxLines = c.header.maxLines
        c.header.lines.take(maxLines).forEachIndexed { i, line ->
            val text = if (i == maxLines - 1 && c.header.lines.size > maxLines) "$line  +${c.header.lines.size - maxLines}" else line
            val k = text.indexOf(':')
            if (k > 0 && c.header.title == null) {
                // Concourse style: muted key, regular value.
                val key = text.substring(0, k + 1)
                g.color = UIUtil.getContextHelpForeground(); g.drawString(key, lineX, y + sfm.ascent)
                g.color = UIUtil.getLabelForeground()
                val kx = lineX + sfm.stringWidth(key)
                g.drawString(fit(text.substring(k + 1), sfm, inner + innerW - kx), kx, y + sfm.ascent)
            } else {
                g.color = UIUtil.getContextHelpForeground()
                g.drawString(fit(text, sfm, inner + innerW - lineX), lineX, y + sfm.ascent)
            }
            y += sfm.height
            lineX = inner
        }
        val footerTop = r.y + r.height - JBUI.scale(FOOTER)
        val graphTop = footerTop - JBUI.scale(GRAPH)
        g.color = divider
        g.fillRect(r.x, graphTop, r.width, 1)
        g.fillRect(r.x, footerTop, r.width, 1)
        paintGraph(g, c, Rectangle(inner, graphTop + JBUI.scale(10), innerW, footerTop - graphTop - JBUI.scale(20)))
        // footer
        var fx = inner
        val fy = footerTop + JBUI.scale(FOOTER) / 2
        c.footerIcon?.let { it.paintIcon(this, g, fx, fy - it.iconHeight / 2); fx += it.iconWidth + JBUI.scale(5) }
        g.font = smallFont()
        g.color = c.footerColor ?: UIUtil.getContextHelpForeground()
        val bell = bellRect(r)
        g.drawString(fit(c.footerText, g.fontMetrics, bell.x - fx - JBUI.scale(4)), fx, fy + g.fontMetrics.ascent / 2 - JBUI.scale(1))
        paintIconButton(g, if (c.subscribed) dev.pipedeck.ui.common.StatusUi.bellFilled else dev.pipedeck.ui.common.StatusUi.bell, bell, hover == (t to BELL))
        g.clip = old
        // outline
        g.stroke = BasicStroke(if (isSel) JBUI.scale(2).toFloat() else 1f)
        g.color = when {
            isSel && isFocusOwner -> JBUI.CurrentTheme.Focus.focusColor()
            isSel -> UIUtil.getListSelectionBackground(false)
            isHover -> RowColors.connector
            else -> divider
        }
        g.draw(shape)
        g.stroke = BasicStroke(1f)
    }

    private fun paintIconButton(g: Graphics2D, icon: Icon, r: Rectangle, hovered: Boolean) {
        if (hovered) {
            g.color = RowColors.hover
            g.fillRoundRect(r.x, r.y, r.width, r.height, JBUI.scale(4), JBUI.scale(4))
        }
        icon.paintIcon(this, g, r.x + (r.width - icon.iconWidth) / 2, r.y + (r.height - icon.iconHeight) / 2)
    }

    /** Columns of job cells: equal widths, jobs of one stage stacked; empty pipelines say so. */
    private fun paintGraph(g: Graphics2D, c: Card, area: Rectangle) {
        if (c.columns.isEmpty()) {
            g.font = smallFont(); g.color = UIUtil.getContextHelpForeground()
            val s = c.emptyText
            g.drawString(s, area.x + (area.width - g.fontMetrics.stringWidth(s)) / 2, area.y + area.height / 2)
            return
        }
        val gap = JBUI.scale(3)
        val n = c.columns.size
        val columnGap = minOf(gap, (area.width / n - 1).coerceAtLeast(0))
        val availableWidth = area.width - columnGap * (n - 1)
        c.columns.forEachIndexed { index, col ->
            val left = index * availableWidth / n
            val right = (index + 1) * availableWidth / n
            val cx = area.x + left + index * columnGap
            val cw = maxOf(1, right - left)
            val m = col.size
            val cellH = (area.height - gap * (m - 1)).toFloat() / m
            col.forEachIndexed { i, cell ->
                val cy = (area.y + i * (cellH + gap)).toInt()
                val ch = maxOf(1, cellH.toInt())
                g.color = cell.color
                g.fillRect(cx, cy, cw, ch)
                if (cell.striped) {
                    val clip = g.clip
                    g.clipRect(cx, cy, cw, ch)
                    g.color = ColorUtil.withAlpha(Color.WHITE, 0.25)
                    g.stroke = BasicStroke(JBUI.scale(3).toFloat())
                    var sx = cx - ch
                    while (sx < cx + cw) { g.drawLine(sx, cy + ch, sx + ch, cy); sx += JBUI.scale(9) }
                    g.stroke = BasicStroke(1f)
                    g.clip = clip
                }
            }
        }
    }

    private fun fit(s: String, fm: FontMetrics, w: Int): String {
        if (fm.stringWidth(s) <= w) return s
        var end = s.length
        while (end > 0 && fm.stringWidth(s.substring(0, end) + "…") > w) end--
        return s.substring(0, end) + "…"
    }

    companion object {
        private const val STAR = "star"
        private const val BELL = "bell"
        const val MIN_CARD = 200
        const val BAR = 4
        const val GRAPH = 80
        const val FOOTER = 30
        const val HEADER = 30
        private val cardBackground: Color get() = JBColor.namedColor("PipeDeck.cardBackground", JBColor(0xF5F6F8, 0x2F3135))
        private val divider: Color get() = RowColors.separator
    }
}
