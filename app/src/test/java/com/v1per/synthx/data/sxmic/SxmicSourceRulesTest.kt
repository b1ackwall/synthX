package com.v1per.synthx.data.sxmic

import com.v1per.synthx.testing.ProductionSource
import com.v1per.synthx.data.sxmic.sync.SxmicCancelStore
import com.v1per.synthx.data.sxmic.sync.SxmicJobStore
import com.v1per.synthx.data.sxmic.sync.SxmicKeptPlaysStore
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionDatabase
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Rules for the sXmic code that are read from the sources:
 * - nothing on PROTOCOL.md section 11's ban list (code, key, nonce, proof, session ID, full fingerprint,
 *   addresses, device key) can be logged, because the sXmic packages contain no logging or printing call at all;
 * - the confirmation and the pin are compared in constant time;
 * - the Settings entry is debug-only and only the debug manifest holds the network permissions and the transfer
 *   service;
 * - the notification, the sync section and the session's shared state show counts only, and the job file stays
 *   out of backups;
 * - song details leave the phone only through one snapshot file, and of a song's art only the stored bytes and their
 *   cover_id: never a path, a file name or a URI;
 * - only one file searches the network, never without the permission and never with Android's own device picker;
 * - only the app on screen and the visible page hold the heartbeat, in debug builds; the transfer service never pings.
 */
class SxmicSourceRulesTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val sxmicCode: Map<String, String> = ProductionSource.allCode().filterKeys { path ->
        path.replace(File.separatorChar, '/').let {
            it.startsWith("com/v1per/synthx/data/sxmic/") || it.startsWith("com/v1per/synthx/ui/screens/sxmic/")
        }
    }

    @Test fun theScanSeesTheSxmicPackages() {
        assertTrue(sxmicCode.keys.any { it.endsWith("SxmicPairingService.kt") }, "found ${sxmicCode.keys}")
        assertTrue(sxmicCode.keys.any { it.endsWith("SxmicViewModel.kt") }, "found ${sxmicCode.keys}")
        for (file in listOf(
            "sync/SxmicSyncService.kt",
            "sync/SxmicJobRunner.kt",
            "sync/SxmicSyncNotification.kt",
            "sync/SxmicNotices.kt",
            "sync/SxmicAcceptedWork.kt",
            "sync/SxmicJobEnd.kt",
            "sync/SxmicVectorStore.kt",
            "sync/SxmicMetadataSnapshot.kt",
            "sync/SxmicMetadataSender.kt",
            "sync/SxmicStoredCovers.kt",
            "sync/SxmicHistoryReceiver.kt",
            "sync/SxmicHistoryStore.kt",
            "sync/SxmicHistoryWrite.kt",
            "sync/SxmicKeptPlays.kt",
            "sync/SxmicPlayResults.kt",
            "sync/SxmicPlayTruth.kt",
            "sync/SxmicPlayTransactions.kt",
            "sync/SxmicPlayRecorder.kt",
            "SxmicPlayKeys.kt",
            "sync/SxmicLibraryState.kt",
            "sync/SxmicTransactionDatabase.kt",
            "sync/SxmicTransactionRecorder.kt",
            "sync/SxmicTransactionFollower.kt",
            "sync/SxmicJobTransactions.kt",
            "sync/SxmicJobTimeline.kt",
            "sync/SxmicJobObserver.kt",
            "sync/SxmicJobRecorder.kt",
            "sync/SxmicSongNames.kt",
            "sync/SxmicResultLine.kt",
            "SxmicTransactionWire.kt",
            "SxmicLibraryWire.kt",
            "SxmicMetadataWire.kt",
            "SxmicHistoryWire.kt",
            "SxmicHistoryRows.kt",
        )) {
            assertTrue(
                sxmicCode.keys.any {
                    it.replace(File.separatorChar, '/').endsWith("data/sxmic/$file")
                },
                "the scan must cover $file",
            )
        }
    }

    /**
     * The notification, the page and the session's shared state show counts only: no song title, file name or path
     * reaches them, the library information's prompt and send state included. The sender handles entries and files
     * only through the snapshot, so it names neither.
     */
    @Test fun theNotificationAndTheSyncSectionShowCountsOnly() {
        val counted = listOf(
            "SxmicSyncNotification.kt",
            "SxmicNotices.kt",
            "SxmicAcceptedWork.kt",
            "SxmicJobSection.kt",
            "SxmicSyncUiState.kt",
            "SxmicTransferDialog.kt",
            "SxmicSyncController.kt",
            "SxmicJobCard.kt",
            "SxmicJobStarter.kt",
            "SxmicRequestPrompt.kt",
            "SxmicAppViewModel.kt",
            "SxmicAppHost.kt",
            "SxmicPopupGate.kt",
            "SxmicSyncFactory.kt",
            "SxmicMetadataSender.kt",
            "SxmicHistoryReceiver.kt",
            "SxmicHistoryPrompt.kt",
            "SxmicPlayResults.kt",
            "SxmicPlayTruth.kt",
            "SxmicKeptPlays.kt",
            "SxmicPlayTransactionText.kt",
            "SxmicSession.kt",
            "SxmicHeartbeat.kt",
            "SxmicLibraryCheck.kt",
            "SxmicViewModel.kt",
            "SxmicUiState.kt",
            "SxmicComputerForm.kt",
            "SxmicFoundList.kt",
            "SxmicAddressFinder.kt",
            "SxmicAddressFollower.kt",
            "SxmicComputersSection.kt",
            "SxmicStoredJob.kt",
            "SxmicTransactionDatabase.kt",
            "SxmicTransactionRecorder.kt",
            "SxmicTransactionFollower.kt",
            "SxmicTransactionWire.kt",
            "SxmicJobObserver.kt",
            "SxmicResultLine.kt",
            "SxmicTransactionsSection.kt",
            "SxmicTransactionsUiState.kt",
            "SxmicTransactionsViewModel.kt",
        )
        val shown = sxmicCode.filterKeys { path -> counted.any { path.endsWith(it) } }
        assertEquals(counted.size, shown.size)
        val songDetail = Regex("""\.(title|artist|album)\b|\b(displayName|filePath|fileUri)\b""")
        val comment = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")
        assertEquals(emptySet(), shown.filterValues { songDetail.containsMatchIn(it.replace(comment, "")) }.keys)
    }

    /**
     * Song details leave the phone only in a `metadata` request's library information (PROTOCOL.md 7.5), and only
     * one file builds it. The only others that read a title or an artist keep or show this phone's own record of a job,
     * and none of them can reach a computer.
     */
    @Test fun onlyTheMetadataSnapshotReadsSongDetails() {
        val comment = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")
        val reads = Regex("""\.(title|artists?|album|albumTitle)\b|\bSxmicSongArtistRow\b|\bSxmicSongDetailRow\b""")
        val readers = sxmicCode.filterValues { reads.containsMatchIn(it.replace(comment, "")) }.keys
            .map { it.replace(File.separatorChar, '/') }
        val record = setOf(
            "sync/SxmicJobRecorder.kt",
            "sync/SxmicPlayRecorder.kt",
            "sync/SxmicSongNames.kt",
            "sxmic/SxmicJobTransaction.kt",
            "sxmic/SxmicPlayTransaction.kt",
        )
        val (own, sending) = readers.partition { path -> record.any(path::endsWith) }
        assertEquals(listOf("com/v1per/synthx/data/sxmic/sync/SxmicMetadataSnapshot.kt"), sending)
        assertEquals(record.size, own.size)
        val calls = Regex("""\bSxmicSyncApi\b|\bSxmicHttpClient\b|\bapi\.""")
        assertEquals(
            emptyList(),
            own.filter {
                calls.containsMatchIn(sxmicCode.getValue(it.replace('/', File.separatorChar)))
            },
        )
    }

    /**
     * Of a song's art only its stored bytes and their cover_id leave the phone (PROTOCOL.md 7.5, "Covers"): one file
     * reads the art, finding it by song ID, and sends it as it is. No sXmic file decodes or re-encodes an image, or
     * names the full-size art or an art URI.
     */
    @Test fun onlyTheStoredCoversReadArtAndSendItAsStored() {
        val code = sxmicCode.mapValues { it.value.replace(COMMENT, "") }
        val fullSize = Regex("""art_full|albumArtFullUri|albumArtUri|album_art""")
        assertEquals(emptySet(), code.filterValues { fullSize.containsMatchIn(it) }.keys)
        val decodes = Regex("""\bBitmapFactory\b|\bBitmap\b|\.compress\(|ImageDecoder""")
        assertEquals(emptySet(), code.filterValues { decodes.containsMatchIn(it) }.keys)
        val readsArt = Regex(""""art_|\bART_PREFIX\b""")
        val readers = code.filterValues {
            readsArt.containsMatchIn(it)
        }.keys.map { it.replace(File.separatorChar, '/') }
        assertEquals(listOf("com/v1per/synthx/data/sxmic/sync/SxmicStoredCovers.kt"), readers)
    }

    /**
     * What a song entry can hold is the wire class's fields, and what the request's `fields` can select is
     * [METADATA_FIELDS], exactly those fields; the snapshot is the only place a file URI or name meets an entry, and
     * no entry field is named after a path, a file name or a URI.
     */
    @Test fun noEntryFieldCanCarryAPathOrAUri() {
        val code = sxmicCode.mapValues { it.value.replace(COMMENT, "") }
        val wire = code.entries.single { it.key.endsWith("SxmicMetadataWire.kt") }.value
        val entry = wire.substringAfter("class MetadataEntryWire(").substringBefore(")\n")
        val pathLike = Regex("""(?i)path|uri|file_?name|display""")
        assertTrue(pathLike.find(entry) == null, entry)
        val descriptor = MetadataEntryWire.serializer().descriptor
        assertEquals(List(descriptor.elementsCount) { descriptor.getElementName(it) }, listOf("id") + METADATA_FIELDS)
        assertTrue(METADATA_FIELDS.none { pathLike.containsMatchIn(it) }, "$METADATA_FIELDS")
        val meetsFiles = Regex("""\bfileUri\b|\bdisplayName\b""")
        val users = code.filter { (path, text) ->
            meetsFiles.containsMatchIn(text) && "MetadataEntryWire" in text && !path.endsWith("SxmicMetadataWire.kt")
        }.keys.map { it.replace(File.separatorChar, '/') }
        assertEquals(listOf("com/v1per/synthx/data/sxmic/sync/SxmicMetadataSnapshot.kt"), users)
    }

    /** The heartbeat needs synthX on screen (PROTOCOL.md 10.1): the transfer service never claims it. */
    @Test fun onlyTheAppShellAndThePageHoldTheHeartbeat() {
        val code = sxmicCode.mapValues { it.value.replace(COMMENT, "") }
        val holders = code.filterValues { Regex("""\bSxmicSession\.Holder\b""").containsMatchIn(it) }
            .keys.map { it.substringAfterLast('/').substringAfterLast(File.separatorChar) }
        assertEquals(setOf("SxmicAppViewModel.kt", "SxmicViewModel.kt"), holders.toSet())
        val service = code.entries.single { it.key.endsWith("SxmicSyncService.kt") }.value
        assertTrue("session.acquire(" !in service && "holdWhileActive" !in service)
    }

    /** Release and benchmark builds never connect: the session checks it, and so does the shell. */
    @Test fun onlyDebugBuildsConnect() {
        val factory = sxmicCode.entries.single { it.key.endsWith("SxmicSessionFactory.kt") }.value
        assertTrue("enabled = BuildConfig.DEBUG" in factory)
        val shell = ProductionSource.allCode().entries.single { it.key.endsWith("SxmicRoutes.kt") }.value
        assertTrue("if (!BuildConfig.DEBUG) return shell()" in shell)
        val hosts = ProductionSource.allCode().filterValues { Regex("""\bSxmicAppHost\(""").containsMatchIn(it) }.keys
            .map { it.substringAfterLast(File.separatorChar) }
        assertEquals(setOf("SxmicAppHost.kt", "SxmicRoutes.kt"), hosts.toSet())
    }

    /** Android would show its own device picker to an app that searches without the permission. */
    @Test fun oneFileSearchesTheNetworkAndNeverWithAndroidsPicker() {
        val code = ProductionSource.allCode().mapValues { it.value.replace(COMMENT, "") }
        val searchers = code.filterValues { "NsdManager" in it }.keys.map { it.substringAfterLast(File.separatorChar) }
        assertEquals(listOf("NsdSxmicDiscovery.kt"), searchers)
        val search = code.entries.single { it.key.endsWith("NsdSxmicDiscovery.kt") }.value
        assertTrue(".setFlags(DiscoveryRequest.FLAG_NO_PICKER)" in search && "SHOW_PICKER" !in search)
        assertTrue(search.indexOf("!permission.granted()") in 0 until search.indexOf("search.start()"))
    }

    @Test fun theTransferServiceIsDeclaredInTheDebugManifestOnly() {
        val src = listOf(File("src"), File("app/src")).first(File::isDirectory)
        val service = "com.v1per.synthx.data.sxmic.sync.SxmicSyncService"
        val debug = File(src, "debug/AndroidManifest.xml").readText()
        assertTrue(service in debug)
        assertTrue(
            Regex(
                """SxmicSyncService"[^>]*android:exported="false"[^>]*android:foregroundServiceType="dataSync"""",
            ).containsMatchIn(debug),
        )
        for (buildType in listOf("main", "benchmark", "release")) {
            val manifest = File(src, "$buildType/AndroidManifest.xml")
            if (manifest.isFile) {
                assertTrue(
                    "SxmicSyncService" !in manifest.readText(),
                    "$buildType must not declare it",
                )
            }
        }
    }

    /** The job, the transactions, every saved computer and the one pairing of earlier versions stay out of backups and transfers. */
    @Test fun theSxmicFilesAreExcludedFromBackups() {
        val src = listOf(File("src"), File("app/src")).first(File::isDirectory)
        val backup = File(src, "main/res/xml/backup_rules.xml").readText()
        val extraction = File(src, "main/res/xml/data_extraction_rules.xml").readText()
        val kept = listOf(
            SxmicJobStore.FILE_NAME,
            SxmicCancelStore.FILE_NAME,
            "${SxmicKeptPlaysStore.DIRECTORY}/",
            "${FileSxmicComputerStore.DIRECTORY}/",
            FileSxmicComputerStore.LEGACY_FILE_NAME,
        ) + listOf("", "-journal", "-shm", "-wal").map { SxmicTransactionDatabase.FILE_NAME + it }
        val database = sxmicCode.entries.single { it.key.endsWith("SxmicTransactionDatabase.kt") }.value
        assertTrue("File(context.noBackupFilesDir, FILE_NAME)" in database, "the transactions under noBackupFilesDir")
        for (path in kept) {
            val rule = """<exclude domain="root" path="no_backup/$path" />"""
            assertTrue(rule in backup, "$path in $backup")
            assertEquals(2, extraction.split(rule).size - 1, "$path: cloud backup and device transfer")
        }
    }

    /**
     * Delivered plays (PROTOCOL.md 7.16, 7.17) reach synthX's listening history through one file only, admitted by
     * RepositoryDbOperation and in one transaction per delivery or undo, and what is kept of them lives under
     * noBackupFilesDir, so it never reaches a backup or a device transfer.
     */
    @Test fun deliveredPlaysAreWrittenByTheHistoryStoreOnly() {
        val code = sxmicCode.mapValues { it.value.replace(COMMENT, "") }
        val writers = code.filterValues { "listenHistoryDao()" in it }.keys.map { it.replace(File.separatorChar, '/') }
        assertEquals(listOf("com/v1per/synthx/data/sxmic/sync/SxmicHistoryStore.kt"), writers)
        val store = code.entries.single { it.key.endsWith("SxmicHistoryStore.kt") }.value
        assertEquals(
            1,
            Regex(
                """RepositoryDbOperation\.run \{\s*val db = database\(\)\s*db\.withTransaction""",
            ).findAll(store).count(),
        )
        assertEquals(1, Regex("""\bwithTransaction\b(?!\n)""").findAll(store.substringAfter("class Android")).count())
        val factory = code.entries.single { it.key.endsWith("SxmicSessionFactory.kt") }.value
        assertTrue("File(app.noBackupFilesDir, SxmicKeptPlaysStore.DIRECTORY)" in factory, "kept out of backups")
    }

    /**
     * The library check is silent (PROTOCOL.md 7.18): only the session answers it, and no page or notification code
     * does more than leave the kind out.
     */
    @Test fun theLibraryCheckIsAnsweredByTheSessionAndShownNowhere() {
        val code = sxmicCode.mapValues { it.value.replace(COMMENT, "") }
        val callers = code.filterValues { ".libraryCheck(" in it }.keys.map { it.substringAfterLast('/') }
        assertEquals(listOf("SxmicLibraryCheck.kt"), callers)
        val screens = code.filterKeys { "/ui/screens/sxmic/" in it.replace(File.separatorChar, '/') }
            .filterValues { "LIBRARY_CHECK" in it }.keys.map { it.substringAfterLast('/') }.toSet()
        assertEquals(setOf("SxmicSyncDecision.kt", "SxmicSyncText.kt"), screens)
        val decision = code.entries.single { it.key.endsWith("SxmicSyncDecision.kt") }.value
        assertTrue("SxmicRequestKind.LIBRARY_CHECK, SxmicRequestKind.UNKNOWN -> SxmicSyncStep.Idle" in decision)
    }

    /** The fingerprint asks no provider and opens no art file: its reader only lists and stamps. */
    @Test fun theLibraryFingerprintOpensNoFile() {
        val state = sxmicCode.entries.single { it.key.endsWith("SxmicLibraryState.kt") }.value.replace(COMMENT, "")
        assertTrue(Regex("""readBytes|inputStream|ContentResolver|\.info\(|\.open\(""").find(state) == null)
        val covers = sxmicCode.entries.single { it.key.endsWith("SxmicStoredCovers.kt") }.value.replace(COMMENT, "")
        val stamps = covers.substringAfter("fun stamps()").substringBefore("override fun read(")
        assertTrue("lastModified()" in stamps && "readBytes" !in stamps, stamps)
    }

    @Test fun theSxmicPackagesNeverLogOrPrint() {
        val logging =
            Regex(
                """\bLog\s*\.\s*(v|d|i|w|e|wtf|println)\s*\(|\bprintln\s*\(|\bprint\s*\(|printStackTrace\s*\(|System\s*\.\s*(out|err)\b|android\.util\.Log\b|\bTimber\b""",
            )
        val offenders = sxmicCode.filterValues { logging.containsMatchIn(it) }.keys
        assertEquals(
            emptySet(),
            offenders,
            "sXmic code must not log: secrets and addresses are banned from logs (PROTOCOL.md 11)",
        )
    }

    @Test fun confirmationAndPinComparisonsAreConstantTime() {
        val protocol = ProductionSource.definingFile("object SxmicProtocol")
        assertTrue(
            Regex(
                """fun constantTimeEquals\([^)]*\): Boolean = MessageDigest\.isEqual\(a, b\)""",
            ).containsMatchIn(protocol),
            "constantTimeEquals must stay MessageDigest.isEqual",
        )
        val verifyConfirm = protocol.substringAfter("fun verifyConfirm(").substringBefore("fun constantTimeEquals")
        assertTrue("return constantTimeEquals(expected, receivedBytes)" in verifyConfirm)
        val tls = ProductionSource.definingFile("class FingerprintTrustManager")
        assertEquals(
            3,
            Regex("""SxmicProtocol\.constantTimeEquals\(""").findAll(tls).count(),
            "trust manager and verifier",
        )
        val compared = Regex("""contentEquals\(|\.equals\(|==\s*expected|expected\s*==|==\s*pinned""")
        val offenders = (sxmicCode.filterKeys { it.endsWith("SxmicTls.kt") || it.endsWith("SxmicProtocol.kt") })
            .filterValues { compared.containsMatchIn(it) }.keys
        assertEquals(emptySet(), offenders)
    }

    @Test fun theSettingsEntryIsDebugOnly() {
        val settings = ProductionSource.code("com/v1per/synthx/ui/screens/settings/SettingsScreen.kt")
        assertEquals(1, Regex("""R\.string\.settings_sxmic""").findAll(settings).count())
        val gated = debugBlocks(settings).filter { "R.string.settings_sxmic" in it }
        assertEquals(1, gated.size, "the sXmic row must sit inside an if (BuildConfig.DEBUG) block")
    }

    @Test fun onlyTheDebugManifestHoldsTheNetworkPermissions() {
        val src = listOf(File("src"), File("app/src")).first(File::isDirectory)
        val main = File(src, "main/AndroidManifest.xml").readText()
        val debug = File(src, "debug/AndroidManifest.xml").readText()
        for (permission in listOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_LOCAL_NETWORK",
            "android.permission.CHANGE_WIFI_MULTICAST_STATE",
        )) {
            assertTrue("\"$permission\"" !in main, "$permission must not be in the main manifest yet")
            assertTrue("\"$permission\"" in debug, "$permission must be in the debug manifest")
        }
        listOf("benchmark", "release").forEach { buildType ->
            val manifest = File(src, "$buildType/AndroidManifest.xml")
            if (manifest.isFile) assertTrue("android.permission.INTERNET" !in manifest.readText(), buildType)
        }
    }

    /** The bodies of every `if (BuildConfig.DEBUG) { ... }` block, braces matched. */
    private fun debugBlocks(code: String): List<String> {
        val blocks = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = code.indexOf("if (BuildConfig.DEBUG) {", from)
            if (start < 0) return blocks
            var depth = 0
            var index = code.indexOf('{', start)
            val open = index
            while (index < code.length) {
                when (code[index]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) break
                }
                index++
            }
            blocks += code.substring(open, index + 1)
            from = index + 1
        }
    }

    private companion object {
        val COMMENT = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")
    }
}
