package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunner
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataRunner
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Starts what was accepted: a stored transfer in the service, other work in [SxmicSession.work] with the service. */
internal class SxmicJobStarter(
    private val session: SxmicSession,
    private val state: MutableStateFlow<SxmicSyncUiState>,
    private val card: SxmicJobCard,
    private val startService: () -> Boolean,
    private val startForWork: () -> Boolean,
    private val metadataRunner: (SxmicSyncApi) -> SxmicMetadataRunner,
    private val historyRunner: (SxmicSyncApi) -> SxmicHistoryRunner,
) {
    /** The accepted [request], answered to this phone as [deviceId]: it is started and shown. */
    suspend fun begin(api: SxmicSyncApi, request: SxmicRequest, deviceId: String?) {
        val jobId = request.job?.id
        if (request.kind == SxmicRequestKind.METADATA || request.kind.isHistory) {
            if (startWork(api, request, deviceId) && !startForWork()) showRefused()
        } else if (jobId != null && remember(request, jobId, deviceId, serviceRunning = false) != null) {
            card.show(request.toJobView())
            start(request.kind)
        } else if (jobId != null) {
            state.update { it.copy(error = R.string.sxmic_sync_error_save) }
        }
    }

    suspend fun remember(
        request: SxmicRequest,
        jobId: String,
        deviceId: String?,
        serviceRunning: Boolean,
    ): SxmicJobState? {
        val device = deviceId?.takeIf { !card.isCancelled(request.id) } ?: return null
        val job = request.toStoredJob(device, jobId, serviceRunning)
        return try {
            session.storedJob.save(job)
            job
        } catch (_: java.io.IOException) {
            null
        }
    }

    fun start(kind: SxmicRequestKind) {
        card.runningKind = kind
        if (!startService()) showRefused()
    }

    /** Android refused the foreground: a transfer starts again with a later answer, accepted work goes on as it is. */
    fun showRefused() {
        val working = session.work.running.value.isNotEmpty()
        val text = if (working) R.string.sxmic_work_refused else R.string.sxmic_sync_error_service
        state.update { it.copy(error = text) }
    }

    /** The accepted request carries what its run needs; the run outlives the page. */
    private fun startWork(api: SxmicSyncApi, request: SxmicRequest, deviceId: String?): Boolean =
        if (request.kind == SxmicRequestKind.METADATA) {
            session.work.startMetadataSend(request.id, deviceId) { metadataRunner(api).run(request) }
        } else {
            session.work.startHistoryRun(request.id, request.kind, deviceId) { historyRunner(api).run(request) }
        }
}
