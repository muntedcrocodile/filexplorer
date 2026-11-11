// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*

/** Opaque members of the ONE injected actual app authority. Facts alone grant nothing. */
interface SshRoutePermit
interface SshUsePermit
enum class SshRouteAdmissionPhase { PROBING, ACTIVE, NO_NEW_CALLS, CLOSED_HELD }
data class SshRouteFacts(val endpoint:RemoteEndpoint,val phase:SshRouteAdmissionPhase)
enum class SshUseDisposition { LOCAL_NO_SEND, HELD_AUTHENTICATED, UNKNOWN, LOCAL_RETIRED }
/** Actual owned-socket capability, registered once BEFORE IO. No socket/output escape.
 * Issuer must match object identity against that original use; a lookalike cannot retire it. */
class SshLocalRetirement internal constructor(private val socket:OwnedSshSocket) {
 fun canBindBeforeConnect():Boolean=!socket.isConnected&&!socket.outputRevoked()&&socket.rawCloseState()==OwnedSshSocket.RawClose.UNATTEMPTED
 fun confirmed():Boolean=socket.rawCloseConfirmed()
 override fun toString()="SshLocalRetirement([opaque])"
}
interface SshRouteAuthority {
 fun resolveRoute(permit:SshRoutePermit):Outcome<SshRouteFacts>
 /** Match the original PreparedConnection's ACTUAL SftpProfile, never copied facts. */
 fun verifyProfile(permit:SshRoutePermit,profile:SftpProfile):Outcome<Unit>
 fun reserveNewUse(route:SshRoutePermit):Outcome<SshUsePermit>
 fun bindRetirement(use:SshUsePermit,capability:SshLocalRetirement):Outcome<Unit>
 /** Before a possible startup effect; RESERVED becomes STARTING, not successful admission. */
 fun checkStartup(use:SshUsePermit):Outcome<Unit>
 fun completeUse(use:SshUsePermit,disposition:SshUseDisposition,retirement:SshLocalRetirement?=null):Outcome<Unit>
}
