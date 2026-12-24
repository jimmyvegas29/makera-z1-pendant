package com.z1pendant

import com.z1pendant.alert.Alert
import com.z1pendant.alert.AlertKind
import com.z1pendant.alert.Alerts
import com.z1pendant.alert.JobAlerts
import com.z1pendant.link.JobFile
import com.z1pendant.link.MachineStatus
import com.z1pendant.link.StatusParser
import com.z1pendant.temp.TempLimits
import com.z1pendant.temp.TempTrace
import com.z1pendant.temp.TempWarn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When job alerts fire: once per event, whatever the number of statuses it spans. */
class JobAlertsTest {
    private class Sink : Alerts {
        val shown = mutableListOf<Alert>()
        val cleared = mutableListOf<AlertKind>()
        val ongoing = mutableListOf<String?>()
        override fun show(a: Alert) { shown += a }
        override fun clear(kind: AlertKind) { cleared += kind }
        override fun ongoing(text: String?) { ongoing += text }
    }

    private val sink = Sink()
    private val alerts = JobAlerts(sink)
    private val file = JobFile("/sd/gcodes/plate.nc", "abc")
    private val tools = JobTools(listOf(ToolChange(1, 1), ToolChange(3, 200)), mapOf(3 to "3.175mm Flat End"), 400)
    private var t = 0L

    /** A status like the Z1's: state, the tool asked for, job line, spindle and box temperatures. */
    private fun st(state: String, target: Int = 1, line: Int? = 120, spindle: Double = 40.0, box: Double = 30.0, halt: Int? = null): MachineStatus =
        StatusParser.parse("<$state|MPos:-1,-1,-1,0,0|WPos:0,0,0,0,0|F:0.0,1000.0,100.0|" +
            "S:0.0,10000.0,100.0,0,$spindle,$box,0,0,0,0|T:1,-7.1,$target" + (line?.let { "|P:$it,30,600" } ?: "") +
            (halt?.let { "|H:$it" } ?: "") + ">", t++)!!

    private fun view(s: MachineStatus) = s.job?.let { JobView(it, file, 400) }

    private fun feed(s: MachineStatus, job: JobView? = view(s), warn: TempWarn? = null, ownStop: Boolean = false, reason: String? = null) =
        alerts.onStatus(s, job, tools, warn, TempLimits.DEFAULT, reason, ownStop, watching = job != null)

    @Test fun toolChangeOnceThenCleared() {
        feed(st("Run"))
        repeat(20) { feed(st("Tool", target = 3, line = 200)) }
        assertEquals(1, sink.shown.size)
        val a = sink.shown[0]
        assertEquals(AlertKind.TOOL_CHANGE, a.kind)
        assertEquals("Tool change waiting", a.title)
        assertEquals("Put in T3 · 3.175mm Flat End", a.text)
        assertTrue(sink.cleared.isEmpty())
        feed(st("Run", target = 3, line = 201))
        feed(st("Run", target = 3, line = 202))
        assertEquals(listOf(AlertKind.TOOL_CHANGE), sink.cleared)
        // The next change (another tool, another line) alerts again.
        feed(st("Tool", target = 4, line = 300))
        assertEquals(2, sink.shown.size)
        assertEquals("Put in T4", sink.shown[1].text)
    }

    @Test fun probeToolInWords() {
        feed(st("Tool", target = com.z1pendant.probe.PROBE_TOOL, line = 0))
        assertEquals("Put in the 3D probe", sink.shown.single().text)
    }

    @Test fun noToolAlertWithoutAJob() {
        repeat(5) { feed(st("Tool", target = 3, line = null)) }
        assertTrue(sink.shown.isEmpty())
    }

    @Test fun jobDoneOnce() {
        repeat(5) { feed(st("Run", line = 100 + it)) }
        val idle = st("Idle", line = null)
        feed(idle, job = null)
        alerts.jobEnded(idle, ownStop = false, whileAway = false, alarmReason = null)
        alerts.jobEnded(idle, ownStop = false, whileAway = false, alarmReason = null)
        repeat(5) { feed(st("Idle", line = null), job = null) }
        val a = sink.shown.single()
        assertEquals(AlertKind.JOB_DONE, a.kind)
        assertEquals("Job done", a.title)
        assertEquals("plate.nc finished in 10m 00s", a.text)
        // The ongoing line came and went.
        assertEquals("plate.nc · 25%", sink.ongoing.first())
        assertNull(sink.ongoing.last())
    }

