// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.fs.visibleText
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.ui.Fx
import dev.muntedcrocodile.filexplorer.ui.PromptGuard
import dev.muntedcrocodile.filexplorer.ui.ReadInFront
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.text.LineSeparator
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private fun NewlineStyle.sora() = when (this) { NewlineStyle.LF -> LineSeparator.LF; NewlineStyle.CRLF -> LineSeparator.CRLF; NewlineStyle.CR -> LineSeparator.CR }

private fun errorText(e: Throwable): String {
    val detail = (e as? FsException)?.userMessage ?: e.message ?: e.javaClass.simpleName
    val syncFailure = e.cause as? DestinationSyncException ?: return visibleText(detail)
    return visibleText("$detail. ${syncFailure.message}")
}

/** A changed draft stops the save before anything is written, so there is no interrupted save to look for. */
internal fun saveFailure(name: String, e: Throwable): String =
    if (e.cause is DraftStore.Changed) "Your edits to ${visibleName(name)} changed while saving. The original is unchanged. Save again to include them."
    else "Saving ${visibleName(name)} failed. ${errorText(e).trimEnd('.')}. Your edits remain here. Reopen to check for an interrupted save."

/** Draft deletion suspends too. Only the final check on Main may authorize closing. */
internal suspend fun finishSave(
    saved: Long,
    revision: () -> Long,
    clearDraft: suspend () -> Unit,
    keepDraft: suspend () -> Unit,
): Boolean {
    if (revision() == saved) clearDraft()
    if (revision() == saved) return true
    keepDraft()
    return false
}

/** Exclude overlapping draft actions and freeze all input before the first suspension. */
internal class DraftTransition(private val freeze: (Boolean) -> Unit) {
    var active = false
        private set

    suspend fun run(block: suspend () -> Unit) {
        if (active) return
        active = true
        freeze(true)
        try { block() } finally {
            active = false
            freeze(false)
        }
    }
}

