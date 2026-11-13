package dev.muntedcrocodile.filexplorer.runtime

import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Negative outer-owner dependency only. It never grants Native data IO, custody,
 * positive admission or a caller Job to an independent producer. Ordinary actual
 * inner resource disposition remains permitted. */
internal class ResidentRecoveryOperation:ThreadContextElement<ResidentRecoveryOperation?>,AbstractCoroutineContextElement(Key){
 companion object Key:CoroutineContext.Key<ResidentRecoveryOperation>{
  private val thread=ThreadLocal<ResidentRecoveryOperation?>()
  fun onThread()=thread.get()
 }
 override fun updateThreadContext(context:CoroutineContext)=thread.get().also{thread.set(this)}
 override fun restoreThreadContext(context:CoroutineContext,oldState:ResidentRecoveryOperation?){thread.set(oldState)}
}
