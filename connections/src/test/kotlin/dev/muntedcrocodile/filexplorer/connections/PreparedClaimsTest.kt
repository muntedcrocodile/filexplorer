// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.*

class PreparedClaimsTest {
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error(code.name)}
 private fun ConnectionResult<*>.bad(code:ConnectionCode){assertEquals(ConnectionResult.Failed(code),this)}
 private fun fixture(block:(Connections,()->PreparedConnection)->Unit){
  val root=Files.createTempDirectory("prepared-claims-")
  try{Connections.open(root.resolve("private"),ConnectionsTest.TestKeys()).ok().use{s->
   var p=s.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
   ConnectionCredentials("fixture",charArrayOf('x')).use{p=s.replaceCredentials(p.id,p.revision,it).ok()}
   block(s,{s.prepare(p.context).ok()})
  }}finally{root.toFile().deleteRecursively()}
 }
 @Test fun actualMemberForeignClaimLookalikeAndRetirement(){fixture{s,prepare->
  val actual=prepare();val claim=s.claimPrepared(actual).ok();assertSame(claim,s.claimPrepared(actual).ok())
  assertEquals(PreparedClaimPhase.CURRENT,s.resolvePrepared(claim).ok().phase)
  s.resolvePrepared(object:PreparedClaim{}).bad(ConnectionCode.INVALID)
  fixture{foreign,_->foreign.resolvePrepared(claim).bad(ConnectionCode.INVALID);foreign.claimPrepared(actual).bad(ConnectionCode.INVALID)}
  actual.close();assertEquals(PreparedClaimPhase.REVOKED,s.resolvePrepared(claim).ok().phase)
  s.releasePreparedClaim(claim).ok();s.resolvePrepared(claim).bad(ConnectionCode.INVALID)
 }}
 @Test fun revocationCurrentRevisionAndServiceCloseKeepKnownFacts(){fixture{s,prepare->
  val watch=s.watchPreparedClaims().ok();val actual=prepare();val claim=s.claimPrepared(actual).ok()
  val first=s.awaitPreparedClaims(watch.watch,watch.throughSequence,0).ok();assertEquals(1,first.events.size)
  val p=s.list().ok().single();ConnectionCredentials("changed",charArrayOf('q')).use{s.replaceCredentials(p.id,p.revision,it).ok()}
  assertEquals(PreparedClaimPhase.REVOKED,s.resolvePrepared(claim).ok().phase)
  val revoked=s.awaitPreparedClaims(watch.watch,first.throughSequence,0).ok();assertEquals(PreparedClaimPhase.REVOKED,revoked.events.single().phase)
  s.claimPrepared(actual).bad(ConnectionCode.INVALID)
  s.close();assertEquals(PreparedClaimPhase.SERVICE_CLOSED,s.resolvePrepared(claim).ok().phase)
  val closed=s.awaitPreparedClaims(watch.watch,revoked.throughSequence,0).ok();assertEquals(PreparedClaimPhase.SERVICE_CLOSED,closed.events.single().phase)
 }}
 @Test fun batchCursorNeverSkipsQueuedEventsAndLostIsSticky(){fixture{s,prepare->
  val watch=s.watchPreparedClaims().ok()
  repeat(70){s.claimPrepared(prepare()).ok()}
  val a=s.awaitPreparedClaims(watch.watch,watch.throughSequence,0).ok();assertEquals(64,a.events.size);assertEquals(a.events.last().sequence,a.throughSequence)
  val b=s.awaitPreparedClaims(watch.watch,a.throughSequence,0).ok();assertEquals(6,b.events.size);assertFalse(b.lost)
  s.awaitPreparedClaims(watch.watch,a.throughSequence,0).bad(ConnectionCode.CONFLICT)
  assertTrue(s.awaitPreparedClaims(watch.watch,b.throughSequence,0).ok().lost)
 }}
 @Test fun watchOverflowAndBothCapacityBoundsRefuseWithoutEviction(){fixture{s,prepare->
  val watch=s.watchPreparedClaims().ok();repeat(3){s.watchPreparedClaims().ok()};s.watchPreparedClaims().bad(ConnectionCode.LIMIT)
  repeat(128){s.claimPrepared(prepare()).ok()}
  // Existing claims remain available; full never evicts an old claim.
  var p=s.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"another.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
  ConnectionCredentials("other",charArrayOf('q')).use{p=s.replaceCredentials(p.id,p.revision,it).ok()}
  val extra=s.prepare(p.context).ok();s.claimPrepared(extra).bad(ConnectionCode.LIMIT)
  extra.close();val original=s.awaitPreparedClaims(watch.watch,watch.throughSequence,0).ok();assertFalse(original.lost)
  s.close();assertTrue(s.awaitPreparedClaims(watch.watch,original.throughSequence,0).ok().lost)
 }}
 @Test fun boundedWaitDoesNotHoldStoreMonitorOrInvokeCallback(){fixture{s,prepare->
  val watch=s.watchPreparedClaims().ok();val executor=Executors.newSingleThreadExecutor()
  try{val pending=executor.submit(Callable{s.awaitPreparedClaims(watch.watch,watch.throughSequence,1000).ok()})
   val claim=s.claimPrepared(prepare()).ok();val result=pending.get(2,TimeUnit.SECONDS)
   assertSame(claim,result.events.single().claim);assertFalse(result.lost)
  }finally{executor.shutdownNow();assertTrue(executor.awaitTermination(2,TimeUnit.SECONDS))}
 }}
}
