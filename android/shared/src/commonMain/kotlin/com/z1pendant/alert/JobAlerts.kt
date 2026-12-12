package com.z1pendant.alert

import com.z1pendant.JobTools
import com.z1pendant.JobView
import com.z1pendant.link.MachineStatus
import com.z1pendant.temp.TempLimits
import com.z1pendant.temp.TempWarn
import com.z1pendant.temp.boxTemp
import com.z1pendant.temp.spindleTemp
import com.z1pendant.ui.fmtDuration
import com.z1pendant.util.Fmt

/** What an alert is about. Each kind has its own notification, so a newer one replaces the older. */
enum class AlertKind { TOOL_CHANGE, JOB_DONE, ALARM, TEMPERATURE }

/** One alert for the phone to show (with sound). [key] says which event it is: the same key is never shown twice. */
data class Alert(val kind: AlertKind, val title: String, val text: String, val key: String)

/**
 * The phone's side of job alerts: a system notification with sound and vibration. Android: notification
 * channels, and a foreground service while a job runs so the link keeps going with the screen off.
 * iOS: UNUserNotificationCenter.
 */
interface Alerts {
    fun show(a: Alert)
    /** The [kind]'s notification is out of date (the tool change is done, the alarm cleared): take it away. */
    fun clear(kind: AlertKind)
    /** A job is running: the ongoing "Job running · 42%" line ([text]), or null once it's over. */
    fun ongoing(text: String?) {}

    /** Nothing shown (tests, previews). */
    object None : Alerts {
        override fun show(a: Alert) {}
        override fun clear(kind: AlertKind) {}
    }
}

/**
 * Decides when to alert someone who isn't looking at the screen: a tool change waiting, the job
 * over, an alarm during a job, a temperature close to its limit. Fed once per status by the view
 * model (after its job and temperature tracking), so it sees every status but alerts once per
 * event: a tool change by its tool and line (as the tool change popup), an alarm and a temperature
 * warning by their rising edge, the job's end once per job.
 *
 * With [enabled] off it keeps following the machine but shows nothing, so turning it back on in
 * the middle of a job doesn't replay what already happened.
 */
class JobAlerts(private val sink: Alerts) {
    var enabled = true
        set(v) {
            if (field && !v) { AlertKind.entries.forEach(sink::clear); setOngoing(null) }
            field = v
        }

    private var toolKey: String? = null
    private var toolShown = false
    private var wasAlarm = false
    private var alarmShown = false
    private var temp: TempWarn? = null
    /** A job was seen since the last end: its end is worth an alert. */
    private var jobSeen = false
    private var lastJob: JobView? = null
    private var ongoingText: String? = null

