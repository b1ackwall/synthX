package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.content.Intent
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.sxmic.sync.AndroidSxmicHistoryStore
import com.v1per.synthx.data.sxmic.sync.RoomSxmicVectorStore
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryReceiver
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryStaging
import com.v1per.synthx.data.sxmic.sync.SxmicJobRecorder
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSender
import com.v1per.synthx.data.sxmic.sync.SxmicNotices
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSyncService
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionDatabase
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionFollower
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionLog
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionRecorder
import com.v1per.synthx.data.sxmic.sync.SxmicVectorDatabase
import com.v1per.synthx.data.sxmic.sync.countOrNull
import com.v1per.synthx.data.sxmic.sync.sxmicLibraryReader
import com.v1per.synthx.data.sxmic.sync.sxmicMetadataSource
import com.v1per.synthx.data.sxmic.sync.sxmicSongNames
import com.v1per.synthx.data.sxmic.sync.sxmicStoredCovers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/** The app's sync controller, over the real session, services and databases. */
internal fun createSxmicSyncController(app: Context): SxmicSyncController = SxmicSyncController(
    session = SxmicSession.get(app),
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    startService = { SxmicSyncService.start(app) },
    startForWork = { SxmicSyncService.startForWork(app) },
    stopService = { app.tellService(SxmicSyncService.stopIntent(app)) },
    cancelService = { app.tellService(SxmicSyncService.cancelIntent(app)) },
    clearLimitNotice = { SxmicNotices.clearLimit(app) },
    metadataRunner = { api ->
        SxmicMetadataSender(
            api = api,
            source = sxmicMetadataSource(app),
            vectors = RoomSxmicVectorStore(SxmicVectorDatabase.getInstance(app).vectorDao()),
            covers = sxmicStoredCovers(app),
            art = sxmicStoredCovers(app),
            io = Dispatchers.IO,
        )
    },
    historyRunner = { api ->
        SxmicHistoryReceiver(
            api = api,
            store = AndroidSxmicHistoryStore(
                database = { SynthXDatabase.getInstance(app) },
                rest = sxmicLibraryReader(app)::rest,
            ),
            staging = SxmicHistoryStaging.of(app),
            io = Dispatchers.IO,
        )
    },
    songCount = { limits -> withContext(Dispatchers.IO) { sxmicMetadataSource(app).countOrNull(limits) } },
    transactions = createSxmicTransactionLog(app),
)

/** Records the library info and the jobs of the whole process, apart from the sync and never in its way. */
private fun createSxmicTransactionLog(app: Context): SxmicTransactionLog {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val recorder = SxmicTransactionRecorder(
        dao = { SxmicTransactionDatabase.getInstance(app).transactionDao() },
        scope = scope,
    )
    val jobs = SxmicJobRecorder(
        recorder = recorder,
        songs = { SxmicTransactionDatabase.getInstance(app).jobDao() },
        names = sxmicSongNames(app),
    )
    return SxmicTransactionFollower(SxmicSession.get(app), recorder, jobs).also { it.start(scope) }
}

private fun Context.tellService(intent: Intent) {
    try {
        startService(intent)
    } catch (_: IllegalStateException) {
        // synthX is in front whenever its buttons are pressed; Android refuses only from the background.
    }
}
