package dev.pipedeck.ui.settings

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.fields.ExtendableTextComponent
import com.intellij.ui.components.fields.ExtendableTextField
import java.nio.file.Files
import java.nio.file.Path

/**
 * Text field for an executable path with a browse icon that opens the IDE file chooser (the native one where the
 * platform uses it, e.g. Finder on macOS). Typing a path still works; an empty field keeps the auto-detected executable.
 */
object ExecutableField {
    fun create(title: String, detected: () -> String? = { null }): ExtendableTextField {
        val field = ExtendableTextField()
        field.addExtension(ExtendableTextComponent.Extension.create(
            AllIcons.General.OpenDisk, AllIcons.General.OpenDiskHover, "Choose $title…",
        ) { choose(field, title, detected) })
        return field
    }

    private fun choose(field: ExtendableTextField, title: String, detected: () -> String?) {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
            .withTitle("Choose $title")
            .withDescription("Select the $title. Leave the field empty to use the one found on your PATH.")
        val start = startDir(field.text.trim().ifEmpty { detected().orEmpty() })
        val file = FileChooser.chooseFile(descriptor, field, null, start) ?: return
        field.text = file.toNioPath().toString()
    }

    private fun startDir(path: String) = path.takeIf { it.isNotBlank() }
        ?.let { runCatching { Path.of(it) }.getOrNull() }
        ?.let { if (Files.isDirectory(it)) it else it.parent }
        ?.let { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it) }
}
