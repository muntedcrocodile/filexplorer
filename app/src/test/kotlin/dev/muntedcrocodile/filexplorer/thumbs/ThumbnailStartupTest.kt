// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailStartupTest {
    private val local = FakeSource()
    private val document = FakeSource()
    private val remote = FakeSource()
    private val names = mapOf<ThumbnailSource, String>(local to "local", document to "document", remote to "remote")

    @Test fun sourcesRegisterInPriorityOrderBeforeInvalidationStarts() {
        val log = mutableListOf<String>()
        ThumbnailStartup.wire(
            register = { log += names.getValue(it) },
            local = { local },
            document = { document },
            remote = { ThumbnailStartup.Remote(remote) { log += "invalidation" } },
        )
        assertEquals(listOf("local", "document", "remote", "invalidation"), log)
    }
}