/** Editing state for one open file. Everything here runs on the main thread; file work hops to IO. */
internal class EditSession(
    val context: Context, val view: CodeEditor, val location: Location, val editLimit: Long, tabId: String?, val onReplaced: (Opened) -> Unit,
) {
    val fs by lazy { sourceFs(location, tabId) }
    val drafts = DraftStore.of(context)
    private val journal = SaveJournal.of(context)
    private val budget = EditBudget()
    private val draftLock = Mutex()

    var syntax by mutableStateOf(Syntax.PLAIN)
    var encoding by mutableStateOf(TextEncoding.UTF8)
    var encodingKnown by mutableStateOf(true)
    var newlines by mutableStateOf(NewlineInfo(0, 0, 0))
    var newlineForNew by mutableStateOf(NewlineStyle.LF)
    var baseline: Baseline? = null
    var undecodable: ByteArray? = null
    private var writable = true
    var readOnly by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var dirty by mutableStateOf(false)
    var changes = 0L
    var drafted = 0L
    private var checking: Job? = null
    var busy by mutableStateOf<String?>(null)
    var line by mutableIntStateOf(1)
    var column by mutableIntStateOf(1)
    var lineCount by mutableIntStateOf(1)
    var canUndo by mutableStateOf(false)
    var canRedo by mutableStateOf(false)
    var textVersion by mutableIntStateOf(0)
    var wrap by mutableStateOf(EditorSettings.wordWrap(context))
    var nonAtomicAccepted = false
    var dialog by mutableStateOf<(@Composable () -> Unit)?>(null)

    // find & replace
    var findOpen by mutableStateOf(false)
    var showReplace by mutableStateOf(false)
    var query by mutableStateOf("")
    var replacement by mutableStateOf("")
    var regex by mutableStateOf(false)
    var matchCase by mutableStateOf(false)
    var wholeWord by mutableStateOf(false)
    var results by mutableStateOf(SearchResult.EMPTY)
    var current by mutableIntStateOf(-1)
    var findError by mutableStateOf<String?>(null)
    var advanceAfterSearch = false

    val searchQuery get() = SearchQuery(query, regex, matchCase, wholeWord)

    init {
        view.subscribeAlways(ContentChangeEvent::class.java) { e ->
            if (e.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) { changes++; dirty = true }
            if (syntax != Syntax.PLAIN && view.text.length > budget.highlightLimit) highlight(Syntax.PLAIN)
            canUndo = view.canUndo(); canRedo = view.canRedo(); lineCount = view.lineCount
            textVersion++
        }
        view.subscribeAlways(SelectionChangeEvent::class.java) { _ ->
            line = view.cursor.leftLine + 1; column = view.cursor.leftColumn + 1
        }
        view.isWordwrap = wrap
    }

    private fun highlight(with: Syntax) {
        syntax = with
        view.setEditorLanguage(SyntaxLanguage(with))
    }

    // ---- dialogs ----

    private suspend fun <T> ask(question: @Composable (CompletableDeferred<T>) -> Unit): T {
        val answer = CompletableDeferred<T>()
        dialog = { question(answer) }
        return try { answer.await() } finally { dialog = null }
    }

    // One question can follow another at once, with its buttons in the same place.
    suspend fun choose(title: String, text: String, choices: List<String>, destructive: Set<Int> = emptySet()): Int = ask { answer ->
        ChoiceDialog(answer, title, text, choices, onChoice = { answer.complete(it) }, onDismiss = { answer.complete(-1) }, destructive = destructive)
    }

    suspend fun tell(title: String, text: String) { choose(title, text, listOf("OK")) }

    suspend fun pickEncoding(title: String, note: String?): TextEncoding? = ask { answer ->
        EncodingPicker(title, note, if (encodingKnown) encoding else null, onPick = { answer.complete(it) }, onDismiss = { answer.complete(null) })
    }

    private val claim = DraftClaim(drafts, location) {
        notice = "Earlier unsaved changes to this file were kept. Find them under Recovery drafts."
    }

    private val draftTransition = DraftTransition { frozen ->
        busy = if (frozen) "Updating draft…" else null
        view.isEditable = !frozen && readOnly == null
    }

    // ---- loading ----

    /** [about] replaces what the notice would say about recovered text. */
    private suspend fun show(o: Opened, about: String = "These are recovered unsaved changes.") {
        val draft = (o as? Opened.Text)?.draft
        val text: String
        when (o) {
            is Opened.Text -> {
                text = o.text
                encoding = o.encoding; undecodable = null; baseline = o.baseline
                newlines = o.newlines
                newlineForNew = draft?.newline ?: o.newlines.dominant ?: NewlineStyle.LF
                view.lineSeparator = newlineForNew.sora()
            }
            is Opened.UnknownEncoding -> {
                text = TextCodec.decodeForDisplay(o.bytes)
                undecodable = o.bytes; baseline = o.baseline
            }
            else -> return onReplaced(o)
        }
        encodingKnown = o is Opened.Text
        highlight(if (!encodingKnown || text.length > budget.highlightLimit) Syntax.PLAIN else Syntax.detect(location.name, text.take(256).substringBefore('\n')))
        // The line structure is built off the main thread, then swapped in.
        val content = withContext(Dispatchers.Default) {
            BoundedContent(text, budget) { notice = "Edit exceeds the safe document or line size limit." }
        }
        view.setText(content, true, null)
        canUndo = false; canRedo = false; lineCount = view.lineCount
        results = SearchResult.EMPTY; current = -1
        readOnly = when {
            o is Opened.UnknownEncoding -> "${o.problem}. Choose the file's encoding to edit it."
            writable -> null
            else -> "This file is read-only for FileXplorer."
        }
        notice = when {
            draft != null -> about
            encodingKnown && newlines.mixed -> "This file mixes line endings (${newlines.label}). They are kept exactly as they are; new lines use ${newlineForNew.label}."
            else -> null
        }
        // Recovered text counts as undrafted, so this editor soon holds a draft of its own.
        dirty = draft != null
        changes = if (dirty) 1 else 0
        drafted = 0
        view.isEditable = readOnly == null
    }

    suspend fun start(initial: Opened) {
        val recovered = (initial as? Opened.Text)?.draft
        if (recovered != null) claim.adopt(recovered)
        else writable = withContext(Dispatchers.IO) { runCatching { fs.capabilities(location).write }.getOrDefault(true) }
        show(initial)
        if (recovered == null) draftTransition.run { offerDraft() }
    }

    private suspend fun offerDraft() {
        val draft = withContext(Dispatchers.IO) { journal.unsavedDraft(location) } ?: return
        if (!writable) return
        val changedSince = draft.baseline == null || baseline?.let { !Documents.sameVersion(draft.baseline, it) } == true
        val text = "Changes to ${visibleName(location.name)} from ${formatTime(draft.savedAt)} were not saved before the editor closed." +
            if (changedSince) "\n\nThe file has changed since then. If you restore and save, you'll be asked before it is overwritten." else ""
        when (choose("Restore unsaved changes?", text, listOf("Discard", "Not now", "Restore"), destructive = setOf(0))) {
            0 -> { claim.adopt(draft); deleteDraft() }
            2 -> {
                val opened = withContext(Dispatchers.IO) { drafts.open(draft) }
                    ?: return tell("Can't restore", "The unsaved changes are damaged and can't be restored. The file is unchanged.")
                claim.adopt(draft)
                show(opened, "Restored unsaved changes from ${formatTime(draft.savedAt)}.")
            }
            // Otherwise the draft stays unclaimed, and the first write here sets it aside.
        }
    }

    // ---- drafts ----

    suspend fun writeDraft() {
        if (draftTransition.active || !dirty || readOnly != null || changes == drafted) return
        draftLock.withLock {
            if (draftTransition.active || !dirty || changes == drafted) return
            try {
                keepDraft(changes, view.text.toString(), encoding)
            } catch (e: Exception) {
                notice = "Couldn't keep a recovery copy of your changes: ${errorText(e)}"
            }
        }
    }

    /** Call it under [draftLock]. */
    private suspend fun keepDraft(revision: Long, text: String, enc: TextEncoding): Draft {
        val base = baseline
        val newline = newlineForNew
        return withContext(Dispatchers.IO) { claim.write(base, enc, newline, text) }.also { drafted = revision }
    }

    private suspend fun deleteDraft() = draftLock.withLock { withContext(Dispatchers.IO) { runCatching { claim.discard() } } }

    // ---- saving ----

    /** What one save writes, however the text changes meanwhile. */
    private class Snapshot(val revision: Long, val text: String, val encoding: TextEncoding, val bytes: ByteArray, val draft: Draft)

    /** Returns true when the file now holds the editor's text. */
    suspend fun save(): Boolean {
        if (busy != null || dialog != null) return false
        busy = "Preparing to save…"
        val job = coroutineContext.job
        return try { snapshot()?.let { publish(it) } == true } finally { if (job.isActive) busy = null }
    }

    private fun unrepresentable(r: EncodeResult.Unrepresentable, enc: TextEncoding) =
        "Line ${r.line}, column ${r.column} contains ${r.display}, which ${enc.label} can't represent."

    /** Null after telling the user why this text can't be saved. */
    private suspend fun snapshot(): Snapshot? {
        readOnly?.let { tell("Can't save", it); return null }
        val revision = changes
        val text = view.text.toString()
        val enc = encoding
        val bytes = when (val r = withContext(Dispatchers.Default) { TextCodec.encode(text, enc) }) {
            is EncodeResult.Ok -> r.bytes
            is EncodeResult.Unrepresentable -> {
                tell("Can't save as ${enc.label}", "${unrepresentable(r, enc)} Nothing was written. Remove the character or choose another encoding from the status bar.")
                return null
            }
        }
        val draft = try {
            draftLock.withLock {
                if (changes != revision) {
                    notice = "Newer edits are still unsaved. Save again to include them."
                    return null
                }
                keepDraft(revision, text, enc)
            }
        } catch (e: Exception) {
            tell("Can't save", "Could not persist a recovery draft. The original is unchanged. ${errorText(e)}")
            return null
        }
        return Snapshot(revision, text, enc, bytes, draft)
    }

    /** Reads what the save depends on. Until it is done, Back can abandon it. */
    private suspend fun <T> check(read: (checkActive: () -> Unit) -> T): T {
        val job = coroutineContext.job
        checking = job
        return try { withContext(Dispatchers.IO) { read { job.ensureActive() } } } finally { if (checking === job) checking = null }
    }

    private suspend fun publish(s: Snapshot): Boolean {
        val name = visibleName(location.name)
        busy = "Checking for changes made elsewhere… Back cancels the check."
        try {
            // An unresolved save still protects its backup. Allow recovery into a
            // separate file without starting another replacement at that location.
            if (withContext(Dispatchers.IO) { journal.pending(location) }) return saveAs(s)
            val options = check { fs.parent(location)?.let { fs.capabilities(it) } }
            if (options?.recoverableReplace != true || !options.publishNoReplace ||
                baseline?.entry?.type?.let { it != EntryType.FILE } == true) return saveAs(s)
            var conflict = false
            while (true) {
                val loaded = baseline
                val observed = try {
                    check { Documents.observe(fs, location, loaded?.size?.takeIf { it >= 0 }, minOf(editLimit, budget.maxChars.toLong()), it) }
                } catch (e: Documents.BeyondCheckLimit) {
                    coroutineContext.ensureActive()
                    // Never read an unbounded file to prove a conflict. Offer the conflict
                    // choices that need no check: reload it, or keep the edits in a new file.
                    when (choose("File changed elsewhere",
                        "$name changed since it was opened and is too large to check before replacing it. " +
                            "Reload it and lose your edits, or save your edits as a new file?",
                        listOf("Cancel", "Reload", "Save as…"), destructive = setOf(1))) {
                        2 -> return saveAs(s, "$name changed elsewhere, so it stays unchanged. Save your edits as a new file in")
                        1 -> reload()
                    }
                    return false
                } catch (e: FsException) {
                    coroutineContext.ensureActive()
                    if (e.error == FsError.UNSUPPORTED) return saveAs(s)
                    if (e.error != FsError.EXISTS && e.error != FsError.NOT_FOUND) throw e
                    if (choose("File changed elsewhere", "The file changed while checking it.", listOf("Cancel", "Check again")) != 1) return false
                    conflict = true
                    continue
                }
                val approved = when {
                    observed == null -> {
                        if (choose("File no longer exists", "$name was deleted or moved. Create a new file at ${visibleName(location.display)}?",
                                listOf("Cancel", "Save")) != 1) return false
                        null
                    }
                    !conflict && loaded != null && Documents.sameVersion(loaded, observed) -> if (loaded.entry != null) loaded else observed
                    else -> {
                        val choice = choose("File changed elsewhere", "$name changed since it was opened. Overwrite this version, or reload it and lose your edits?",
                            listOf("Cancel", "Reload", "Overwrite"), destructive = setOf(1, 2))
                        if (choice == 1) reload()
                        if (choice != 2) return false
                        observed
                    }
                }
                if (approved != null && !nonAtomicAccepted) {
                    if (choose("Save $name?", "The original will move to a backup before the new file takes its place. A concurrent change may escape the final check. An interruption can leave both files for recovery.",
                            listOf("Cancel", "Save")) != 1) return false
                    nonAtomicAccepted = true
                }
                busy = "Saving…"
                try {
                    baseline = withContext(Dispatchers.IO) { Documents.save(fs, location, s.bytes, approved, journal, s.draft) }
                } catch (e: FsException) {
                    if (e.error != FsError.EXISTS && e.error != FsError.NOT_FOUND && e.error != FsError.UNSUPPORTED) throw e
                    notice = withContext(Dispatchers.IO) { journal.reconcile(fs, location) } ?: e.userMessage
                    if (e.error == FsError.UNSUPPORTED) return saveAs(s)
                    conflict = true
                    continue
                }
                newlines = withContext(Dispatchers.Default) { TextCodec.newlines(s.text) }
                return markSaved(s.revision).also { toast(context, if (it) "Saved $name" else "Newer changes are still unsaved") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            writeDraft()
            tell("Couldn't save", saveFailure(location.name, e))
            return false
        }
    }

    private suspend fun markSaved(snapshot: Long): Boolean {
        // Folder tabs show the size and time of the saved file.
        Workspace.refreshShowing(null)
        val current = finishSave(snapshot, { changes }, {
            dirty = false
            drafted = changes
        }, {
            drafted = -1
            writeDraft()
        })
        if (notice?.startsWith("Restored") == true || notice?.startsWith("These are recovered") == true) notice = null
        return current
    }

    private suspend fun saveAs(
        s: Snapshot, reason: String = "Safe replacement is unavailable. The original stays unchanged. Save a new file in",
    ): Boolean {
        val parent = withContext(Dispatchers.IO) { copyDirectory(location) }
        val guard = PromptGuard<Any>()
        val name = ask<String?> { answer ->
            NumberDialog("Save as…", "New file name", "$reason ${visibleName(parent.display)}.",
                onValue = { name ->
                    try { validateName(name); answer.complete(name); null }
                    catch (e: FsException) { e.userMessage }
                }, onDismiss = { guard.answer(answer) { answer.complete(null) } }, confirmText = "Save",
                inWindow = { ReadInFront(guard, answer) })
        } ?: return false
        val (target, saved) = withContext(Dispatchers.IO) {
            Documents.saveCopy(FileSystems.of(parent), parent, name, s.bytes, drafts, s.draft)
        }
        val current = markSaved(s.revision)
        if (current) {
            onReplaced(Opened.Text(target, s.text, s.encoding, TextCodec.newlines(s.text), saved))
            toast(context, "Saved ${visibleName(target.display)}")
        } else tell("Copy saved", "Saved ${visibleName(target.display)}. Newer changes are still open here.")
        return current
    }

    private suspend fun replaceFromFile(action: String, load: suspend () -> Opened) {
        busy = action
        view.isEditable = false
        try {
            val opened = load()
            deleteDraft()
            show(opened)
        } catch (e: Exception) {
            tell("Couldn't open file", errorText(e))
        } finally {
            view.isEditable = readOnly == null
            busy = null
        }
    }

    suspend fun reload() = replaceFromFile("Reloading…") {
        withContext(Dispatchers.IO) { Documents.open(fs, location, editLimit) }
    }

    suspend fun confirmDiscard(action: String): Boolean =
        !dirty || choose("Discard changes?", "$action discards your unsaved changes.", listOf("Cancel", "Discard"), destructive = setOf(1)) == 1

    suspend fun requestClose(onClose: () -> Unit) {
        // The read-only conflict probe can be abandoned even if the transport
        // is still blocked. A cancelled probe cannot proceed to publication.
        checking?.let {
            checking = null
            it.cancel()
            busy = null
            return
        }
        if (busy != null || dialog != null) return
        if (!dirty) { onClose(); return }
        when (choose("Save changes?", "Your changes to ${visibleName(location.name)} haven't been saved.", listOf("Cancel", "Discard", "Save"), destructive = setOf(1))) {
            2 -> if (save()) onClose()
            1 -> draftTransition.run {
                val revision = changes
                deleteDraft()
                if (changes == revision) {
                    dirty = false
                    onClose()
                } else drafted = -1
            }
        }
    }

    // ---- encoding & line endings ----

    suspend fun reopenWithEncoding() {
        if (busy != null) return
        val note = if (encodingKnown) "Reads the file's bytes again using the encoding you pick." else readOnly
        val enc = pickEncoding("Reopen with encoding", note) ?: return
        if (!confirmDiscard("Reopening")) return
        val bytes = undecodable
        val base = baseline
        replaceFromFile("Reopening…") {
            if (bytes != null && base != null) withContext(Dispatchers.Default) { Documents.reinterpret(location, bytes, base, enc) }
            else withContext(Dispatchers.IO) { Documents.reopen(fs, location, editLimit, enc) }
        }
    }

    suspend fun saveWithEncoding() {
        if (busy != null || readOnly != null) return
        val enc = pickEncoding("Save with encoding", "The text stays the same; the next save writes it as the encoding you pick.") ?: return
        if (enc == encoding) return
        val text = view.text.toString()
        busy = "Checking encoding…"
        val r = try { withContext(Dispatchers.Default) { TextCodec.encode(text, enc) } } finally { busy = null }
        if (r is EncodeResult.Unrepresentable) return tell("Can't use ${enc.label}", "${unrepresentable(r, enc)} The encoding was not changed.")
        encoding = enc
        changes++; dirty = true
        toast(context, "Will save as ${enc.label}")
    }

    fun convertNewlines(style: NewlineStyle) {
        if (busy != null || readOnly != null) return
        val text = view.text.toString()
        val converted = TextCodec.convertNewlines(text, style)
        if (!budget.permits(converted)) {
            notice = "Conversion exceeds the editor memory limit."
            return
        }
        newlineForNew = style
        view.lineSeparator = style.sora()
        if (converted != text) replaceWhole(converted)
        newlines = TextCodec.newlines(converted)
        if (notice?.startsWith("This file mixes") == true) notice = null
    }

    /** Replaces the whole content as one undoable edit. */
    private fun replaceWhole(text: String) = (view.text as BoundedContent).replaceDocument(text)

    // ---- find & replace ----

    /** Null after showing why the pattern can't be used or took too long. */
    private suspend fun <T : Any> search(work: (checkActive: () -> Unit) -> T): T? = try {
        withContext(Dispatchers.Default) {
            val job = coroutineContext.job
            work { job.ensureActive() }
        }
    } catch (e: SearchPatternException) {
        findError = e.message; null
    } catch (e: SearchTimeoutException) {
        findError = e.message; null
    }

    suspend fun runSearch() {
        if (!findOpen || query.isEmpty()) { results = SearchResult.EMPTY; current = -1; findError = null; return }
        val text = view.text.toString()
        val q = searchQuery
        val r = search { TextSearch.findAll(text, q) }
        results = r ?: SearchResult.EMPTY
        if (r == null) return
        current = -1
        findError = if (r.truncated) "Showing the first ${TextSearch.MAX_MATCHES} matches" else null
        if (advanceAfterSearch) { advanceAfterSearch = false; goTo(forward = true) }
    }

    private fun selectionIs(i: Int) =
        i in 0 until results.count && view.cursor.left == results.start(i) && view.cursor.right == results.end(i)

    fun goTo(forward: Boolean) {
        val r = results
        if (r.count == 0) return
        val from = if (selectionIs(current)) r.start(current) + (if (forward) 1 else 0) else view.cursor.left
        val after = r.indexAtOrAfter(from) // 0 also if there is none
        select(if (forward) after else if (after == 0) r.count - 1 else after - 1)
    }

    private fun select(i: Int) {
        val ix = view.text.indexer
        val s = ix.getCharPosition(results.start(i))
        val e = ix.getCharPosition(results.end(i))
        view.setSelectionRegion(s.line, s.column, e.line, e.column)
        view.ensureSelectionVisible()
        current = i
    }

    suspend fun replaceCurrent() {
        if (busy != null || readOnly != null) return
        if (!selectionIs(current)) return goTo(forward = true)
        val revision = changes
        val start = results.start(current)
        val end = results.end(current)
        val text = view.text.toString()
        val q = searchQuery
        val repl = replacement
        // Not the same as a failed search: the pattern no longer matches here.
        var gone = false
        val out = search { TextSearch.replacementAt(text, q, start, end, repl, it) ?: "".also { gone = true } } ?: return
        if (revision != changes) return
        if (gone) return runSearch()
        val ix = view.text.indexer
        val s = ix.getCharPosition(start)
        val e = ix.getCharPosition(end)
        view.text.replace(s.line, s.column, e.line, e.column, out)
        if (revision == changes) return
        val after = view.text.indexer.getCharPosition(start + out.length)
        view.setSelection(after.line, after.column)
        advanceAfterSearch = true
    }

    suspend fun replaceAll() {
        if (busy != null || readOnly != null || query.isEmpty()) return
        val text = view.text.toString()
        val q = searchQuery
        val repl = replacement
        val revision = changes
        busy = "Replacing…"
        try {
            val r = search { TextSearch.replaceAll(text, q, repl, checkActive = it) } ?: return
            when {
                revision != changes -> findError = "The text changed. Try replacing again."
                !budget.permits(r.text) -> findError = "Replacement exceeds the safe document or line size limit"
                else -> {
                    if (r.count > 0) replaceWhole(r.text)
                    toast(context, if (r.count == 1) "Replaced 1 match" else "Replaced ${r.count} matches")
                }
            }
        } finally { busy = null }
    }
}

/** The caller composes it anew for each [initial], so the session and its view end together. */
@Composable
internal fun TextEditor(initial: Opened, editLimit: Long, onClose: () -> Unit, onReplaced: (Opened) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tabId = LocalArchiveTab.current
    val session = remember { EditSession(context, createCodeEditor(context), initial.location, editLimit, tabId, onReplaced) }
    var menu by remember { mutableStateOf(false) }
    var goToLine by remember { mutableStateOf(false) }
    var encodingMenu by remember { mutableStateOf(false) }
    var newlineMenu by remember { mutableStateOf(false) }

    BackHandler { scope.launch { session.requestClose(onClose) } }

    val view = session.view
    LaunchedEffect(session) { session.start(initial) }
    LaunchedEffect(session) {
        while (true) { delay(5_000); session.writeDraft() }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) scope.launch { session.writeDraft() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(session.findOpen, session.query, session.regex, session.matchCase, session.wholeWord, session.textVersion) {
        if (session.findOpen) { delay(250); session.runSearch() }
    }

    Column(Modifier.fillMaxSize().background(Fx.bg).imePadding()) {
        val subtitle = (if (session.dirty) "Unsaved · " else "") + session.location.display
        EditorTopBar(session.location.name, subtitle, onBack = { scope.launch { session.requestClose(onClose) } }) {
            val editable = session.readOnly == null && session.busy == null
            Tool(Icons.AutoMirrored.Filled.Undo, "Undo", enabled = editable && session.canUndo) { view.undo() }
            Tool(Icons.AutoMirrored.Filled.Redo, "Redo", enabled = editable && session.canRedo) { view.redo() }
            Tool(Icons.Filled.Search, "Find", if (session.findOpen) Fx.focus else Fx.fg) { session.findOpen = !session.findOpen }
            Tool(Icons.Filled.Save, "Save", Fx.focus, enabled = editable && session.dirty) { scope.launch { session.save() } }
            Box {
                Tool(Icons.Filled.MoreVert, "More") { menu = true }
                DropdownMenu(menu, { menu = false }, containerColor = Fx.panel) {
                    DropdownMenuItem(text = { Text("Go to line…") }, onClick = { menu = false; goToLine = true })
                    DropdownMenuItem(text = { Text("Find and replace") }, enabled = editable, onClick = { menu = false; session.findOpen = true; session.showReplace = true })
                    DropdownMenuItem(
                        text = { Text("Wrap long lines") },
                        trailingIcon = { Checkbox(session.wrap, null, colors = CheckboxDefaults.colors(checkedColor = Fx.accent)) },
                        onClick = {
                            menu = false
                            session.wrap = !session.wrap
                            view.isWordwrap = session.wrap
                            EditorSettings.setWordWrap(context, session.wrap)
                        },
                    )
                    DropdownMenuItem(text = { Text("Reopen with encoding…") }, onClick = { menu = false; scope.launch { session.reopenWithEncoding() } })
                    DropdownMenuItem(text = { Text("Save with encoding…") }, enabled = editable, onClick = { menu = false; scope.launch { session.saveWithEncoding() } })
                    DropdownMenuItem(text = { Text("Reload from file") }, onClick = {
                        menu = false
                        scope.launch { if (session.busy == null && session.confirmDiscard("Reloading")) session.reload() }
                    })
                }
            }
        }
        session.busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth(), color = Fx.accent, trackColor = Fx.panel2) }
        session.readOnly?.let { reason ->
            if (session.encodingKnown) Banner(reason)
            else Banner(reason, action = "Choose encoding") { scope.launch { session.reopenWithEncoding() } }
        }
        session.notice?.let { Banner(it, Fx.muted, action = "Dismiss") { session.notice = null } }
        if (session.findOpen) FindBar(session, onClose = { session.findOpen = false; session.showReplace = false }, launch = { block -> scope.launch { block() } })

        AndroidView(
            factory = { view },
            onRelease = { it.release() },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )

        HorizontalDivider(color = Fx.border)
        Row(
            Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val small = MaterialTheme.typography.labelMedium
            Text("Ln ${session.line}, Col ${session.column} · ${session.lineCount} lines · ${session.syntax.name}", style = small, color = Fx.muted, modifier = Modifier.weight(1f), maxLines = 1)
            Box {
                Text(
                    if (session.encodingKnown) session.encoding.label else "Unknown encoding",
                    style = small, color = if (session.encodingKnown) Fx.fg else Fx.warn,
                    modifier = Modifier.clickable { encodingMenu = true }.padding(horizontal = 6.dp, vertical = 6.dp),
                )
                DropdownMenu(encodingMenu, { encodingMenu = false }, containerColor = Fx.panel) {
                    DropdownMenuItem(text = { Text("Reopen with encoding…") }, onClick = { encodingMenu = false; scope.launch { session.reopenWithEncoding() } })
                    DropdownMenuItem(text = { Text("Save with encoding…") }, enabled = session.readOnly == null, onClick = { encodingMenu = false; scope.launch { session.saveWithEncoding() } })
                }
            }
            Box {
                val nl = session.newlines
                Text(
                    if (nl.mixed) nl.label else session.newlineForNew.label,
                    style = small, color = if (nl.mixed) Fx.warn else Fx.fg,
                    modifier = Modifier.clickable { newlineMenu = true }.padding(horizontal = 6.dp, vertical = 6.dp),
                )
                DropdownMenu(newlineMenu, { newlineMenu = false }, containerColor = Fx.panel) {
                    NewlineStyle.entries.forEach { style ->
                        DropdownMenuItem(
                            text = { Text("Convert all line endings to ${style.label}") },
                            enabled = session.readOnly == null,
                            onClick = { newlineMenu = false; session.convertNewlines(style) },
                        )
                    }
                }
            }
        }
    }

    if (goToLine) {
        NumberDialog("Go to line", "Line number", "1 – ${session.lineCount}", onValue = { input ->
            val n = input.toIntOrNull()
            when {
                n == null -> "Enter a line number"
                n < 1 || n > view.lineCount -> "This file has ${view.lineCount} lines"
                else -> {
                    goToLine = false
                    view.setSelection(n - 1, 0)
                    view.ensureSelectionVisible()
                    null
                }
            }
        }, onDismiss = { goToLine = false })
    }
    session.dialog?.invoke()
}

@Composable
private fun Tool(icon: ImageVector, label: String, tint: Color = Fx.fg, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick, enabled = enabled) { Icon(icon, contentDescription = label, tint = if (enabled) tint else Fx.border) }

@Composable
private fun FindBar(session: EditSession, onClose: () -> Unit, launch: (suspend () -> Unit) -> Unit) {
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = Fx.focus, unfocusedBorderColor = Fx.border, cursorColor = Fx.focus,
        focusedTextColor = Fx.fg, unfocusedTextColor = Fx.fg,
    )
    val textStyle = TextStyle(fontFamily = Fx.mono, fontSize = 13.sp, color = Fx.fg)
    Column(Modifier.fillMaxWidth().background(Fx.panel).padding(horizontal = 6.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                session.query, { session.query = it }, singleLine = true, textStyle = textStyle, colors = fieldColors,
                placeholder = { Text("Find", style = textStyle.copy(color = Fx.muted)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { session.goTo(forward = true) }),
                modifier = Modifier.weight(1f),
            )
            val r = session.results
            Text(
                when {
                    session.query.isEmpty() -> ""
                    r.count == 0 -> "0"
                    session.current >= 0 -> "${session.current + 1}/${r.count}${if (r.truncated) "+" else ""}"
                    else -> "${r.count}${if (r.truncated) "+" else ""}"
                },
                style = MaterialTheme.typography.labelMedium, color = Fx.muted, modifier = Modifier.padding(horizontal = 4.dp),
            )
            Tool(Icons.Filled.KeyboardArrowUp, "Previous match") { session.goTo(forward = false) }
            Tool(Icons.Filled.KeyboardArrowDown, "Next match") { session.goTo(forward = true) }
            Tool(Icons.Filled.Close, "Close find", onClick = onClose)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Toggle("Aa", "Match case", session.matchCase) { session.matchCase = it }
            Toggle("Word", "Whole words. Only A to Z, 0 to 9 and _ count as part of a word", session.wholeWord) { session.wholeWord = it }
            Toggle(".*", "Regular expression", session.regex) { session.regex = it }
            Box(Modifier.weight(1f))
            if (session.readOnly == null) {
                TextButton(onClick = { session.showReplace = !session.showReplace }) {
                    Text(if (session.showReplace) "Hide replace" else "Replace…", color = Fx.focus, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        session.findError?.let { Text(it, color = Fx.warn, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp)) }
        if (session.showReplace && session.readOnly == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    session.replacement, { session.replacement = it }, singleLine = true, textStyle = textStyle, colors = fieldColors,
                    placeholder = { Text(if (session.regex) "Replace (\$1, \\n allowed)" else "Replace", style = textStyle.copy(color = Fx.muted)) },
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { launch { session.replaceCurrent() } }, enabled = session.results.count > 0) { Text("Replace", color = Fx.focus) }
                TextButton(onClick = { launch { session.replaceAll() } }, enabled = session.results.count > 0) { Text("All", color = Fx.focus) }
            }
        }
    }
}

@Composable
private fun Toggle(label: String, description: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = if (on) Fx.accentFg else Fx.fg,
        modifier = Modifier
            .padding(end = 4.dp)
            .background(if (on) Fx.focus else Color.Transparent)
            .clickable(onClickLabel = description) { onChange(!on) }
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}
