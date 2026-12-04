package com.v1per.synthx.playback

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real [SynthXPlaybackService]'s exits close the open play with logout: removing the app's task
 * from Recents (`onTaskRemoved`) and the service being stopped and destroyed without a task removal.
 *
 * Same lifecycle discipline as [PlaybackServiceExitInstrumentedTest]: each test starts from a
 * destroyed service and ends with its own instance destroyed. Items are built by [buildMediaItem], so
 * they carry the song id the recorder needs, and loaded through a controller flagged as the
 * media-notification controller, so releasing it does not trigger the owner gate's stop.
 */
@RunWith(AndroidJUnit4::class)
class ListenHistoryServiceExitInstrumentedTest : PlaybackServiceTestBase() {

    override val createEngineInSetUp = false
    override val connectExtraControllerInSetUp = false

    private val sink = RecordingListenSink()

    @Before fun startFromADestroyedService() {
        PlaybackServiceLifecycle.stopAndAwaitDestroyed(context)
        onMain {
            ListenHistoryRecorder.sinkOverride = sink
            ListenHistoryRecorder.resetForTest()
        }
    }

    @After fun endWithThisTestsServiceDestroyed() {
        if (runCatching { onMain { extraController.isConnected } }.getOrDefault(false)) releaseExtraController()
        PlaybackServiceLifecycle.stopAndAwaitDestroyed(context)
        onMain {
            ListenHistoryRecorder.sinkOverride = classListenSink
            ListenHistoryRecorder.resetForTest()
        }
    }

    /** Loads three songs and plays the first until the recorder has opened its play. */
    private fun playThreeSongs() {
        extraController = connectExtraController(notificationFlagHints())
        onMain {
            extraController.setMediaItems((0 until 3).map { buildMediaItem("slot-$it", song("song-$it"), null) }, 0, 0L)
            extraController.prepare()
            extraController.play()
        }
        await("playing") { onMain { extraController.isPlaying } }
        await("play opened") { sink.opens.isNotEmpty() }
    }

    @Test fun removingTheTaskClosesThePlayWithLogout() {
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            context.startService(Intent(context, SynthXPlaybackService::class.java))
            playThreeSongs()
            Thread.sleep(500)

            scenario.onActivity { it.finishAndRemoveTask() }
            await("closed with logout") { sink.endOf(sink.opens[0].token) == ListenReason.LOGOUT }
            assertEquals("song-0", sink.opens.single().songId)
        } finally {
            scenario.close()
        }
    }

    @Test fun destroyWithoutTaskRemovalClosesThePlayWithLogout() {
        playThreeSongs()
        onMain { extraController.pause() }
        await("paused") { onMain { !extraController.isPlaying } }

        // Played audio leaves the service started, so it is stopped directly, as the system would.
        releaseExtraController()
        PlaybackServiceLifecycle.stopAndAwaitDestroyed(context)

        await("closed with logout") { sink.endOf(sink.opens[0].token) == ListenReason.LOGOUT }
        assertEquals(1, sink.opens.size)
    }
}
