package dev.pipedeck.ui.editor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.util.ui.JBUI
import java.awt.Rectangle

/**
 * Keeps a log editor at its newest line. Following stops only when the view moves up right after real user input
 * (mouse wheel, scrollbar drag, navigation keys, a caret move such as Find next). Everything else that moves the view
 * off the end (header rows appearing, the find bar, resizes, late soft-wrap layout, lines dropped from the head at the
 * memory limit) is not the user, so while following the view is put back. Guessing intent from the geometry alone
 * stopped following whenever the head was trimmed in a wrapped log.
 */
internal class TailFollow(private val editor: EditorEx, private val onChange: (Boolean) -> Unit) {
    var following = true
        private set
    private var programmatic = false
    private var rescrollQueued = false
    private var lastInput = 0L
    private var dragging = false

    init {
        editor.scrollingModel.addVisibleAreaListener { e -> onVisibleArea(e.oldRectangle, e.newRectangle) }
        val input = { lastInput = System.currentTimeMillis() }
        editor.scrollPane.addMouseWheelListener { input() }
        editor.contentComponent.addMouseWheelListener { input() }
        editor.scrollPane.verticalScrollBar.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(e: java.awt.event.MouseEvent) { dragging = true; input() }
            override fun mouseReleased(e: java.awt.event.MouseEvent) { dragging = false; input() }
        })
        editor.contentComponent.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) { input() }
        })
        // Find next/previous, clicks and Go to Line move the caret outside a write action; appending log text does not count.
        editor.caretModel.addCaretListener(object : com.intellij.openapi.editor.event.CaretListener {
            override fun caretPositionChanged(e: com.intellij.openapi.editor.event.CaretEvent) {
                if (!programmatic && !ApplicationManager.getApplication().isWriteAccessAllowed) input()
            }
        })
    }

    private fun userActive() = dragging || System.currentTimeMillis() - lastInput < USER_WINDOW_MS

    private fun onVisibleArea(old: Rectangle?, new: Rectangle) {
        if (programmatic) return
        when (decide(following, old, new, editor.contentComponent.height, userActive(), JBUI.scale(4))) {
            Step.STOP -> set(false)
            Step.START -> set(true)
            Step.RESCROLL -> scrollToEndLater()
            Step.NONE -> {}
        }
    }

    /** Follow again and jump to the newest line. */
    fun start() {
        set(true)
        scrollToEnd()
    }

    /** Stop following, e.g. when navigating to an error line. */
    fun stop() = set(false)

    /** Called after lines were added or removed. */
    fun contentChanged() {
        if (!following) return
        scrollToEnd()
        // Soft wraps and the component size are laid out later; settle on the real end afterwards.
        scrollToEndLater()
    }

    private fun set(on: Boolean) {
        if (following == on) return
        following = on
        onChange(on)
    }

    private fun scrollToEndLater() {
        if (rescrollQueued) return
        rescrollQueued = true
        ApplicationManager.getApplication().invokeLater {
            rescrollQueued = false
            if (following && !editor.isDisposed) scrollToEnd()
        }
    }

    private fun scrollToEnd() {
        if (editor.isDisposed) return
        programmatic = true
        try {
            editor.scrollingModel.disableAnimation()
            editor.caretModel.moveToOffset(editor.document.textLength)
            editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        } finally {
            editor.scrollingModel.enableAnimation()
            programmatic = false
        }
    }

    enum class Step { NONE, STOP, START, RESCROLL }

    companion object {
        /** How long after a wheel tick, key press or caret move a view change still counts as the user's. */
        const val USER_WINDOW_MS = 400L

        fun decide(following: Boolean, old: Rectangle?, new: Rectangle, contentHeight: Int, user: Boolean, tolerance: Int): Step {
            val atBottom = new.y + new.height >= contentHeight - tolerance
            if (following) {
                if (atBottom) return Step.NONE
                val userScrolledUp = user && old != null && new.y < old.y
                return if (userScrolledUp) Step.STOP else Step.RESCROLL
            }
            return if (user && atBottom && old != null && new.y > old.y) Step.START else Step.NONE
        }
    }
}
