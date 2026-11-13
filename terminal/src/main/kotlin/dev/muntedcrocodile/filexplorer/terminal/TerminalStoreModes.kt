// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import java.util.IdentityHashMap

/** Negative cross-family descriptor exclusion only. Unknown original constructors
 * remain retained. This does not certify a kernel lock, current shell or recovery. */
internal class TerminalStoreModes {
    private val monitor=Any()
    private val legacy=IdentityHashMap<Any,Any>()
    private val native=IdentityHashMap<Any,Any>()
    private val legacyKeys=IdentityHashMap<Any,String>()
    fun legacy(actual:Any,key:String?=null)=synchronized(monitor){
        check(native.isEmpty()&&legacy.size<64){"Original native terminal metadata remains held"}
        check(key==null||legacyKeys.values.none{it==key}){"Original legacy terminal descriptor key remains held"}
        check(legacy.put(actual,actual)==null);if(key!=null)legacyKeys[actual]=key
    }
    fun native(actual:Any)=synchronized(monitor){
        check(legacy.isEmpty()&&native.size<8){"Original legacy terminal metadata remains held"}
        check(native.put(actual,actual)==null)
    }
    fun releaseLegacy(actual:Any)=synchronized(monitor){check(legacy.remove(actual)===actual);legacyKeys.remove(actual);Unit}
    fun releaseNative(actual:Any)=synchronized(monitor){check(native.remove(actual)===actual)}
    companion object {val owner=TerminalStoreModes();val terminfo=TerminalStoreModes()}
}
