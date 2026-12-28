// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.TimeZone

/**
 * The small Linux of the app: Alpine's base system under PRoot, which needs no root access. The
 * shell and the history search are the same programs as on Android, so both share the home folder,
 * the settings and the history. Everything about the system comes from the assets in [ASSETS].
 */
internal object Linux : ShellSystem {
    private const val ASSETS = "filexplorer-linux"
    private const val TAG = "FXTerminal"
    private const val INSTALL_SCRIPT = "recommended-install"
    private const val SDCARD = "/storage/emulated/0"

    // Android's own programs need these. fish and atuin are such programs.
    private val ANDROID_FOLDERS = listOf("/system", "/apex", "/vendor", "/product", "/system_ext", "/odm")

    // For Android's linker. Apps may read this file, but on some phones not the folder it is in.
    private const val LINKER_CONFIG = "/linkerconfig/ld.config.txt"

    private var files: LinuxFiles? = null
    private var watching = false

    @Synchronized
    fun files(context: Context): LinuxFiles = files ?: run {
        val assets = context.assets
        val version = assets.open("$ASSETS/version").use { it.readBytes() }.decodeToString().trim()
        if (!Regex("[A-Za-z0-9][A-Za-z0-9.-]*").matches(version)) throw IOException("bad version of the Linux system")
        LinuxFiles(folder(context), version, programs(context), { assets.open("$ASSETS/system.tar") }).also { files = it }
    }

    private fun folder(context: Context) = File(context.filesDir, "linux")

    /** Linux sees this file too, so that "restore-programs" can take names off the list. */
    private fun programs(context: Context) = File(ShellFiles.dir(File(context.filesDir, "fish")), "linux-programs")

    /** How to run [command] inside, in [dir] if Linux can see that folder and else at home. */
    fun environment(context: Context, android: ShellEnvironment, command: List<String>): ShellEnvironment {
        val libraries = File(context.applicationInfo.nativeLibraryDir)
        val proot = ShellFiles.program(libraries, "libfilexplorer_proot.so")
        val loader = ShellFiles.program(libraries, "libfilexplorer_proot_loader.so")
        val root = files(context).root
        val home = ShellFiles.home(context)
        // Not in the system folder: a link that the user puts there could lead anywhere.
        val names = nameServers(context)
        val zone = timeZone(context)
        val scratch = ShellFiles.dir(ShellTemp.proot(context.cacheDir))
        val memory = ShellFiles.dir(ShellTemp.memory(context.cacheDir))
        // The app clears this folder. The one inside the system would keep its files.
        val temporary = ShellFiles.dir(ShellTemp.linux(context.cacheDir))
        ShellFiles.writeOnce(File(home, INSTALL_SCRIPT), context.assets.open("filexplorer-terminal/$INSTALL_SCRIPT").use { it.readBytes() }, context.cacheDir)

        val shared = listOf(home, File(context.filesDir, "fish"), File(context.filesDir, "terminfo"), libraries, File("/storage"), temporary) +
            (ANDROID_FOLDERS + listOf("/dev", "/proc", "/sys")).map(::File).filter { it.isDirectory }
        val paths = LinuxPaths(root, shared, mapOf("/sdcard" to SDCARD, "/tmp" to temporary.path))
        val argv = mutableListOf(proot.path, "-0", "--link2symlink", "--kill-on-exit", "-r", root.path)
        for (folder in shared) argv += listOf("-b", folder.path)
        if (File(LINKER_CONFIG).isFile) argv += listOf("-b", LINKER_CONFIG)
        argv += listOf("-b", "$SDCARD:/sdcard", "-b", "${names.path}:/etc/resolv.conf", "-b", "${memory.path}:/dev/shm", "-b", "${temporary.path}:/tmp")
        argv += listOf("-b", "${zone.path}:/etc/localtime")

        val env = LinkedHashMap<String, String>()
        for (line in android.environment) {
            val (key, value) = line.split('=', limit = 2)
            if (key in KEPT) env[key] = value
        }
        // Programs of the app that make sense only in Linux.
        val tools = ShellFiles.dir(File(context.filesDir, "fish/linux-bin"))
        for (name in listOf("restore-programs", INSTALL_SCRIPT)) {
            val tool = File(tools, name)
            ShellFiles.copyAsset(context, "filexplorer-terminal/$name", tool)
            if (!tool.canExecute() && !tool.setExecutable(true, true)) throw IOException("cannot prepare $name")
        }
        env["FILEXPLORER_PROGRAMS"] = programs(context).path
        env["PATH"] = File(context.filesDir, "fish/bin").path + ":${tools.path}:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        env["XDG_DATA_DIRS"] = File(context.filesDir, "fish/share").path + ":/usr/local/share:/usr/share"
        env["TMPDIR"] = "/tmp"
        env["PROOT_LOADER"] = loader.path
        env["PROOT_TMP_DIR"] = scratch.path
        return ShellEnvironment(proot, argv, env, android.requestFile, paths, command)
    }

