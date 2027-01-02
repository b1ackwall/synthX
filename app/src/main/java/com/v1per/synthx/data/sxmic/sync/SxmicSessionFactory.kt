package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.v1per.synthx.BuildConfig
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.sxmic.FileSxmicComputerStore
import com.v1per.synthx.data.sxmic.KeystoreSecretWrapper
import com.v1per.synthx.data.sxmic.NsdSxmicDiscovery
import com.v1per.synthx.data.sxmic.SxmicPairingService
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicSyncClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/** The app's session, over the real stores, permission and network. */
internal fun createSxmicSession(app: Context): SxmicSession {
    val permission = SxmicPermissionCheck(Build.VERSION.SDK_INT) {
        ContextCompat.checkSelfPermission(app, SxmicPermissionCheck.PERMISSION) == PackageManager.PERMISSION_GRANTED
    }
    return SxmicSession(
        store = FileSxmicComputerStore(app.noBackupFilesDir, KeystoreSecretWrapper()),
        jobStore = SxmicJobStore(app.noBackupFilesDir),
        service = SxmicPairingService(),
        permission = permission,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        io = Dispatchers.IO,
        apiFactory = { pairing -> SxmicSyncClient(pairing) },
        library = { sxmicLibraryReader(app).state()?.fingerprint() },
        enabled = BuildConfig.DEBUG,
        discovery = NsdSxmicDiscovery(app, permission),
        cancelStore = SxmicCancelStore(app.noBackupFilesDir),
        keptPlays = SxmicKeptPlaysStore(File(app.noBackupFilesDir, SxmicKeptPlaysStore.DIRECTORY)),
        playHistory = sxmicHistoryStore(app),
    )
}

/** Delivered plays in synthX's database. */
internal fun sxmicHistoryStore(app: Context): SxmicHistoryStore = AndroidSxmicHistoryStore(
    database = { SynthXDatabase.getInstance(app) },
    rest = { sxmicLibraryReader(app).rest() },
)
