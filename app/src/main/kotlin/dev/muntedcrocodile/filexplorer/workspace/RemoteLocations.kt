// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Connection

internal tailrec fun Location.remoteOrigin(): Location.Remote? = when (this) {
    is Location.Remote -> this
    is Location.Archive -> container.remoteOrigin()
    else -> null
}

/** Only after explicit confirmation. Preserve member paths but replace the endpoint label and identity. */
internal fun Location.rebound(profile: Connection): Location = when (this) {
    is Location.Archive -> copy(container = container.rebound(profile))
    is Location.Remote -> {
        require(profile.id == connectionId)
        copy(label = profile.address, fingerprint = profile.fingerprint)
    }
    else -> error("Not a remote location")
}

/**
 * [this] with its remote origin moved from [from]'s identity to [to]'s; other locations are unchanged.
 * A missing (legacy) fingerprint proves nothing, so a legacy entry moves only when it was saved under
 * the same address ([Location.Remote.label]) that the user confirmed for [from].
 */
internal fun Location.reboundFrom(from: Location.Remote, to: Location.Remote): Location = when (this) {
    is Location.Archive -> copy(container = container.reboundFrom(from, to))
    is Location.Remote ->
        if (sameIdentity(from) && to.connectionId == connectionId) copy(label = to.label, fingerprint = to.fingerprint)
        else this
    else -> this
}

private fun Location.Remote.sameIdentity(other: Location.Remote) = connectionId == other.connectionId &&
    if (other.fingerprint == null) fingerprint == null && label == other.label else fingerprint == other.fingerprint
