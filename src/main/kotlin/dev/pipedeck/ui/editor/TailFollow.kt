package dev.pipedeck.ui.editor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.util.ui.JBUI
import java.awt.Rectangle

/**
 * Keeps a log editor at its newest line. Following stops only when the user scrolls up (same viewport size, top moved
 * up, content not shrunk). Layout changes such as header rows appearing, the find bar, resizes, late soft-wrap layout
 * or dropped head lines move the view off the end without user intent; while following, the view is put back.
 */
internal class TailFollow(private val editor: EditorEx, private val onChange: (Boolean) -> Unit) {
    var following = true
        private set
    private var programmatic = false
    private var lastContentHeight = 0
    private var rescrollQueued = false

    init {
        editor.scrollingModel.addVisibleAreaListener { e -> onVisibleArea(e.oldRectangle, e.newRectangle) }
    }

    private fun onVisibleArea(old: Rectangle?, new: Rectangle) {
        val contentHeight = editor.contentComponent.height
        val shrank = contentHeight < lastContentHeight
        lastContentHeight = contentHeight
        if (programmatic) return
        when (decide(following, old, new, contentHeight, shrank, JBUI.scale(4))) {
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
        fun decide(following: Boolean, old: Rectangle?, new: Rectangle, contentHeight: Int, contentShrank: Boolean, tolerance: Int): Step {
            val atBottom = new.y + new.height >= contentHeight - tolerance
            if (following) {
                if (atBottom) return Step.NONE
                val userScrolledUp = old != null && new.y < old.y && new.height == old.height && new.width == old.width && !contentShrank
                return if (userScrolledUp) Step.STOP else Step.RESCROLL
            }
            return if (atBottom && old != null && new.y > old.y) Step.START else Step.NONE
        }
    }
}
