package dev.muntedcrocodile.filexplorer.archives

import java.nio.file.Path
import java.time.Instant

/** Actual filesystem observations for private ownership only, NEVER backend evidence tokens. */
internal data class PrivateNodeStat(val key: String, val directory: Boolean, val regular: Boolean, val mode: Int, val modified: Instant, val size: Long)
internal interface PrivateTreeHandle : AutoCloseable { val stat: PrivateNodeStat }
internal interface PrivateTreeFile : PrivateTreeHandle {
    fun write(bytes: ByteArray, offset: Int, length: Int)
    fun sync()
    fun mode(value: Int)
    fun modified(value: Instant)
}
internal interface PrivateTreeDirectory : PrivateTreeHandle {
    val path: Path
    fun names(maximum: Int, checkpoint: () -> Unit = {}): Set<String>
    fun stat(rawName: String): PrivateNodeStat?
    fun mkdir(rawName: String): PrivateTreeDirectory
    fun openDirectory(rawName: String): PrivateTreeDirectory
    fun createFile(rawName: String): PrivateTreeFile
    fun openFile(rawName: String): PrivateTreeFile
    fun unlink(rawName: String, directory: Boolean)
    fun sync()
    fun mode(value: Int)
    fun modified(value: Instant)
}
internal interface PrivateTreeResources {
    fun acquired(handle: PrivateTreeHandle)
    fun released(handle: PrivateTreeHandle)
}
internal fun interface PrivateTreeFactory { fun open(path: Path, resources: PrivateTreeResources): PrivateTreeDirectory }
/** All live tree handles, including retained cleanup failures, share a hard descriptor cap.
 * Individual traversals close prior parents, keeping descriptor cost independent of members. */
internal object PrivateTreeDescriptors {
    private var live = 0
    @Synchronized fun acquire(): Lease { if(live>=256)reject(ArchiveCode.LIMIT);live++;return Lease() }
    class Lease { private var released=false;@Synchronized fun release(){if(!released){released=true;PrivateTreeDescriptors.release()}} }
    @Synchronized private fun release(){live--}
    @Synchronized internal fun count()=live
}
