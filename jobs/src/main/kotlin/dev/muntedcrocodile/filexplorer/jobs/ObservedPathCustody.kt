package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*

enum class ObservedPathCustodyOperation { COPY, CREATE, RENAME, REPLACE_CONTENT }
enum class ObservedPathCustodyPersistence { PERSISTENCE_UNCONFIRMED }
/** Current-process diagnostic custody only. This is neither a durable receipt nor permission
 * to retry/write/delete/adopt this address. Keep the actual engine owner to inspect it. */
data class ObservedPathCustody(val job: JobId, val item: ItemId, val operation: ObservedPathCustodyOperation,
    val backendId: String, val operationId: String, val location: Location, val observation: PathObservation?, val persistence: ObservedPathCustodyPersistence = ObservedPathCustodyPersistence.PERSISTENCE_UNCONFIRMED,
    val interpretation: ObservedPathInterpretation = ObservedPathInterpretation.REPORTED_REGULAR_FILE)
data class ObservedPathCustodySnapshot(val entries: List<ObservedPathCustody>, val truncated: Boolean)
