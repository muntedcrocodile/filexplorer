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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.muntedcrocodile.filexplorer.fs.Capabilities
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
private class EditSession(
    val context: Context, val location: Location, val editLimit: Long, val tabId: String?, val onReplaced: (Opened) -> Unit,
) {
    val fs by lazy { sourceFs(location, tabId) }
    val drafts = DraftStore.of(context)
    private val journal = SaveJournal.of(context)
    private val budget = EditBudget()
    private val draftLock = Mutex()

    var view by mutableStateOf<CodeEditor?>(null)
    var syntax by mutableStateOf(Syntax.PLAIN)
    var encoding by mutableStateOf(TextEncoding.UTF8)
    var encodingKnown by mutableStateOf(true)
    var newlines by mutableStateOf(NewlineInfo(0, 0, 0))
    var newlineForNew by mutableStateOf(NewlineStyle.LF)
    var baseline: Baseline? = null
    var undecodable: ByteArray? = null
    var caps: Capabilities? = null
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

    fun attach(v: CodeEditor) {
        v.subscribeAlways(ContentChangeEvent::class.java) { e ->
            if (e.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) { changes++; dirty = true }
            if (syntax != Syntax.PLAIN && v.text.length > budget.highlightLimit) {
                syntax = Syntax.PLAIN
                v.setEditorLanguage(SyntaxLanguage(syntax))
            }
            canUndo = v.canUndo(); canRedo = v.canRedo(); lineCount = v.lineCount
            textVersion++
        }
        v.subscribeAlways(SelectionChangeEvent::class.java) { _ ->
            line = v.cursor.leftLine + 1; column = v.cursor.leftColumn + 1
        }
        v.isWordwrap = wrap
        view = v
    }

    // ---- dialogs ----

    suspend fun choose(title: String, text: String, choices: List<String>, destructive: Set<Int> = emptySet()): Int {
        val answer = CompletableDeferred<Int>()
        // One question can follow another at once, with its buttons in the same place.
        dialog = {
            ChoiceDialog(answer, title, text, choices, onChoice = { answer.complete(it) }, onDismiss = { answer.complete(-1) }, destructive = destructive)
        }
        return try { answer.await() } finally { dialog = null }
    }

    suspend fun tell(title: String, text: String) { choose(title, text, listOf("OK")) }

    suspend fun pickEncoding(title: String, note: String?): TextEncoding? {
        val answer = CompletableDeferred<TextEncoding?>()
        dialog = { EncodingPicker(title, note, if (encodingKnown) encoding else null, onPick = { answer.complete(it) }, onDismiss = { answer.complete(null) }) }
        return try { answer.await() } finally { dialog = null }
    }

    private val claim = DraftClaim(drafts, location) {
        notice = "Earlier unsaved changes to this file were kept. Find them under Recovery drafts."
    }

    private val draftTransition = DraftTransition { frozen ->
        busy = if (frozen) "Updating draft…" else null
        view?.isEditable = !frozen && readOnly == null
    }

    // ---- loading ----

    private fun writeBlocker(): String? = caps?.let { if (!it.write) "This file is read-only for FileXplorer." else null }

    /** Builds the editor's line structure off the main thread, then swaps it in. */
    private suspend fun setWholeText(v: CodeEditor, text: String) {
        val content = withContext(Dispatchers.Default) {
            BoundedContent(text, budget) { notice = "Edit exceeds the safe document or line size limit." }
        }
        v.setText(content, true, null)
        canUndo = false; canRedo = false; lineCount = v.lineCount
        results = SearchResult.EMPTY; current = -1
    }

    suspend fun show(o: Opened) {
        val v = view ?: return
        when (o) {
            is Opened.Text -> {
                syntax = if (o.text.length > budget.highlightLimit) Syntax.PLAIN else Syntax.detect(location.name, o.text.take(256).substringBefore('\n'))
                v.setEditorLanguage(SyntaxLanguage(syntax))
                encoding = o.encoding; encodingKnown = true; undecodable = null; baseline = o.baseline
                newlines = o.newlines
                newlineForNew = o.draftNewline ?: o.newlines.dominant ?: NewlineStyle.LF
                v.lineSeparator = newlineForNew.sora()
                setWholeText(v, o.text)
                readOnly = writeBlocker()
                notice = when {
                    o.recovered -> "These are recovered unsaved changes."
                    o.newlines.mixed -> "This file mixes line endings (${o.newlines.label}). They are kept exactly as they are; new lines use ${newlineForNew.label}."
                    else -> null
                }
                // Recovered text counts as undrafted, so this editor soon holds a draft of its own.
                changes = if (o.recovered) 1 else 0
                drafted = 0
                dirty = o.recovered
            }
            is Opened.UnknownEncoding -> {
                syntax = Syntax.PLAIN
                v.setEditorLanguage(SyntaxLanguage(syntax))
                undecodable = o.bytes; baseline = o.baseline; encodingKnown = false
                setWholeText(v, TextCodec.decodeForDisplay(o.bytes, TextEncoding.UTF8))
                readOnly = "${o.problem}. Choose the file's encoding to edit it."
                notice = null
                changes = 0; drafted = 0; dirty = false
            }
            else -> { onReplaced(o); return }
        }
        v.isEditable = readOnly == null
    }

    suspend fun start(initial: Opened) {
        if (initial is Opened.Text && initial.recovered) {
            claim.adopt(withContext(Dispatchers.IO) { drafts.source(initial) })
            show(initial)
            return
        }
        caps = withContext(Dispatchers.IO) { runCatching { fs.capabilities(location) }.getOrNull() }
        show(initial)
        draftTransition.run { offerDraft() }
    }

    private suspend fun offerDraft() {
        val draft = withContext(Dispatchers.IO) { journal.unsavedDraft(location) } ?: return
        if (writeBlocker() != null) return
        val changedSince = draft.baseline == null || baseline?.let { !Documents.sameVersion(draft.baseline, it) } == true
        val text = "Changes to ${visibleName(location.name)} from ${formatTime(draft.savedAt)} were not saved before the editor closed." +
            if (changedSince) "\n\nThe file has changed since then. If you restore and save, you'll be asked before it is overwritten." else ""
        when (choose("Restore unsaved changes?", text, listOf("Discard", "Not now", "Restore"), destructive = setOf(0))) {
            0 -> { claim.adopt(draft); deleteDraft() }
            2 -> restore(draft)
            // Otherwise the draft stays unclaimed, and the first write here sets it aside.
        }
    }

    private suspend fun restore(draft: Draft) {
        val v = view ?: return
        val text = withContext(Dispatchers.IO) { drafts.text(draft) }
            ?: return tell("Can't restore", "The unsaved changes are damaged and can't be restored. The file is unchanged.")
        claim.adopt(draft)
        encoding = draft.encoding; encodingKnown = true; undecodable = null
        newlines = TextCodec.newlines(text)
        newlineForNew = draft.newline
        v.lineSeparator = newlineForNew.sora()
        syntax = if (text.length > budget.highlightLimit) Syntax.PLAIN else Syntax.detect(location.name, text.take(256).substringBefore('\n'))
        v.setEditorLanguage(SyntaxLanguage(syntax))
        setWholeText(v, text)
        baseline = draft.baseline
        readOnly = writeBlocker()
        notice = "Restored unsaved changes from ${formatTime(draft.savedAt)}."
        changes++; dirty = true
    }

    // ---- drafts ----

    suspend fun writeDraft() {
        val v = view ?: return
        if (draftTransition.active || !dirty || readOnly != null || changes == drafted) return
        draftLock.withLock {
            if (draftTransition.active || !dirty || changes == drafted) return
            val count = changes
            val text = v.text.toString()
            val enc = encoding
            val nl = newlineForNew
            val base = baseline
            try {
                withContext(Dispatchers.IO) { claim.write(base, enc, nl, text) }
                drafted = count
            } catch (e: Exception) {
                notice = "Couldn't keep a recovery copy of your changes: ${errorText(e)}"
            }
        }
    }

    private suspend fun deleteDraft() = draftLock.withLock { withContext(Dispatchers.IO) { runCatching { claim.discard() } } }

    // ---- saving ----

    /** Returns true when the file now holds the editor's text. */
    suspend fun save(): Boolean {
        val v = view ?: return false
        if (busy != null || dialog != null) return false
        busy = "Preparing to save…"
        val job = coroutineContext.job
        return try { saveSnapshot(v) } finally {
            if (checking === job) checking = null
            if (job.isActive) busy = null
        }
    }

    private suspend fun saveSnapshot(v: CodeEditor): Boolean {
        readOnly?.let { tell("Can't save", it); return false }
        val snapshot = changes
        val text = v.text.toString()
        val enc = encoding
        val bytes = when (val r = withContext(Dispatchers.Default) { TextCodec.encode(text, enc) }) {
            is EncodeResult.Ok -> r.bytes
            is EncodeResult.Unrepresentable -> {
                tell("Can't save as ${enc.label}", "Line ${r.line}, column ${r.column} contains ${r.display}, which ${enc.label} can't represent. " +
                    "Nothing was written. Remove the character or choose another encoding from the status bar.")
                return false
            }
        }
        val recovery = try {
            draftLock.withLock {
                if (changes != snapshot) {
                    notice = "Newer edits are still unsaved. Save again to include them."
                    return false
                }
                val base = baseline
                val newline = newlineForNew
                withContext(Dispatchers.IO) {
                    claim.write(base, enc, newline, text)
                }.also { drafted = snapshot }
            }
        } catch (e: Exception) {
            tell("Can't save", "Could not persist a recovery draft. The original is unchanged. ${errorText(e)}")
            return false
        }
        busy = "Checking for changes made elsewhere… Back cancels the check."
        try {
            // An unresolved save still protects its backup. Allow recovery into a
            // separate file without starting another replacement at that location.
            if (withContext(Dispatchers.IO) { journal.pending(location) }) {
                return saveAs(snapshot, text, enc, bytes, recovery)
            }
            val probe = coroutineContext.job
            checking = probe
            val options = try {
                withContext(Dispatchers.IO) { fs.parent(location)?.let { fs.capabilities(it) } }
            } finally {
                if (checking === probe) checking = null
            }
            if (options?.recoverableReplace != true || !options.publishNoReplace ||
                baseline?.entry?.type?.let { it != EntryType.FILE } == true) {
                return saveAs(snapshot, text, enc, bytes, recovery)
            }
            var conflict = false
            while (true) {
                val observed = try {
                    val job = coroutineContext.job
                    checking = job
                    try {
                        val loadedSize = baseline?.size?.takeIf { it >= 0 }
                        withContext(Dispatchers.IO) {
                            Documents.observe(fs, location, loadedSize, minOf(editLimit, budget.maxChars.toLong())) {
                                job.ensureActive()
                            }
                        }
                    } finally {
                        if (checking === job) checking = null
                    }
                } catch (e: Documents.BeyondCheckLimit) {
                    coroutineContext.ensureActive()
                    // Never read an unbounded file to prove a conflict. Offer the conflict
                    // choices that need no check: reload it, or keep the edits in a new file.
                    when (choose("File changed elsewhere",
                        "${visibleName(location.name)} changed since it was opened and is too large to check before replacing it. " +
                            "Reload it and lose your edits, or save your edits as a new file?",
                        listOf("Cancel", "Reload", "Save as…"), destructive = setOf(1))) {
                        2 -> return saveAs(snapshot, text, enc, bytes, recovery,
                            "${visibleName(location.name)} changed elsewhere, so it stays unchanged. Save your edits as a new file in")
                        1 -> { reload(); return false }
                        else -> return false
                    }
                } catch (e: FsException) {
                    coroutineContext.ensureActive()
                    if (e.error == FsError.UNSUPPORTED) return saveAs(snapshot, text, enc, bytes, recovery)
                    if (e.error != FsError.EXISTS && e.error != FsError.NOT_FOUND) throw e
                    if (choose("File changed elsewhere", "The file changed while checking it.", listOf("Cancel", "Check again")) != 1) return false
                    conflict = true
                    continue
                }
                val loaded = baseline
                val approved = when {
                    observed == null -> {
                        if (choose("File no longer exists",
                                "${visibleName(location.name)} was deleted or moved. Create a new file at ${visibleName(location.display)}?",
                                listOf("Cancel", "Save")) != 1) return false
                        null
                    }
                    !conflict && loaded != null && Documents.sameVersion(loaded, observed) ->
                        if (loaded.entry != null) loaded else observed
                    else -> {
                        when (choose("File changed elsewhere",
                            "${visibleName(location.name)} changed since it was opened. Overwrite this version, or reload it and lose your edits?",
                            listOf("Cancel", "Reload", "Overwrite"), destructive = setOf(1, 2))) {
                            2 -> observed
                            1 -> { reload(); return false }
                            else -> return false
                        }
                    }
                }
                if (approved != null && !nonAtomicAccepted) {
                    if (choose("Save ${visibleName(location.name)}?", "The original will move to a backup before the new file takes its place. A concurrent change may escape the final check. An interruption can leave both files for recovery.",
                            listOf("Cancel", "Save")) != 1) return false
                    nonAtomicAccepted = true
                }
                busy = "Saving…"
                val out = try {
                    withContext(Dispatchers.IO) { Documents.save(fs, location, bytes, approved, journal, recovery) }
                } catch (e: FsException) {
                    if (e.error != FsError.EXISTS && e.error != FsError.NOT_FOUND && e.error != FsError.UNSUPPORTED) throw e
                    notice = withContext(Dispatchers.IO) { journal.reconcile(fs, location) } ?: e.userMessage
                    if (e.error == FsError.UNSUPPORTED) return saveAs(snapshot, text, enc, bytes, recovery)
                    conflict = true
                    continue
                }
                baseline = out.baseline
                newlines = withContext(Dispatchers.Default) { TextCodec.newlines(text) }
                val current = markSaved(snapshot)
                toast(context, if (current) "Saved ${visibleName(location.name)}" else "Newer changes are still unsaved")
                return current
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
        snapshot: Long, text: String, enc: TextEncoding, bytes: ByteArray, recovery: Draft,
        reason: String = "Safe replacement is unavailable. The original stays unchanged. Save a new file in",
    ): Boolean {
        val parent = withContext(Dispatchers.IO) { copyDirectory(location) }
        val answer = CompletableDeferred<String?>()
        val guard = PromptGuard<Any>()
        dialog = {
            NumberDialog("Save as…", "New file name", "$reason ${visibleName(parent.display)}.",
                onValue = { name ->
                    try { validateName(name); answer.complete(name); null }
                    catch (e: FsException) { e.userMessage }
                }, onDismiss = { guard.answer(answer) { answer.complete(null) } }, confirmText = "Save",
                inWindow = { ReadInFront(guard, answer) })
        }
        val name = try { answer.await() } finally { dialog = null } ?: return false
        val (target, saved) = withContext(Dispatchers.IO) {
            Documents.saveCopy(FileSystems.of(parent), parent, name, bytes, drafts, recovery)
        }
        val current = markSaved(snapshot)
        if (current) {
            onReplaced(Opened.Text(target, text, enc, TextCodec.newlines(text), saved))
            toast(context, "Saved ${visibleName(target.display)}")
        } else tell("Copy saved", "Saved ${visibleName(target.display)}. Newer changes are still open here.")
        return current
    }

    private suspend fun replaceFromFile(action: String, load: suspend () -> Opened) {
        val v = view ?: return
        busy = action
        v.isEditable = false
        try {
            val opened = load()
            deleteDraft()
            show(opened)
        } catch (e: Exception) {
            tell("Couldn't open file", errorText(e))
        } finally {
            v.isEditable = readOnly == null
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
        if (busy != null) return
        val v = view ?: return
        if (readOnly != null) return
        val enc = pickEncoding("Save with encoding", "The text stays the same; the next save writes it as the encoding you pick.") ?: return
        if (enc == encoding) return
        val text = v.text.toString()
        busy = "Checking encoding…"
        val r = try {
            withContext(Dispatchers.Default) { TextCodec.encode(text, enc) }
        } finally { busy = null }
        if (r is EncodeResult.Unrepresentable) {
            tell("Can't use ${enc.label}", "Line ${r.line}, column ${r.column} contains ${r.display}, which ${enc.label} can't represent. The encoding was not changed.")
            return
        }
        encoding = enc
        changes++; dirty = true
        toast(context, "Will save as ${enc.label}")
    }

    fun convertNewlines(style: NewlineStyle) {
        if (busy != null) return
        val v = view ?: return
        if (readOnly != null) return
        val text = v.text.toString()
        val converted = TextCodec.convertNewlines(text, style)
        if (!budget.permits(converted)) {
            notice = "Conversion exceeds the editor memory limit."
            return
        }
        newlineForNew = style
        v.lineSeparator = style.sora()
        if (converted != text) replaceWhole(v, converted)
        newlines = TextCodec.newlines(converted)
        if (notice?.startsWith("This file mixes") == true) notice = null
    }

    /** Replaces the whole content as one undoable edit. */
    private fun replaceWhole(v: CodeEditor, text: String) {
        (v.text as BoundedContent).replaceDocument(text)
    }

    // ---- find & replace ----

    suspend fun runSearch() {
        val v = view ?: return
        if (!findOpen || query.isEmpty()) { results = SearchResult.EMPTY; current = -1; findError = null; return }
        val text = v.text.toString()
        val q = searchQuery
        try {
            val r = withContext(Dispatchers.Default) { TextSearch.findAll(text, q) }
            results = r
            current = -1
            findError = if (r.truncated) "Showing the first ${TextSearch.MAX_MATCHES} matches" else null
            if (advanceAfterSearch) { advanceAfterSearch = false; goTo(forward = true) }
        } catch (e: SearchPatternException) {
            results = SearchResult.EMPTY; findError = e.message
        } catch (e: SearchTimeoutException) {
            results = SearchResult.EMPTY; findError = e.message
        }
    }

    private fun selectionIs(i: Int): Boolean {
        val v = view ?: return false
        return i in 0 until results.count && v.cursor.left == results.start(i) && v.cursor.right == results.end(i)
    }

    fun goTo(forward: Boolean) {
        val v = view ?: return
        val r = results
        if (r.count == 0) return
        val i = if (forward) {
            r.indexAtOrAfter(if (selectionIs(current)) r.start(current) + 1 else v.cursor.left)
        } else {
            val target = if (selectionIs(current)) r.start(current) else v.cursor.left
            val after = r.indexAtOrAfter(target)
            val firstAtOrAfter = if (after == 0 && r.start(0) < target) r.count else after
            if (firstAtOrAfter == 0) r.count - 1 else firstAtOrAfter - 1
        }
        select(i)
    }

    private fun select(i: Int) {
        val v = view ?: return
        val ix = v.text.indexer
        val s = ix.getCharPosition(results.start(i))
        val e = ix.getCharPosition(results.end(i))
        v.setSelectionRegion(s.line, s.column, e.line, e.column)
        v.ensureSelectionVisible()
        current = i
    }

    suspend fun replaceCurrent() {
        if (busy != null) return
        val v = view ?: return
        if (readOnly != null) return
        if (!selectionIs(current)) { goTo(forward = true); return }
        val revision = changes
        val start = results.start(current)
        val end = results.end(current)
        val text = v.text.toString()
        val q = searchQuery
        val repl = replacement
        val out = try {
            withContext(Dispatchers.Default) {
                val job = coroutineContext.job
                TextSearch.replacementAt(text, q, start, end, repl) { job.ensureActive() }
            }
        } catch (e: SearchPatternException) {
            findError = e.message; return
        } catch (e: SearchTimeoutException) { findError = e.message; return }
        if (revision != changes) return
        if (out == null) { runSearch(); return }
        val ix = v.text.indexer
        val s = ix.getCharPosition(start)
        val e = ix.getCharPosition(end)
        v.text.replace(s.line, s.column, e.line, e.column, out)
        if (revision == changes) return
        val after = v.text.indexer.getCharPosition(start + out.length)
        v.setSelection(after.line, after.column)
        advanceAfterSearch = true
    }

    suspend fun replaceAll() {
        val v = view ?: return
        if (busy != null || readOnly != null || query.isEmpty()) return
        val text = v.text.toString()
        val q = searchQuery
        val repl = replacement
        val revision = changes
        busy = "Replacing…"
        try {
            val r = withContext(Dispatchers.Default) {
                val job = coroutineContext.job
                TextSearch.replaceAll(text, q, repl) { job.ensureActive() }
            }
            if (revision != changes) {
                findError = "The text changed. Try replacing again."
                return
            }
            if (!budget.permits(r.text)) throw SearchPatternException("Replacement exceeds the safe document or line size limit")
            if (r.count > 0) replaceWhole(v, r.text)
            toast(context, if (r.count == 1) "Replaced 1 match" else "Replaced ${r.count} matches")
        } catch (e: SearchPatternException) { findError = e.message } catch (e: SearchTimeoutException) { findError = e.message } finally { busy = null }
    }
}

@Composable
internal fun TextEditor(initial: Opened, editLimit: Long, onClose: () -> Unit, onReplaced: (Opened) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tabId = LocalArchiveTab.current
    val session = remember(initial) { EditSession(context, initial.location, editLimit, tabId, onReplaced) }
    var menu by remember { mutableStateOf(false) }
    var goToLine by remember { mutableStateOf(false) }
    var encodingMenu by remember { mutableStateOf(false) }
    var newlineMenu by remember { mutableStateOf(false) }

    BackHandler { scope.launch { session.requestClose(onClose) } }

    val view = session.view
    LaunchedEffect(view) { if (view != null) session.start(initial) }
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
            IconButton(onClick = { view?.undo() }, enabled = editable && session.canUndo) {
                Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo", tint = if (editable && session.canUndo) Fx.fg else Fx.border)
            }
            IconButton(onClick = { view?.redo() }, enabled = editable && session.canRedo) {
                Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo", tint = if (editable && session.canRedo) Fx.fg else Fx.border)
            }
            IconButton(onClick = { session.findOpen = !session.findOpen }) {
                Icon(Icons.Filled.Search, contentDescription = "Find", tint = if (session.findOpen) Fx.focus else Fx.fg)
            }
            IconButton(onClick = { scope.launch { session.save() } }, enabled = editable && session.dirty && session.busy == null) {
                Icon(Icons.Filled.Save, contentDescription = "Save", tint = if (editable && session.dirty) Fx.focus else Fx.border)
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More", tint = Fx.fg) }
                DropdownMenu(menu, { menu = false }, containerColor = Fx.panel) {
                    DropdownMenuItem(text = { Text("Go to line…") }, onClick = { menu = false; goToLine = true })
                    DropdownMenuItem(text = { Text("Find and replace") }, enabled = editable, onClick = { menu = false; session.findOpen = true; session.showReplace = true })
                    DropdownMenuItem(
                        text = { Text("Wrap long lines") },
                        trailingIcon = { Checkbox(session.wrap, null, colors = CheckboxDefaults.colors(checkedColor = Fx.accent)) },
                        onClick = {
                            menu = false
                            session.wrap = !session.wrap
                            view?.isWordwrap = session.wrap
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
            factory = { ctx -> createCodeEditor(ctx).also { session.attach(it) } },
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
            val v = session.view
            when {
                n == null || v == null -> "Enter a line number"
                n < 1 || n > v.lineCount -> "This file has ${v.lineCount} lines"
                else -> {
                    goToLine = false
                    v.setSelection(n - 1, 0)
                    v.ensureSelectionVisible()
                    null
                }
            }
        }, onDismiss = { goToLine = false })
    }
    session.dialog?.invoke()
}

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
            IconButton(onClick = { session.goTo(forward = false) }) { Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Previous match", tint = Fx.fg) }
            IconButton(onClick = { session.goTo(forward = true) }) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Next match", tint = Fx.fg) }
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "Close find", tint = Fx.fg) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Toggle("Aa", "Match case", session.matchCase) { session.matchCase = it }
            Toggle("ASCII word", "Word boundaries use A to Z, a to z, 0 to 9 and underscore", session.wholeWord) { session.wholeWord = it }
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
