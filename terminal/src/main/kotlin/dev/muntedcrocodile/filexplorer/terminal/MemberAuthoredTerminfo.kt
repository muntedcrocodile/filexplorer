// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.security.MessageDigest

/** Original selected data only. A standard TERM name does not claim full xterm/SSH compatibility. */
internal object SelectedTerminfo {
    const val SOURCE="f8fcf41e57f88fd09e115aafdb97d704b60019e64a6c84e0e1b87a2f279da911"
    const val COMPILED="8958dfd2e04f5f819ff72977469f5149a642e4b40c9037267bc6d92525ae1084"
    const val MANIFEST="c052bfaeec858f03209cefaff6196d84ad5c84ccf9e6a2d3efb12dada814b467"
    const val GENERATION="$SOURCE-$COMPILED-ti32v1"
    fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt()and 255)}
    fun validate(manifest:ByteArray,data:ByteArray){
        check(manifest.size<=8192&&data.size==1546&&sha(manifest)==MANIFEST&&sha(data)==COMPILED)
        check(data[0]==0x1e.toByte()&&data[1]==0x02.toByte())
        val expected="FXTERMINFO1\nterm=xterm-256color\nsource=$SOURCE\ncompiled=$COMPILED\nsize=1546\nformat=terminfo32-le-v1\nentry=x/xterm-256color\ngeneration=$GENERATION\n"
        check(manifest.contentEquals(expected.toByteArray(Charsets.UTF_8)))
    }
}

/** Native DATA-only deployment using actual retained members/controls. The logical
 * hint is supplied by the original App source; never filesystem/capability authority. */
internal class MemberAuthoredTerminfo private constructor(private val parent:PrivateIoMember,
    private val hint:Path,private val opening:TerminalMemberStoreOpening,
    private val assets:(String)->InputStream):AutoCloseable {
    private val serial=Any();private var closed=false;private var poisoned=false
    private val root:PrivateIoMember
    private val generations=linkedMapOf<String,Pair<PrivateIoMember,PrivateIoMember>>()
    val binding:PrivateIoStoreBinding
    init {
        check(hint.isAbsolute&&hint.toString().none{it==':'||it=='\n'||it=='\t'}){"Unrepresentable ncurses TERMINFO root"}
        strictUtf8(hint.resolve("terminal-terminfo").resolve(SelectedTerminfo.GENERATION).toString(),4095)
        opening.enter(this)
        binding=opening.owner(parent,"terminal-terminfo.native-lock",this)
        check(opening.probe(parent,"terminal-terminfo.native-anchor.next") is PrivateIoProbe.Missing)
        val anchor=opening.probe(parent,"terminal-terminfo.native-anchor")
        val child=opening.probe(parent,"terminal-terminfo")
        if(anchor is PrivateIoProbe.Missing&&child is PrivateIoProbe.Missing){
            opening.write(parent,"terminal-terminfo.native-anchor.next","terminal-terminfo.native-anchor","INITIALIZING\n".toByteArray())
            root=opening.child(parent,"terminal-terminfo",true);opening.force(parent)
            writeIndex(emptyMap())
            opening.write(parent,"terminal-terminfo.native-anchor.next","terminal-terminfo.native-anchor","READY1\n".toByteArray())
        }else{
            check(anchor is PrivateIoProbe.Present&&child is PrivateIoProbe.Present&&child.type==PrivateIoNodeType.DIRECTORY&&child.mode and 0x1ff==0x1c0)
            check(opening.read(parent,"terminal-terminfo.native-anchor",7).contentEquals("READY1\n".toByteArray()))
            root=opening.child(parent,"terminal-terminfo",false)
        }
        opening.published()
    }
    companion object {
        fun open(parent:PrivateIoMember,hint:Path,assets:(String)->InputStream,retain:(TerminalMemberStoreOpening)->Unit)=
            openOwned(parent,hint,assets,TerminalMemberStoreOpening(TerminalStoreModes.terminfo),retain)
        internal fun openOwned(parent:PrivateIoMember,hint:Path,assets:(String)->InputStream,opening:TerminalMemberStoreOpening,retain:(TerminalMemberStoreOpening)->Unit):MemberAuthoredTerminfo {
            retain(opening)
            try{return MemberAuthoredTerminfo(parent,hint,opening,assets)}catch(original:Throwable){opening.failed(original);throw original}
        }
    }
    private fun writeIndex(records:Map<String,String>){
        val body=("FXTIINDEX1\n"+records.toSortedMap().entries.joinToString(""){"${it.key} ${it.value}\n"}).toByteArray(Charsets.US_ASCII)
        opening.write(root,"index.next","index",body+MessageDigest.getInstance("SHA-256").digest(body))
    }
    private fun index():MutableMap<String,String>{
        check(opening.probe(root,"index.next") is PrivateIoProbe.Missing)
        val data=opening.read(root,"index",8192);check(data.size>=43)
        val body=data.copyOfRange(0,data.size-32)
        check(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(body),data.copyOfRange(data.size-32,data.size)))
        check(body.all{it.toInt() in 0..127})
        val lines=body.toString(Charsets.US_ASCII).split('\n');check(lines.first()=="FXTIINDEX1"&&lines.last()=="")
        val records=linkedMapOf<String,String>()
        for(line in lines.drop(1).dropLast(1)){
            check(records.size<16);val fields=line.split(' ')
            check(fields.size==2&&fields[0].matches(Regex("[a-f0-9]{64}-[a-f0-9]{64}-ti32v1"))&&fields[1] in setOf("ADMITTED","COMMITTED"))
            check(records.put(fields[0],fields[1])==null)
        };return records
    }
    fun prepare():Path=synchronized(serial){
        check(!closed&&!poisoned&&opening.usable())
        try{opening.operation{
            // Capture actual immutable APK/owned host asset stream BEFORE read/close.
            val manifest=opening.asset{assets("manifest.txt")};val data=opening.asset{assets("x/xterm-256color")}
            SelectedTerminfo.validate(manifest,data)
            val records=index();check(records.values.all{it=="COMMITTED"})
            check(opening.names(root).all{it=="index"||it in records})
            val generation=SelectedTerminfo.GENERATION
            val isNew=records[generation]==null
            if(isNew){
                check(records.size<16&&opening.probe(root,generation) is PrivateIoProbe.Missing)
                records[generation]="ADMITTED";writeIndex(records) // BEFORE any final generation CREATE
            }
            val members=generations[generation]?:run{
                check(generations.size<16)
                val directory=opening.child(root,generation,isNew)
                val x=opening.child(directory,"x",isNew)
                (directory to x).also{generations[generation]=it}
            }
            val (directory,x)=members
            if(isNew){
                opening.write(x,"xterm-256color.next","xterm-256color",data)
                opening.write(directory,"manifest.next","manifest.txt",manifest)
                opening.force(x);opening.force(directory);opening.force(root)
                records[generation]="COMMITTED";writeIndex(records)
            }
            check(opening.names(directory).toSet()==setOf("x","manifest.txt")&&opening.names(x)==listOf("xterm-256color"))
            SelectedTerminfo.validate(opening.read(directory,"manifest.txt",8192),opening.read(x,"xterm-256color",8192))
            hint.resolve("terminal-terminfo").resolve(generation)
        }}catch(original:Throwable){poisoned=true;throw original}
    }
    override fun close()=synchronized(serial){
        if(closed)return@synchronized
        if(poisoned)throw IOException("Original selected Native data remains held")
        if(opening.closeResources() is Outcome.Failed)throw IOException("Original selected Native data resources remain held")
        closed=true
    }
}