    override fun ready(context: Context) = files(context).ready
    override fun enter(context: Context) = files(context).enter()
    override fun leave(context: Context) = files(context).leave()
    override fun prepareEarly(context: Context) = files(context).prepareUnlessRemoved()

    /** What to say above the prompt while programs that an update removed are not back. */
    override fun notice(context: Context): String? = lostPrograms(files(context).missingPrograms())

    internal fun lostPrograms(missing: List<String>): String? {
        if (missing.isEmpty()) return null
        val names = missing.map { if (it == LinuxFiles.BUN) "Bun" else it }
        val shown = names.take(8).joinToString(", ") + if (names.size > 8) " and ${names.size - 8} more" else ""
        return "[An update replaced the Linux system. Only files in your home folder were kept. Missing: $shown.\nTo install them again: restore-programs. To stop this message: restore-programs --forget]\n"
    }

    /** Android has no resolv.conf, so the app writes the name servers that Android itself uses. */
    @SuppressLint("MissingPermission")
    private fun nameServers(context: Context): File {
        val file = File(ShellFiles.dir(folder(context)), "resolv.conf")
        val connections = context.getSystemService(ConnectivityManager::class.java)
        writeNames(file, connections?.getLinkProperties(connections.activeNetwork))
        synchronized(this) {
            if (!watching && connections != null) {
                watching = true
                connections.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = writeNames(file, properties)
                })
            }
        }
        return file
    }

    /** Linux has no list of time zones, so the app writes the phone's own. Read by every program that starts later. */
    private fun timeZone(context: Context) = File(ShellFiles.dir(folder(context)), "localtime").also {
        val zone = TimeZone.getDefault()
        val region = try { android.icu.util.TimeZone.getRegion(zone.id) } catch (_: IllegalArgumentException) { null }
        ZoneFile.update(it, "1 ${zone.id} $region ${android.icu.util.TimeZone.getTZDataVersion()}") {
            ZoneFile.bytes(zone, Locale.Builder().setLanguage("en").setRegion(region).build())
        }
    }

    /** PRoot looks the file up by its name each time, so running shells see the new one. */
    @Synchronized
    private fun writeNames(file: File, properties: LinkProperties?) {
        val text = properties?.dnsServers.orEmpty().joinToString("") { "nameserver ${it.hostAddress}\n" }
        try {
            ShellFiles.writeAtomically(file, text.toByteArray())
        } catch (e: IOException) {
            Log.w(TAG, "cannot write the name servers: ${e.message}")
        }
    }

    private val KEPT = setOf(
        "HOME", "TERM", "TERMINFO", "COLORTERM", "LANG", "SHELL", "ANDROID_ROOT", "ANDROID_DATA",
        "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT",
        FishIntegration.SYNC_ENV, FishIntegration.REQUESTS_ENV, FishIntegration.ATUIN_ENV,
    )

    /** fish inside Linux, with the same startup file, history and folder sync as on Android. */
    data object Fish : LocalShell("fish in Linux") {
        override val system get() = Linux
        override fun prepare(context: Context): ShellEnvironment = environment(
            context, LocalShell.Fish.prepare(context), listOf(File(context.filesDir, "fish/bin/fish").path, "-l", "-i"),
        )
    }

    /** Alpine's own shell, without folder sync. Only for when fish cannot start inside. */
    data object Sh : LocalShell("Alpine's sh") {
        override val system get() = Linux
        override fun prepare(context: Context): ShellEnvironment =
            environment(context, LocalShell.Sh.prepare(context), listOf("/bin/sh", "-l", "-i"))
    }
}

/** The kinds of local terminal that a tab can show. */
enum class ShellKind(val label: String) {
    ANDROID("Android"), LINUX("Linux");

    internal val shells: List<LocalShell>
        get() = when (this) {
            ANDROID -> LocalShell.ALL
            LINUX -> listOf(Linux.Fish, Linux.Sh)
        }

    internal companion object {
        private const val PREFERENCES = "terminal"
        private const val KEY = "kind"

        /** The kind that the user chose last. */
        fun preferred(context: Context): ShellKind =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)?.getString(KEY, null)
                ?.let { name -> entries.firstOrNull { it.name == name } } ?: ANDROID

        fun prefer(context: Context, kind: ShellKind) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)?.edit()?.putString(KEY, kind.name)?.apply()
        }
    }
}
