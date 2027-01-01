// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Renames that change only upper and lower case, on storage that ignores case and on storage that keeps it. */
class LetterCaseRenameTest {
    private class Killed : Error()

    /**
     * One folder. Names map to an inode. Where [ignoring] is set it behaves like shared storage on a phone:
     * a rename to another spelling of the same entry succeeds and does nothing.
     */
    private class Storage(
        val ignoring: Boolean,
        vararg names: Pair<String, Long>,
        /** Shared storage knows no rename that refuses taken names, except that it sees a taken name first. */
        val exclusive: Boolean = !ignoring,
        val type: EntryType = EntryType.FILE,
    ) : LocalMoveOps {
        val files = linkedMapOf(*names)
        var calls = 0
        /** Runs before each call, with its number. */
        var before: (Int) -> Unit = {}
        var after: (Int) -> Unit = {}
        /** Renames to these names report success and do nothing. */
        var idle: Set<String> = emptySet()
        /** Whether the first rename accepts another spelling of the same entry, and does nothing. */
        var acceptsOwnName = false
        /**
         * Android keeps a name that was looked up, and knows other spellings of it only for A to Z. An older kernel
         * believes such a name even after the entry was renamed under another spelling. Then it counts as taken.
         */
        var remembersNames = false
        /** This name counts as taken in every rename to it. */
        var refused: String? = null
        private val remembered = HashMap<String, Long>()
        private var dead = false
        val history = mutableListOf(files.toMap())
        val asked = mutableListOf<String>()

        private fun name(path: String) = path.substringAfterLast('/')
        fun find(path: String) = files.keys.firstOrNull { it.equals(name(path), ignoreCase = ignoring) }

        private fun <T> call(effect: () -> T): T {
            if (dead) throw Killed()
            val number = ++calls
            try {
                before(number)
                val result = effect()
                history += files.toMap()
                after(number)
                return result
            } catch (kill: Killed) {
                dead = true // Cleanup does not run either.
                throw kill
            }
        }

        /** The entry that a lookup of this spelling reports. */
        private fun lookup(path: String): Long? = remembered[name(path)] ?: find(path)?.let(files::getValue)?.also {
            if (remembersNames && name(path).any { c -> c.code > 127 }) remembered[name(path)] = it
        }

        private fun put(from: String, to: String) {
            lookup(from)
            val source = find(from) ?: throw FsException(FsError.NOT_FOUND, "Not found: $from")
            val target = find(to)
            if (name(to) in idle || target != null && files[target] == files[source]) return
            val inode = files.remove(source)!!
            if (target != null) files.remove(target)
            files[name(to)] = inode
            remembered.remove(name(from))
            remembered.remove(name(to))
        }

        override fun stat(name: String) = call {
            val found = lookup(name) ?: throw FsException(FsError.NOT_FOUND, "Not found: $name")
            Entry(Location.Local(name), name(name), type, size = 0, inode = found, device = 7)
        }
        override fun noReplace(from: String, to: String) = call {
            asked += name(to)
            when {
                acceptsOwnName && find(to) == find(from) -> 0
                name(to) == refused || lookup(to) != null -> 17
                !exclusive -> 22
                else -> { put(from, to); 0 }
            }
        }
        override fun fail(path: String, code: Int): Nothing =
            throw FsException(if (code == 17) FsError.EXISTS else FsError.IO, "Already exists: ${name(path)}")
        override fun link(from: String, to: String) = 1
        override fun reserve(name: String, directory: Boolean) = call {
            if (name(name) == refused || lookup(name) != null) fail(name, 17)
            files[name(name)] = RESERVED
            Reservation(7, RESERVED, directory)
        }
        override fun writeExclusive(name: String, restore: RollbackMetadata?, write: (Reservation, OutputStream) -> Unit) =
            error("Unexpected write")
        override fun open(name: String, expected: Entry?): InputStream = error("Unexpected read")
        override fun rename(from: String, to: String) { call { put(from, to) } }
        override fun names(dir: String) = call { files.keys.toSet() }
        override fun ignoresCase(dir: String) = ignoring
        override fun unlink(name: String, directory: Boolean) { call { files.remove(find(name)); remembered.remove(name(name)) } }

        fun respell(to: String = NEW, from: String = OLD) = renamePublic("/d/$from", "/d/$to")
        /** The only name of the entry that is renamed. */
        fun nameOfEntry() = files.filterValues { it == 1L }.keys.single()
    }

