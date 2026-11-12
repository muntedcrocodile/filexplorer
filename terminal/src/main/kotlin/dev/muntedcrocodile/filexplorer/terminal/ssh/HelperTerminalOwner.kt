// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*

/** Deliberately closed mapped-lease gate. H3O supplies the actual helper source/session
 * issuer, not H3M's current SFTP anchor or H3S's custodian. HostProofOnly never creates
 * core Live/Available/attachment/receipt/navigation tokens, including from caller facts.
 * This implements the shared consumer seam so composition can stay explicitly unavailable;
 * positive mapped operations require a separately reviewed actual admission transition. */
class HelperTerminalOwner(private val helper:SshHelperOwner):TerminalOwner {
    private fun <T> gate():Outcome<T> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Actual current mapped helper lease and custodian admission required"))
    override suspend fun inspectRecovery()=helper.inspectRecovery()
    override suspend fun availability(location:Location):TerminalAvailability=TerminalAvailability.Unavailable(
        if(location is Location.Remote&&location.endpoint.protocol==RemoteProtocol.SFTP)ShellUnavailableReason.PATH_UNMAPPED else ShellUnavailableReason.NO_FILESYSTEM_SHELL,
        "Helper source exists independently; current mapped/custodian admission is not available")
    override suspend fun open(binding:ShellBinding,size:TerminalSize,terminalType:String):Outcome<TerminalSession> = gate()
    override suspend fun openLease(binding:ShellBinding,size:TerminalSize):Outcome<SessionLease> = gate()
    override fun session(lease:SessionLease):Outcome<TerminalSession> = gate()
    override suspend fun reattach(id:SessionId):Outcome<TerminalSession> = gate()
    override fun retainSurviving(id:SessionId):Outcome<SessionLease> = gate()
    override suspend fun refresh(lease:SessionLease):Outcome<CwdObservation> = gate()
    override fun registerWriter(lease:SessionLease,origin:InputOrigin):Outcome<InputWriter> = gate()
    override fun beginInput(writer:InputWriter):Outcome<InputIntent> = gate()
    override fun abandonInput(intent:InputIntent):Outcome<Unit> = gate()
    override fun enqueueInput(intent:InputIntent,encodedBytes:ByteArray):Outcome<InputTicket> = gate()
    override suspend fun flush(ticket:InputTicket):InputWriteOutcome=InputWriteOutcome.Refused(Failure(FailureCode.DENIED,"No admitted mapped lease; use the actual original raw source"))
    override suspend fun releaseWriter(writer:InputWriter):Outcome<Unit> = gate()
    override suspend fun release(lease:SessionLease):Outcome<ReleaseDisposition> = gate()
    override suspend fun enqueueOwnership(lease:SessionLease,request:OwnerRequest):Outcome<OwnerOperationToken> = gate()
    override fun resolve(operation:OwnerOperationToken):Outcome<OwnershipStatus> = gate()
    override fun resolve(operation:DirectoryOperationToken):Outcome<DirectoryStatus> = gate()
    override fun resolve(token:OwnerReceiptToken,request:OwnerRequest):Outcome<OwnerReceipt> = gate()
    override fun resolve(receipt:DirectoryReceiptToken,request:DirectoryRequestFacts):Outcome<DirectoryReceiptFacts> = gate()
    override fun resolve(token:ObservationToken):Outcome<CwdObservation> = gate()
    override fun resolve(token:NavigationCommitToken,tab:TabId,request:NavigationRequestId):Outcome<NavigationCommitFacts> = gate()
    override suspend fun enqueue(lease:SessionLease,request:DirectoryRequestFacts):Outcome<DirectoryOperationToken> = gate()
    override suspend fun cancel(operation:DirectoryOperationToken):Outcome<Unit> = gate()
    override suspend fun cancel(operation:OwnerOperationToken):Outcome<Unit> = gate()
    override suspend fun consume(receipt:DirectoryReceiptToken):Outcome<Unit> = gate()
    override suspend fun consume(receipt:OwnerReceiptToken):Outcome<Unit> = gate()
    override suspend fun retire(operation:DirectoryOperationToken):Outcome<DirectoryStatus> = gate()
    override suspend fun retire(operation:OwnerOperationToken):Outcome<OwnershipStatus> = gate()
    override fun retireObservation(token:ObservationToken):Outcome<Unit> = gate()
    override suspend fun initialAttachment(tab:TabId,lease:SessionLease,expected:Location):Outcome<InitialAttachmentToken> = gate()
    override fun resolveInitial(token:InitialAttachmentToken,tab:TabId,expected:Location):Outcome<InitialAttachmentFacts> = gate()
    override suspend fun observeOwner(lease:SessionLease,afterCursor:Long,emit:suspend(OwnerEvent)->Unit):Outcome<Unit> = gate()
    override suspend fun observe(lease:SessionLease,afterCursor:Long,emit:suspend(DirectoryReported)->Unit):Outcome<Unit> = gate()
}