    /**
     * One status. [job] is the view model's job (null when there's none, or while the link is down);
     * [watching] is true while a job runs or the link dropped during one, which keeps the ongoing
     * notification (and on Android the service) up. [warn] is the view model's temperature warning;
     * [alarmReason] the halt in words; [ownStop] is true while our own Stop is under way (its Alarm
     * is no surprise).
     */
    fun onStatus(st: MachineStatus?, job: JobView?, tools: JobTools?, warn: TempWarn?, limits: TempLimits,
                 alarmReason: String?, ownStop: Boolean, watching: Boolean) {
        if (job != null) { jobSeen = true; lastJob = job }
        setOngoing(if (watching) ongoingLine(job ?: lastJob, job == null) else null)
        if (st == null) return

        // Tool change: the Z1 waits in "Tool" for the user to put in the next tool.
        val waiting = st.state.equals("Tool", true) && (job != null || st.job != null)
        if (waiting) {
            val key = "${st.toolTarget}:${(st.job ?: job?.progress)?.line}"
            if (key != toolKey) {
                toolKey = key
                val t = st.toolTarget
                val what = toolName(t) + (t?.takeIf { it > 0 }?.let { tools?.describe(it) }?.let { " · $it" } ?: "")
                toolShown = emit(Alert(AlertKind.TOOL_CHANGE, "Tool change waiting", "Put in $what", "tool:$key"))
            }
        } else if (toolShown) {
            toolShown = false
            sink.clear(AlertKind.TOOL_CHANGE)
        }

        // Alarm during a job (not our own Stop's).
        val alarm = st.isAlarm
        if (alarm && !wasAlarm && !ownStop && (job != null || st.job != null)) {
            val name = (job ?: lastJob)?.file?.name
            alarmShown = emit(Alert(AlertKind.ALARM, "Machine alarm", (alarmReason ?: "The Z1 is in Alarm") +
                (name?.let { " · $it" } ?: ""), "alarm:${st.atMs}"))
        }
        if (!alarm && wasAlarm && alarmShown) { alarmShown = false; sink.clear(AlertKind.ALARM) }
        wasAlarm = alarm

        // Temperature close to its limit: once per crossing (TempTrace.warn's 1 °C hysteresis keeps it from flickering).
        if (warn != null && warn != temp) {
            val (what, v, lim) = when (warn) {
                TempWarn.SPINDLE -> Triple("Spindle", st.spindleTemp, limits.spindle)
                TempWarn.BOX -> Triple("Power box", st.boxTemp, limits.box)
            }
            emit(Alert(AlertKind.TEMPERATURE, "$what temperature high",
                "${v?.let { Fmt.fixed(it, 1) } ?: "?"} °C, the Z1 stops at ${Fmt.fixed(lim, 0)} °C", "temp:$warn:${st.atMs}"))
        }
        temp = warn
    }

    /**
     * The job is over (the view model's jobEnded). [ownStop]: we stopped it (no alert: the user is
     * at the screen). [whileAway]: it ended while the link was down, so how it ended is unknown.
     * After an alarm alert nothing more: that notification already says why and which job.
     */
    fun jobEnded(st: MachineStatus, ownStop: Boolean, whileAway: Boolean, alarmReason: String?) {
        if (!jobSeen) return
        jobSeen = false
        val j = lastJob
        lastJob = null
        toolKey = null
        if (toolShown) { toolShown = false; sink.clear(AlertKind.TOOL_CHANGE) }
        setOngoing(null)
        if (ownStop || alarmShown) return
        val name = j?.file?.name ?: "The job"
        val key = "end:${j?.file?.path}:${j?.progress?.elapsedS}"
        emit(when {
            st.isAlarm -> Alert(AlertKind.JOB_DONE, "Job stopped", "$name · ${alarmReason ?: "the Z1 went into Alarm"}", key)
            whileAway -> Alert(AlertKind.JOB_DONE, "Job over", "$name ended while the pendant was away", key)
            else -> Alert(AlertKind.JOB_DONE, "Job done", "$name finished" +
                (j?.progress?.elapsedS?.takeIf { it > 0 }?.let { " in ${fmtDuration(it)}" } ?: ""), key)
        })
    }

    /** The view model is going away (the app closed): no ongoing notification left behind. */
    fun close() = setOngoing(null)

    private fun emit(a: Alert): Boolean {
        if (!enabled) return false
        sink.show(a)
        return true
    }

    private fun setOngoing(text: String?) {
        val t = text?.takeIf { enabled }
        if (t == ongoingText) return
        ongoingText = t
        sink.ongoing(t)
    }

    private fun ongoingLine(j: JobView?, linkDown: Boolean): String {
        val name = j?.file?.name
        if (linkDown) return listOfNotNull(name, "no link to the Z1").joinToString(" · ")
        return listOfNotNull(name, j?.let { "${it.percent}%" }).joinToString(" · ").ifEmpty { "Job running" }
    }

    companion object {
        /** The tool the Z1 asks for, in words: "T3", "the laser probe", "the 3D probe". */
        fun toolName(target: Int?): String = when (target) {
            0 -> "the laser probe"
            com.z1pendant.probe.PROBE_TOOL -> "the 3D probe"
            null -> "the next tool"
            else -> "T$target"
        }
    }
}