    private fun phone(type: EntryType = EntryType.FILE, vararg more: Pair<String, Long>) = Storage(true, OLD to 1L, *more, type = type)
    private val types = listOf(EntryType.FILE, EntryType.DIRECTORY)
    private fun calls(type: EntryType) = phone(type).apply { respell() }.calls
    private fun middle(type: EntryType) = middleNames(NEW, type == EntryType.DIRECTORY).first()

    /** Visible, and only ever under names of this rename. */
    private fun assertAlwaysNamed(storage: Storage, type: EntryType) {
        val names = setOf(OLD, NEW) + middleNames(NEW, type == EntryType.DIRECTORY).take(5)
        for (state in storage.history) {
            val name = state.filterValues { it == 1L }.keys.single()
            assertTrue("$name in $state", name in names && !name.startsWith("."))
        }
    }

    @Test fun filesAndFoldersGetTheNewSpelling() {
        for (type in types) {
            val storage = phone(type, "other" to 2L)
            storage.respell()
            assertEquals(mapOf(NEW to 1L, "other" to 2L), storage.files)
            assertAlwaysNamed(storage, type)
            assertTrue(storage.history.any { it[middle(type)] == 1L })
        }
    }

    @Test fun killAtAnyPointLeavesTheEntryUnderAVisibleName() {
        for (type in types) for (step in 1..calls(type)) for (afterEffect in listOf(false, true)) {
            val storage = phone(type)
            val kill = { number: Int -> if (number == step) throw Killed() }
            if (afterEffect) storage.after = kill else storage.before = kill
            assertThrows(Killed::class.java) { storage.respell() }
            assertAlwaysNamed(storage, type)
            // At most an empty reservation is left beside it.
            assertTrue("${storage.files}", storage.files.values.all { it == 1L || it == RESERVED } && storage.files.size <= 2)
        }
    }

    @Test fun anotherAppTakingANameAtAnyPointLosesNothing() {
        for (type in types) for (taken in listOf(middle(type), NEW)) for (step in 1..calls(type)) {
            val storage = phone(type)
            var placed = false
            storage.before = { if (it == step && storage.find(taken) == null) { storage.files[taken] = 2L; placed = true } }
            val failure = runCatching { storage.respell() }.exceptionOrNull()
            assertAlwaysNamed(storage, type)
            assertEquals("$taken at $step", if (placed) 1 else 0, storage.files.values.count { it == 2L })
            assertFalse("$taken at $step", RESERVED in storage.files.values)
            if (failure == null) assertEquals(NEW, storage.nameOfEntry())
            else assertTrue("${failure.message}", "\"${storage.nameOfEntry()}\"" in failure.message!!)
            if (placed && taken == NEW) {
                assertEquals(FsError.EXISTS, (failure as FsException).error)
                assertTrue("${failure.message}", "is now named \"${middle(type)}\"" in failure.message!!)
            }
        }
    }

    @Test fun anErrorAtAnyPointNamesTheEntryAsItIs() {
        val told = HashSet<String>()
        for (type in types) for (afterEffect in listOf(false, true)) for (lasting in listOf(false, true)) for (step in 1..calls(type)) {
            val storage = phone(type)
            // A lasting error affects every later change of the folder, but it can still be read.
            val fault = { number: Int -> if (number == step) throw FsException(FsError.IO, "Input/output error") }
            if (afterEffect) storage.after = fault else storage.before = fault
            if (lasting) {
                val once = storage.before
                storage.before = { once(it); if (it > step && it % 2 == 0) throw FsException(FsError.IO, "Input/output error") }
            }
            val failure = runCatching { storage.respell() }.exceptionOrNull()
            assertAlwaysNamed(storage, type)
            if (failure == null) assertEquals(NEW, storage.nameOfEntry())
            // Before the first of the two renames nothing has changed, and the plain error is enough.
            else if (storage.asked.size > 1) {
                assertTrue("$step: ${failure.message} ${storage.files}", "\"${storage.nameOfEntry()}\"" in failure.message!!)
                told += listOf("still named", "has its old name", "is now named", "Check").first { it in failure.message!! }
            } else assertEquals(OLD, storage.nameOfEntry())
        }
        assertTrue("$told", told.containsAll(listOf("still named", "has its old name", "is now named")))
    }

