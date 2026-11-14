package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.JobIoEffectRecord
import dev.muntedcrocodile.filexplorer.storage.JobLocalIoRequest

internal enum class ManagedInputPhase { PRODUCING, SEALED, CLAIMED, SETTLED, FROZEN, DISPOSING, DISPOSED, UNKNOWN }
internal enum class ManagedReadPhase { INTENT, OPEN, CLOSE_CONFIRMED, UNKNOWN }

/** Durable actual-consumer history. These values are facts, never live issuer capabilities.
 * An INTENT precedes native acquisition; unknown acquisition/close is never reset/replayed. */
internal data class ManagedReadRecord(val scopeId: String, val phase: ManagedReadPhase,
    val cap: Long, val readId: StrictReadId? = null, val observedBytes: Long = 0,
    val readCalls: Long = 0, val eofObserved: Boolean = false) {
    fun validate() {
        require(scopeId.length in 1..128 && cap > 0 && observedBytes in 0..cap && readCalls >= 0)
        require(readId == null || readId.value.length in 1..128)
        require(!eofObserved || readCalls > 0)
        require(observedBytes == 0L || readCalls > 0)
        if (phase == ManagedReadPhase.INTENT) require(readId == null && observedBytes == 0L && readCalls == 0L && !eofObserved)
        if (phase == ManagedReadPhase.OPEN || phase == ManagedReadPhase.CLOSE_CONFIRMED) require(readId != null)
    }
}

/** One row and its claimed job share ONE checksummed journal commit. The original positive
 * source/hash/count never refresh after exposure. Process restart cannot reconstruct a live
 * producer, permit, native descriptor, task or no-future-consumer barrier from these facts. */
