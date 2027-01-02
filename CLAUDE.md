# synthX — Claude Code Instructions

## Git
- The working branch is `main`. Check the current branch first (`git branch --show-current`).
- Agents never run git write commands (add, commit, push, checkout, branch, stash, mv, reset,
  merge, etc.) and never run `gh` write commands (issue/PR create, edit, comment, close, etc.).
  The owner commits and pushes. A task prompt may grant a scoped exception for that task
  only; the grant ends with the task. Report changes made; do not stage or commit them.
- Read-only git (status, diff, log, show, ls-files, archive, `apply --check`) and read-only `gh`
  are fine on any branch.

## Connected Device — VERIFY BEFORE TOUCHING
Every device task starts with a gate: run `adb devices -l` and confirm the targeted device is
listed. The emulator is the default (see Emulator below). When a task targets the Redmi Note 7
Pro and it is missing, STOP and report; do not fall back to the emulator.
- Devices:
  - Redmi Note 7 Pro (serial supplied in the task prompt, `device:violet`): used only when the
    emulator is ruled out, for example performance benchmarks, behaviour that needs real
    hardware, or a failure that must be confirmed on a second device. Only
    `com.v1per.synthx.debug` is installed. Dev-only device, safe to reinstall and test on.
  - Samsung Galaxy S25 Ultra (serial withheld): OFF-LIMITS to agents. It holds the
    production package `com.v1per.synthx`.
  - Emulator `emulator-5554` (Pixel_9a AVD): the default device for all instrumented tests.
- Rules:
  1. Run `adb devices -l` and confirm the targeted device before ANY adb command.
  2. Always pass `-s <serial>` to `adb`; never rely on `ANDROID_SERIAL` or on a single attached
     device.
  3. Never run Gradle `connected*` tasks (for example `connectedDebugAndroidTest`): they ignore
     `ANDROID_SERIAL` and run on every attached device.
  4. Never run any command that targets `com.v1per.synthx` (production).
- `com.v1per.synthx` (no suffix) = PRODUCTION, wherever it is actually installed. NEVER run
  `adb shell pm clear`, `adb uninstall`, `adb shell pm uninstall`, or any other
  destructive/data-touching adb command against this package, under any circumstances, even to
  "rule out stale state" while debugging a test.
- `com.v1per.synthx.debug` (note the `.debug` suffix) = the debug build package
  (`applicationIdSuffix` in app/build.gradle.kts), used by `assembleDebug` and instrumented
  tests. This one is fair game on the Redmi — clear it, uninstall it, wipe it, reinstall it
  freely as needed for debugging or testing, no need to ask first. On the emulator, clear or
  uninstall it only when a test strictly needs it.
- Before any adb command that touches app data or packages, double-check the package name
  argument is the `.debug`-suffixed one. If a command's target package is ambiguous, or more
  than one device is attached, or you're about to run something broad (e.g. an adb command
  without an explicit package filter), stop and ask first rather than guessing.
- Emulator: an API 37 Google APIs (Play Store) x86_64 image with 16 KB pages, 6 GB RAM, 6 cores,
  host GPU rendering and cold boot. Its large data partition holds a test library of about 1,270
  songs (about 52 GB) under /sdcard/Music/Library.
  1. Before using it, `adb devices -l` must show `emulator-5554` as `device`, and
     `adb -s emulator-5554 shell dumpsys SurfaceFlinger | grep -i GLES` must name the discrete
     GPU, not Intel, Mesa or SwiftShader. On a laptop with a discrete GPU, start it on that GPU;
     without it the suite is very slow and timing tests fail falsely.
  2. Start it only when none is running: detached, with the host GPU. Leave it running. Never
     start a second instance. `prime-run` is not installed on this machine; the working start command:
         __NV_PRIME_RENDER_OFFLOAD=1 __GLX_VENDOR_LIBRARY_NAME=nvidia __VK_LAYER_NV_optimus=NVIDIA_only setsid nohup ~/Android/Sdk/emulator/emulator -avd Pixel_9a -gpu host -no-snapshot-load &
     The emulator can crash in the NVIDIA GL driver (`libnvidia-glcore`, gfxstream) during long
     suites; a class that failed in the crash passes when rerun in a fresh process.
  3. Never use `-wipe-data`, never wipe or reset it, never write to /sdcard and never touch
     /sdcard/Music/Library. No `pm clear` or uninstall of any package other than
     `com.v1per.synthx.debug`.
  4. Always `adb -s emulator-5554`, never Gradle `connected*` tasks. Before a run, revoke
     POST_NOTIFICATIONS on `com.v1per.synthx.debug` and record the stay-awake value; restore it
     afterwards. Run instrumented tests one class per process. A full pass takes about 28 minutes.

