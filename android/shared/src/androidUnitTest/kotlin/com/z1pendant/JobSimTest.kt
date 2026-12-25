package com.z1pendant

import android.os.SystemClock
import com.z1pendant.link.ConnState
import com.z1pendant.link.MachineTarget
import com.z1pendant.Haptics
import com.z1pendant.platform.Platform
import com.z1pendant.platform.Prefs
import com.z1pendant.platform.PrefsEditor
import com.z1pendant.platform.TextFile
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * A job on the machine simulator (python/z1sim.py, `play`), through the real view model and link:
 * |P: makes a job, 0xB7 names the file, the file downloads and its tools are read, and when the
 * job ends the feed / spindle overrides go back to 100 %. Skipped when Python isn't available.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JobSimTest {
    private val port = 22231
    private var sim: Process? = null
    private lateinit var simDir: File
    private val simLog = File(System.getProperty("java.io.tmpdir"), "z1sim_job_test.log")

    @Before fun startSim() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000 }
        Dispatchers.setMain(Dispatchers.Unconfined)
        // A short job: one move, a tool change, another move.
        simDir = File(System.getProperty("java.io.tmpdir"), "z1sim_sd_${System.nanoTime()}").apply { mkdirs() }
        File(simDir, "t.cnc").writeText("""
            (T1  Flat 3.175  D=3.175 - flat end mill)
            (T2  Ball 1/8  D=3.175 CR=1.5 - ball end mill)
            G90 G94 G21
            T1M6
            S8000 M3
            G0 X5 Y5
            G1 X15 F1200
            T2M6
            G1 X5 F1200
            M5
            M30
        """.trimIndent() + "\n")
        launchSim()
    }

    private fun launchSim(vararg extra: String) {
        val script = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "python/z1sim.py") }.firstOrNull { it.exists() }
        assumeTrue("z1sim.py not found", script != null)
        sim = try {
            ProcessBuilder("python", script!!.path, "--port", "$port", "--no-broadcast", "--tool-ok", "1", "--sd", simDir.path, *extra)
                .redirectErrorStream(true).redirectOutput(simLog).start()
        } catch (_: Exception) { null }
        assumeTrue("python not runnable", sim != null)
        val up = (1..50).any { runCatching { Socket("127.0.0.1", port).close() }.isSuccess || run { Thread.sleep(100); false } }
        assumeTrue("simulator didn't start", up)
    }

    private fun stopSimProcess() { sim?.destroy(); sim?.waitFor(5, TimeUnit.SECONDS) }

    @After fun stopSim() {
        stopSimProcess()
        Dispatchers.resetMain()
        unmockkStatic(SystemClock::class)
        simDir.deleteRecursively()
    }

    @Test fun jobFileToolsAndOverrideReset() = runBlocking {
        val vm = AppViewModel(FakePlatform())
        val link = vm.link
        vm.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        // Home, set a work zero mid-table, leave overrides off 100 %, then play.
        for (l in listOf("\$H", "G53 G0 X-100 Y-100 Z-60", "G10L20P0X0Y0Z0", "M220 S120", "M3 S6000", "M223 S85", "M5")) link.sendLine(l)
        withTimeout(15_000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -100.0 } != true) delay(50) }
        delay(500)
        assertEquals(85.0, link.status.value!!.spindleOverride!!, 0.01)
        link.sendLine("play t.cnc")

        withTimeout(10_000) { while (vm.job.value == null) delay(20) }
        withTimeout(10_000) { while (vm.job.value?.file == null) delay(20) }
        assertEquals("t.cnc", vm.job.value!!.file!!.name)
        withTimeout(15_000) { while (vm.jobTools.value == null) delay(20) }
        val tools = vm.jobTools.value!!
        assertEquals(listOf(1, 2), tools.changes.map { it.tool })
        assertEquals("Flat 3.175 · flat end mill", tools.describe(1))
        assertNotNull(tools.describe(2))

        // Job ends → both overrides back to 100 %.
        withTimeout(40_000) { while (vm.job.value != null) delay(50) }
        withTimeout(5_000) {
            while (link.status.value?.let { it.feedOverride == 100.0 && it.spindleOverride == 100.0 } != true) delay(50)
        }
        link.disconnect()
    }

    /** Another client homes the machine and plays long.cnc (about 40 s). The link to leave open until the test ends. */
    private suspend fun playLongJob(): com.z1pendant.link.makera.MakeraLink {
        File(simDir, "long.cnc").writeText("(T1  Flat 3.175  D=3.175 - flat end mill)\nG90 G94 G21\nT1M6\n" +
            (1..40).joinToString("\n") { "G1 X${if (it % 2 == 0) 5 else 15} F600" } + "\nM30\n")
        val other = com.z1pendant.link.makera.MakeraLink()
        other.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (other.conn.value != ConnState.Connected) delay(20) }
        other.sendLine("\$H")
        withTimeout(5000) { while (other.status.value?.state != "Home") delay(10) }
        withTimeout(15_000) { while (other.status.value?.isIdle != true) delay(20) }
        other.sendLine("G53 G0 X-100 Y-100 Z-60")
        withTimeout(15_000) { while (other.status.value?.let { it.isIdle && it.mpos[0] == -100.0 } != true) delay(20) }
        other.sendLine("G10L20P0X0Y0Z0"); other.sendLine("play long.cnc")
        withTimeout(10_000) { while (other.status.value?.job == null) delay(20) }
        return other
    }

    /**
     * Joining a running job: the first status comes just before the link counts as Connected, and a question
     * sent then goes nowhere. The job stayed nameless, without its tools, to the end (a Z Fold on a
     * real Z1, 2026-12-12). It's asked once Connected: answered well before the first retry (3 s).
     */
    @Test fun joiningARunningJobGetsItsFile() = runBlocking {
        val other = playLongJob()
        val vm = AppViewModel(FakePlatform())
        vm.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (vm.link.conn.value != ConnState.Connected) delay(5) }
        withTimeout(2500) { while (vm.job.value?.file == null) delay(10) }
        assertEquals("long.cnc", vm.job.value!!.file!!.name)
        withTimeout(10_000) { while (vm.jobTools.value == null) delay(20) }
        assertEquals(listOf(1), vm.jobTools.value!!.changes.map { it.tool })
        vm.link.disconnect(); other.disconnect()
    }

    /** The first question goes unanswered: it's asked again, and the job still gets its file. */
    @Test fun jobFileAskedAgainWhenUnanswered() = runBlocking {
        stopSimProcess(); launchSim("--drop-job-file", "1")
        val other = playLongJob()
        val vm = AppViewModel(FakePlatform())
        vm.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (vm.link.conn.value != ConnState.Connected) delay(5) }
        withTimeout(10_000) { while (vm.job.value?.file == null) delay(20) }
        assertEquals("long.cnc", vm.job.value!!.file!!.name)
        assertEquals("the first one was dropped", 1, simLog.readText().split("job file query dropped").size - 1)
        vm.link.disconnect(); other.disconnect()
    }

    /** The pendant leaves mid-job; the job ends while it's away; back on an idle machine → overrides reset. */
    @Test fun jobEndedWhileAway() = runBlocking {
        val vm = AppViewModel(FakePlatform())
        val link = vm.link
        val target = MachineTarget("sim", "127.0.0.1", port)
        vm.connect(target)
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        for (l in listOf("\$H", "G53 G0 X-100 Y-100 Z-60", "G10L20P0X0Y0Z0", "M3 S6000", "M223 S85", "M5")) link.sendLine(l)
        withTimeout(15_000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -100.0 } != true) delay(50) }
        link.sendLine("play t.cnc")
        withTimeout(10_000) { while (vm.job.value == null) delay(20) }
        vm.disconnect()
        assertEquals(null, vm.job.value)                            // forgotten while away
        // Let the job finish without us (another client watches the sim).
        val spy = com.z1pendant.link.makera.MakeraLink()
        spy.connect(target)
        withTimeout(5000) { while (spy.conn.value != ConnState.Connected) delay(20) }
        withTimeout(40_000) { while (spy.status.value?.job != null || spy.status.value == null) delay(50) }
        assertEquals(85.0, spy.status.value!!.spindleOverride!!, 0.01)  // nobody reset it yet
        vm.connect(target)
        withTimeout(10_000) { while (spy.status.value?.spindleOverride != 100.0) delay(50) }
        spy.disconnect(); link.disconnect()
    }

    /**
     * A download left running by a connection that dropped (the board keeps it, and the next connection
     * in that slot inherits it, seen on the Z1 2026-11-16): the link cancels it first and its own download
     * works at once, twice in a row. Before the fix it resent its start and the queued one blocked 9 s.
     */
    @Test fun downloadAfterLeftoverTransfer() = runBlocking {
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write(com.z1pendant.link.makera.MakeraFrame.build(0xB0, "download /sd/gcodes/t.cnc\n".encodeToByteArray()))
            s.getOutputStream().flush()
            Thread.sleep(300)                                     // started; then the connection drops
        }
        Thread.sleep(300)
        val link = com.z1pendant.link.makera.MakeraLink()
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        for (i in 1..2) {
            val t0 = System.nanoTime()
            val text = link.downloadFile("/sd/gcodes/t.cnc")
            val secs = (System.nanoTime() - t0) / 1e9
            assertNotNull("download $i", text)
            assertEquals(true, text!!.contains("T2M6"))
            assertEquals("download $i took $secs s", true, secs < 3.0)
        }
        link.disconnect()
    }
}

