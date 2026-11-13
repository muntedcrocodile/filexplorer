package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
/** Controlled reported close faults around actual Native metadata descriptors.
 * No claim of an actual kernel close error; original session/root custody retained. */
class ManagedTreeInspectionFaultTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 @Test fun beforeAndAfterMetadataCloseFailuresStayInspectableAndHoldOriginalRoot()=runBlocking{
  for(after in listOf(false,true)){
   val root=Files.createTempDirectory("tree-meta-fault-");val gate=PrivateIoGate.open{};val base=gate.enrollRoot(root){}
   val j=base.child("journal",true){};val t=base.child("tree",true){}
   val jl=j.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val tl=t.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
   val catalog=Any();val js=Any();val ts=Any();val context=gate.initializeEvidence{}
   val managed=ManagedContentCatalogSession.open(j,j.bindStore(jl,js),js,catalog,context){}
   val ns=PrivateArchiveTreeNamespace.open(t,t.bindStore(tl,ts),ts,context){};val s=ManagedTreeCatalogSession.open(managed,catalog,ns){}
   val p=ns.begin("output",PrivateArchiveTreeBounds(maxNameBytes=100,maxTotalBytes=1,deadlineNanos=System.nanoTime()+10000000000)){}
   val w=p.file(p.root,"file",1){};w.write(byteArrayOf(7));val file=w.sealAndClose{};val m=p.sealManifest{}.ok()
   var slot=0L;var attempts=0
   try{
    val result=s.inspectNodeOwned(catalog,p,m,file){actual->slot=actual;attempts++;if(after)assertEquals(0,NativePrivateIo.closeSlot0(actual));5}
    assertTrue(result is Outcome.Failed);assertEquals(1,attempts)
    val snapshots=s.inspectNodeOpenings();assertEquals(1,snapshots.size);assertFalse(snapshots.single().closeConfirmed);assertNotNull(snapshots.single().failure)
    assertTrue(gate.closeAndJoin() is Outcome.Failed);assertEquals(1,attempts)
    assertEquals(snapshots,s.inspectNodeOpenings())
   }finally{
    // Exact fixture teardown is NOT later success/retirement of the failed owner.
    for(id in listOf(slot,jl.resource.token,tl.resource.token,t.resource.token,j.resource.token,base.resource.token)){
     val n=NativePrivateIo.closeSlot0(id);assertTrue(n==0||n==9)
    }
    assertEquals(0,NativePrivateIo.closeGate0(gate.nativeId))
    Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
   }
  }
 }
}