## Environment Setup (machine-aware)

The owner's terminal is fish, so set env vars there with `set -gx VAR value`, not `export`.
The agent tool shell varies by session (zsh or fish): do not rely on `$SHELL`. Write helper
scripts with a bash shebang and run them by absolute path.

Check that the JDK exists, then set JAVA_HOME for this session:
    ls -d /usr/lib/jvm/java-17-openjdk
    set -gx JAVA_HOME /usr/lib/jvm/java-17-openjdk

Verify before building:
    $JAVA_HOME/bin/java -version
Expect OpenJDK 17.x. That is the launcher JDK; the Gradle daemon itself builds on JDK 25
(gradle/gradle-daemon-jvm.properties, auto-provisioned).

## Build Command (verified working on cachyOS)
    set -gx JAVA_HOME /usr/lib/jvm/java-17-openjdk
    ./gradlew assembleDebug --console=plain
Expect: BUILD SUCCESSFUL.

Do not probe for JDKs in Program Files\Java, Adoptium, Zulu, Corretto, or .jdks folders —
the path above is verified and correct. If it fails, stop and report the exact error;
do not attempt alternate JDK paths on your own.

## Project Structure

Two Gradle modules: app/ (the application) and benchmark/ (macrobenchmarks).

Packages under app/src/main/java/com/v1per/synthx/:

