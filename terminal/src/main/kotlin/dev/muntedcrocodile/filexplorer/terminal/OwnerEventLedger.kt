// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.OwnerEvent
import java.io.IOException

/** One ordered history, bounded observers; wakeups may conflate, facts never silently do. */
internal class OwnerEventLedger {
    private val events = ArrayDeque<OwnerEvent>()
    private val readers = mutableMapOf<Long, Long>()
    private var readerSerial = 0L
    private var cursor = 0L
    @Synchronized fun append(make: (Long) -> OwnerEvent): OwnerEvent {
        val delivered = readers.values.minOrNull() ?: 0
        while (events.size >= 127 && events.first().cursor <= delivered) events.removeFirst()
        if (events.size >= 127) throw IOException("Owner ingress capacity; explicit loss required")
        return make(++cursor).also { events.addLast(it) }
    }
    @Synchronized fun lost(make: (Long) -> OwnerEvent): OwnerEvent? {
        if (events.size >= 128) return null
        return make(++cursor).also { events.addLast(it) }
    }
    @Synchronized fun register(after: Long): Long {
        if (readers.size >= 8 || after < 0 || after > cursor || events.firstOrNull()?.cursor?.let { after < it - 1 } == true)
            throw IOException("Owner event cursor gap/observer capacity")
        return (++readerSerial).also { readers[it] = after }
    }
    @Synchronized fun next(reader: Long): OwnerEvent? {
        val after = readers[reader] ?: throw IOException("Retired event observer")
        return events.firstOrNull { it.cursor > after }
    }
    @Synchronized fun delivered(reader: Long, event: OwnerEvent) {
        if (readers[reader] != event.cursor - 1) throw IOException("Noncontiguous owner delivery")
        readers[reader] = event.cursor
    }
    @Synchronized fun release(reader: Long) { readers.remove(reader) }
}
