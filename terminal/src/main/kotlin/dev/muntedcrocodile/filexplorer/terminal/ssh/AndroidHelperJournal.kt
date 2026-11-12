// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Stores Application Context + an already retained opening owner only. NO constructor
 * filesystem access/launch. There is no public File/Location/root override. */
internal class AndroidHelperJournal(context:Context,private val openings:HelperJournalOpeningOwner) {
    private val app=checkNotNull(context.applicationContext)
    private val mutex=Mutex()
    @Volatile private var attempted=false
    private var result:Outcome<FileHelperJournal>?=null
    @Volatile private var rootFailure:Throwable?=null // original root preparation failure kept, never printed
    suspend fun requestedOpen():Outcome<FileHelperJournal> =withContext(NonCancellable+Dispatchers.IO){mutex.withLock{
        result?.let{return@withLock it}
        if(attempted)return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Private helper root opening remains held"))
        attempted=true // actual root-opening custody predates Context/FS acquisition
        try{
            check(!app.isDeviceProtectedStorage)
            val parent=app.noBackupFilesDir
            val actual=Os.lstat(parent.path)
            check(OsConstants.S_ISDIR(actual.st_mode)&&actual.st_uid==Process.myUid())
            when(val opened=openings.open(parent.toPath())){
                is HelperJournalOpenResult.Ready->Outcome.Success(opened.journal)
                is HelperJournalOpenResult.Held->Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual helper journal opening resources/state held"))
                is HelperJournalOpenResult.RefusedNoAllocation->Outcome.Failed(Failure(FailureCode.IO,"Private helper opening capacity refused"))
            }.also{result=it}
        }catch(failure:Throwable){
            rootFailure=failure
            // Root preparation is retained here; no invented acquired-channel/lock record.
            Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Private Android helper root preparation held")).also{result=it}
        }
    }}
    fun rootPreparationHeld():Boolean=attempted&&rootFailure!=null
}
