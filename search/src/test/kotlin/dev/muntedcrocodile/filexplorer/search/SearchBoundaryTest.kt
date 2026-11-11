package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.concurrent.*

class SearchBoundaryTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed ${failure.code}")}
 private inner class Fixture:AutoCloseable{
  val path=Files.createTempDirectory("chosen-search-root-");val disk=DiskFixture();val files:FileWorkspace=BackendFileWorkspace(BackendRegistry(listOf(disk)))
  val root get()=disk.location(path)
  fun file(name:String,body:String="needle")=disk.location(Files.writeString(path.resolve(name),body))
  suspend fun chosen()=files.inspect(root).ok().let{SourceObject(it.location,it.evidence)}
  override fun close(){path.toFile().deleteRecursively()}
 }
 @Test fun chosenRootChangeOrAddressMismatchRefusesBeforeListingOrContent()=runBlocking{Fixture().use{f->
  f.file("old");val source=f.chosen();f.file("later")
  val result=SearchService(f.files).search(source,SearchRequest(f.root,content=LiteralContentQuery("needle"))){} as Outcome.Failed
  assertEquals(FailureCode.CHANGED,result.failure.code);assertEquals(0,f.disk.listedEntries);assertEquals(0,f.disk.reads)
  val mismatch=SearchService(f.files).search(source,SearchRequest(f.disk.location(f.path.parent))){} as Outcome.Failed
  assertEquals(FailureCode.INVALID_INPUT,mismatch.failure.code);assertEquals(0,f.disk.listedEntries)
 }}
 @Test fun originalChosenRootPendingEvidenceRejectsLaterMetadataChangeWithoutRefreshingAuthority()=runBlocking{Fixture().use{f->
  f.file("file");val source=f.chosen();var inspections=0
  val changed=object:FileWorkspace by f.files{
   override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{val actual=f.files.inspect(location).ok();return Outcome.Success(if(location==f.root&&++inspections>1)actual.copy(evidence=source.expected.copy(sizeBytes=Metadata.Reported(999999L)))else actual)}
  }
  val events=ArrayList<SearchEvent>();val result=SearchService(changed).search(source,SearchRequest(f.root)){events+=it}.ok()
  assertFalse(result.complete);assertEquals(0,f.disk.listedEntries);assertTrue(events.filterIsInstance<SearchEvent.Incomplete>().any{it.issue.code==SearchIssueCode.CHANGED_SOURCE})
 }}
 @Test fun actualRootMutationDuringListingIsIncompleteAndWeakRemainsNamesOnly()=runBlocking{Fixture().use{f->
  f.file("file");val source=f.chosen();f.disk.afterList={if(it==f.root)f.file("new")}
  val events=ArrayList<SearchEvent>();assertFalse(SearchService(f.files).search(source,SearchRequest(f.root)){events+=it}.ok().complete)
  assertTrue(events.filterIsInstance<SearchEvent.Incomplete>().any{it.issue.code==SearchIssueCode.CHANGED_SOURCE})
  f.disk.afterList=null;f.disk.weak=true;val weak=f.chosen()
  assertTrue(SearchService(f.files).search(weak,SearchRequest(f.root)){}.ok().complete)
  val weakEvents=ArrayList<SearchEvent>();assertFalse(SearchService(f.files).search(weak,SearchRequest(f.root,content=LiteralContentQuery("needle"))){weakEvents+=it}.ok().complete)
  assertEquals(0,f.disk.reads);assertTrue(weakEvents.filterIsInstance<SearchEvent.Incomplete>().any{it.issue.code==SearchIssueCode.WEAK_CONTENT_EVIDENCE})
 }}
 @Test fun invalidCountsCloseActualReaderBeforeProgressAndStopAllLaterContentAndListingContinuation()=runBlocking{
  for(count in listOf(-2,0,5,Int.MAX_VALUE)){Fixture().use{f->
   f.file("first");f.file("second");f.file("third");val source=f.chosen();var opens=0;var closed=0;var actualReads=0
   val bad=object:FileWorkspace by f.files{
    override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{
     opens++;val actual=f.files.openRead(location,expected,offsetBytes).ok();return Outcome.Success(object:ContentReader{
      override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int{actualReads++;actual.read(buffer,offset,length);return count}
      override fun close(){closed++;actual.close()}
     })
    }
   }
   val events=ArrayList<SearchEvent>();val summary=SearchService(bad).search(source,SearchRequest(f.root,content=LiteralContentQuery("needle"))){events+=it}.ok()
   assertFalse(summary.complete);assertEquals(1L,summary.visitedItems);assertEquals(0L,summary.observedContentBytes);assertEquals(1,opens);assertEquals(1,closed);assertEquals(1,actualReads)
   assertTrue(events.none{it is SearchEvent.ContentProgress});assertEquals(SearchIssueCode.CONTENT_READ,events.filterIsInstance<SearchEvent.Incomplete>().single().issue.code)
   assertTrue(events.last() is SearchEvent.Finished)
  }}
 }
 @Test fun earlierRealMatchSurvivesInvalidLaterReaderWithoutFakeCompletion()=runBlocking{Fixture().use{f->
  f.file("a","needle");f.file("b","needle");val source=f.chosen();var ordinal=0;var closed=0
  val bad=object:FileWorkspace by f.files{override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{val actual=f.files.openRead(location,expected,offsetBytes).ok();val index=++ordinal;return Outcome.Success(object:ContentReader{override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int{val n=actual.read(buffer,offset,length);return if(index==2)length+1 else n};override fun close(){closed++;actual.close()}})}}
  val events=ArrayList<SearchEvent>();val summary=SearchService(bad).search(source,SearchRequest(f.root,content=LiteralContentQuery("needle"))){events+=it}.ok()
  assertEquals(1,events.filterIsInstance<SearchEvent.Match>().size);assertFalse(summary.complete);assertEquals(2,closed);assertTrue(summary.observedContentBytes>0)
 }}
 private class CallerSet(private val name:String,private val mutated:CountDownLatch):AbstractMutableSet<EntryType>(){
  private val values=linkedSetOf(EntryType.REGULAR_FILE)
  override val size get()=synchronized(values){values.size}
  override fun add(element:EntryType)=synchronized(values){values.add(element)}
  override fun clear()=synchronized(values){values.clear()}
  override fun iterator():MutableIterator<EntryType>{if(!Thread.currentThread().name.startsWith(name))check(mutated.await(5,TimeUnit.SECONDS));return synchronized(values){values.toMutableList().iterator()}}
 }
 @Test fun bothPublicOverloadsOwnCallerSetBeforeQueuedMutationAndIoDispatch()=runBlocking{
  for(bound in listOf(false,true)){Fixture().use{f->
   f.file("file");Files.createDirectory(f.path.resolve("directory"));val source=f.chosen();val mutated=CountDownLatch(1);val name="search-caller-$bound"
   val executor=Executors.newSingleThreadExecutor{r->Thread(r,name)};val dispatcher=executor.asCoroutineDispatcher();val types=CallerSet(name,mutated)
   try{
    val request=SearchRequest(f.root,filters=MetadataFilters(types=types));val events=ArrayList<SearchEvent>()
    val search=async(dispatcher){if(bound)SearchService(f.files).search(source,request){events+=it}.ok()else SearchService(f.files).search(request){events+=it}.ok()}
    val mutation=async(dispatcher){types.clear();types.add(EntryType.DIRECTORY);mutated.countDown()};mutation.await();assertTrue(search.await().complete)
    assertEquals(listOf("file"),events.filterIsInstance<SearchEvent.Match>().map{it.value.entry.rawName})
   }finally{mutated.countDown();dispatcher.close();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS))}
  }}
 }
}