    @Test fun jobEndedInAlarmIsStopped() {
        feed(st("Run"))
        val alarm = st("Alarm", line = null, halt = 1)
        alerts.jobEnded(alarm, ownStop = false, whileAway = false, alarmReason = "Stopped by hand")
        assertEquals("Job stopped", sink.shown.single().title)
        assertEquals("plate.nc · Stopped by hand", sink.shown.single().text)
    }

    @Test fun ourOwnStopIsQuiet() {
        feed(st("Run"))
        feed(st("Alarm"), ownStop = true)
        alerts.jobEnded(st("Alarm", line = null), ownStop = true, whileAway = false, alarmReason = null)
        assertTrue(sink.shown.isEmpty())
    }

    @Test fun endedWhileAway() {
        feed(st("Run"))
        alerts.jobEnded(st("Idle", line = null), ownStop = false, whileAway = true, alarmReason = null)
        assertEquals("Job over", sink.shown.single().title)
    }

    @Test fun alarmOnceThenCleared() {
        feed(st("Run"))
        repeat(10) { feed(st("Alarm", halt = 9), reason = "Spindle overheated") }
        val a = sink.shown.single()
        assertEquals(AlertKind.ALARM, a.kind)
        assertEquals("Spindle overheated · plate.nc", a.text)
        // The job then ends in that alarm: the alarm notification already said so.
        alerts.jobEnded(st("Alarm", line = null, halt = 9), ownStop = false, whileAway = false, alarmReason = "Spindle overheated")
        assertEquals(1, sink.shown.size)
        feed(st("Idle", line = null), job = null)
        assertEquals(listOf(AlertKind.ALARM), sink.cleared)
    }

    @Test fun noAlarmAlertWithoutAJob() {
        feed(st("Alarm", line = null), job = null)
        assertTrue(sink.shown.isEmpty())
    }

    @Test fun temperatureOncePerCrossing() {
        val lim = TempLimits.DEFAULT                                  // spindle 70 °C: warns from 65
        var warn: TempWarn? = null
        fun at(spindle: Double) {
            val s = st("Run", spindle = spindle)
            warn = TempTrace.warn(spindle, 30.0, lim, warn)
            feed(s, warn = warn)
        }
        listOf(60.0, 64.0, 65.2, 66.0, 65.0, 64.5, 65.5, 66.0).forEach(::at)
        assertEquals(1, sink.shown.size)                              // 64.5 is inside the 1 °C hysteresis
        assertEquals("Spindle temperature high", sink.shown[0].title)
        assertEquals("65.2 °C, the Z1 stops at 70 °C", sink.shown[0].text)
        listOf(63.0, 62.0, 65.1).forEach(::at)                       // cooled down, then crossed again
        assertEquals(2, sink.shown.size)
    }

    @Test fun settingOffShowsNothing() {
        alerts.enabled = false
        feed(st("Run"))
        feed(st("Tool", target = 3, line = 200))
        feed(st("Alarm"))
        feed(st("Run", spindle = 69.0), warn = TempWarn.SPINDLE)
        alerts.jobEnded(st("Idle", line = null), ownStop = false, whileAway = false, alarmReason = null)
        assertTrue(sink.shown.isEmpty())
        assertTrue(sink.ongoing.isEmpty())
    }

    @Test fun turningOffClearsWhatsShown() {
        feed(st("Run"))
        feed(st("Tool", target = 3, line = 200))
        alerts.enabled = false
        assertTrue(AlertKind.TOOL_CHANGE in sink.cleared)
        assertNull(sink.ongoing.last())
        // Back on in the same tool change: it isn't announced again.
        alerts.enabled = true
        feed(st("Tool", target = 3, line = 200))
        assertEquals(1, sink.shown.size)
    }
}
