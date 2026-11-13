package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Actual Native binding and three concrete pre-client admissions, no network. */
class BackendJobEffectBindingTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun profileKey():SftpHostKey{
        val bytes=java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}
        return SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(bytes.toByteArray()))
    }
    private fun bind(actual:StorageBackend,member:JobEffectBackendMember):Outcome<Unit> = when(actual){
        is SftpStorageBackend->actual.bindJobEffects(member)
        is SmbStorageBackend->actual.bindJobEffects(member)
        is WebDavStorageBackend->actual.bindJobEffects(member)
        else->error("Concrete fixture backend")
    }
    private suspend fun close(actual:StorageBackend)=when(actual){
        is SftpStorageBackend->actual.closeCanonicalAndJoin()
        is SmbStorageBackend->actual.closeCanonicalAndJoin()
        is WebDavStorageBackend->actual.closeCanonicalAndJoin()
        else->error("Concrete fixture backend")
    }
    @Test fun allConcreteBoundCreatesRefuseMissingScopeBeforeCredentialsOrAnyClient()=runBlocking {
        val root=Files.createTempDirectory("backend-effect-binding-");val gate=PrivateIoGate.open{}
        val member=gate.enrollRoot(root){};val fileLock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
        val store=Any();val owner=Any();val session=JobEffectSession.open(member,member.bindStore(fileLock,store),store,owner){}
        var credentials=0
        val sftp=SftpProfile(RemoteEndpoint(EndpointId("bound-sftp"),RemoteProtocol.SFTP,"example.invalid",22),"test",listOf(profileKey()),SftpCredentials{credentials++;error("No credentials/network")})
        val smb=SmbProfile(RemoteEndpoint(EndpointId("bound-smb"),RemoteProtocol.SMB3,"example.invalid",445,"share"),SmbCredentials{credentials++;error("No credentials/network")})
        val dav=WebDavProfile(RemoteEndpoint(EndpointId("bound-dav"),RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),WebDavCredentials{credentials++;error("No credentials/network")})
        val backends=listOf<StorageBackend>(SftpStorageBackend.configuredCanonical(listOf(sftp)),SmbStorageBackend.configuredCanonical(listOf(smb)),WebDavStorageBackend.configuredCanonical(listOf(dav)))
        try{
            backends.forEach{bind(it,session.registerBackend(it)).ok()};session.start(owner)
            for((index,actual)in backends.withIndex()){
                val endpoint=listOf(sftp.endpoint,smb.endpoint,dav.endpoint)[index]
                val parent=Location.Remote(endpoint,AbsolutePath(if(index==2)"/chosen/"else"/chosen"))
                val observation=PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata(type=Metadata.Reported(EntryType.DIRECTORY)))
                val interpretation=listOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION,ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE,ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)[index]
                val request=ObservedPathCreateRequest(ObservedPathDirectory(parent,observation),"new","operation",interpretation,16,8)
                val result=actual.openCreateObserved(request){fail("No actual output without original execution scope")}
                assertEquals(FailureCode.UNSUPPORTED,(result as Outcome.Failed).failure.code)
                lateinit var use:JobEffectUse;lateinit var scope:Job
                coroutineScope{
                    scope=currentCoroutineContext()[Job]!!;use=session.begin(owner,Any(),JobId("job-$index"),ItemId("item"),scope)
                    val independent=CoroutineScope(SupervisorJob()+Dispatchers.IO)
                    try{val copied=independent.async(use){actual.openCreateObserved(request){fail("Copied scope cannot produce output")}}.await()
                        assertEquals(FailureCode.CHANGED,(copied as Outcome.Failed).failure.code)
                    }finally{independent.cancel()}
                }
                session.publish(owner,use,scope){}.ok() // Controlled callback; no actual job-journal claim.
                assertEquals(0,credentials)
                assertTrue((actual as OwnedIoInspection).inspectOwnedIo().ok().entries.isEmpty())
                val facts=(actual as CanonicalRemoteIoInspection).inspectCanonicalIo().ok();assertTrue(facts.entries.isEmpty());assertTrue(facts.effects.isEmpty())
                close(actual).ok()
            }
            session.close(owner).ok()
        }finally{
            backends.forEach{close(it)};fileLock.close();gate.closeAndJoin().ok()
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }
    @Test fun existingConstructorsDoNotGainBindingFromActualMemberOrPublicFacts()=runBlocking {
        val root=Files.createTempDirectory("legacy-effect-binding-");val gate=PrivateIoGate.open{}
        val member=gate.enrollRoot(root){};val fileLock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
        val store=Any();val owner=Any();val session=JobEffectSession.open(member,member.bindStore(fileLock,store),store,owner){}
        val legacy=listOf<StorageBackend>(SftpStorageBackend(emptyList()),SmbStorageBackend(emptyList()),WebDavStorageBackend(emptyList()))
        try{
            legacy.forEach{assertEquals(FailureCode.UNSUPPORTED,(bind(it,session.registerBackend(it)) as Outcome.Failed).failure.code)}
            session.start(owner);session.close(owner).ok()
        }finally{
            legacy.forEach{(it as AutoCloseable).close()};fileLock.close();gate.closeAndJoin().ok()
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }
    @Test fun allConcreteReservedHooksRunOutsideBackendMonitorsAndRetainPartialBindings()=runBlocking {
        val root=Files.createTempDirectory("backend-effect-hook-");val gate=PrivateIoGate.open{}
        val member=gate.enrollRoot(root){};val fileLock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
        val store=Any();val owner=Any();val session=JobEffectSession.open(member,member.bindStore(fileLock,store),store,owner){}
        var credentials=0
        val sftp=SftpProfile(RemoteEndpoint(EndpointId("hook-sftp"),RemoteProtocol.SFTP,"example.invalid",22),"test",listOf(profileKey()),SftpCredentials{credentials++;error("No credentials/network")})
        val smb=SmbProfile(RemoteEndpoint(EndpointId("hook-smb"),RemoteProtocol.SMB3,"example.invalid",445,"share"),SmbCredentials{credentials++;error("No credentials/network")})
        val dav=WebDavProfile(RemoteEndpoint(EndpointId("hook-dav"),RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),WebDavCredentials{credentials++;error("No credentials/network")})
        val backends=listOf<StorageBackend>(SftpStorageBackend.configuredCanonical(listOf(sftp)),SmbStorageBackend.configuredCanonical(listOf(smb)),WebDavStorageBackend.configuredCanonical(listOf(dav)))
        val inspector=Executors.newSingleThreadExecutor()
        try{
            val memberships=backends.map{session.registerBackend(it).also{m->bind(it,m).ok()}};session.start(owner)
            for((index,actual)in backends.withIndex()){
                val endpoint=listOf(sftp.endpoint,smb.endpoint,dav.endpoint)[index]
                val parent=Location.Remote(endpoint,AbsolutePath(if(index==2)"/chosen/"else"/chosen"))
                val observation=PathObservation("chosen",ObjectEvidence(null,null),EntryMetadata(type=Metadata.Reported(EntryType.DIRECTORY)))
                val interpretation=listOf(ObservedPathInterpretation.SFTP_PATH_RESOLUTION,ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE,ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)[index]
                val request=ObservedPathCreateRequest(ObservedPathDirectory(parent,observation),"new","operation",interpretation,16,8)
                lateinit var use:JobEffectUse;lateinit var scope:Job;var reserved=0;var acknowledged=0
                coroutineScope{
                    scope=currentCoroutineContext()[Job]!!;use=session.begin(owner,Any(),JobId("hook-job-$index"),ItemId("item"),scope)
                    withContext(use){val original=memberships[index].capture(actual).ok()!!
                        original.call(actual,{
                            reserved++
                            inspector.submit<Boolean>{
                                (actual as AutoCloseable).close() // Takes the real backend admission monitor, signals original owners only.
                                val facts=(actual as CanonicalRemoteIoInspection).inspectCanonicalIo().ok()
                                facts.entries.size==1&&facts.effects.size==1
                            }.get(2,TimeUnit.SECONDS).also{assertTrue(it)}
                            throw java.io.IOException("Controlled Root reservation after original entry indexed")
                        },{acknowledged++}){
                            val answer=actual.openCreateObserved(request){fail("No producer after partial reserved hook")}
                            assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(answer as Outcome.Failed).failure.code)
                        }
                    }
                }
                assertEquals(1,reserved);assertEquals(0,acknowledged);assertEquals(0,credentials)
                assertEquals(1,(actual as CanonicalRemoteIoInspection).inspectCanonicalIo().ok().entries.size)
                assertEquals(FailureCode.CONFLICT,(close(actual) as Outcome.Failed).failure.code) // Actual empty owner closed; metadata still original-job held.
                session.publish(owner,use,scope){records->assertEquals(1,records.size);assertTrue(records.single().localRetirementConfirmed);assertNull(records.single().returnedAddress)}.ok()
                assertEquals(1,acknowledged);close(actual).ok()
                assertTrue((actual as OwnedIoInspection).inspectOwnedIo().ok().entries.isEmpty())
            }
            session.close(owner).ok()
        }finally{
            inspector.shutdownNow();backends.forEach{close(it)};fileLock.close();gate.closeAndJoin().ok()
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }
}
