// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

/** For a connection that must not ask or reject anything, except for what a test overrides. */
internal open class NoSignIn : RemoteCredentials {
    override fun password(c: Connection, retry: Boolean): String = error("Unexpected sign-in")
    override fun privateKey(c: Connection, retry: Boolean): String = error("Unexpected sign-in")
    override fun passphrase(c: Connection, retry: Boolean): String = error("Unexpected sign-in")
    override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean): Unit = error("Unexpected rejection")
    override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean = error("Unexpected sign-in")
}
