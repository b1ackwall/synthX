package com.v1per.synthx.playback

import com.v1per.synthx.data.repository.QueueSource
import com.v1per.synthx.playback.QueueModelEngine.Companion.song
import com.v1per.synthx.ui.testing.RecordingPlaybackEngine
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Rule
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the listening history learns from the view model's play entry points: a song tap starts its
 * queue as clickrow, Play and Shuffle as playbtn, both with the tapped list's source, and Keep moves
 * to the tapped song as a tap.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelListenOriginTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val songs = listOf(song("a"), song("b"), song("c"))
    private val album = QueueSource.album("album-1")

    private fun <E : PlaybackEngine> withViewModel(engine: E, block: TestScope.(PlaybackViewModel, E) -> Unit) {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val viewModel = PlaybackViewModel(PlaybackController(engine), random = Random(1))
                advanceUntilIdle()
                block(viewModel, engine)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun aSongTapStartsAsClickrowWithItsSource() = withViewModel(RecordingPlaybackEngine()) { vm, engine ->
        vm.requestPlayQueue(songs, 1, album)
        advanceUntilIdle()

        assertEquals(listOf(PlayOrigin(ListenCause.CLICKROW, album)), engine.playOrigins)
    }

    @Test fun playAndShuffleStartAsPlaybtnWithTheirSource() = withViewModel(RecordingPlaybackEngine()) { vm, engine ->
        vm.playAll(songs, QueueSource.playlist("p1"))
        advanceUntilIdle()
        vm.shuffleAll(songs, QueueSource.STARRED)
        advanceUntilIdle()

        assertEquals(
            listOf(
                PlayOrigin(ListenCause.PLAYBTN, QueueSource.playlist("p1")),
                PlayOrigin(ListenCause.PLAYBTN, QueueSource.STARRED),
            ),
            engine.playOrigins,
        )
    }

    @Test fun aTapWithoutASourceRecordsNone() = withViewModel(RecordingPlaybackEngine()) { vm, engine ->
        vm.requestPlayQueue(songs, 0)
        advanceUntilIdle()

        assertEquals(listOf(PlayOrigin(ListenCause.CLICKROW, null)), engine.playOrigins)
    }

    @Test fun keepMovesToTheTappedSongAsATap() = withViewModel(QueueModelEngine()) { vm, engine ->
        engine.install(listOf(song("p"), song("q")), 0)
        engine.customized.value = true
        advanceUntilIdle()

        vm.keepQueueAndPlayNext(QueuePromptEvent(song("x"), listOf(song("x")), 0, album))

        assertEquals(1, engine.tapNexts)
        assertEquals(listOf("playNext:x", "next", "resume"), engine.calls)
    }
}
