// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.RemoteCredentials
import dev.muntedcrocodile.filexplorer.remote.Secrets
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey

/**
 * Credentials for thumbnail sessions: only secrets the store already holds for this exact
 * profile identity (saved, or entered earlier this app session), one attempt, no prompts.
 * Never trusts a new host key, never retries a rejected secret, never forgets or saves anything.
 * Anything that would need the user fails with AUTH, which the borrower turns into "no session".
 */
class PromptFreeCredentials(private val secretsOf: (Connection) -> Secrets) : RemoteCredentials {
    /** [ConnectionStore]'s identity-bound lookup: fails when [Connection]'s endpoint no longer matches. */
    constructor(store: ConnectionStore) : this({ c -> store.secrets(c) })

    override fun password(c: Connection, retry: Boolean): String =
        if (retry) refuse() else secretsOf(c).password ?: refuse()

    override fun privateKey(c: Connection, retry: Boolean): String =
        if (retry) refuse() else secretsOf(c).privateKey ?: refuse()

    override fun passphrase(c: Connection, retry: Boolean): String =
        if (retry) refuse() else secretsOf(c).passphrase ?: refuse()

    /** A thumbnail never changes what the user saved. */
    override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = Unit

    /** Only a key the user already pinned is accepted (the session checks it); never ask. */
    override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean = false

    private fun refuse(): Nothing = throw FsException(FsError.AUTH, REFUSED)

    companion object {
        const val REFUSED = "Not signed in: thumbnails never ask for credentials"
    }
}
