package com.v1per.synthx.playback

import java.util.concurrent.CopyOnWriteArrayList

/** A [ListenSink] that records every write, for [ListenHistoryRecorder.sinkOverride]. */
internal class RecordingListenSink : ListenSink {
    val opens = CopyOnWriteArrayList<ListenOpen>()
    val progress = CopyOnWriteArrayList<ListenProgress>()

    override fun open(play: ListenOpen) {
        opens += play
    }

    override fun progress(update: ListenProgress) {
        this.progress += update
    }

    /** The last write for [token], or null. */
    fun lastProgress(token: Long): ListenProgress? = progress.lastOrNull { it.token == token }

    /** The end reason [token] closed with, or null while it is open. */
    fun endOf(token: Long): ListenReason? = progress.lastOrNull {
        it.token == token &&
            it.reasonEnd != ListenReason.UNKNOWN
    }
        ?.reasonEnd
}