    @Test fun otherLettersThanAToZGetTheNewSpellingToo() {
        val names = listOf("Ärger.txt" to "ärger.txt", "ärger" to "ÄRGER", "Éa.txt" to "éA.txt", "Ж" to "ж", "a.txt" to "A.TXT")
        for (type in types) for (remembers in listOf(true, false)) for ((old, new) in names) {
            fun storage() = Storage(true, old to 1L, "other" to 2L, type = type).apply { remembersNames = remembers }
            val storage = storage()
            storage.respell(from = old, to = new)
            assertEquals(mapOf(new to 1L, "other" to 2L), storage.files)
            // And back, with what the storage remembers from the first time.
            storage.respell(from = new, to = old)
            assertEquals(mapOf(old to 1L, "other" to 2L), storage.files)

            // A kill or another app's entry under the new name, at every call.
            val middle = middleNames(new, type == EntryType.DIRECTORY).first()
            val calls = storage().apply { respell(from = old, to = new) }.calls
            for (step in 1..calls) {
                val killed = storage().apply { before = { if (it == step) throw Killed() } }
                assertThrows(Killed::class.java) { killed.respell(from = old, to = new) }
                assertTrue("$step ${killed.files}", killed.nameOfEntry() in listOf(old, new, middle) && killed.files["other"] == 2L)
                val taken = storage()
                var placed = false
                taken.before = { if (it == step && taken.find(new) == null) { taken.files[new] = 3L; placed = true } }
                val failure = runCatching { taken.respell(from = old, to = new) }.exceptionOrNull()
                assertEquals("$step", if (placed) 1 else 0, taken.files.values.count { it == 3L })
                assertFalse("$step", RESERVED in taken.files.values)
                if (failure == null) assertEquals(new, taken.nameOfEntry())
                else assertTrue("$step ${failure.message}", "\"${taken.nameOfEntry()}\"" in failure.message!!)
            }
        }
    }

    @Test fun aRefusedSpellingNamesBothAndTheOldNameThatIsLeft() {
        for (type in types) {
            val storage = Storage(true, "Ärger.txt" to 1L, type = type)
            // The storage keeps saying that the new spelling is taken, and the folder doesn't list it.
            storage.refused = "ärger.txt"
            val failure = assertThrows(FsException::class.java) { storage.respell(from = "Ärger.txt", to = "ärger.txt") }
            assertEquals("The storage takes \"Ärger.txt\" and \"ärger.txt\" as the same name and refused the change. " +
                "The item has its old name \"Ärger.txt\" again", failure.userMessage)
            assertEquals(mapOf("Ärger.txt" to 1L), storage.files)
        }
    }

    private fun assertRefused(storage: Storage, said: String, vararg left: Pair<String, Long>) {
        val failure = assertThrows(FsException::class.java) { storage.respell() }
        assertTrue(failure.userMessage, failure.userMessage.endsWith(said))
        // A name that was reserved for the rename is free again.
        assertEquals(mapOf(*left), storage.files)
    }

    @Test fun aDirectRenameThatDoesNothingIsNotTakenForDone() {
        for (type in types) {
            val storage = phone(type).apply { acceptsOwnName = true }
            storage.respell()
            assertEquals(mapOf(NEW to 1L), storage.files)
        }
        // Storage that is not known to ignore case gets no name in between.
        assertRefused(Storage(false, OLD to 1L).apply { idle = setOf(NEW) }, "Check \"$OLD\" and \"$NEW\"", OLD to 1L)
    }

    @Test fun aFirstStepThatDoesNothingIsNotTakenForDone() {
        for (type in types) for (exclusive in listOf(false, true)) {
            val storage = Storage(true, OLD to 1L, exclusive = exclusive, type = type).apply { idle = setOf(middle(type)) }
            assertRefused(storage, "is still named \"$OLD\"", OLD to 1L)
        }
    }

    @Test fun aSecondStepThatDoesNothingIsNotTakenForDone() {
        for (type in types) for (exclusive in listOf(false, true)) {
            val storage = Storage(true, OLD to 1L, exclusive = exclusive, type = type).apply { idle = setOf(NEW) }
            assertRefused(storage, "has its old name \"$OLD\" again", OLD to 1L)
        }
    }

    @Test fun aWayBackThatDoesNothingIsNotTakenForDone() {
        for (type in types) for (exclusive in listOf(false, true)) {
            val storage = Storage(true, OLD to 1L, exclusive = exclusive, type = type).apply { idle = setOf(NEW, OLD) }
            assertRefused(storage, "is now named \"${middle(type)}\"", middle(type) to 1L)
        }
    }

    @Test fun aMiddleNameThatAnotherJobHoldsIsSkipped() {
        val (first, second) = middleNames(NEW, false).take(2).toList()
        for (exclusive in listOf(false, true)) {
            val storage = Storage(true, OLD to 1L, exclusive = exclusive)
            ReservedNames.hold("/d/$first") { storage.respell() }
            assertEquals(mapOf(NEW to 1L), storage.files)
            assertFalse(storage.history.any { first in it })
            assertTrue(storage.history.any { it[second] == 1L })
        }
    }

