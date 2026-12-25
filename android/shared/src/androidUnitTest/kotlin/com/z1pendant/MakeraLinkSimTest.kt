package com.z1pendant

import android.os.SystemClock
import com.z1pendant.jog.JogEngine
import com.z1pendant.link.ConnState
import com.z1pendant.link.MachineTarget
import com.z1pendant.link.makera.MakeraFrame
import com.z1pendant.link.makera.MakeraLink
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * The ktor-network link against the machine simulator (python/z1sim.py), on the host JVM:
 * connect, status polling, a line with its "ok", disconnect. Skipped when Python isn't available.
 */
class MakeraLinkSimTest {
    private val port = 22229
    private var sim: Process? = null

    @Before fun startSim() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000 }
        val script = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "python/z1sim.py") }.firstOrNull { it.exists() }
        assumeTrue("z1sim.py not found", script != null)
        sim = try {
            ProcessBuilder("python", script!!.path, "--port", "$port", "--no-broadcast")
                .redirectErrorStream(true).redirectOutput(File(System.getProperty("java.io.tmpdir"), "z1sim_test.log")).start()
        } catch (_: Exception) { null }
        assumeTrue("python not runnable", sim != null)
        val up = (1..50).any { runCatching { Socket("127.0.0.1", port).close() }.isSuccess || run { Thread.sleep(100); false } }
        assumeTrue("simulator didn't start", up)
    }

    @After fun stopSim() {
        sim?.destroy(); sim?.waitFor(5, TimeUnit.SECONDS)
        unmockkStatic(SystemClock::class)
    }

    /**
     * Jog engine + link + sim end to end: ten 0.1 mm clicks move X by 1 mm, and the machine is not
     * left in relative mode: a plain absolute G0 afterwards lands where it says.
     */
    @Test fun jogLeavesNoRelativeModeBehind() = runBlocking {
        val link = MakeraLink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val jog = JogEngine(link, scope)
        jog.axis = 'X'; jog.step = 0.1
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val x0 = link.status.value!!.mpos[0]
        jog.start()
        repeat(10) { jog.click(1); delay(30) }
        withTimeout(10000) {
            while (link.status.value?.let { it.isIdle && kotlin.math.abs(it.mpos[0] - (x0 + 1.0)) < 1e-6 } != true) delay(20)
        }
        delay(600)                                   // the engine's quiet time after a jog
        jog.stop()

        val ack = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("G0 X-90") { ok, reply -> ack.complete(ok to reply) }
        assertTrue("ok for G0 X-90", withTimeout(3000) { ack.await() }.first)
        withTimeout(10000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -90.0 } != true) delay(20) }
        link.disconnect(); scope.cancel()
    }

    @Test fun connectPollSendDisconnect() = runBlocking {
        val link = MakeraLink()
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val st = link.status.value!!
        assertTrue(st.raw, st.mpos.size >= 4)
        val first = st.atMs
        withTimeout(3000) { while (link.status.value!!.atMs == first) delay(20) }        // polled again
        assertTrue("latency measured", link.latencyMs.value != null)

        val ack = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("G91 G0 X-1") { ok, reply -> ack.complete(ok to reply) }
        val (ok, reply) = withTimeout(3000) { ack.await() }
        assertTrue("ok for the move: $reply", ok)
        link.sendLine("G90")
        withTimeout(3000) { while (link.pendingLines > 0) delay(10) }

        link.disconnect()
        assertEquals(ConnState.Disconnected, link.conn.value)
        delay(300)
        assertEquals("stays disconnected", ConnState.Disconnected, link.conn.value)
    }

    /** Every state the link goes through, in order (repeats collapsed). */
    private fun CoroutineScope.recordStates(link: MakeraLink): MutableList<ConnState> {
        val seen = java.util.Collections.synchronizedList(mutableListOf<ConnState>())
        launch { link.conn.collect { if (seen.lastOrNull() != it) seen += it } }
        return seen
    }

    /**
     * The machine goes quiet for 3 s (a stalled Z1 network): the link calls it Stalled, sends
     * nothing, refuses new lines, and carries on over the same connection once statuses come back.
     */
    @Test fun shortStallKeepsTheConnection() = runBlocking {
        val link = MakeraLink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val states = scope.recordStates(link)
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val x0 = link.status.value!!.mpos[0]

        link.sendLine("simfreeze 3")
        withTimeout(3000) { while (link.conn.value != ConnState.Stalled) delay(20) }
        val refused = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("G0 X-10") { ok, reply -> refused.complete(ok to reply) }
        val (ok, reply) = withTimeout(1000) { refused.await() }
        assertTrue("refused while stalled", !ok)
        assertEquals("machine not answering", reply)

        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val seen = states.toList()
        assertTrue("stalled, then back on the same connection: $seen",
            ConnState.Stalled in seen && ConnState.Lost !in seen && seen.count { it == ConnState.Connecting } == 1)
        assertEquals("the refused line never ran", x0, link.status.value!!.mpos[0], 1e-9)

        val ack = CompletableDeferred<Boolean>()
        link.sendLine("G0 X-1") { ok2, _ -> ack.complete(ok2) }
        assertTrue("lines flow again", withTimeout(3000) { ack.await() })
        link.disconnect(); scope.cancel()
    }

    /**
     * The machine goes quiet with a line still unanswered: the link doesn't wait in Stalled, it drops
     * the socket at once (that line fails) and reconnects.
     */
    @Test fun stallWithUnansweredLineDropsAtOnce() = runBlocking {
        val link = MakeraLink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val states = scope.recordStates(link)
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }

        link.sendLine("simfreeze 4")
        val ack = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("G4 P0") { ok, reply -> ack.complete(ok to reply) }
        val (ok, reply) = withTimeout(4000) { ack.await() }
        assertTrue("the unanswered line failed: $reply", !ok)
        assertEquals("link lost", reply)
        withTimeout(8000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val seen = states.toList()
        assertTrue("dropped without a stall: $seen", ConnState.Stalled !in seen && ConnState.Lost in seen)
        link.disconnect(); scope.cancel()
    }

    /** A stall longer than the give-up time drops the socket and reconnects once the machine is back. */
    @Test fun longStallGivesUpAndReconnects() = runBlocking {
        val link = MakeraLink(giveUpMs = 2500)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val states = scope.recordStates(link)
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }

        link.sendLine("simfreeze 5")
        withTimeout(5000) { while (link.conn.value != ConnState.Lost) delay(20) }
        withTimeout(10000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val seen = states.toList()
        assertTrue("stalled before giving up: $seen", seen.indexOf(ConnState.Stalled) in 0 until seen.indexOf(ConnState.Lost))
        link.disconnect(); scope.cancel()
    }

    /**
     * Homing from far away takes more than 4 s, and the Z1 answers \$H only when it's done. The "ok"
     * belongs to \$H (not reported early), and the line after it gets its own reply. That line is held
     * until homing has answered: sent during homing, the Z1 would answer it at once and never run it.
     */
    @Test fun slowHomingAnswerGoesToHoming() = runBlocking {
        val link = MakeraLink(ackTimeoutMs = 3000)      // shorter than homing, which isn't counted
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        link.sendLine("G0 X-200")
        withTimeout(10000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -200.0 } != true) delay(20) }

        var idleAt = 0L
        val homed = CompletableDeferred<Pair<Boolean, Long>>()
        val next = CompletableDeferred<Pair<Boolean, String>>()
        var nextAt = 0L
        val t0 = System.currentTimeMillis()
        link.sendLine("\$H") { ok, _ -> homed.complete(ok to System.currentTimeMillis()) }
        link.sendLine("G0 X-150") { ok, reply -> nextAt = System.currentTimeMillis(); next.complete(ok to reply) }
        withTimeout(5000) { while (link.status.value?.state != "Home") delay(10) }
        withTimeout(15000) { while (link.status.value?.isIdle != true) delay(10) }
        idleAt = System.currentTimeMillis()
        val (ok, at) = withTimeout(3000) { homed.await() }
        assertTrue("homing took over 4 s (${idleAt - t0} ms)", idleAt - t0 > 4500)
        assertTrue("\$H ok", ok)
        assertTrue("\$H answered when homing ended, not before (${idleAt - at} ms early)", at > idleAt - 400)
        val (ok2, reply2) = withTimeout(3000) { next.await() }
        assertTrue("next line's own ok: $reply2", ok2)
        assertTrue("the next line answered after \$H, not during homing", nextAt >= at)
        // It ran: a line sent during homing gets its "ok" but the machine never moves for it.
        withTimeout(10000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -150.0 } != true) delay(20) }
        link.disconnect()
    }

    /**
     * Reset during homing: \$H fails ("reset") right away, but the Z1 still sends its "ok" after the
     * alarm. That late "ok" must not be taken as the next line's reply: in Alarm, the next line gets
     * "error:Alarm lock".
     */
    @Test fun resetSwallowsTheLateReplyOfALineCut() = runBlocking {
        val link = MakeraLink()
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val homed = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("\$H") { ok, reply -> homed.complete(ok to reply) }
        withTimeout(5000) { while (link.status.value?.state != "Home") delay(10) }
        link.reset()
        assertEquals(false to "reset", withTimeout(1000) { homed.await() })

        val next = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("G0 X-50") { ok, reply -> next.complete(ok to reply) }
        val (ok, reply) = withTimeout(5000) { next.await() }
        assertTrue("the next line got its own reply, not \$H's late ok: $ok $reply", !ok && reply.contains("Alarm lock"))
        withTimeout(2000) { while (link.status.value?.isAlarm != true) delay(10) }

        val unlock = CompletableDeferred<Boolean>()
        link.sendLine("\$X") { ok3, _ -> unlock.complete(ok3) }
        assertTrue("\$X ok", withTimeout(3000) { unlock.await() })
        withTimeout(3000) { while (link.pendingLines > 0) delay(10) }
        link.disconnect()
    }

    /** The simulator is as silent as the firmware: no reply at all to \$X when not halted. */
    @Test fun simDoesNotAnswerUnlockWhenIdle() {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 700
            s.getOutputStream().apply { write(MakeraFrame.line("\$X")); flush() }
            val got = StringBuilder(); val buf = ByteArray(256)          // (the version greeting comes unasked)
            try { while (true) { val n = s.getInputStream().read(buf); if (n < 0) break; got.append(String(buf, 0, n, Charsets.ISO_8859_1)) } }
            catch (_: java.net.SocketTimeoutException) {}
            assertTrue("no reply to \$X on an idle machine: $got", "ok" !in got)
        }
    }

    /** Unlock tapped on an idle machine (or twice in Alarm) leaves no line waiting for a reply that never comes. */
    @Test fun unlockOnlyGoesOutInAlarm() = runBlocking {
        val link = MakeraLink()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { link.sent.collect { sent += it } }
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }

        suspend fun send(line: String): Boolean {
            val done = CompletableDeferred<Boolean>()
            link.sendLine(line) { ok, _ -> done.complete(ok) }
            return withTimeout(1500) { done.await() }
        }
        repeat(3) { assertTrue("a no-op that succeeds", send("\$X")) }
        assertTrue("the next line isn't held up", send("G0 X-5"))
        assertEquals("not sent when idle", 0, sent.count { it == "\$X" })

        withTimeout(5000) { while (link.status.value?.isIdle != true) delay(20) }
        link.reset()
        assertTrue("sent right after a reset, before a status says Alarm", send("\$X"))
        assertTrue("a second tap", send("\$X"))
        assertTrue(send("G0 X-6"))
        assertEquals("sent once", 1, sent.count { it == "\$X" })
        withTimeout(5000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -6.0 } != true) delay(20) }
        link.disconnect(); scope.cancel()
    }

    /** Lines the firmware never answers (\$I) fill both places; after the timeout the next line goes out. */
    @Test fun missingRepliesDontJamTheQueue() = runBlocking {
        val link = MakeraLink(ackTimeoutMs = 1000)
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val t0 = System.currentTimeMillis()
        val moved = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("\$I"); link.sendLine("\$I")
        link.sendLine("G0 X-5") { ok, reply -> moved.complete(ok to reply) }
        val (ok, reply) = withTimeout(4000) { moved.await() }
        val took = System.currentTimeMillis() - t0
        assertTrue("waited for the timeout first ($took ms)", took >= 1000)
        assertTrue("answered by the machine, not timed out: '$reply'", ok && reply.startsWith("ok"))
        assertEquals(0, link.pendingLines)
        link.disconnect()
    }

    /** A line cut by a reset is reported once, also when the link goes before its late reply came. */
    @Test fun resetThenDisconnectReportsOnce() = runBlocking {
        val link = MakeraLink()
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        val replies = java.util.concurrent.CopyOnWriteArrayList<String>()
        link.sendLine("\$H") { _, reply -> replies += reply }
        withTimeout(5000) { while (link.status.value?.state != "Home") delay(10) }
        link.reset(); link.disconnect()
        delay(300)
        assertEquals(listOf("reset"), replies.toList())
    }

    @Test fun homingLinesAreRecognised() {
        for (l in listOf("\$H", "\$h", " \$H ", "\$H X", "\$HZ", "G28", "g28.2", "G28 X0")) assertTrue(l, MakeraLink.isHoming(l))
        for (l in listOf("\$X", "G28.1", "G280", "G0 X1", "M28")) assertTrue(l, !MakeraLink.isHoming(l))
    }

    /** \$H ends at the soft max (-1), like the real Z1, so the first move after homing doesn't alarm. */
    @Test fun moveAfterHomingStaysInsideSoftLimits() = runBlocking {
        val link = MakeraLink()
        link.connect(MachineTarget("sim", "127.0.0.1", port))
        withTimeout(5000) { while (link.conn.value != ConnState.Connected) delay(20) }
        link.sendLine("\$H")
        withTimeout(15000) {
            while (link.status.value?.let { it.isIdle && it.mpos.take(3).all { m -> m == -1.0 } } != true) delay(50)
        }
        val ack = CompletableDeferred<Pair<Boolean, String>>()
        link.sendLine("G91 G0 X-1") { ok, reply -> ack.complete(ok to reply) }
        val (ok, reply) = withTimeout(3000) { ack.await() }
        assertTrue("ok for the first move after homing: $reply", ok)
        link.sendLine("G90")
        // The firmware (and the sim) waits 100 ms before running a queue that was empty: wait for the position.
        withTimeout(5000) { while (link.status.value?.let { it.isIdle && it.mpos[0] == -2.0 } != true) delay(20) }
        assertEquals(link.status.value!!.raw, "Idle", link.status.value!!.state)
        link.disconnect()
    }
}