private class FakePlatform : Platform {
    private val map = HashMap<String, Any?>()
    override val prefs = object : Prefs {
        override fun getBoolean(key: String, default: Boolean) = map[key] as? Boolean ?: default
        override fun getInt(key: String, default: Int) = map[key] as? Int ?: default
        override fun getLong(key: String, default: Long) = map[key] as? Long ?: default
        override fun getFloat(key: String, default: Float) = map[key] as? Float ?: default
        override fun getString(key: String, default: String?) = map[key] as? String ?: default
        override fun edit(block: PrefsEditor.() -> Unit) {
            object : PrefsEditor {
                override fun putBoolean(key: String, value: Boolean) { map[key] = value }
                override fun putInt(key: String, value: Int) { map[key] = value }
                override fun putLong(key: String, value: Long) { map[key] = value }
                override fun putFloat(key: String, value: Float) { map[key] = value }
                override fun putString(key: String, value: String) { map[key] = value }
            }.block()
        }
    }
    override val hotkeyFile = object : TextFile {
        var text: String? = null
        override fun exists() = text != null
        override fun readText() = text ?: ""
        override fun writeText(text: String) { this.text = text }
    }
    override val haptics = object : Haptics {
        override var strength = 0f
        override val description = "none"
        override fun tick() {}
        override fun majorTick() {}
        override fun thud() {}
        override fun limit() {}
        override fun press() {}
    }
}
