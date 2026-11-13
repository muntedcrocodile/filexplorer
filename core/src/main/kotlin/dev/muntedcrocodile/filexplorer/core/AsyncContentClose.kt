package dev.muntedcrocodile.filexplorer.core

/** Optional lifecycle of an ACTUAL content resource. This is not file identity, a read
 * snapshot, mutation/admission authority, managed-input disposal permission or durability.
 * A legacy synchronous close cannot be forwarded and declared successful owned retirement.
 *
 * The issuer retains the actual opening/task/resources before acquisition/delivery and keeps
 * uncertain closure independently inspectable. abort is a nonblocking signal only. The
 * SAME concrete resource's closeAndJoin joins actual work/known-result callbacks and requires
 * actual single-attempt resource retirement; failed closure remains sticky, never repaired
 * by a second close/no-op/caller receipt or resolving an equal address into another owner.
 * Original caller cancellation remains primary during noncancellable cleanup.
 *
 * Core deliberately provides no default close adapter or dispatcher. Concrete issuers and
 * wrappers preserve this interface only when they implement its real lifetime contract.
 */
interface AsyncContentClose {
    fun abort()
    suspend fun closeAndJoin(): Outcome<Unit>
}

/** Sanitized typed failure; the issuer, not this exception, retains the actual resource. */
class ContentCloseException(val failure: Failure) : IllegalStateException("Actual content retirement unconfirmed")

/** Consumer finalizer, not an owned-retirement receipt for legacy resources.
 * The caller supplies its IO dispatcher and cancellation-safe finally scope. Direct async
 * calls must retain caller ancestry until the issuer checks self/producer retirement.
 * A legacy resource executes only its legacy close, with no owned-success conversion.
 */
suspend fun AutoCloseable.closeContent() {
    if (this is AsyncContentClose) {
        when (val result = closeAndJoin()) {
            is Outcome.Success -> Unit
            is Outcome.Failed -> throw ContentCloseException(result.failure)
        }
    } else close()
}
