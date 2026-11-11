package dev.muntedcrocodile.filexplorer.archives

import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.*
import java.nio.file.attribute.*
import java.time.Instant

/** Host-only real filesystem adapter. SecureDirectoryStream pins IO/unlink parents.
 * Java exposes no mkdirat: mkdir checks its private advertised parent before/after using
 * Files.createDirectory. This is host evidence, NOT Android FD mkdir/runtime proof. */
internal object NioPrivateTrees:PrivateTreeFactory {
    private fun stat(a:PosixFileAttributes)=PrivateNodeStat(a.fileKey()?.toString()?:reject(ArchiveCode.UNSUPPORTED),a.isDirectory,a.isRegularFile,
        PosixFilePermission.entries.filter{it in a.permissions()}.fold(0){n,p->n or (1 shl (8-p.ordinal))},a.lastModifiedTime().toInstant(),a.size())
    override fun open(path:Path,resources:PrivateTreeResources):PrivateTreeDirectory {
        val lease=PrivateTreeDescriptors.acquire()
        val stream=try{Files.newDirectoryStream(path)}catch(failure:Throwable){lease.release();throw failure}
        if(stream !is SecureDirectoryStream<Path>){stream.close();lease.release();reject(ArchiveCode.UNSUPPORTED)}
        val core=Core(stream,path,lease,resources);resources.acquired(core)
        return Directory(core)
    }
    private class Core(val stream:SecureDirectoryStream<Path>,val path:Path,val lease:PrivateTreeDescriptors.Lease,val resources:PrivateTreeResources):PrivateTreeHandle {
        var refs=1;private var closed=false
        override val stat get()=stat(stream.getFileAttributeView(PosixFileAttributeView::class.java).readAttributes())
        fun retain(){check(!closed);refs++}
        fun release(){refs--;if(refs==0)close()}
        override fun close(){if(!closed){stream.close();closed=true;lease.release();resources.released(this)}}
        fun attrs(name:String)=stream.getFileAttributeView(Paths.get(name),PosixFileAttributeView::class.java,LinkOption.NOFOLLOW_LINKS)
        fun checkedPath(){if(Files.isSymbolicLink(path)||stat(Files.readAttributes(path,PosixFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)).key!=stat.key)reject(ArchiveCode.ATTENTION)}
    }
    private class Directory(private val core:Core):PrivateTreeDirectory {
        override val path get()=core.path
        private var closed=false
        override val stat get()=core.stat
        private fun name(raw:String):Path {if(safeName(raw,ArchiveLimits()).size!=1)reject(ArchiveCode.UNSAFE);return Paths.get(raw)}
        override fun names(maximum:Int,checkpoint:()->Unit):Set<String> {
            // SecureDirectoryStream's iterator is single-use: open a fresh relative '.' view.
            val lease=PrivateTreeDescriptors.acquire()
            val stream=try{core.stream.newDirectoryStream(Paths.get("."),LinkOption.NOFOLLOW_LINKS)}catch(failure:Throwable){lease.release();throw failure}
            val temporary=Core(stream,path,lease,core.resources);core.resources.acquired(temporary)
            temporary.use{val result=LinkedHashSet<String>();for(p in it.stream){checkpoint();if(p!=Paths.get(p.toString()))reject(ArchiveCode.UNSAFE);if(result.size>=maximum)reject(ArchiveCode.LIMIT);if(!result.add(p.fileName.toString()))reject(ArchiveCode.UNSAFE)};return result}
        }
        override fun stat(rawName:String):PrivateNodeStat?=try{stat(core.attrs(name(rawName).toString()).readAttributes())}catch(_:NoSuchFileException){null}
        override fun mkdir(rawName:String):PrivateTreeDirectory {
            name(rawName);core.checkedPath()
            Files.createDirectory(path.resolve(rawName),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            core.checkedPath();return openDirectory(rawName)
        }
        override fun openDirectory(rawName:String):PrivateTreeDirectory {
            val lease=PrivateTreeDescriptors.acquire()
            val stream=try{core.stream.newDirectoryStream(name(rawName),LinkOption.NOFOLLOW_LINKS)}catch(failure:Throwable){lease.release();throw failure}
            val child=Core(stream,path.resolve(rawName),lease,core.resources);core.resources.acquired(child);return Directory(child)
        }
        private fun file(rawName:String,create:Boolean):PrivateTreeFile {
            val relative=name(rawName);val lease=PrivateTreeDescriptors.acquire();core.retain()
            val options=if(create)setOf(StandardOpenOption.CREATE_NEW,StandardOpenOption.READ,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)else setOf(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)
            val channel=try{core.stream.newByteChannel(relative,options,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))}catch(failure:Throwable){lease.release();core.release();throw failure}
            val file=File(core,rawName,channel,lease);core.resources.acquired(file);return file
        }
        override fun createFile(rawName:String)=file(rawName,true)
        override fun openFile(rawName:String)=file(rawName,false)
        override fun unlink(rawName:String,directory:Boolean){if(directory)core.stream.deleteDirectory(name(rawName))else core.stream.deleteFile(name(rawName))}
        override fun sync(){
            val lease=PrivateTreeDescriptors.acquire()
            val channel=try{core.stream.newByteChannel(Paths.get("."),setOf(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS))}catch(failure:Throwable){lease.release();throw failure}
            val sync=object:PrivateTreeHandle {
                private var done=false
                override val stat get()=core.stat
                override fun close(){if(!done){channel.close();done=true;lease.release();core.resources.released(this)}}
            }
            core.resources.acquired(sync)
            sync.use{(channel as FileChannel).force(true)}
        }
        override fun mode(value:Int){core.stream.getFileAttributeView(PosixFileAttributeView::class.java).setPermissions(permissions(value))}
        override fun modified(value:Instant){core.stream.getFileAttributeView(BasicFileAttributeView::class.java).setTimes(FileTime.from(value),null,null)}
        override fun close(){if(!closed){closed=true;core.release()}}
    }
    private fun permissions(mode:Int)=PosixFilePermission.entries.filterTo(linkedSetOf()){mode and (1 shl (8-it.ordinal))!=0}
    private class File(private val core:Core,private val name:String,private val channel:SeekableByteChannel,private val lease:PrivateTreeDescriptors.Lease):PrivateTreeFile {
        private var channelClosed=false;private var released=false
        override val stat get()=stat(core.attrs(name).readAttributes())
        override fun write(bytes:ByteArray,offset:Int,length:Int){val buffer=java.nio.ByteBuffer.wrap(bytes,offset,length);while(buffer.hasRemaining())if(channel.write(buffer)<=0)error("Private test write failed")}
        override fun sync(){(channel as FileChannel).force(true)}
        override fun mode(value:Int){core.attrs(name).setPermissions(permissions(value))}
        override fun modified(value:Instant){core.attrs(name).setTimes(FileTime.from(value),null,null)}
        override fun close(){if(!channelClosed){channel.close();channelClosed=true};if(!released){released=true;lease.release();core.resources.released(this);core.release()}}
    }
}
