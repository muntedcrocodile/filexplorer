// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.Context
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailSource

/** Factories for the local and document-provider sources. Registration is the caller's job. */
object ThumbnailSources {
    fun local(context: Context): ThumbnailSource = LocalThumbnailSource(AndroidThumbDecoders(context))

    fun document(context: Context): ThumbnailSource =
        DocumentThumbnailSource(ResolverDocumentAccess(context.applicationContext.contentResolver), AndroidThumbDecoders(context))
}
