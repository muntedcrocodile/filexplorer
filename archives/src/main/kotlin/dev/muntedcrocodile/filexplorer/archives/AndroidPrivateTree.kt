package dev.muntedcrocodile.filexplorer.archives

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.*
import android.system.StructStat
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.time.Instant

/** Public Android FD APIs, no reflection/hidden fd accessor. /proc aliases refer ONLY to
 * held private descriptors; children open NOFOLLOW, and unlink never follows a leaf link.
 * stat+unlink is CHECKED, not an atomic identity-conditional syscall. */
internal object AndroidPrivateTrees : PrivateTreeFactory {
    private fun observe(s:StructStat)=PrivateNodeStat("${s.st_dev}:${s.st_ino}",s.st_mode and S_IFMT==S_IFDIR,s.st_mode and S_IFMT==S_IFREG,s.st_mode and 0xfff,Instant.ofEpochSecond(s.st_mtim.tv_sec,s.st_mtim.tv_nsec),s.st_size)
    private fun open(path:Path,directory:Boolean,flags:Int,resources:PrivateTreeResources,mode:Int=0):Native {
        val lease=PrivateTreeDescriptors.acquire()
        val fd=try{Os.open(path.toString(),flags or O_NOFOLLOW or O_CLOEXEC or O_NONBLOCK,mode)}catch(failure:Throwable){lease.release();throw failure}
        // Register the actual descriptor before any further fallible IO/dup/stat.
        val native=Native(fd,lease,resources)
        resources.acquired(native)
        try {
            val actual=native.stat
            if(if(directory)!actual.directory else !actual.regular)reject(ArchiveCode.UNSAFE)
            return native
        }catch(failure:Throwable){cleanupAfterFailure(failure){native.close()};throw failure}
    }
    override fun open(path:Path,resources:PrivateTreeResources):PrivateTreeDirectory=Directory(path,open(path,true,O_RDONLY,resources),resources)
    private class Native(val fd:java.io.FileDescriptor,val lease:PrivateTreeDescriptors.Lease,val resources:PrivateTreeResources):PrivateTreeHandle {
        private var parcel:ParcelFileDescriptor?=null
        private var fdClosed=false
        private var parcelClosed=false
        val alias:Path get(){val p=parcel?:ParcelFileDescriptor.dup(fd).also{parcel=it};return Paths.get("/proc/self/fd/${p.fd}")}
        override val stat get()=observe(Os.fstat(fd))
        @Synchronized override fun close(){
            var failure:Throwable?=null
            if(!parcelClosed)try{parcel?.close();parcelClosed=true}catch(e:Throwable){failure=e}
            if(!fdClosed)try{Os.close(fd);fdClosed=true}catch(e:Throwable){if(failure==null)failure=e else failure.addSuppressed(e)}
            if(failure!=null)throw failure
            lease.release();resources.released(this)
        }
    }
    private class Directory(override val path:Path,private val handle:Native,private val resources:PrivateTreeResources):PrivateTreeDirectory {
        override val stat get()=handle.stat
        private fun child(raw:String):Path {if(safeName(raw,ArchiveLimits()).size!=1)reject(ArchiveCode.UNSAFE);return handle.alias.resolve(raw)}
        override fun names(maximum:Int,checkpoint:()->Unit):Set<String> {
            val names=LinkedHashSet<String>()
            Files.newDirectoryStream(handle.alias).use{stream->for(p in stream){checkpoint();if(p!=Paths.get(p.toString()))reject(ArchiveCode.UNSAFE);if(names.size>=maximum)reject(ArchiveCode.LIMIT);if(!names.add(p.fileName.toString()))reject(ArchiveCode.UNSAFE)}}
            return names
        }
        override fun stat(rawName:String):PrivateNodeStat?=try{observe(Os.lstat(child(rawName).toString()))}catch(e:ErrnoException){if(e.errno==ENOENT)null else throw e}
        override fun mkdir(rawName:String):PrivateTreeDirectory {Os.mkdir(child(rawName).toString(),448);return openDirectory(rawName)}
        override fun openDirectory(rawName:String):PrivateTreeDirectory=Directory(path.resolve(rawName),open(child(rawName),true,O_RDONLY,resources),resources)
        override fun createFile(rawName:String):PrivateTreeFile=File(open(child(rawName),false,O_RDWR or O_CREAT or O_EXCL,resources,384))
        override fun openFile(rawName:String):PrivateTreeFile=File(open(child(rawName),false,O_RDONLY,resources))
        override fun unlink(rawName:String,directory:Boolean){Os.remove(child(rawName).toString())}
        override fun sync(){Os.fsync(handle.fd)}
        override fun mode(value:Int){Os.fchmod(handle.fd,value)}
        override fun modified(value:Instant){Files.setLastModifiedTime(handle.alias,FileTime.from(value))}
        override fun close()=handle.close()
    }
    private class File(private val handle:Native):PrivateTreeFile {
        override val stat get()=handle.stat
        override fun write(bytes:ByteArray,offset:Int,length:Int){var at=offset;val end=offset+length;while(at<end){val n=Os.write(handle.fd,bytes,at,end-at);if(n<=0)reject(ArchiveCode.SOURCE_FAILED);at+=n}}
        override fun sync(){Os.fsync(handle.fd)}
        override fun mode(value:Int){Os.fchmod(handle.fd,value)}
        override fun modified(value:Instant){Files.setLastModifiedTime(handle.alias,FileTime.from(value))}
        override fun close()=handle.close()
    }
}
