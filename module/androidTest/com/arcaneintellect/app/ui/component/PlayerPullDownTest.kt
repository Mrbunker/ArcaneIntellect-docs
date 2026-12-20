package com.arcaneintellect.app.ui.component

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PlayerPullDownTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var motion: PlayerOverlayMotion
    private lateinit var scroll: ScrollState
    private val player get() = compose.onNodeWithTag("player")

    private fun mount(enabled: Boolean = true, withList: Boolean = false) {
        compose.setContent {
            val scope = rememberCoroutineScope()
            motion = remember(scope) { PlayerOverlayMotion(scope) }
            LaunchedEffect(motion) { motion.open() }
            Box(Modifier.size(320.dp).testTag("player").playerPullDown(motion, enabled, 0)) {
                if (withList) {
                    scroll = rememberScrollState(160)
                    Box(Modifier.fillMaxSize().verticalScroll(scroll)) {
                        Box(Modifier.height(800.dp))
                    }
                }
            }
        }
        compose.runOnIdle { assertTrue(motion.canDrag) }
    }

    @Test fun longPullTracksFingerWithResistanceThenDismisses() {
        mount()
        player.performTouchInput {
            down(Offset(center.x, 1f))
            moveBy(Offset(0f, height * 0.35f), 200)
        }
        compose.runOnIdle { assertTrue(motion.progress in 0.66f..0.99f) }
        player.performTouchInput { up() }
        compose.runOnIdle { assertFalse(motion.visible) }
    }

    @Test fun shortSlowPullSpringsBack() {
        mount()
        player.performTouchInput {
            swipe(Offset(center.x, 1f), Offset(center.x, height * 0.18f), 500)
        }
        compose.runOnIdle {
            assertTrue(motion.canDrag)
            assertEquals(1f, motion.progress, 0f)
        }
    }

    @Test fun shortFastFlingDismisses() {
        mount()
        player.performTouchInput {
            swipe(Offset(center.x, 1f), Offset(center.x, height * 0.22f), 32)
        }
        compose.runOnIdle { assertFalse(motion.visible) }
    }

    @Test fun lowerListReceivesItsDownwardScroll() {
        mount(withList = true)
        player.performTouchInput { swipe(center, Offset(center.x, height * 0.9f), 250) }
        compose.runOnIdle {
            assertTrue(scroll.value < 160)
            assertTrue(motion.canDrag)
        }
    }

    @Test fun horizontalGestureDoesNotDismiss() {
        mount()
        player.performTouchInput {
            swipe(Offset(center.x, 2f), Offset(width * 0.95f, 8f), 100)
        }
        compose.runOnIdle { assertTrue(motion.canDrag) }
    }

    @Test fun disabledGestureLeavesPlayerOpen() {
        mount(enabled = false)
        player.performTouchInput { swipe(Offset(center.x, 1f), center, 120) }
        compose.runOnIdle { assertTrue(motion.canDrag) }
    }

    @Test fun reopeningDuringCloseCancelsThePendingHide() {
        mount()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            motion.close()
            assertFalse(motion.handlesBack)
        }
        compose.mainClock.advanceTimeBy(80)
        compose.runOnIdle {
            assertTrue(motion.progress > 0f && motion.progress < 1f)
            val before = motion.progress
            motion.open()
            assertEquals(before, motion.progress, 0f)
            assertTrue(motion.handlesBack)
        }
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertTrue(motion.canDrag) }
    }
}
