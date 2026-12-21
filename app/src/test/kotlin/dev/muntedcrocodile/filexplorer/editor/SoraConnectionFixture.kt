// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.rosemoe.sora.widget

import android.view.inputmethod.InputConnection
import dev.muntedcrocodile.filexplorer.editor.BoundedContent
import dev.muntedcrocodile.filexplorer.editor.BudgetInputConnection
import dev.muntedcrocodile.filexplorer.editor.BudgetCodeEditor
import io.github.rosemoe.sora.event.EventManager
import io.github.rosemoe.sora.lang.EmptyLanguage
import sun.misc.Unsafe

/** Skip Android view construction on the host JVM. Keep Sora's actual connection,
 * Content, cursor and commit implementation. Only viewport/IME notifications are inert. */
internal class SoraConnectionFixture private constructor() : BudgetCodeEditor(null) {
    override fun isEditable() = true
    override fun acceptsComposingText() = true
    override fun notifyIMEExternalCursorChange() = Unit
    override fun updateSelection() = Unit
    override fun updateCursor() = Unit
    override fun setSelectionRegion(sl: Int, sc: Int, el: Int, ec: Int, visible: Boolean, cause: Int) {
        cursor.setLeft(sl, sc)
        cursor.setRight(el, ec)
    }

    fun connect(content: BoundedContent): InputConnection {
        fun field(name: String, value: Any) {
            CodeEditor::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
        }
        field("text", content)
        field("cursor", content.cursor)
        field("props", DirectAccessProps().apply { symbolPairAutoCompletion = false })
        field("editorLanguage", EmptyLanguage())
        eventManager = EventManager()
        inputConnection = EditorInputConnection(this)
        // CodeEditor.onCreateInputConnection resets the initial (0, 0)
        // composition before exposing the connection to the IME.
        inputConnection.reset()
        return BudgetInputConnection(inputConnection, content, { isEditable && text === content },
            { cursor.left to cursor.right }, { compositionBounds() })
    }

    companion object {
        fun create(): SoraConnectionFixture {
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            return unsafe.allocateInstance(SoraConnectionFixture::class.java) as SoraConnectionFixture
        }
    }
}