internal data class ManagedInputRecord(val ref: ManagedInputRef, val rawName: String,
    val maxBytes: Long, val phase: ManagedInputPhase, val source: SourceObject? = null,
    val sha256: String? = null, val sizeBytes: Long? = null, val jobId: JobId? = null,
    val reads: List<ManagedReadRecord> = emptyList(), val futureReadsFrozen: Boolean = false,
    val jobScopeJoined: Boolean = false,
    val discardAcceptedAt: java.time.Instant? = null, val discardCompletedAt: java.time.Instant? = null) {
    fun validate(jobs: List<WorkJob>) {
        require(rawName.length in 1..255 && rawName !in setOf(".", "..") && rawName.none { it == '/' || it == '\u0000' })
        require(discardCompletedAt==null || (discardAcceptedAt!=null&&phase==ManagedInputPhase.DISPOSED))
        require(discardAcceptedAt==null || phase in setOf(ManagedInputPhase.FROZEN,ManagedInputPhase.DISPOSING,ManagedInputPhase.DISPOSED,ManagedInputPhase.UNKNOWN))
        require(maxBytes >= 0 && reads.size <= 64 && reads.map { it.scopeId }.distinct().size == reads.size)
        reads.forEach { it.validate() }
        require((source == null) == (sha256 == null) && (source == null) == (sizeBytes == null))
        if (source != null) {
            require(source.location is Location.Local && sizeBytes!! in 0..maxBytes)
            StrictReadRequest(source, maxOf(1L, sizeBytes)).owned()
            require(source.expected.sizeBytes == Metadata.Reported(sizeBytes))
            require(sha256!!.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' })
        }
        if (phase == ManagedInputPhase.PRODUCING) require(source == null && jobId == null && reads.isEmpty() && !futureReadsFrozen && !jobScopeJoined)
        if (phase !in setOf(ManagedInputPhase.PRODUCING, ManagedInputPhase.UNKNOWN)) require(source != null)
        if (phase == ManagedInputPhase.SEALED) require(jobId == null && reads.isEmpty() && !futureReadsFrozen && !jobScopeJoined)
        if (phase == ManagedInputPhase.CLAIMED || phase == ManagedInputPhase.SETTLED) require(jobId != null)
        if (jobScopeJoined) require(jobId != null && futureReadsFrozen && reads.all { it.phase == ManagedReadPhase.CLOSE_CONFIRMED })
        if (phase == ManagedInputPhase.SETTLED) require(jobScopeJoined)
        if (phase in setOf(ManagedInputPhase.FROZEN, ManagedInputPhase.DISPOSING, ManagedInputPhase.DISPOSED)) {
            require(futureReadsFrozen && reads.all { it.phase == ManagedReadPhase.CLOSE_CONFIRMED })
            if (jobId != null) require(jobScopeJoined)
        }
        jobId?.let { id ->
            val job = jobs.single { it.id == id }
            val original = requireNotNull(source)
            val requested = when (val request = job.request) {
                is OperationRequest.ReplaceContent -> request.stagedContent == original.location
                is OperationRequest.Copy -> request.sources.any { it == original }
                else -> false
            }
            require(requested) { "Managed claim must match the same committed full request" }
            if (jobScopeJoined) require(job.state in setOf(JobState.COMPLETED, JobState.PARTIALLY_COMPLETED, JobState.FAILED, JobState.CANCELLED, JobState.NEEDS_ATTENTION))
        }
    }
    /** No live issuer/native ownership is reconstructed across process boundaries. */
    fun afterRestart() = if (phase == ManagedInputPhase.DISPOSED) this else copy(phase = ManagedInputPhase.UNKNOWN,
        reads = reads.map { if (it.phase == ManagedReadPhase.CLOSE_CONFIRMED) it else it.copy(phase = ManagedReadPhase.UNKNOWN) })
}

internal data class ManagedDisposedHistory(val original: ManagedInputRecord, val receipt: ManagedInputDiscardReceipt) {
    fun validate(jobs: List<WorkJob>) {
        original.validate(jobs)
        require(original.phase==ManagedInputPhase.DISPOSED&&original.futureReadsFrozen)
        require(original.ref==receipt.ref&&original.sha256==receipt.sha256&&original.sizeBytes==receipt.sizeBytes&&original.jobId==receipt.actualJob)
        require(original.discardAcceptedAt==receipt.acceptedAt&&original.discardCompletedAt==receipt.completedAt)
    }
}
internal data class JobJournalImage(val jobs: List<WorkJob>, val managedInputs: List<ManagedInputRecord>,
    val disposedInputs: List<ManagedDisposedHistory> = emptyList(),
    val effects:List<JobIoEffectRecord> = emptyList(),val requiresEffectCustody:Boolean=false,
    val managedTrees:List<ManagedTreeRecord> = emptyList(),
    val incompleteTrees:List<ManagedIncompleteTreeRecord> = emptyList()) {
    fun validate() {
        require(incompleteTrees.size<=4096&&incompleteTrees.map{it.ref}.distinct().size==incompleteTrees.size)
        incompleteTrees.forEach{it.validate()}
        require(managedTrees.size<=4096 && managedTrees.map{it.ref}.distinct().size==managedTrees.size)
        require(managedTrees.filter{it.phase!=ManagedTreePhase.DISPOSED}.map{it.root.location}.distinct().size==managedTrees.count{it.phase!=ManagedTreePhase.DISPOSED})
        require(managedTrees.mapNotNull{it.job}.distinct().size==managedTrees.count{it.job!=null})
        managedTrees.forEach{it.validate(jobs)}
        require(effects.size<=100_000&&effects.map{it.entry}.distinct().size==effects.size)
        require(requiresEffectCustody||effects.none{it.request is JobLocalIoRequest||it.returnedAddress!=null&&it.returnedAddress !is Location.Remote}) {"Local IO effect history requires original custody"}
        val byId=jobs.associateBy{it.id}
        effects.forEach{effect->
            require(effect==effect.owned())
            val job=requireNotNull(byId[effect.job])
            require(job.items.any{it.snapshot.id==effect.item})
        }
        require(managedInputs.size <= 64 && managedInputs.map { it.ref }.distinct().size == managedInputs.size)
        require(managedInputs.map { it.rawName }.distinct().size == managedInputs.size)
        require(managedInputs.mapNotNull { it.source?.location }.distinct().size == managedInputs.count { it.source != null })
        require(managedInputs.mapNotNull { it.jobId }.distinct().size == managedInputs.count { it.jobId != null })
        require(disposedInputs.size<=4096 && disposedInputs.map { it.original.ref }.distinct().size==disposedInputs.size)
        require(disposedInputs.map { it.original.rawName }.distinct().size==disposedInputs.size)
        require(disposedInputs.map { it.original.source }.distinct().size==disposedInputs.size)
        require(disposedInputs.mapNotNull { it.original.jobId }.distinct().size==disposedInputs.count { it.original.jobId!=null })
        require(disposedInputs.none { history -> managedInputs.any { it.ref==history.original.ref || it.rawName==history.original.rawName || it.source==history.original.source } })
        disposedInputs.forEach { it.validate(jobs) }
        managedInputs.forEach { it.validate(jobs) }
        for(job in jobs)if(job.request is OperationRequest.Copy&&job.items.any{it.editorInput!=null}){
            val input=checkNotNull(job.items.single().editorInput)
            require(job.request.sources==listOf(SourceObject(input.location,input.evidence)))
            require((managedInputs+disposedInputs.map{it.original}).single{it.jobId==job.id}.source==job.request.sources.single())
        }
    }
}
