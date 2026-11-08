package dev.muntedcrocodile.filexplorer.storage

import java.io.File

/** Optional resolver. Numeric identities always survive missing names. */
interface PrincipalNames {
    fun user(uid: Int): String?
    fun group(gid: Int): String?
}
/** Public Android Os does not expose getpwuid/getgrgid. Read available system databases;
 * absent/generated Android accounts retain numeric IDs instead of fabricated names. */
class AndroidPrincipalNames : PrincipalNames {
    private fun database(name: String): Map<Int, String> = listOf("/system/etc/$name", "/vendor/etc/$name").flatMap { path ->
        runCatching {
            File(path).useLines { lines -> lines.mapNotNull { line ->
                val fields = line.split(':')
                if (fields.size < 3 || fields[0].isEmpty() || fields[0].startsWith('#')) null
                else fields[2].toIntOrNull()?.let { it to fields[0] }
            }.toList() }
        }.getOrDefault(emptyList())
    }.toMap()
    private val users by lazy { database("passwd") }
    private val groups by lazy { database("group") }
    override fun user(uid: Int) = users[uid]
    override fun group(gid: Int) = groups[gid]
}
