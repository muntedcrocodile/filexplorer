// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

/** UNIT-TEST fixture only, matching the existing instrumented-test JNI helper. */
internal object BoundedPtyFixture { @JvmStatic external fun closeExitedIo(handle: Long) }

/** Known bounded commands only; NOT general escaped-work/production close authority. */
internal class HostPtyFixtureCustody(private val owner: PackagedTerminalOwner) {
    private data class Child(val handle:Long,val process:ProcessHandle,val born:java.time.Instant)
    private val children=mutableMapOf<Long,Child>()
    private val jvm=ProcessHandle.current().pid()
    private fun handles():List<Long> {
        // Exact test-owned registry object, never persisted PID/session reconstruction.
        val contexts=owner.javaClass.getDeclaredField("contexts").apply { isAccessible=true }.get(owner) as List<*>
        return contexts.mapNotNull { c->c?.javaClass?.getDeclaredField("handle")?.apply { isAccessible=true }?.getLong(c)?.takeIf { it>0 } }
    }
    /** Capture original child identity immediately after open, BEFORE running test commands. */
    fun capture() {
        for(handle in handles()) if(handle !in children) {
            val process=ProcessHandle.of(NativeShell.pid(handle).toLong()).orElseThrow()
            check(process.parent().map { it.pid()==jvm }.orElse(false)) { "Fixture child identity unavailable" }
            val born=process.info().startInstant().orElseThrow()
            children[handle]=Child(handle,process,born)
        }
    }
    fun disconnectControl() { check(children.size==1);NativeShell.disconnectControl(children.values.single().handle) }
    fun stopKnownScript(script:String) {
        val targets=children.values.flatMap { child->
            check(child.process.info().startInstant().orElse(null)==child.born)
            child.process.descendants().use { stream->stream.filter { it.info().arguments().orElse(emptyArray()).contains(script) }.toList() }
        }
        check(targets.size==1) { "Exact known fixture script identity required" }
        val target=targets.single();val born=target.info().startInstant().orElseThrow()
        check(target.info().startInstant().orElse(null)==born);target.destroy()
    }
    fun close() {
        check(handles().all { it in children }) { "Uncaptured fixture child; no cleanup authority" }
        for(child in children.values) {
            val process=child.process
            if(process.isAlive) check(process.info().startInstant().orElse(null)==child.born) { "Fixture identity changed; refuse cleanup" }
            val descendants=if(process.isAlive) process.descendants().use { it.toList() } else emptyList()
            val identities=descendants.associateWith { it.info().startInstant().orElseThrow() }
            fun terminate(targets:List<ProcessHandle>) {
                targets.forEach { if(it.isAlive) {
                    check(it.info().startInstant().orElse(null)==(if(it==process)child.born else identities[it]))
                    it.destroy()
                } }
                val end=System.nanoTime()+500_000_000L
                while(targets.any { it.isAlive } && System.nanoTime()<end)Thread.sleep(5)
                targets.forEach { if(it.isAlive) {
                    check(it.info().startInstant().orElse(null)==(if(it==process)child.born else identities[it]))
                    it.destroyForcibly()
                } }
            }
            // Tests use normal user exit on success. Failure cleanup is deliberate fixture
            // termination, limited to captured child/its known bounded command descendants.
            terminate(descendants);if(process.isAlive)terminate(listOf(process))
            val end=System.nanoTime()+2_000_000_000L
            while(NativeShell.waitNoHang(child.handle)==Int.MIN_VALUE && System.nanoTime()<end)Thread.sleep(5)
            check(NativeShell.waitNoHang(child.handle)!=Int.MIN_VALUE) { "Exact fixture parent not reaped" }
            check(descendants.none { it.isAlive }) { "Known fixture survivor uncertain; IO held" }
            // JNI helper independently checks reaped parent + actual HUP; never closes live IO.
            BoundedPtyFixture.closeExitedIo(child.handle)
        }
    }
}
