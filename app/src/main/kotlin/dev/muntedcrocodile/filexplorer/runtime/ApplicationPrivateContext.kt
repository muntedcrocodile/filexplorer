package dev.muntedcrocodile.filexplorer.runtime

import android.app.Application
import android.os.Process
import dev.muntedcrocodile.filexplorer.FileXplorerApplication
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.IdentityHashMap

/** Powerless responsive facts, no private path/UID/root/store or admission capability. */
data class ApplicationPrivateContextSnapshot(val phase:String,val factsFrozen:Boolean,val nativeOpeningRetained:Boolean)

/** Original actual Application identity, captured without invoking filesystem getters.
 * Public copied ApplicationInfo/UID/path facts alone never join this private registry.
 * No Context.getNoBackupFilesDir/getDataDir, canonicalization or lexical alias fallback. */
internal class ApplicationPrivateContext private constructor(private val application:Application) {
    private class Frozen(val packageName:String,val uid:Int,val dataDir:String)
    private val monitor=Any()
    @Volatile private var phase="CAPTURED"
    private var frozen:Frozen?=null
    private var nativeOpening:PrivateIoAndroidRootOpening?=null
    private var actualGate:PrivateIoGate?=null
    private var actualMember:PrivateIoMember?=null
    fun snapshot()=synchronized(monitor){ApplicationPrivateContextSnapshot(phase,frozen!=null,nativeOpening!=null)}
    private fun freeze():Frozen {
        synchronized(monitor){check(phase=="CAPTURED");phase="FREEZING"}
        try{
            // Selected ContextImpl/LoadedApk getters below read flags/package fields only.
            // getDataDir is deliberately NOT called: selected source even stats res.exists().
            check(application.applicationContext===application)
            val info=application.applicationInfo
            val packageName=application.packageName
            check(info.packageName==packageName&&packageName=="dev.muntedcrocodile.filexplorer")
            val device=application.isDeviceProtectedStorage
            val uid=info.uid;check(uid==Process.myUid())
            val data=if(device)checkNotNull(info.deviceProtectedDataDir) else checkNotNull(info.dataDir)
            // This Application manifest has no default-to-device-protected mode. Normal
            // storage uses its public dataDir; neither credentialProtectedDataDir nor
            // isCredentialProtectedStorage is in the public SDK, so no reflection/guess.
            // An ambiguous default is refused instead of silently selecting another root.
            if(!device&&info.deviceProtectedDataDir!=null)check(data!=info.deviceProtectedDataDir)
            require(packageName.length in 1..255&&data.length in 1..4096&&data[0]=='/')
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(data))
            return Frozen(packageName,uid,data).also{synchronized(monitor){check(frozen==null);frozen=it;phase="FROZEN"}}
        }catch(primary:Throwable){phase="HELD_CONTEXT";throw primary}
    }
    fun enroll(gate:PrivateIoGate):PrivateIoMember {
        val facts=freeze()
        synchronized(monitor){check(actualGate==null);actualGate=gate;phase="ENROLLING"}
        try{
            val member=gate.enrollAndroidApplicationRoot(facts.packageName,facts.uid,facts.dataDir){opening->
                synchronized(monitor){check(nativeOpening==null);nativeOpening=opening} // BEFORE native path IO
            }
            synchronized(monitor){check(actualMember==null);actualMember=member;phase="BOUND"}
            return member
        }catch(primary:Throwable){phase="HELD_NATIVE";throw primary}
    }
    /** Original source binding, not caller triples. Capture callback/terminal owner
     * stays under this actual Application cohort before store validation or FS. */
    suspend fun bindTerminals(gate:PrivateIoGate,parent:PrivateIoMember,binding:PrivateIoStoreBinding,root:Any,
        retain:(dev.muntedcrocodile.filexplorer.terminal.TerminalPrivateStoreOpening)->Unit):ApplicationTerminals {
        synchronized(monitor){check(phase=="BOUND"&&actualGate===gate&&actualMember===parent&&frozen!=null&&nativeOpening!=null)}
        val terminals=ApplicationTerminals.get(application)
        terminals.bindPrivateStores(application,gate,parent,binding,root,originalNoBackupPath(),retain)
        return terminals
    }
    /** Hint solely for still-legacy PRIVATE factories, AFTER native accepted this source.
     * Not a user Location, canonical substitute, current inode/graph or read authority. */
    fun originalNoBackupPath():Path = synchronized(monitor){
        check(phase=="BOUND"&&actualGate!=null&&actualMember!=null&&nativeOpening!=null)
        Path.of(checkNotNull(frozen).dataDir).resolve("no_backup")
    }
    companion object {
        private val registry=IdentityHashMap<Application,ApplicationPrivateContext>()
        fun capture(actual:Application):ApplicationPrivateContext = synchronized(registry){
            check(actual is FileXplorerApplication)
            registry[actual]?:run{check(registry.isEmpty());ApplicationPrivateContext(actual).also{registry[actual]=it}}
        }
    }
}
