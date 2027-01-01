// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.widget.Toast
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import io.github.rosemoe.sora.widget.SoraEditorFixture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** Opening, saving and closing in the editor, with the questions that it asks. */
class EditSessionTest {
    @get:Rule val temp = TemporaryFolder()

    private val location = Location.Remote("session-${UUID.randomUUID()}", "/etc/app.conf", "sftp://host")
    private val files = MemoryFs().apply { files[location.path] = "old".toByteArray(); times[location.path] = 1000L }
    private var beforeRead: () -> Unit = {}
    private val replaced = mutableListOf<Opened>()
    private lateinit var view: SoraEditorFixture

    private val context: Context by lazy {
        val filesDir = temp.newFolder()
        val preferences = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, _, args -> args!![1] }
        object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getSharedPreferences(name: String?, mode: Int) = preferences as SharedPreferences
        }
    }
    private val drafts by lazy { DraftStore.of(context) }
    private var onDisk: String
        get() = String(files.files.getValue(location.path))
        set(value) { files.files[location.path] = value.toByteArray(); files.times[location.path] = 5000L }

    init {
        FileSystems.register(object : FileSystem by files {
            override fun handles(location: Location) = (location as? Location.Remote)?.connectionId == this@EditSessionTest.location.connectionId
            override fun openInput(location: Location, offset: Long): InputStream { beforeRead(); return files.openInput(location, offset) }
        })
    }

    private fun session(limit: Long = 1L shl 20): EditSession {
        view = SoraEditorFixture.create()
        return EditSession(context, location, limit, null) { replaced += it }.also { it.attach(view) }
    }

    private fun opened(limit: Long = 1L shl 20) = Documents.open(files, location, limit)

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    /** Everything that a question holds on to, among it its words and where its answer goes. */
    private fun held(from: Any?, depth: Int = 7): List<Any> = if (from == null || depth == 0) emptyList() else
        listOf(from) + if (from is CompletableDeferred<*> || from is EditSession || from.javaClass.name.startsWith("java.")) emptyList() else
            from.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) || it.type.isPrimitive }
                .flatMap { held(it.apply { isAccessible = true }.get(from), depth - 1) }

    /** Waits for the question with this title or text, does [meanwhile] and answers. */
    private suspend fun EditSession.answer(title: String, answer: Any?, meanwhile: suspend () -> Unit = {}) {
        while (dialog == null) delay(1)
        val asked = dialog
        val parts = held(asked)
        assertTrue("$title in ${parts.filterIsInstance<String>()}", title in parts)
        meanwhile()
        @Suppress("UNCHECKED_CAST")
        (parts.first { it is CompletableDeferred<*> } as CompletableDeferred<Any?>).complete(answer)
        while (dialog === asked) delay(1)
    }

    private fun EditSession.assertSettled(dirty: Boolean) {
        assertEquals(dirty, this.dirty)
        assertNull(busy)
        assertNull(dialog)
        assertTrue(this@EditSessionTest.view.isEditable)
    }

    @Test fun aSaveAsksOnceAndRetiresTheDraft() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        assertTrue(session.dirty)
        val saving = async { session.save() }
        session.answer("Save app.conf?", 1)
        assertTrue(saving.await())
        assertEquals("new", onDisk)
        assertEquals("Saved app.conf", Toast.shown)
        assertEquals(emptyList<Draft>(), drafts.list())
        session.assertSettled(dirty = false)
        view.type("newer")
        assertTrue(session.save())
        assertEquals("newer", onDisk)
    }

    @Test fun aCancelledSaveKeepsTheFileAndADraft() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        val saving = async { session.save() }
        session.answer("Save app.conf?", 0)
        assertFalse(saving.await())
        assertEquals("old", onDisk)
        assertEquals("new", drafts.text(drafts.list().single()))
        session.assertSettled(dirty = true)
    }

    @Test fun aChangedFileIsOverwrittenOnlyAfterItsOwnQuestion() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        onDisk = "theirs"
        val saving = async { session.save() }
        session.answer("File changed elsewhere", 2)
        session.answer("Save app.conf?", 1)
        assertTrue(saving.await())
        assertEquals("new", onDisk)
        session.assertSettled(dirty = false)
    }

    @Test fun aReloadTakesTheOtherTextAndDropsTheDraft() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        onDisk = "theirs"
        val saving = async { session.save() }
        session.answer("File changed elsewhere", 1)
        assertFalse(saving.await())
        assertEquals("theirs", view.text.toString())
        assertEquals("theirs", onDisk)
        assertEquals(emptyList<Draft>(), drafts.list())
        session.assertSettled(dirty = false)
    }

    @Test fun anEditDuringASaveStaysUnsavedAndGetsADraft() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        val saving = async { session.save() }
        session.answer("Save app.conf?", 1) { view.type("newer") }
        assertFalse(saving.await())
        assertEquals("new", onDisk)
        assertEquals("newer", drafts.text(drafts.list().single()))
        assertEquals("Newer changes are still unsaved", Toast.shown)
        session.assertSettled(dirty = true)
    }

    @Test fun aDeletedFileIsCreatedAgainAfterOneQuestion() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        files.files.clear()
        val saving = async { session.save() }
        session.answer("File no longer exists", 1)
        assertTrue(saving.await())
        assertEquals("new", onDisk)
    }

    @Test fun aFailedSaveSaysSoAndKeepsTheDraft() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        files.failPublish = true
        val saving = async { session.save() }
        session.answer("Save app.conf?", 1)
        session.answer("Couldn't save", 0)
        assertFalse(saving.await())
        assertEquals("new", drafts.text(drafts.list().single()))
        session.assertSettled(dirty = true)
    }

    @Test fun whereNothingCanBeReplacedTheEditsGoToANewFile() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        files.replace = false
        val saving = async { session.save() }
        session.answer("Safe replacement is unavailable. The original stays unchanged. Save a new file in", "copy.conf")
        assertTrue(saving.await())
        assertEquals("old", onDisk)
        assertEquals("new", String(files.files.getValue("/etc/copy.conf")))
        assertEquals("/etc/copy.conf", (replaced.single().location as Location.Remote).path)
        assertEquals(emptyList<Draft>(), drafts.list())
    }

    @Test fun aFileTooLargeToCheckIsNeverReplaced() = test {
        for ((choice, text) in listOf(2 to "new", 0 to "new")) {
            onDisk = "old"
            val session = session(limit = 64).apply { start(opened(64)) }
            view.type(text)
            onDisk = "x".repeat(100)
            val saving = async { session.save() }
            session.answer("File changed elsewhere", choice)
            if (choice == 2) session.answer("app.conf changed elsewhere, so it stays unchanged. Save your edits as a new file in", null)
            assertFalse(saving.await())
            assertEquals("x".repeat(100), onDisk)
            session.assertSettled(dirty = true)
            session.confirmedDiscard()
        }
    }

    private suspend fun EditSession.confirmedDiscard() = kotlinx.coroutines.coroutineScope {
        var closed = false
        val closing = async { requestClose { closed = true } }
        answer("Save changes?", 1)
        closing.await()
        assertTrue(closed)
        assertEquals(emptyList<Draft>(), drafts.list())
    }

    @Test fun backAbandonsACheckThatHangs() = test {
        val session = session().apply { start(opened()) }
        view.type("new")
        val hangs = CountDownLatch(1)
        val reached = CountDownLatch(1)
        beforeRead = { reached.countDown(); hangs.await() }
        val saving = async { session.save() }
        while (reached.count > 0) delay(1)
        session.requestClose { fail("The first Back only ends the check") }
        assertNull(session.busy)
        hangs.countDown()
        saving.join()
        assertTrue(saving.isCancelled)
        assertEquals("old", onDisk)
        assertEquals("new", drafts.text(drafts.list().single()))
        beforeRead = {}
        session.confirmedDiscard()
    }

    @Test fun closingSavesFirstIfAsked() = test {
        val session = session().apply { start(opened()) }
        var closed = 0
        session.requestClose { closed++ }
        assertEquals("nothing to ask", 1, closed)
        view.type("new")
        val cancelled = async { session.requestClose { closed++ } }
        session.answer("Save changes?", 0)
        cancelled.await()
        assertEquals(1, closed)
        val closing = async { session.requestClose { closed++ } }
        session.answer("Save changes?", 2)
        session.answer("Save app.conf?", 1)
        closing.await()
        assertEquals(2, closed)
        assertEquals("new", onDisk)
    }

    private fun earlier(text: String, baseline: Baseline? = null) =
        drafts.save(location, baseline, TextEncoding("ISO-8859-1"), NewlineStyle.CRLF, text)

    @Test fun aRestoredDraftBringsItsEncodingAndIsReplacedByTheNextOne() = test {
        val file = opened() as Opened.Text
        earlier("é\r\nmine", file.baseline)
        val session = session()
        val starting = async { session.start(file) }
        session.answer("Restore unsaved changes?", 2)
        starting.await()
        assertEquals("é\r\nmine", view.text.toString())
        assertEquals("ISO-8859-1" to NewlineStyle.CRLF, session.encoding.charset to session.newlineForNew)
        assertTrue(session.notice!!.startsWith("Restored unsaved changes from "))
        session.assertSettled(dirty = true)
        session.writeDraft()
        assertEquals(1, drafts.list().size)
        val saving = async { session.save() }
        session.answer("Save app.conf?", 1)
        assertTrue(saving.await())
        assertArrayEquals("é\r\nmine".toByteArray(Charsets.ISO_8859_1), files.files[location.path])
        assertNull(session.notice)
        assertEquals(emptyList<Draft>(), drafts.list())
    }

    @Test fun aDraftOfAnotherVersionAsksBeforeItOverwrites() = test {
        earlier("mine")
        val session = session()
        val starting = async { session.start(opened()) }
        session.answer("Restore unsaved changes?", 2)
        starting.await()
        val saving = async { session.save() }
        session.answer("File changed elsewhere", 0)
        assertFalse(saving.await())
        assertEquals("old", onDisk)
    }

    @Test fun aDraftThatWasDeclinedIsKeptBesideTheNewOne() = test {
        val first = earlier("mine")
        val session = session()
        val starting = async { session.start(opened()) }
        session.answer("Restore unsaved changes?", 1)
        starting.await()
        session.assertSettled(dirty = false)
        view.type("new")
        session.writeDraft()
        assertEquals(setOf("mine", "new"), drafts.list().map { drafts.text(it) }.toSet())
        assertNotNull(drafts.find(location, first.id))
        assertTrue(session.notice!!.startsWith("Earlier unsaved changes"))
    }

    @Test fun aDraftThatAnotherEditorReplacesDuringTheQuestionIsNotRestored() = test {
        earlier("mine")
        val session = session()
        val starting = async { session.start(opened()) }
        session.answer("Restore unsaved changes?", 2) { earlier("theirs") }
        session.answer("Can't restore", 0)
        starting.await()
        assertEquals("old", view.text.toString())
        assertEquals(setOf("mine", "theirs"), drafts.list().map { drafts.text(it) }.toSet())
        session.assertSettled(dirty = false)
    }

    @Test fun aDraftThatWasDiscardedIsGone() = test {
        earlier("mine")
        val session = session()
        val starting = async { session.start(opened()) }
        session.answer("Restore unsaved changes?", 0)
        starting.await()
        assertEquals("old", view.text.toString())
        assertEquals(emptyList<Draft>(), drafts.list())
    }

    @Test fun aRecoveredDraftOpensWithoutAQuestionAndIsRetiredByItsSave() = test {
        val draft = earlier("mine", (opened() as Opened.Text).baseline)
        val session = session().apply { start(drafts.recover(location, draft.id)!!) }
        assertEquals("These are recovered unsaved changes.", session.notice)
        assertEquals(NewlineStyle.CRLF, session.newlineForNew)
        session.assertSettled(dirty = true)
        session.writeDraft()
        assertEquals(1, drafts.list().size)
        val saving = async { session.save() }
        session.answer("Save app.conf?", 1)
        assertTrue(saving.await())
        assertEquals("mine", onDisk)
        assertEquals(emptyList<Draft>(), drafts.list())
    }

    @Test fun anEncodingIsTakenOnlyIfItHasEveryCharacter() = test {
        val session = session().apply { start(opened()) }
        view.type("a€")
        for ((charset, taken) in listOf("ISO-8859-1" to false, "windows-1252" to true)) {
            val choosing = async { session.saveWithEncoding() }
            session.answer("Save with encoding", TextEncoding(charset))
            if (!taken) session.answer("Can't use $charset", 0)
            choosing.await()
            assertEquals(if (taken) charset else "UTF-8", session.encoding.charset)
        }
        view.type("a€ф")
        val saving = async { session.save() }
        session.answer("Can't save as windows-1252", 0)
        assertFalse(saving.await())
        assertEquals("old", onDisk)
    }

    @Test fun bytesOfAnUnknownEncodingAreReadOnlyUntilOneIsChosen() = test {
        files.files[location.path] = byteArrayOf('a'.code.toByte(), 0xE9.toByte())
        val session = session().apply { start(opened()) }
        assertFalse(session.encodingKnown || view.isEditable)
        val saving = async { session.save() }
        session.answer("Can't save", 0)
        assertFalse(saving.await())
        val choosing = async { session.reopenWithEncoding() }
        session.answer("Reopen with encoding", TextEncoding("ISO-8859-1"))
        choosing.await()
        assertEquals("aé", view.text.toString())
        assertTrue(session.encodingKnown)
        session.assertSettled(dirty = false)
    }

    @Test fun findAndReplaceWorkOnTheOpenText() = test {
        files.files[location.path] = "one two one\none".toByteArray()
        val session = session().apply { start(opened()); findOpen = true; query = "one"; replacement = "1" }
        session.runSearch()
        assertEquals(3, session.results.count)
        session.goTo(forward = true)
        session.goTo(forward = true)
        assertEquals(1, session.current)
        session.goTo(forward = false)
        assertEquals(0, session.current)
        session.goTo(forward = false)
        assertEquals("wraps", 2, session.current)
        session.replaceAll()
        assertEquals("1 two 1\n1", view.text.toString())
        assertEquals("Replaced 3 matches", Toast.shown)
        session.apply { regex = true; query = "(" }
        session.runSearch()
        assertEquals(0, session.results.count)
        assertNotNull(session.findError)
        session.convertNewlines(NewlineStyle.CRLF)
        assertEquals("1 two 1\r\n1", view.text.toString())
        assertEquals("CRLF", session.newlineForNew.name)
    }
}