    @Test fun aHardLinkAtTheMiddleNameIsNotAFinishedMove() {
        val (first, second) = middleNames(NEW, false).take(2).toList()
        for (exclusive in listOf(false, true)) {
            val storage = Storage(true, OLD to 1L, first to 1L, exclusive = exclusive)
            storage.respell()
            assertEquals(mapOf(NEW to 1L, first to 1L), storage.files)
            val stuck = Storage(true, OLD to 1L, first to 1L, exclusive = exclusive).apply { idle = setOf(second) }
            assertRefused(stuck, "is still named \"$OLD\"", OLD to 1L, first to 1L)
        }
    }

    @Test fun takenMiddleNamesAreSkipped() {
        val (first, second, third) = middleNames(NEW, false).take(3).toList()
        val storage = phone(EntryType.FILE, first.uppercase() to 2L, second to 3L)
        storage.respell()
        assertEquals(mapOf(NEW to 1L, first.uppercase() to 2L, second to 3L), storage.files)
        assertTrue(storage.history.any { it[third] == 1L })

        val full = phone(EntryType.FILE, *middleNames(NEW, false).map { it to 2L }.toList().toTypedArray())
        val failure = assertThrows(FsException::class.java) { full.respell() }
        assertTrue(failure.userMessage.endsWith("still named \"$OLD\""))
        assertEquals(OLD, full.nameOfEntry())
    }

    @Test fun middleNamesAreHiddenOnlyWithTheItemKeepTheEndingAndFit() {
        fun first(name: String, directory: Boolean = false) = middleNames(name, directory).first()
        assertEquals("report (renaming).txt", first("report.txt"))
        assertEquals("report (renaming 2).txt", middleNames("report.txt", false).elementAt(1))
        assertEquals("my.folder (renaming)", first("my.folder", directory = true))
        assertEquals("readme (renaming)", first("readme"))
        assertEquals(".nomedia (renaming)", first(".nomedia"))
        assertEquals(".a (renaming).b", first(".a.b"))
        assertEquals("... (renaming)", first("..."))
        assertEquals("..txt (renaming)", first("..txt"))
        assertEquals(" .txt (renaming)", first(" .txt"))
        assertEquals("a. (renaming)", first("a."))
        for (name in listOf("x".repeat(251) + ".txt", "é".repeat(125) + ".txt", "😀".repeat(62) + ".txt", "a." + "y".repeat(253), "x".repeat(255))) {
            for (directory in listOf(false, true)) for (middle in middleNames(name, directory)) {
                assertTrue(middle, middle.encodeToByteArray(throwOnInvalidSequence = true).size <= 255)
                if (!directory && name.endsWith(".txt")) assertTrue(middle, middle.endsWith(").txt"))
            }
            assertEquals(100, middleNames(name, false).toSet().size)
            val changed = name.replaceFirst('x', 'X').replaceFirst('y', 'Y').replaceFirst(".txt", ".TXT")
            if (changed == name) continue
            val storage = Storage(true, changed to 1L)
            storage.respell(from = changed, to = name)
            assertEquals(mapOf(name to 1L), storage.files)
        }
    }

    @Test fun anotherFileUnderTheNewNameStaysRefused() {
        for (exclusive in listOf(true, false)) for (inode in listOf(2L, 1L)) {
            // The second one is a hard link, where rename(2) does nothing and reports success.
            val names = arrayOf(OLD to 1L, NEW to inode)
            val storage = Storage(false, *names, exclusive = exclusive)
            assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { storage.respell() }.error)
            assertEquals(mapOf(*names), storage.files)
            assertEquals(1, storage.history.toSet().size)
        }
    }

    @Test fun twoSpellingsInOneFolderStayRefusedEvenOnSharedStorage() {
        val storage = phone(EntryType.FILE, NEW to 1L)
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { storage.respell() }.error)
        assertEquals(1, storage.history.toSet().size)
    }

    @Test fun storageThatKeepsCaseNeedsNoNameInBetween() {
        val storage = Storage(false, OLD to 1L)
        storage.respell()
        assertEquals(mapOf(NEW to 1L), storage.files)
        assertEquals(listOf(NEW), storage.asked)
    }

    @Test fun anotherNameIsStillRefusedAtOnce() {
        val storage = phone(EntryType.FILE, "Notes.txt" to 2L)
        assertThrows(FsException::class.java) { storage.respell(to = "notes.txt") }
        assertEquals(mapOf(OLD to 1L, "Notes.txt" to 2L), storage.files)
        assertEquals(1, storage.calls)
    }

    private companion object {
        const val OLD = "Report.txt"
        const val NEW = "report.txt"
        const val RESERVED = 99L
    }
}
