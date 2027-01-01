// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.rosemoe.sora.widget

import android.os.Bundle
import dev.muntedcrocodile.filexplorer.editor.BoundedContent
import dev.muntedcrocodile.filexplorer.editor.BudgetCodeEditor
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.EventManager
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.text.LineSeparator
import sun.misc.Unsafe

/** An editor without its Android view. It holds a real document and tells of changes, but draws nothing. */
internal class SoraEditorFixture private constructor() : BudgetCodeEditor(null) {
    private fun field(name: String) = CodeEditor::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun field(name: String, value: Any?) = field(name).set(this, value)

    override fun setText(text: CharSequence?, reuseContentObject: Boolean, extraArguments: Bundle?) {
        val content = text as BoundedContent
        field("text", content)
        field("cursor", content.cursor)
    }
    override fun setEditable(editable: Boolean) = field("editable", editable)
    override fun isEditable() = field("editable").getBoolean(this)
    override fun setEditorLanguage(lang: Language?) = Unit
    override fun setLineSeparator(lineSeparator: LineSeparator) = field("lineSeparator", lineSeparator)
    override fun setWordwrap(wordwrap: Boolean) = Unit
    override fun setSelection(line: Int, column: Int) = cursor.set(line, column)
    override fun setSelectionRegion(sl: Int, sc: Int, el: Int, ec: Int) {
        cursor.setLeft(sl, sc)
        cursor.setRight(el, ec)
    }
    override fun ensureSelectionVisible() = Unit

    /** What Sora does after typing. */
    fun type(text: String) {
        (this.text as BoundedContent).replaceDocument(text)
        changed()
    }

    fun changed() {
        val at = text.indexer.getCharPosition(0)
        dispatchEvent(ContentChangeEvent(this, ContentChangeEvent.ACTION_INSERT, at, at, "", false))
    }

    companion object {
        fun create(): SoraEditorFixture {
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            return (unsafe.allocateInstance(SoraEditorFixture::class.java) as SoraEditorFixture).apply { eventManager = EventManager() }
        }
    }
}
