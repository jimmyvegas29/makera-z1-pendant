package com.z1pendant

import android.os.SystemClock
import com.z1pendant.link.ConnState
import com.z1pendant.link.MachineTarget
import com.z1pendant.platform.Platform
import com.z1pendant.platform.Prefs
import com.z1pendant.platform.PrefsEditor
import com.z1pendant.platform.TextFile
import com.z1pendant.run.RunController
import com.z1pendant.run.ToolMeasure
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Measure tool at start on the machine simulator: the job's first tool is the one already in (the
 * sim starts with T1), so the firmware would skip its M6 and Start measures it first (M491). The
 * sim gives each tool its own length, so the TLO moves.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeasureToolSimTest {
    private val port = 22456
    private var sim: Process? = null
    private lateinit var simDir: File

    @Before fun startSim() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000 }
        Dispatchers.setMain(Dispatchers.Unconfined)
        val script = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "python/z1sim.py") }.firstOrNull { it.exists() }
        assumeTrue("z1sim.py not found", script != null)
        simDir = File(System.getProperty("java.io.tmpdir"), "z1sim_sd_${System.nanoTime()}").apply { mkdirs() }
        File(simDir, "same.cnc").writeText("G90 G94 G21\nT1M6\nG0 X5 Y5\nG1 X15 F1200\nM30\n")
        sim = try {
            ProcessBuilder("python", script!!.path, "--port", "$port", "--no-broadcast", "--speed", "4", "--sd", simDir.path)
                .redirectErrorStream(true).redirectOutput(File(System.getProperty("java.io.tmpdir"), "z1sim_measure_test.log")).start()
        } catch (_: Exception) { null }
        assumeTrue("python not runnable", sim != null)
        val up = (1..50).any { runCatching { Socket("127.0.0.1", port).close() }.isSuccess || run { Thread.sleep(100); false } }
        assumeTrue("simulator didn't start", up)
    }

    @After fun stopSim() {
        sim?.destroy(); sim?.waitFor(5, TimeUnit.SECONDS)
        Dispatchers.resetMain()
        unmockkStatic(SystemClock::class)
        simDir.deleteRecursively()
    }

    private suspend fun ready(vm: AppViewModel) {
        val link = vm.link
        vm.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        for (l in listOf("\$H", "G53 G0 X-100 Y-100 Z-60", "G10L20P0X0Y0Z0")) link.sendLine(l)
        withTimeout(5_000) { while (link.status.value?.isIdle == true) delay(20) }          // homing has started
        withTimeout(30_000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -100.0 } != true) delay(50) }
        vm.run.open("/sd/gcodes/same.cnc")
        withTimeout(10_000) { while (vm.run.load.value !is RunController.Load.Ready) delay(20) }
    }

    @Test fun sameToolIsMeasuredBeforeTheJob() = runBlocking {
        val vm = AppViewModel(MeasureFakePlatform())
        ready(vm)
        val tloBefore = vm.link.status.value!!.tlo!!
        assertEquals(ToolMeasure.Before(1), vm.run.measurePlan(vm.link.status.value))
        vm.run.start()
        assertEquals("start error: ${vm.run.error.value}", RunController.MeasurePhase.RUNNING, vm.run.measure.value.phase)
        assertNotNull(vm.run.startBlock(vm.link.status.value))                      // no second Start meanwhile
        withTimeout(60_000) { while (vm.run.measure.value.phase == RunController.MeasurePhase.RUNNING) delay(50) }
        assertEquals(vm.run.measure.value.note, RunController.MeasurePhase.DONE, vm.run.measure.value.phase)
        val tloAfter = vm.link.status.value!!.tlo!!
        assertTrue("TLO $tloBefore → $tloAfter", kotlin.math.abs(tloAfter - tloBefore) > 1.0)
        assertEquals(ToolMeasure.resultText(1, tloAfter - tloBefore), vm.run.measured.value!!.text)
        withTimeout(10_000) { while (vm.job.value == null) delay(20) }                // then the job ran
        assertEquals(true, vm.run.started.value)
        vm.link.disconnect()
    }

    @Test fun switchedOffStartsStraightAway() = runBlocking {
        val vm = AppViewModel(MeasureFakePlatform())
        ready(vm)
        val tloBefore = vm.link.status.value!!.tlo!!
        vm.run.update(vm.run.setup.value.copy(measureTool = false))
        vm.run.start()
        withTimeout(10_000) { while (vm.job.value == null) delay(20) }
        assertEquals(RunController.MeasurePhase.NONE, vm.run.measure.value.phase)
        assertNull(vm.run.measured.value)
        assertEquals(tloBefore, vm.link.status.value!!.tlo!!, 1e-9)
        vm.link.disconnect()
    }
}

private class MeasureFakePlatform : Platform {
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
