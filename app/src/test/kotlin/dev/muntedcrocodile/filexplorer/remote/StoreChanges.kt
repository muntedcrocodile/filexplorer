// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

/** What a finished sign-in stores. */
internal fun ConnectionStore.remember(c: Connection, update: Secrets, save: Boolean) {
    val now = snapshot(c)
    accept(c, now.revision, now.edit, update, if (save) update else Secrets())
}

/** The password is taken away by someone other than a sign-in, so it counts as an edit. */
internal fun ConnectionStore.forgetPassword(id: String) {
    val c = get(id)!!
    forget(c, snapshot(c).revision, setOf(SecretKind.PASSWORD))
    val left = get(id)
    saveEdit(left, left!!, Secrets())
}
