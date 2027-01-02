package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.SxmicJobCounts
import com.v1per.synthx.data.sxmic.sync.SxmicJobEvent
import com.v1per.synthx.data.sxmic.sync.SxmicJobEventEntity
import com.v1per.synthx.data.sxmic.sync.SxmicJobPause
import com.v1per.synthx.data.sxmic.sync.SxmicJobSongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicLine
import com.v1per.synthx.data.sxmic.sync.SxmicSongStep
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionType

/** The words for the recorded transfers and deliveries: the step, what stops one, the timeline and every song's result. */
internal object SxmicJobTransactionText {
    /** A row's short result: the step while open, how many vectors arrived once over; null when its state says it. */
    fun result(row: SxmicTransactionRow): SxmicLine? {
        val counts = row.job ?: return null
        return when (row.state) {
            SxmicTransactionState.RUNNING -> step(row.type, counts)

            SxmicTransactionState.PAUSED -> SxmicLine(pause(row.reason))

            SxmicTransactionState.SUCCESS -> SxmicLine(R.string.sxmic_job_success, counts.onPhone)

            SxmicTransactionState.FAILED -> SxmicLine(
                if (row.type == SxmicTransactionType.SEND) {
                    R.string.sxmic_job_none_sent
                } else {
                    R.string.sxmic_job_none_computed
                },
            )

            SxmicTransactionState.PARTIAL, SxmicTransactionState.CANCELLED ->
                SxmicLine.counted(R.plurals.sxmic_job_some, counts.wanted, counts.onPhone, counts.wanted)

            else -> null
        }
    }

    fun isComputingPaused(row: SxmicTransactionRow): Boolean =
        row.state == SxmicTransactionState.RUNNING && row.reason == SxmicJobPause.COMPUTE_PAUSED

    private fun step(type: String, counts: SxmicJobCounts): SxmicLine = with(counts) {
        when {
            type == SxmicTransactionType.STREAM ->
                SxmicLine.counted(R.plurals.sxmic_job_stream, received, received, computed, onPhone)

            received + skipped + unsent < toReceive -> SxmicLine(R.string.sxmic_job_sending, received, toReceive)

            computed + failed < toCompute -> SxmicLine(R.string.sxmic_job_computing, computed, toCompute)

            else -> SxmicLine(R.string.sxmic_job_receiving, onPhone, vectors)
        }
    }

    /** How far it got; "verified" stands only beside a number that was checked. [size] is the received songs' size. */
    fun facts(row: SxmicTransactionRow, size: String): List<SxmicLine> = with(row.job ?: return emptyList()) {
        if (songs == 0 || row.accepted == SxmicAccepted.NOT) return emptyList()
        listOfNotNull(
            when {
                toReceive == 0 -> null
                received == 0 -> SxmicLine(R.string.sxmic_job_fact_songs, received, toReceive)
                else -> SxmicLine(R.string.sxmic_job_fact_songs_verified, received, toReceive, size)
            },
            SxmicLine(R.string.sxmic_job_fact_gone, skipped).takeIf { skipped > 0 },
            SxmicLine(R.string.sxmic_job_fact_computed, computed, toCompute)
                .takeIf { row.type != SxmicTransactionType.SEND },
            SxmicLine(
                if (onPhone > 0) R.string.sxmic_job_fact_vectors_verified else R.string.sxmic_job_fact_vectors,
                onPhone,
                vectors,
            ),
        )
    }

    @StringRes
    fun pause(reason: String?): Int = when (reason) {
        "user_stop" -> R.string.sxmic_job_pause_user_stop
        "fgs_timeout" -> R.string.sxmic_job_pause_time_limit
        "pc_unreachable" -> R.string.sxmic_job_pause_unreachable
        "reboot" -> R.string.sxmic_job_pause_reboot
        "backend_restarted" -> R.string.sxmic_job_pause_backend_restarted
        SxmicJobPause.CONNECTION_LOST, SxmicJobPause.WAITING_FOR_PHONE -> R.string.sxmic_job_pause_connection
        SxmicJobPause.COMPUTE_PAUSED -> R.string.sxmic_job_pause_compute
        "compute_stopped" -> R.string.sxmic_job_pause_compute_stopped
        SxmicJobPause.QUEUED -> R.string.sxmic_job_pause_queued
        "compute_busy" -> R.string.sxmic_job_pause_busy
        SxmicJobPause.PROBLEM -> R.string.sxmic_job_pause_problem
        SxmicJobPause.PHONE_CANCELLED -> R.string.sxmic_job_pause_cancelled
        else -> R.string.sxmic_transaction_paused
    }

    /** A line of the timeline; null for one this version does not know. */
    @StringRes
    fun event(event: SxmicJobEventEntity): Int? = when (SxmicJobEvent.fromWire(event.event)) {
        SxmicJobEvent.ACCEPTED -> R.string.sxmic_job_event_accepted

        SxmicJobEvent.SENDING_SONGS -> R.string.sxmic_job_event_sending

        SxmicJobEvent.SONGS_SENT -> R.string.sxmic_job_event_sent

        SxmicJobEvent.COMPUTING -> R.string.sxmic_job_event_computing

        SxmicJobEvent.COMPUTED -> R.string.sxmic_job_event_computed

        SxmicJobEvent.RECEIVING_VECTORS -> R.string.sxmic_job_event_receiving

        SxmicJobEvent.VECTORS_RECEIVED -> R.string.sxmic_job_event_received

        SxmicJobEvent.PAUSED -> pause(event.reason)

        SxmicJobEvent.RESUMED -> when (event.reason) {
            SxmicJobPause.CONNECTION_LOST -> R.string.sxmic_job_event_connected
            SxmicJobPause.COMPUTE_PAUSED -> R.string.sxmic_job_event_compute_resumed
            else -> R.string.sxmic_job_event_resumed
        }

        SxmicJobEvent.ENDED -> R.string.sxmic_job_event_ended

        null -> null
    }

    @StringRes
    fun song(song: SxmicJobSongEntity, over: Boolean): Int = when (SxmicSongStep.fromWire(song.step)) {
        SxmicSongStep.ON_PHONE -> R.string.sxmic_job_song_on_phone

        SxmicSongStep.FAILED -> when (song.reason) {
            "unreadable" -> R.string.sxmic_job_song_failed_unreadable
            "too_short" -> R.string.sxmic_job_song_failed_short
            "invalid_output" -> R.string.sxmic_job_song_failed_output
            else -> R.string.sxmic_job_song_failed
        }

        SxmicSongStep.SKIPPED -> when (song.reason) {
            MISSING -> R.string.sxmic_job_song_gone
            "changed" -> R.string.sxmic_job_song_changed
            "unreadable" -> R.string.sxmic_job_song_unreadable
            else -> R.string.sxmic_job_song_skipped
        }

        SxmicSongStep.RECEIVED, null ->
            if (over) R.string.sxmic_job_song_no_vector else R.string.sxmic_job_song_sent
    }

    /** A song no longer on the phone is no problem: the job can succeed without it. */
    fun isProblem(song: SxmicJobSongEntity): Boolean =
        song.step == SxmicSongStep.FAILED.wire || (song.step == SxmicSongStep.SKIPPED.wire && song.reason != MISSING)

    private const val MISSING = "missing"
}
