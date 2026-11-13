package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions

/** App-state IO only. Android supplies a noBackupFilesDir child, never a user-selected location. */
internal class PrivateRuntimeRoot private constructor(source: () -> Path, private val opening: RuntimeRootOpening, private val privateResources:GateRuntimeRootResources?=null, private val freshPrivate:Boolean=false) : AutoCloseable {
    constructor(path: Path) : this({ path }, RuntimeRootOpening())
    val path: Path
    internal var binding:PrivateIoStoreBinding?=null;private set
    internal val privateDirectories:Map<String,PrivateIoMember> get()=privateResources?.directories?:emptyMap()
    private val names = listOf("jobs", "workspace", "drafts", "connections", "archives")
    init {
        opening.attach(this)
        try {
            path = source().toAbsolutePath().normalize()
            if(privateResources!=null){
                opening.attachPrivate(privateResources)
                privateResources.initialize(freshPrivate,names)
                binding=privateResources.bind(this)
            }else{
            require(Files.isDirectory(path.parent))
            // A second descriptor's close can release this process's original POSIX record
            // lock even after tryLock refused it. Reserve before opening that descriptor.
            opening.claim(path.parent.toRealPath().resolve(path.fileName))
            val fresh = !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            if (fresh) Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            checkPrivateDirectory(path)
            opening.acquireOwner(path.resolve("runtime.owner"))
            val marker = path.resolve("layout-v1")
            val content = "FileXplorer private runtime v1\n".toByteArray(Charsets.UTF_8)
            if (fresh) {
                names.forEach { Files.createDirectory(path.resolve(it), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))) }
                opening.query(marker, setOf(CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS)) { file ->
                    val bytes = ByteBuffer.wrap(content)
                    while (bytes.hasRemaining()) check(file.write(bytes) > 0) { "Runtime marker write made no progress" }
                    file.force(true)
                }
                opening.force(path); opening.force(path.parent)
            } else {
                opening.query(marker, setOf(READ, LinkOption.NOFOLLOW_LINKS)) { file ->
                    require(file.size() == content.size.toLong())
                    val bytes = ByteBuffer.allocate(content.size)
                    while (bytes.hasRemaining()) check(file.read(bytes) > 0)
                    require(file.read(ByteBuffer.allocate(1)) == -1)
                    require(bytes.array().contentEquals(content))
                }
                names.forEach { checkPrivateDirectory(path.resolve(it)) }
            }
            opening.completed()
            }
        } catch (primary: Throwable) { opening.failed(primary); throw primary }
    }
    companion object {
        internal fun openPrivate(source:()->Path,member:PrivateIoMember,parent:PrivateIoMember,fresh:Boolean,retain:(RuntimeRootOpening)->Unit):PrivateRuntimeRoot {
            val opening=RuntimeRootOpening()
            try{retain(opening);return PrivateRuntimeRoot(source,opening,GateRuntimeRootResources(member,parent),fresh)}
            catch(primary:Throwable){opening.failed(primary);throw primary}
        }
        /** Retain the actual partial root BEFORE source invocation or filesystem IO. */
        fun open(source: () -> Path, retain: (RuntimeRootOpening) -> Unit): PrivateRuntimeRoot =
            openOwned(source, RuntimeRootOpening(), retain)
        internal fun openOwned(source: () -> Path, opening: RuntimeRootOpening,
            retain: (RuntimeRootOpening) -> Unit): PrivateRuntimeRoot {
            try { retain(opening); return PrivateRuntimeRoot(source, opening) }
            catch (primary: Throwable) { opening.failed(primary); throw primary }
        }
    }
    fun directory(name: String): Path { require(name in names); return path.resolve(name) }
    override fun close() = opening.close()
}
internal fun checkPrivateDirectory(path: Path) {
    require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
    require(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).none { it.name.startsWith("GROUP") || it.name.startsWith("OTHERS") })
}
internal fun force(path: Path) { FileChannel.open(path, READ).use { it.force(true) } }