- Root: MainActivity.kt, DatabaseStartupContent.kt (startup-failure composables MainActivity shows), SynthXApplication.kt
- data/ (root files) - shared data-layer helpers: file-operation coordination, song deletion/remap events, safe flow collection
- data/backup/ - backup, restore and startup gating: BackupManager (catalog and verification in BackupManager*.kt siblings), RestoreCoordinator (the admission authority), RestoreTransaction, DatabaseStartupGate
- data/db/ - Room entities, DAOs, SynthXDatabase (see Architecture), SynthXLegacyMigrations (frozen MIGRATION_1_2 to MIGRATION_7_8) and SynthXMigrations (MIGRATION_8_9 onward; new migrations go here); the chain itself stays in SynthXDatabase.ALL_MIGRATIONS
- data/playlistart/ - generated playlist cover art support (hue selection, palette helpers, backfill for playlists that predate the art columns). The drawing itself lives in ui/components/PlaylistArt*.kt
- data/repository/ - domain models, SongRepository/SongRepositoryImpl (override bodies in SongRepositoryImpl*.kt siblings), and the admission wrappers RepositoryDbOperation/RepositoryDbFlow (see Architecture - do not bypass these)
- data/scanner/ - FolderScanner (scan body in FolderScannerScan.kt), scan workers, HashUtils (SHA-256 fingerprinting)
- data/sxmic/ - pairing and sync with the sXmic PC app, on up to 10 saved computers, one at a time (its protocol: sXmic repo, webapp/protocol/PROTOCOL.md): SxmicProtocol (pure JVM: code normalisation, PBKDF2 key, proof and confirm), SxmicHttpClient over HttpsURLConnection with SxmicTls (TLS 1.3 only, trust and hostname checks by the pinned SHA-256 of the whole certificate), SxmicPairingService, SxmicPairing (a computer's identity is its certificate's SHA-256), FileSxmicComputerStore (one file per computer, sxmic_computers/<fingerprint>.json in noBackupFilesDir, each device key wrapped by KeystoreSecretWrapper's one shared key, which is deleted only with the last computer, plus the name the computer sent, its last use and the per-PC "Always allow for this PC" flag, which goes with the pairing on unpair or a 401; a sxmic_pairing.json of an earlier version is moved there as it is), the sync wire and client (SxmicSyncWire, SxmicMetadataWire, SxmicSyncApi, SxmicSyncClient over it with SxmicCallGuard, SxmicVectorMessage, SxmicUpload, SxmicSongId, SxmicBackoff), SxmicPermission (the local network permission check; it lives here, not in ui/screens/sxmic), and SxmicDiscovery (the search for sXmic computers that announce themselves on the network, `_sxmic._tcp`; NsdSxmicDiscovery is it over NsdManager and the one file that uses that: it never searches without the permission, never lets Android show its device picker, and holds a multicast lock only on Android 13 and earlier without the update that makes it unnecessary). An announcement proves nothing: it only says where to look. The computer files are outside Room, the backups and restore admission. Nothing in data/sxmic (sync/ included) or ui/screens/sxmic may log or print, and the sync notification, SxmicJobSection, SxmicSyncUiState, SxmicTransferDialog, SxmicSyncController, SxmicSession, the view models and SxmicMetadataSender show counts only, never a song title, artist, album, display name or path (both in SxmicSourceRulesTest). Song titles, artists and albums leave the phone for one request kind only: a `metadata` request (PROTOCOL.md 7.5), after the user taps Accept on its prompt or ticked "Always allow for this PC" on an earlier one (then synthX accepts at once after pickup, silently; only `metadata` requests, never transfers or deliveries). SxmicMetadataSnapshot is the one sXmic file that reads them (SxmicSourceRulesTest.onlyTheMetadataSnapshotReadsSongDetails) and the only place a file URI meets an entry; each entry carries only ID, title, artists, album, duration, the missing flag and time, cover_id, file size and extension, vector status and its counts of imported plays per service (the completion adds the held delivery IDs with their row counts, at most 400: the most recent, by their newest listen_history row id), never a path, file name or URI (SxmicSourceRulesTest.noEntryFieldCanCarryAPathOrAUri). Chunks are cut by bytes before any file is looked at, every entry counted with the reserved size, extension and cover_id. Of the art only the stored bytes and cover_id (their SHA-256) leave the phone: SxmicStoredCovers is the one file that reads art (art_<id>.jpg in filesDir/art, found by song ID, sent as stored, nothing decoded or re-encoded; no cover when absent, over max_cover_bytes or not a JPEG; SxmicSourceRulesTest.onlyTheStoredCoversReadArtAndSendItAsStored), and SxmicMetadataSender streams each chunk followed by those of its new covers that the PC's answer names in `needed_covers` (all of them when it names none; PUT .../covers/{cover_id}, image/jpeg). The send runs in SxmicSession's process scope (SxmicAcceptedWork), at most once per request and process, while SxmicSyncService keeps the app in the foreground; the page shows no progress. If it stops, the PC fails the request (`metadata_timeout`) and the user asks again there
- data/sxmic/sync/ - the phone side of a sync, plus the library information send (SxmicMetadataSnapshot, SxmicMetadataSender, SxmicStoredCovers) and the library fingerprint (SxmicLibraryState: a hash of what a send would hold, with the art files' size and time instead of their bytes and no provider query; raise its VERSION when what is hashed changes. SxmicLibraryCheck answers a library_check with it, never asking or showing anything, and the completion, receipts and vector acknowledgements carry it): SxmicSession (the current computer, its heartbeat, and the shared sync state, built by SxmicSessionFactory; `enabled` is false outside debug builds and then nothing is ever sent), SxmicPingLoop (the one heartbeat of the process, a long-poll ping the PC holds up to 25 s; SxmicHeartbeat is one beat of it, SxmicRetryPace its waits after failures: 3 s, doubling to 60 s, back to 3 s after sxmicNetworkChanges, a return to the screen, a tapped computer or entering the page, and always 3 s while the page is visible), SxmicComputers (the saved list), SxmicComputerPicker (the automatic choice, once per process as the app connects and again as the page is entered while no computer is connected; otherwise the session never moves to another computer by itself; when the last used one does not answer it is searched for on the network for 2 s before another one is used), SxmicAddressFollower (searches for a computer that does not answer at its saved address, for 8 s at once, on sxmicNetworkChanges, a return to the screen and entering the page, and otherwise every 5 minutes; it runs under the app's STARTED lifecycle and in SxmicSyncService while a transfer runs) and SxmicAddressFinder (checks every announced address with SxmicService.identify and the full pinned certificate; only then does SxmicSession save the address, and a failed check is silent), SxmicStoredJob (the stored job as a flow, and sxmicLock: the one value that blocks switching, adding and unpairing while there is work), SxmicJobRunner (drives an accepted job: uploads, vector pulls, acknowledgements, reconciliation), SxmicJobStore (sxmic_job.json in noBackupFilesDir: the open job and its computer's device ID, no per-song data; the service and owed pauses act on that computer, never on the current one; like sxmic_computers and sxmic_pairing.json it is also excluded by name from cloud backup and device transfer in backup_rules.xml and data_extraction_rules.xml; SxmicSourceRulesTest checks the job file's entries), SxmicCancels (the jobs cancelled on this phone, kept in sxmic_cancels.json in noBackupFilesDir by SxmicCancelStore, excluded from backups the same way, until their computer has answered: SxmicHeartbeat tells a computer its waiting cancels before each ping, each computer can have some, and the transaction gets no final state before the answer; an older sXmic is told of a stop instead), SxmicSessionJob (what the session does with the stored job: cancel, owed pauses), SxmicSongFiles (song rows through RepositoryDbOperation and the repository, file access through the content resolver, and AndroidSxmicMetadataSource), SxmicSyncService (the foreground service) and SxmicSyncNotification, SxmicVectorDatabase and SxmicVectorStore (the received vectors, see Architecture), the transactions (PROTOCOL.md 7.19; library info, jobs, deliveries of plays and undos: SxmicTransactionState holds the states and the only changes allowed between them, SxmicTransactionDatabase the rows, see Architecture, SxmicTransactionRecorder writes each step in its own scope, so a sync never waits for the record and one that fails is left out, and SxmicTransactionFollower watches the session and asks the computer how a request ended once it no longer lists it; without an answer it stays Unconfirmed), and the delivered plays (PROTOCOL.md 7.16, 7.17 and 10.18): SxmicHistoryReceiver pulls a `history` request's chunks one at a time, checks each chunk's SHA-256, every row (SxmicHistoryRows, with the three key formats of SxmicPlayKeys), the set's count, SHA-256 and counts per service, asks whether the request is still open, and only then writes. SxmicHistoryWrite is the write itself (INSERT OR IGNORE in batches of 400; an Apple Music or Tidal play is already there when its song holds its key, whatever the end time, also within one delivery; a play that is there is never changed) and the recount after a crash; SxmicHistoryStore runs either in one transaction under RepositoryDbOperation, or, for `history_undo`, deletes the rows with that delivery ID. No result may be lost: SxmicPlayResults keeps each delivery and undo from just before its accept until its computer has confirmed the result (SxmicKeptPlaysStore: sxmic_plays/<request id>/ in noBackupFilesDir, excluded from backups by name, with the chunks and a record), tells waiting results first on every connection, and after a crash works out from the listening history whether the write took place (SxmicPlayTruth); it never writes again. "Nothing was changed" may be said only when that is certain. SxmicPlayRecorder records both with this phone's own numbers. SxmicHistoryStore is the only sXmic file that opens listen_history (SxmicSourceRulesTest). Both kinds are prompted every time; "Always allow for this PC" never covers them. Like the metadata send, a run lives in SxmicSession's process scope under the foreground service, whose notification names the job and the computer and offers no Stop; the page shows a failure only. SxmicJobEnd holds what the service leaves in the stored job as a run ends (Android's time limit, a cancel on the PC; one whose result is recorded is forgotten, the card shows the record), and SxmicNotices the notifications it leaves behind: the time limit's, and how a job ended when synthX is not on screen; tapping one opens the sXmic page (MainActivity, SxmicNotices.ACTION_OPEN_PAGE, debug builds only)
- navigation/ - Screen.kt (nav routes)
- perf/ - perf trace section names and test tags shared by app code and benchmarks
- playback/ - PlaybackEngine -> ExoPlayerEngine (split across ExoPlayerEngine*.kt siblings) -> PlaybackController -> PlaybackViewModel, SynthXPlaybackService, QueuePersistence, and the listening history: ListenSession (pure state machine), ListenHistoryRecorder (process singleton fed by the service's player and by the causes the engine records in ExoPlayerEngineListenHistory.kt) and ListenHistoryWriter
- preferences/ - PreferencesManager and the small trackers/gates built on it
- ui/ (root files) - MainScaffold.kt does shell-level gating on RestoreCoordinator.Mode/Terminal and switches between the normal nav graph, the restore-maintenance surface and the terminal (restart-required) surface (the two restore surfaces live in RestoreShellSurfaces.kt); SynthXNavHost.kt plus the *Routes.kt files hold the nav graph
- ui/common/ - UiState and small shared UI helpers
- ui/components/ - shared composables (SongRow, TopBars, Wordmark, etc.)
- ui/player/ - the live player UI (PlayerSheetSkeleton and its siblings), float-lerp based (hand-lerp pattern per namida/Tear Music reference), independent of the ReadinessCoverOverlay standard below - known, deliberate gap, not yet reconciled
- ui/screens/ - one dir per screen, each with <Name>Screen.kt + <Name>ViewModel.kt
  (ui/screens/sxmic/ is the sXmic page and sXmic for the whole app, both hooked up in ui/SxmicRoutes.kt. SxmicAppHost wraps NormalShell in debug builds, outside onboarding: 2 s after the shell stands, SxmicAppViewModel holds SxmicSession's heartbeat under repeatOnLifecycle(STARTED) while a computer is saved, so the phone is reachable whenever synthX is on screen; SxmicSyncService never pings. SxmicSyncController is one per process, shared by the app and the page, in a scope that outlives both; SxmicRequestPrompt, SxmicJobCard (which shows a job that ended in its transaction's words), SxmicResumeOffers and SxmicJobStarter are its parts, SxmicSyncFactory builds it. SxmicTransferDialog is the one popup for every request that needs an answer: SxmicPopupGate opens it only while no SynthXAlertDialog is open (LocalOpenDialogs counts them, so every dialog must be one), taps in its first 500 ms are ignored, and a dismissed request is asked about only on the page. SxmicComputerForm is Add computer: the computers found on the network (SxmicFoundList, searched for while the form is open and on screen), or a typed address, then the code. "Resume transfer?" is drawn by the page alone. SxmicTransactionsSection, at the bottom of the page with its own SxmicTransactionsViewModel, lists the selected computer's transactions)
- ui/theme/ - design tokens, one file per token family (Color.kt is the source of truth for colours)

res/: drawable/, font/, mipmap-anydpi/, values/, xml/ - fully Compose, no layout/ XML.

Single Activity (MainActivity). Foreground services in the app manifest: SynthXPlaybackService
(mediaPlayback) and WorkManager's SystemForegroundService (dataSync), which the manifest
re-declares to add the missing type. A third, SxmicSyncService (data/sxmic/sync, dataSync), is
declared only in app/src/debug/AndroidManifest.xml for now. Unlike the WorkManager workers it is our
own Service: started only as synthX is on screen or was just left, START_NOT_STICKY (after a crash or reboot the
page offers to resume, never Android). onTimeout reports the pause `fgs_timeout` to the PC first, for at most 3 s,
then stops; only after that pause does synthX continue the transfer without asking, on any page. Accepted work cannot be resumed
and ends there. A refused foreground start keeps the stored job, and accepted work then goes on in the process.
Versions centralized in gradle/libs.versions.toml.

Network: only debug builds hold INTERNET, ACCESS_LOCAL_NETWORK and CHANGE_WIFI_MULTICAST_STATE, in app/src/debug/AndroidManifest.xml, for
sXmic; release and benchmark have no INTERNET permission. The Settings row is gated on BuildConfig.DEBUG
like Developer Settings, and so are the app-wide connection (WithSxmic) and the session itself (SxmicSessionFactory).
To ship the feature, move the three permissions to src/main/AndroidManifest.xml, drop the gates
in SettingsScreen.kt, SxmicRoutes.kt and SxmicSessionFactory.kt, move the SxmicSyncService declaration to src/main/AndroidManifest.xml, and update
SxmicSourceRulesTest in the same change: it enforces the debug-only state (onlyTheDebugManifestHoldsTheNetworkPermissions,
theSettingsEntryIsDebugOnly, onlyDebugBuildsConnect, theTransferServiceIsDeclaredInTheDebugManifestOnly). ACCESS_LOCAL_NETWORK is
a runtime permission on Android 17 (API 37) and later only (SxmicPermissionCheck); a denial shows up as a connection
timeout, so the session, its searches and SxmicSyncService check it before connecting; only the page asks for it, with a rationale
first, never the app start. The heartbeat runs only while synthX is on screen (a running job keeps its own job calls going). There is no network
security config: cleartext is off by default at this target SDK, and the sXmic pin is a whole-certificate hash that
the config cannot express. The local wire tests against a running sXmic (SxmicWireCompatibilityTest, SxmicWireSyncTest) are skipped
unless SXMIC_WIRE_UI_PORT and SXMIC_WIRE_SYNC_PORT are set.

## Architecture (do not violate)
- Strict MVVM throughout.
- Documented exception: the startup recovery screens (DatabaseStartupContent.kt:
  DatabaseStartupFailureContent, MigrationRecoveryContent, RestoreTerminalContent) have no ViewModel.
  They run before Room exists and launch their operations (listBackups, emergencyRestore,
  MigrationRecoveryAction.restoreFromInternalSnapshot) from a composition-scoped coroutine scope
  (rememberCoroutineScope), then call exitProcess(0). Known gaps: their state (availableBackups,
  actionError, actionRunning, isRestoring) resets if the Activity is recreated mid-operation, and
  restoreFromInternalSnapshot has no mutex, so a second run is possible after recreation. Their
  text comes from string resources (startup_recovery_strings.xml, strings.xml), shared with
  RestoreShellSurfaces.kt.
- Playback chain: PlaybackEngine (interface) → ExoPlayerEngine (impl) → PlaybackController → PlaybackViewModel.
  Never bypass this chain or call ExoPlayer APIs directly from ViewModels or UI.
- Manual DI ONLY — no Hilt, no Dagger, no other DI framework.
  Current pattern: each ViewModel builds its own dependency graph in a factory, typically via
  SongRepositoryImpl.create(context) → SynthXDatabase.getInstance(context). Two shapes exist:
  a nested `class Factory` (ViewModelProvider.Factory) or a companion `fun factory(...)`
  returning one (used where the route passes an id). Follow the shape of the neighbouring screen.
  There is intentionally no di/ package — do not add one unless explicitly instructed.
- Room DB (SynthXDatabase), version 20. Entities: songs (incl. album_art_full_uri, in_inbox), artists, albums,
  song_artists, playlist_groups, playlists (incl. art_hue, art_structure_seed), playlist_songs,
  queue_items, queue_baseline_items, pending_cleanups,
  playback_cursor (single-row resume cursor + shuffle/repeat mode + the saved queue's play source, see
  PlaybackCursorEntity), listen_history (one row per play, no foreign key to songs, see ListenHistoryEntity; plays imported
  by sXmic carry delivery_id and, in spotify_track_uri, a key: the Spotify track URI, `apple:<start in ms>` or
  `tidal:<start in ms>` (SxmicPlayKeys). A unique index on song_id, spotify_track_uri and ended_at keeps each Spotify play
  once; Apple Music and Tidal plays are the same by song and key alone, which SxmicHistoryWrite and repointSong check.
  synthX's own plays, with a null key, never conflict).
- ALL_MIGRATIONS in SynthXDatabase.kt is the single canonical migration chain — both the
  normal Room builder and createStandalone() (used for offline restore-candidate validation)
  must reference this same shared list. Never give createStandalone() or any other SynthXDatabase
  builder its own independent migration list — this has caused a real production bug before.
- Backup/restore admission model: all SynthXDatabase access that can overlap a restore must go through
  RestoreCoordinator admission (withDbOperation, acquireOperation, acquireReactiveOperation).
  Use the named entry points: DatabaseStartupGate (data/backup, startup/open gating),
  RepositoryDbOperation.run (data/repository, finite writes/mutations), or
  RepositoryDbFlow.observe (data/repository, reactive Flow-returning reads) — the DAO
  Flow/operation must be constructed *inside* the lambda passed to these wrappers, never
  built outside and captured. Other direct entry points that call RestoreCoordinator
  themselves: WorkerDatabaseAccess.run (workers), PlaylistExportMaterialization.run,
  FolderScannerAdmission.direct, FolderScanner.verify, BackupManager, SongGraduation,
  QueuePersistence and ListenHistoryWriter. This lets RestoreCoordinator safely quiesce/drain live DB work during a
  restore. The only legitimate bypasses are restore's own internal machinery
  (getInstanceForRestore, createStandalone, RestoreTransaction) operating under
  RestoreCoordinator.exclusive — never bypass these gates for ordinary
  application/repository/scanner/worker code. The one exception is the separate
  SxmicVectorDatabase and SxmicTransactionDatabase (below), which a restore never reads or replaces; it
  covers only their own DAOs. Any SynthXDatabase read the sync makes (song rows, file paths) still goes
  through RepositoryDbOperation or the repository.
- SxmicVectorDatabase (data/sxmic/sync, file sxmic_vectors.db) is a second Room database holding
  the vectors received from sXmic, one row per song ID with its vector version. It is deliberately
  outside RestoreCoordinator admission and outside BackupSchemaContracts, ALL_MIGRATIONS and the
  version-bump checklist below: it has its own version (1), its own migration list
  (SxmicVectorDatabase.MIGRATIONS) and its own exported schema under
  app/schemas/com.v1per.synthx.data.sxmic.sync.SxmicVectorDatabase/. Why: vectors are derived
  data keyed by content hash and the PC sends any missing one again, so synthX backups and restores
  never touch the file and backups stay small. Vectors are kept when songs are deleted and when the
  phone is unpaired.
- SxmicTransactionDatabase (data/sxmic/sync, file no_backup/sxmic_transactions.db) is a third Room
  database: one row per sync with an sXmic computer, by request ID and computer fingerprint, with the results per song
  of jobs (job_songs, job_events) and of deliveries of plays and undos (play_songs), titles included; none of it leaves the phone.
  Like SxmicVectorDatabase it is outside RestoreCoordinator and has its own version (3), migrations and
  exported schema; it is excluded by name from cloud backup and device transfer. Nothing deletes its rows.
- BackupSchemaContracts (data/backup/BackupSchemaContract.kt) must have an entry for
  every SynthXDatabase schema version — current database version must always resolve via
  BackupSchemaContracts.current, or backup creation, safety snapshots, and restore
  validation all break. Bumping SynthXDatabase's version is a checklist, not a single
  edit — do all of the following in the same change:
    1. Bump SynthXDatabase.VERSION (and the @Database(version = ...) annotation).
    2. Add the new migration to ALL_MIGRATIONS (see above — never a separate list).
    3. Add the corresponding BackupSchemaContracts entry: the new userVersion, the Room
       identity hash copied from the freshly exported app/schemas/.../<N>.json, and the
       updated expectedTables set.
    4. Add a MigrationTestHelper-based test for the new leg — Migration{N}To{N+1}Test.kt,
       following Migration8To9Test.kt's pattern (seed the old schema, run the single
       migration, validate the new schema, assert real pre/post data survives — not
       just that the migration object exists).
    5. Confirm MigrationFullChainTest and MigrationCompletenessTest (app/src/androidTest
       and app/src/test under data/db) still pass. Note: MigrationCompletenessTest's
       "a dedicated test file exists" check only enforces this from version 8 onward —
       a deliberate scoping decision (versions 1-7 predate that convention and were not
       retroactively backfilled) — so it will not catch a missing file for an
       already-old leg, only for the new one you just added.
    6. Run PhaseBRestoreJournalUpgradeInstrumentedTest to verify a retained COMPLETE restore
       journal from the prior schema version does not block startup or the normal Room migration.
    7. Never write a destructive migration (one that deletes or overwrites existing data
       with no backfill path) unless there is a genuinely unavoidable reason — see the
       note above ALL_MIGRATIONS in SynthXDatabase.kt. Treat it as an exceptional,
       carefully reviewed decision, not routine practice. Existing destructive legs: 2-to-3
       and 3-to-4 wipe song-derived data (before the app held real user data), 6-to-7 drops
       listen_history and two songs columns, 11-to-12 recreates the two queue tables empty
       and clears the cursor's slot id (position and shuffle/repeat are kept), 15-to-16 merges
       case-duplicate albums (repoints their songs, deletes the duplicate rows). All other legs are additive. This app now
       holds years of hand-curated user data with no external backup of future changes.
    8. Bump the active golden restore journal: in active-post-validated.json under both
       app/src/test/resources/restore-journals and app/src/androidTest/assets/restore-journals,
       change "candidateVersion" and "oldVersion" to the new version, keep the two files
       byte-identical (cmp), and follow the README there. RestoreJournalCompatibilityTest
       fails until this is done.
    Also grep for tests that hardcode the *current* schema's Room identity hash as a
    literal (e.g. BackupPrimitivesTest's "schema contracts resolve current and known
    migration versions", BackupSnapshotInstrumentedTest's
    "productionSchemaSnapshotPassesFullLocalValidation") and update them too — those
    literals go stale on every version bump exactly like a skipped BackupSchemaContracts
    entry would, and neither MigrationFullChainTest nor MigrationCompletenessTest catches it.
- SHA-256 song fingerprinting: the whole file up to 64KB, the first 64KB from 64KB to 128KB, the first
  and last 64KB above 128KB; the file size is always included; via HashUtils.kt. Accepted limitation:
  distinct files of 64KB to 128KB with the same size and first 64KB share an id.
- Compose compiler reports are off by default. Pass `-PcomposeReports` to a Gradle compile
  (via freeCompilerArgs in app/build.gradle.kts); reports land in
  app/build/compose-reports/<compilation>/ (composables list, classes list, stability summary).
- Lazy-flow trap: reading `.value` of a `WhileSubscribed` or `Lazily` StateFlow that nobody is
  collecting returns the stale initial value. Collect it, or use `Eagerly` when code reads
  `.value` (see the Eagerly copy of activeSongId in PlaybackViewModel).
- Unit tests (app/src/test) must not reach `String.toUri()`: under core-ktx 1.19 it throws an NPE
  because `Uri.parse` returns null on the JVM stub (`isReturnDefaultValues`); the app is unaffected.
  40 calls exist in app/src/main; `ScanDuplicateCopies.compare` is the likely first trap. Test those
  paths as instrumented tests on a device or emulator, or pass the Uri-making code in as a parameter.
- `UiState<T>.isReady()` (ui/common/UiState.kt) exists to gate destination-level readiness
  covers (ReadinessCoverOverlay): everything past the initial load, success or failure, is ready.

## Design System (locked — no scope creep)
- Dark-only theme.
- #32CC3F neon accent (`Accent` in ui/theme/Color.kt, the source of truth for all colours)
  used ONLY in these seven contexts — never elsewhere:
  1. Wordmark "X"
  2. Selected bottom nav item
  3. Playing indicator bar in song rows
  4. Ripple on clickable rows
  5. Hairline (Color.kt: Accent at 8% alpha) for dividers, card borders and the theme outline.
     The Secondary button border uses ButtonBorder (Color.kt: TextPrimary at 38% alpha), not Hairline
  6. Static glow behind the onboarding wordmark (Accent at Alpha.OnboardingGlow fading to 0,
     OnboardingChoiceStep.kt)
  7. Primary write-to-phone actions: the sXmic web app's Deliver and Send vectors buttons. No synthX
     control uses it.
- The theme's primary and secondary are Accent, so a TextButton or other primary-coloured
  control without an explicit colour inherits it.
- Snackbars: one shared host, SynthXSnackbarHost (ui/components/SynthXSnackbar.kt), a light box in the
  Primary button colours (TextPrimary fill, Background text, no border) that a horizontal swipe dismisses.
  Producers call showSynthXSnackbar, never showSnackbar (SharedControlUsageTest): a new message replaces a
  showing snackbar without an action and queues behind one with an action.
- Outfit font (body/UI). The wordmark is the fixed-colour vector drawable ic_wordmark (no font).
- 2dp corner radius via MaterialTheme.shapes.small — single source of truth, don't hardcode radii.
- Apple Music-inspired UX: smooth navigation, instant cut transitions (not slow fades).
- "refined-instant-cut" navigation standard: ReadinessCoverOverlay (ui/components) wraps nine
  destinations that load data on entry, applied per route in BrowseRoutes (Songs, Starred,
  ArtistList, AlbumList, ArtistDetail, AlbumDetail) and PlaylistRoutes (CreatePlaylist,
  GroupDetail, PlaylistDetail). Issues, Restore and PlaylistList keep the LoadingIndicator
  because their loads can be long. Other destinations show their own loading state. The live
  player UI (ui/player/) is a known, deliberate exception, see Project Structure above.

## File Size
- No source file should exceed 500 raw lines (as counted by `wc -l`).
- When a file crosses it, do a discovery-first refactor: plan the seams, then split it by
  move-only moves into sibling files in the same package — no behavior change, no renames.

## Checks
- After editing Kotlin, run `scripts/format.sh` (formats the changed files with the pinned ktlint 1.8.0).
- Before finishing any task that changed code, run `scripts/check.sh`: ktlint (app, benchmark,
  *.kts), compile of all source sets (including androidTest and the benchmark module) with
  warnings as errors, `:app:lintDebug` (`checkAllWarnings`, warnings as errors), and the quick
  unit suite. It stops at the first failure. No device is involved.
- No baselines and no blanket suppressions. Fix the finding, or record a narrow, commented
  ignore (`@SuppressLint` with a reason line, or an entry in `app/lint.xml`).
- The instrumented suite on the emulator (see Connected Device) stays a manual proof for risky
  changes; `scripts/check.sh` does not replace it.

## Gesture and Animation Rules
- Use `rememberUpdatedState` for callbacks read inside no-key `remember` blocks — frozen
  closures are the most expensive recurring bug.
- Never gate `anchoredDraggable`'s `enabled` parameter on dynamic conditions — it tears down
  the gesture node.
- When an element must leave hit-testing, compose it conditionally instead of alpha-fading it.
  Accepted exception: ui/player fades content with alpha while deriving `enabled` from that alpha.
- Resolve song identity at the UI layer before async boundaries.
- Prefer reactive `LaunchedEffect` keying over timer-based self-healing.

## Working Style
- Gesture and animation work: small changes, one variable at a time.
- Design tokens only — no raw `dp` literals in new code. Accepted exception: ui/player may use
  raw dp literals for its own geometry (sizes, thresholds, corner targets). New screens still
  use design tokens.
- Comments: KDoc on non-trivial APIs and safety rationale may be long; inline `//` comments stay
  short; every comment describes current behaviour only (no history, no planning IDs).

## Conventions
- Files importing `androidx.annotation.OptIn` shadow Kotlin's own `OptIn`; use the fully qualified
  `kotlin.OptIn` there.
- Incremental, debuggable sub-tasks — do not attempt large multi-file rewrites in one pass.
- Detailed, specific error messages preferred over generic ones.
- Full ViewModel per screen, even if initially near-empty — no screens without one.
- If a build fails, attempt to fix it and continue — don't stop and wait for approval mid-task.
- Mutation-test critical fixes where practical: deliberately break the fix, confirm the
  test catches it, then restore — a passing test that can't fail is not verification.
- Commented-out blocks marked "DEAD CODE: <why>. Delete in a cleanup pass. Ask the owner before
  deleting." must never be deleted without asking the owner first. Whenever the owner mentions a cleanup
  pass, offer to list and remove them.
- Always end with a report covering:
  - What was done (files touched, changes made)
  - Any deviations from the original prompt
  - Any assumptions made where the prompt was ambiguous
  - Any alternate approaches taken instead of what was asked, with reasoning why
  This report gets reviewed before the next task is planned — accuracy here matters
  more than brevity.
