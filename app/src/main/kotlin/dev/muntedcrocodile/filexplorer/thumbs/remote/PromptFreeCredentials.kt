// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.RemoteCredentials
import dev.muntedcrocodile.filexplorer.remote.Secrets
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Credentials for thumbnail sessions: only secrets the store already holds for this exact
 * profile identity (saved, or entered earlier this app session), one attempt, no prompts.
 * Never trusts a new host key, never retries a rejected secret, never forgets or saves anything.
 * Anything that would need the user fails with AUTH, which the borrower turns into "no session".
 *
 * Tracks, per connection, whether a secret went out in a sign-in that has not yet succeeded
 * ([signingIn]): a failure in that window (a disconnect after a wrong password, a lockout
 * reported as a connection error) counts as a refusal, not a network error. WebDAV takes its
 * password when the session opens but sends it only once the server asks, which may be much
 * later; until a request that carried it succeeds the session is [unproven].
 */
class PromptFreeCredentials(private val secretsOf: (Connection) -> Secrets) : RemoteCredentials {
    /** [ConnectionStore]'s identity-bound lookup: fails when [Connection]'s endpoint no longer matches. */
    constructor(store: ConnectionStore) : this({ c -> store.secrets(c) })

    private val sent = ConcurrentHashMap.newKeySet<String>()
    private val unproven = ConcurrentHashMap.newKeySet<String>()

    override fun password(c: Connection, retry: Boolean): String =
        if (retry) refuse() else hand(c, secretsOf(c).password)

    override fun privateKey(c: Connection, retry: Boolean): String =
        if (retry) refuse() else hand(c, secretsOf(c).privateKey)

    override fun passphrase(c: Connection, retry: Boolean): String =
        if (retry) refuse() else hand(c, secretsOf(c).passphrase)

    override fun authenticated(c: Connection) {
        unproven.remove(c.id)
        settled(c.id)
    }

    override fun sendingPassword(c: Connection) {
        sent.add(c.id)
    }

    /** A secret went out for [connectionId], and nothing has succeeded since. */
    fun signingIn(connectionId: String): Boolean = connectionId in sent

    /** [connectionId]'s WebDAV session is open, but no request has shown its password to be right. */
    fun unproven(connectionId: String): Boolean = connectionId in unproven

    /** The attempt is over (signed in, a file opened, or a new attempt starts). */
    fun settled(connectionId: String) {
        sent.remove(connectionId)
    }

    private fun hand(c: Connection, secret: String?): String {
        if (secret == null) refuse()
        if (c.protocol == Protocol.WEBDAV) unproven.add(c.id) else sent.add(c.id)
        return secret
    }

    /** A thumbnail never changes what the user saved. */
    override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = Unit

    /** Only a key the user already pinned is accepted (the session checks it); never ask. */
    override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean = false

    private fun refuse(): Nothing = throw FsException(FsError.AUTH, REFUSED)

    companion object {
        const val REFUSED = "Not signed in: thumbnails never ask for credentials"
    }
}
