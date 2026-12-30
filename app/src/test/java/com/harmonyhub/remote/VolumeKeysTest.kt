package com.harmonyhub.remote

import com.harmonyhub.remote.VolumeKeys.Direction.DOWN
import com.harmonyhub.remote.VolumeKeys.Direction.UP
import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeKeysTest {
    private val scripts = mutableListOf<String>()
    private val replies = mutableListOf<(String?) -> Unit>()
    private val phone = mutableListOf<VolumeKeys.Direction>()
    private val keys = VolumeKeys({ script, reply -> scripts += script; replies += reply }) { phone += it }

    private fun press(d: VolumeKeys.Direction) = VolumeKeys.pressScript(d)
    private fun again(d: VolumeKeys.Direction) = VolumeKeys.repeatScript(d)
    private fun letGo(d: VolumeKeys.Direction) = VolumeKeys.releaseScript(d)

    @Test fun aTapIsOnePressAndOneRelease() {
        keys.keyDown(UP, 0)
        keys.keyUp(UP)
        assertEquals(listOf(press(UP), letGo(UP)), scripts)
        assertEquals(emptyList<VolumeKeys.Direction>(), phone)
    }

    @Test fun repeatsAskOnlyForTheOlderHook() {
        keys.keyDown(DOWN, 0)
        replies[0]("true")
        keys.keyDown(DOWN, 1)
        keys.keyDown(DOWN, 2)
        keys.keyUp(DOWN)
        assertEquals(listOf(press(DOWN), again(DOWN), again(DOWN), letGo(DOWN)), scripts)
        assertEquals(emptyList<VolumeKeys.Direction>(), phone)
    }

    @Test fun withNoTargetTheHeldKeyChangesThePhonesVolume() {
        keys.keyDown(UP, 0)
        replies[0]("false")
        keys.keyDown(UP, 1)
        keys.keyUp(UP)
        assertEquals(listOf(UP, UP), phone)
        assertEquals(listOf(press(UP), letGo(UP)), scripts)
    }

    @Test fun aTapAnsweredAfterTheKeyIsUpStillChangesThePhonesVolume() {
        keys.keyDown(DOWN, 0)
        keys.keyUp(DOWN)
        replies[0]("false")
        assertEquals(listOf(DOWN), phone)
    }

    @Test fun eachPressAsksThePageAgain() {
        keys.keyDown(UP, 0)
        replies[0]("false")
        keys.keyUp(UP)
        keys.keyDown(UP, 0)
        keys.keyDown(UP, 1)
        assertEquals(listOf(UP), phone)
        assertEquals(listOf(press(UP), letGo(UP), press(UP), again(UP)), scripts)
    }

    @Test fun anUnclearAnswerLeavesThePhoneAlone() {
        keys.keyDown(UP, 0)
        replies[0]("null")   // the hook threw
        replies[0](null)
        assertEquals(emptyList<VolumeKeys.Direction>(), phone)
    }

    @Test fun losingFocusEndsEveryHoldOnce() {
        keys.keyDown(UP, 0)
        keys.keyDown(DOWN, 0)
        keys.releaseAll()
        keys.releaseAll()
        keys.keyDown(UP, 3)
        keys.keyUp(UP)
        keys.keyUp(DOWN)
        assertEquals(listOf(press(UP), press(DOWN), letGo(UP), letGo(DOWN)), scripts)
    }

    @Test fun aLostKeyUpIsEndedBeforeTheNextPress() {
        keys.keyDown(UP, 0)
        keys.keyDown(UP, 0)
        assertEquals(listOf(press(UP), letGo(UP), press(UP)), scripts)
    }

    @Test fun aKeyUpWithoutAPressSaysNothing() {
        keys.keyUp(UP)
        keys.releaseAll()
        assertEquals(emptyList<String>(), scripts)
    }
}
