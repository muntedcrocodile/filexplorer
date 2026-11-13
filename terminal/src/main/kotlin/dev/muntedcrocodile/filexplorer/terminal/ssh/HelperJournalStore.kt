// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.remote.SshAdmissionJournal

/** Closed set of actual local implementations. No caller-provided interface,
 * metadata decoder or hash can substitute a journal into the production owner. */
internal sealed interface HelperJournalStore:SshAdmissionJournal {
    fun snapshot():HelperRecoverySnapshot
    fun transact(expectedRevision:Long,record:HelperJournalRecord):HelperPersistResult
    fun allowsNewControl():Boolean
    fun closeLocalLock():HelperJournalCloseResult
}
