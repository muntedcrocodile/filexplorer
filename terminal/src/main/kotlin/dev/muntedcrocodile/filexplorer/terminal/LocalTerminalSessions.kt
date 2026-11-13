// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.file.Path
import dev.muntedcrocodile.filexplorer.core.*

internal fun failure(code: FailureCode, message: String) = Outcome.Failed(Failure(code, message))

/** Application identity owner. Activity/View detach never releases a live session. */
class LocalTerminalSessions private constructor(private val owner: PackagedTerminalOwner) : TerminalOwner by owner {
    /** Only the original actual Application/root factory supplies these actual Native
     * capabilities. No raw UI directory, DTO, interface assertion or equal root binds. */
    suspend fun bindPrivateStores(actualApplication:android.app.Application,gate:PrivateIoGate,parent:PrivateIoMember,
        binding:PrivateIoStoreBinding,actualRoot:Any,hint:Path,retain:(TerminalPrivateStoreOpening)->Unit){
        require(actualApplication.applicationContext===actualApplication&&owner.belongsToApplication(actualApplication))
        owner.bindMemberStores(gate,parent,binding,actualRoot,hint,retain)
    }
    fun inspectPrivateStores()=owner.privateStores()
    fun engine(id: SessionId): TerminalEngine? = owner.engine(id)
    suspend fun resumeAttachment(tab: TabId, lease: SessionLease, expected: Location): Outcome<InitialAttachmentToken> = owner.resumeAttachment(tab, lease, expected)
    fun retainedSessions(): List<Pair<SessionId, ShellSessionState>> = owner.retainedSessions()
    fun latest(lease: SessionLease): Outcome<CwdObservation> = owner.latest(lease)
    fun nextNativeId(lease: SessionLease): Outcome<Long> = owner.nextNativeId(lease)
    fun directoryCommit(tab: TabId, operation: DirectoryOperationToken): Outcome<NavigationCommitToken> = owner.directoryCommit(tab, operation)
    suspend fun shutdownDisposition(): ReleaseDisposition = owner.shutdownDisposition()
    /** Releases this reference only; it never kills foreground, held or uncertain work. */
    suspend fun release(id: SessionId): Outcome<Unit> = owner.releaseById(id)
    companion object {
        @Volatile private var instance: LocalTerminalSessions? = null
        fun get(context: Context): LocalTerminalSessions = instance ?: synchronized(this) {
            instance ?: LocalTerminalSessions(PackagedTerminalOwner(context.applicationContext)).also { instance = it }
        }
    }
}
