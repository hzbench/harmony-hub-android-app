package com.harmonyhub.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunningActivityTest {
    private fun button(key: String, label: String) =
        """{"key":"$key","label":"$label","deviceId":"1","command":"Cmd$key","transport":"ir"}"""

    @Test fun parsesTheThreeButtonsInOrder() {
        val running = RunningActivity.parse(
            """{"id":"watch","name":"Watch TV","buttons":[${button("volumedown", "Volume down")},${button("play", "Play")},${button("volumeup", "Volume up")}]}"""
        )!!
        assertEquals("Watch TV", running.name)
        assertEquals(listOf("volumedown", "play", "volumeup"), running.buttons.map { it.key })
        assertEquals(LockButton("play", "Play", "1", "Cmdplay", "ir"), running.buttons[1])
    }

    @Test fun nothingRunningIsNull() {
        assertNull(RunningActivity.parse(""))
        assertNull(RunningActivity.parse(null))
        assertNull(RunningActivity.parse("   "))
    }

    @Test fun garbageIsNull() {
        assertNull(RunningActivity.parse("not json"))
        assertNull(RunningActivity.parse("[]"))
        assertNull(RunningActivity.parse("""{"id":"a","name":"A"}"""))
        assertNull(RunningActivity.parse("""{"name":"A","buttons":[${button("play", "Play")}]}"""))
    }

    @Test fun incompleteButtonsAreDroppedAndNoButtonsIsNull() {
        val partial = RunningActivity.parse(
            """{"id":"a","name":"A","buttons":[{"label":"Play"},${button("play", "Play")},{"label":"X","deviceId":"1","command":"","transport":"ir"}]}"""
        )!!
        assertEquals(1, partial.buttons.size)
        assertNull(RunningActivity.parse("""{"id":"a","name":"A","buttons":[{"label":"Play"}]}"""))
        assertNull(RunningActivity.parse("""{"id":"a","name":"A","buttons":[]}"""))
    }

    @Test fun aJsonNullIsMissingNotTheTextNull() {
        // Android reads a JSON null back as the text "null"; it must not become a device id.
        val nulls = """{"id":"a","name":"A","buttons":[{"label":"Play","deviceId":null,"command":"Play","transport":"ir"},{"label":"Play","deviceId":"1","command":null,"transport":"ir"}]}"""
        assertNull(RunningActivity.parse(nulls))
        assertNull(RunningActivity.parse("""{"id":null,"name":"A","buttons":[${button("play", "Play")}]}"""))
        assertEquals("a", RunningActivity.parse("""{"id":"a","name":null,"buttons":[${button("play", "Play")}]}""")!!.name)
    }

    @Test fun tooLongValuesAreRejectedNotShortened() {
        val long = "x".repeat(200)
        val tooLongCommand = """{"label":"Play","deviceId":"1","command":"$long","transport":"ir"}"""
        assertNull(RunningActivity.parse("""{"id":"a","name":"A","buttons":[$tooLongCommand]}"""))
        val mixed = RunningActivity.parse("""{"id":"a","name":"A","buttons":[$tooLongCommand,${button("play", "Play")}]}""")!!
        assertEquals(listOf("play"), mixed.buttons.map { it.key })
        assertNull(RunningActivity.parse("""{"id":"$long","name":"A","buttons":[${button("play", "Play")}]}"""))
    }

    @Test fun atMostFiveButtons() {
        val many = (1..6).joinToString(",") { button("k$it", "B$it") }
        assertEquals(5, RunningActivity.parse("""{"id":"a","name":"A","buttons":[$many]}""")!!.buttons.size)
    }

    private fun running(vararg keys: String) =
        RunningActivity("a", "A", keys.map { LockButton(it, it, "1", it, "ir") })

    private fun collapsed(vararg keys: String) = running(*keys).let { r -> r.compactButtons().map { r.buttons[it].key } }

    @Test fun okIsTheFifthButtonAndStaysLast() {
        val keys = listOf("volumedown", "play", "volumeup", "mute", "ok")
        val parsed = RunningActivity.parse("""{"id":"a","name":"A","buttons":[${keys.joinToString(",") { button(it, it) }}]}""")!!
        assertEquals(keys, parsed.buttons.map { it.key })
    }

    @Test fun collapsedPutsOkBetweenTheVolumeButtons() {
        val expected = listOf("volumedown", "ok", "volumeup")
        assertEquals(expected, collapsed("volumedown", "play", "volumeup", "mute", "ok"))
        assertEquals(expected, collapsed("volumedown", "play", "volumeup", "ok"))
        assertEquals(expected, collapsed("volumedown", "volumeup", "ok"))
    }

    @Test fun collapsedWithoutOkIsUnchanged() {
        assertEquals(listOf("volumedown", "play", "volumeup"), collapsed("volumedown", "play", "volumeup", "mute"))
        assertEquals(listOf("volumedown", "play", "volumeup"), collapsed("volumedown", "play", "volumeup"))
        assertEquals(listOf("volumedown", "volumeup", "mute"), collapsed("volumedown", "volumeup", "mute"))
        assertEquals(listOf("play"), collapsed("play"))
        // The order the hub sends.
        assertEquals(listOf("play", "volumedown", "volumeup"), collapsed("play", "mute", "volumedown", "volumeup"))
    }

    @Test fun collapsedWithOkButNotBothVolumeButtons() {
        assertEquals(listOf("play", "ok"), collapsed("play", "ok"))
        assertEquals(listOf("volumedown", "play", "ok"), collapsed("volumedown", "play", "mute", "ok"))
    }

    @Test fun nameIsCleanedCappedAndFallsBackToTheId() {
        assertEquals("Den", RunningActivity.parse("""{"id":"a","name":"D\ten\n","buttons":[${button("play", "Play")}]}""")!!.name)
        assertEquals(RunningActivity.MAX_NAME, RunningActivity.parse("""{"id":"a","name":"${"x".repeat(200)}","buttons":[${button("play", "Play")}]}""")!!.name.length)
        assertEquals("a", RunningActivity.parse("""{"id":"a","name":"  ","buttons":[${button("play", "Play")}]}""")!!.name)
    }

    @Test fun theWidgetSaysWhenNothingIsRunning() {
        assertEquals(WidgetState.NothingRunning, WidgetState.of(null))
        assertEquals(WidgetState.NothingRunning, WidgetState.of(RunningActivity.parse("")))
    }

    private fun widget(vararg keys: String) = WidgetState.of(running(*keys)) as WidgetState.Running

    @Test fun theWidgetShowsVolumeAndMuteInItsOwnOrder() {
        val shown = widget("volumedown", "play", "volumeup", "mute", "ok")
        assertEquals("A", shown.name)
        assertEquals(listOf("volumedown", "mute", "volumeup"), shown.buttons.keys.toList())
        assertEquals(listOf("volumedown", "mute", "volumeup"), shown.buttons.values.map { it.command })
    }

    @Test fun theWidgetLeavesOutWhatTheHubDoesNotOffer() {
        assertEquals(listOf("volumedown", "volumeup"), widget("volumeup", "volumedown").buttons.keys.toList())
        // Still running, so Stop is there even without a volume button.
        assertEquals(emptyList<String>(), widget("play").buttons.keys.toList())
    }

    @Test fun aButtonIsFoundByItsKey() {
        assertEquals("mute", running("play", "mute").button("mute")!!.command)
        assertNull(running("play").button("mute"))
    }

    @Test fun roundTripsThroughJson() {
        val original = RunningActivity("a", "A", listOf(LockButton("play", "Play", "rk", "Play", "roku")))
        assertEquals(original, RunningActivity.parse(original.toJson()))
    }
}
