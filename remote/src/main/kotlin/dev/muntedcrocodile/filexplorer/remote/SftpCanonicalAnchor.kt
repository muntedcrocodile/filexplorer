package dev.muntedcrocodile.filexplorer.remote

/** Opaque correlation with one backend's retained actual canonical connection.
 * Construction, type or possession alone grants no App mapping/file authority.
 * The issuing backend and namespace factory must resolve their SAME private member.
 */
class SftpCanonicalAnchor private constructor() {
    internal companion object { fun issue() = SftpCanonicalAnchor() }
    override fun toString() = "SftpCanonicalAnchor(opaque)"
}
