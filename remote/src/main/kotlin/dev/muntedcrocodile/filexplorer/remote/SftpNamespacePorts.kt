// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*

interface HelperAdmission
interface HelperReference
enum class HelperReleaseDisposition { RELEASED_REFERENCE, HELD_LIVE, HELD_UNKNOWN }
/** Facts returned ONLY by the ONE actual injected helper issuer resolving a real member.
 * No production helper issuer is installed by this change. */
class HelperNamespaceObservation(val endpoint:RemoteEndpoint,val namespace:NamespaceObservation,nonce:ByteArray){
 private val nonce=nonce.also{require(it.size==32)}.copyOf()
 internal fun nonce()=nonce.copyOf()
 override fun toString()="HelperNamespaceObservation([private facts])"
}
interface HelperAdmissionAuthority {
 fun resolveHelper(member:HelperAdmission,route:SshRoutePermit):Outcome<HelperNamespaceObservation>
 fun retainHelper(member:HelperAdmission):Outcome<HelperReference>
 fun releaseHelper(reference:HelperReference):Outcome<HelperReleaseDisposition>
}
enum class NamespaceJournalPhase { SCOPE_HELD, ADMITTED_BEFORE_CONNECT, STARTUP, WITNESS_FINAL, STREAM_RELEASED, UNKNOWN, LOCAL_RETIRED, SCOPE_RELEASED, CONSUMED, RETIRED, NO_NEW_USES }
/** Private metadata only; never raw terminal input/transcript/credentials. */
data class NamespaceJournalRecord(val id:String,val endpointId:String,val phase:NamespaceJournalPhase,val requestHex:String="",val receiptHex:String="")
/** Actual app-private durable store must be injected before runtime use. This port alone
 * is NOT a journal implementation/durability claim. No in-memory default is supplied. */
interface SshAdmissionJournal { fun persist(record:NamespaceJournalRecord):Outcome<Unit> }
interface SftpWitnessScope
interface SftpNamespaceReport
data class NamespaceCustodyFacts(val id:String,val phase:String,val hasWitness:Boolean,val holdsReference:Boolean)
