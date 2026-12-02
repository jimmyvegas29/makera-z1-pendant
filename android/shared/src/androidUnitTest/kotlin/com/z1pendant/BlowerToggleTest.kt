package com.z1pendant

import com.z1pendant.hotkeys.BuiltIn
import com.z1pendant.hotkeys.Hotkey
import com.z1pendant.hotkeys.Kind
import com.z1pendant.hotkeys.Step
import com.z1pendant.hotkeys.Trigger
import com.z1pendant.hotkeys.foldBlowerPair
import com.z1pendant.link.GrblishDialect
import com.z1pendant.ui.toggleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** The spindle blower (switch.spindlefan, M811 / M812) as one toggle, like the light and vacuum. */
class BlowerToggleTest {
    private fun g(label: String, code: String, shown: Boolean = true, trig: List<Trigger> = emptyList()) =
        Hotkey(label = label, icon = "mi:Toys", kind = Kind.GCODE, steps = listOf(Step.GCode(code)),
            showOnMain = shown, triggers = trig)

    @Test fun userPairFoldsIntoOneToggle() {
        val home = Hotkey.defaults()[1]
        val a = Trigger(24, false, null, "Volume up")
        val b = Trigger(25, false, null, "Volume down")
        val l = listOf(home, g("Blower on", "M811", trig = listOf(a)), g("Blower off", " m812 ", shown = false, trig = listOf(b)))
        val out = foldBlowerPair(l)
        assertEquals(2, out.size)
        assertSame(home, out[0])
        val t = out[1]
        assertEquals("Blower", t.label)
        assertEquals(Kind.BUILTIN, t.kind)
        assertEquals(listOf(Step.Builtin(BuiltIn.BLOWER_TOGGLE)), t.steps)
        assertEquals(listOf(a, b), t.triggers)
        assertEquals(true, t.showOnMain)
        assertEquals(l[1].id, t.id)
        assertEquals(false, t.onlyIdle)
    }

    @Test fun labelKeepsTheUsersName() {
        assertEquals("Spindle fan", foldBlowerPair(listOf(g("Fan off", "M812"), g("Spindle fan ON", "M811")))[0].label)
        assertEquals("Blower", foldBlowerPair(listOf(g("on", "M811"), g("off", "M812")))[0].label)
    }

    @Test fun leftAloneWithoutBothHalves() {
        val one = listOf(g("Blower on", "M811"))
        assertSame(one, foldBlowerPair(one))
        val withS = listOf(g("Blower 50%", "M811 S50"), g("Blower off", "M812"))
        assertSame(withS, foldBlowerPair(withS))
        assertEquals(Hotkey.defaults().map { it.label }, foldBlowerPair(Hotkey.defaults()).map { it.label })
    }

    @Test fun tileStateFollowsTheDiagnoseField() {
        val tile = Hotkey.defaults().first { it.label == "Blower" }
        assertEquals(true, toggleState(tile, mapOf("blower" to true), connected = true))
        assertEquals(false, toggleState(tile, mapOf("blower" to false), connected = true))
        assertNull(toggleState(tile, mapOf("blower" to true), connected = false))
        assertNull(toggleState(tile, emptyMap(), connected = true))
        assertEquals(listOf("M811"), GrblishDialect.blower(true))
        assertEquals(listOf("M812"), GrblishDialect.blower(false))
    }
}
