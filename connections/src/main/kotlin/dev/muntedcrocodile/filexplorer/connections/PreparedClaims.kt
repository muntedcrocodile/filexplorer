// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.connections

import java.util.IdentityHashMap
import java.util.Collections

/** Pure bounded ledger. No disk, secrets, callbacks, sockets or service/global timer.
 * Connections serializes current-revision admission; await releases this independent monitor.
 * Direct PreparedConnection.close is observed by resolve/await (at most the bounded wait).
 */
internal class PreparedClaims {
 private class Claim : PreparedClaim { override fun toString()="PreparedClaim([opaque])" }
 private class Watch(var delivered:Long) : PreparedClaimWatch {
  val queue=ArrayDeque<PreparedClaimEvent>();var lost=false
  override fun toString()="PreparedClaimWatch([opaque])"
 }
 private class Member(val actual:PreparedConnection,var phase:PreparedClaimPhase)
 private val monitor=Object()
 private val members=IdentityHashMap<PreparedClaim,Member>()
 private val watches=IdentityHashMap<PreparedClaimWatch,Watch>()
 private var sequence=0L;private var stopped=false;private var broken=false
 companion object {const val MAX_CLAIMS=128;const val MAX_WATCHES=4;const val MAX_EVENTS=128;const val MAX_BATCH=64}
 private fun publish(claim:PreparedClaim,phase:PreparedClaimPhase){
  if(sequence==Long.MAX_VALUE){broken=true;watches.values.forEach{it.lost=true};monitor.notifyAll();return}
  val seq=++sequence
  for(w in watches.values){if(w.lost)continue;if(w.queue.size==MAX_EVENTS)w.lost=true else w.queue.addLast(PreparedClaimEvent(seq,claim,phase))}
  monitor.notifyAll()
 }
 private fun phase(claim:PreparedClaim,m:Member,next:PreparedClaimPhase){if(m.phase!=next){m.phase=next;publish(claim,next)}}
 private fun refresh(){for((claim,m) in members)if(m.phase==PreparedClaimPhase.CURRENT&&m.actual.isClosed)phase(claim,m,PreparedClaimPhase.REVOKED)}
 fun claim(actual:PreparedConnection):PreparedClaim=synchronized(monitor){
  if(stopped||broken)fail(ConnectionCode.CLOSED)
  refresh();members.entries.firstOrNull{it.value.actual===actual}?.let{if(it.value.phase!=PreparedClaimPhase.CURRENT)fail(ConnectionCode.CHANGED);return@synchronized it.key}
  if(members.size>=MAX_CLAIMS)fail(ConnectionCode.LIMIT)
  Claim().also{members[it]=Member(actual,PreparedClaimPhase.CURRENT);publish(it,PreparedClaimPhase.CURRENT)}
 }
 fun resolve(claim:PreparedClaim):PreparedClaimFacts=synchronized(monitor){
  refresh();val m=members[claim]?:fail(ConnectionCode.INVALID)
  PreparedClaimFacts(m.actual.context,m.actual.endpoint,m.phase)
 }
 fun revoke(profileId:String)=synchronized(monitor){for((claim,m)in members)if(m.actual.context.profileId==profileId)phase(claim,m,PreparedClaimPhase.REVOKED)}
 fun invalidateAll()=synchronized(monitor){for((claim,m)in members)phase(claim,m,PreparedClaimPhase.REVOKED)}
 fun release(claim:PreparedClaim)=synchronized(monitor){val m=members[claim]?:fail(ConnectionCode.INVALID);if(m.phase==PreparedClaimPhase.CURRENT)phase(claim,m,PreparedClaimPhase.REVOKED);members.remove(claim);Unit}
 fun watch():PreparedWatchStart=synchronized(monitor){
  if(stopped||broken)fail(ConnectionCode.CLOSED)
  if(watches.size>=MAX_WATCHES)fail(ConnectionCode.LIMIT)
  val w=Watch(sequence);watches[w]=w;PreparedWatchStart(w,sequence)
 }
 fun await(token:PreparedClaimWatch,after:Long,millis:Int):PreparedClaimBatch=synchronized(monitor){
  if(millis !in 0..1000)fail(ConnectionCode.INVALID)
  val w=watches[token]?:fail(ConnectionCode.INVALID)
  if(after!=w.delivered){w.lost=true;fail(ConnectionCode.CONFLICT)}
  refresh()
  if(w.queue.isEmpty()&&!w.lost&&!stopped&&millis>0){
   try{monitor.wait(millis.toLong())}catch(_:InterruptedException){Thread.currentThread().interrupt();fail(ConnectionCode.CLOSED)}
   if(watches[token]!==w)fail(ConnectionCode.INVALID)
   refresh()
  }
  val events=ArrayList<PreparedClaimEvent>(minOf(w.queue.size,MAX_BATCH))
  repeat(minOf(w.queue.size,MAX_BATCH)){events.add(w.queue.removeFirst())}
  if(events.isNotEmpty())w.delivered=events.last().sequence
  PreparedClaimBatch(w.delivered,Collections.unmodifiableList(events),w.lost)
 }
 fun releaseWatch(token:PreparedClaimWatch)=synchronized(monitor){if(watches.remove(token)==null)fail(ConnectionCode.INVALID);monitor.notifyAll();Unit}
 internal fun hasMembers():Boolean=synchronized(monitor){refresh();members.isNotEmpty()||watches.isNotEmpty()}
 fun close()=synchronized(monitor){stopped=true;for((claim,m)in members)phase(claim,m,PreparedClaimPhase.SERVICE_CLOSED);monitor.notifyAll()}
}
