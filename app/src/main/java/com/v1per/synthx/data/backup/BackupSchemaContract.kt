package com.v1per.synthx.data.backup

import com.v1per.synthx.data.db.SynthXDatabase

/**
 * Minimal backup-validation facts copied from Room's exported schemas in app/schemas.
 *
 * This deliberately does not reproduce columns, indices, or foreign keys. Room's exported schema
 * and migrations remain the schema source of truth; this map only identifies which exported schema
 * a standalone snapshot claims to be and which managed tables must be present.
 */
internal data class BackupSchemaContract(
    val userVersion: Int,
    val roomIdentityHash: String,
    val expectedTables: Set<String>,
    val hasMigrationPathToCurrent: Boolean,
)

internal object BackupSchemaContracts {
    private val coreTables = setOf(
        "songs",
        "artists",
        "albums",
        "song_artists",
        "playlist_groups",
        "playlists",
        "playlist_songs",
    )

    private val contracts = listOf(
        BackupSchemaContract(
            userVersion = 1,
            roomIdentityHash = "125da6b603c6298a972408a3c7561382",
            expectedTables = coreTables + "listen_history",
            hasMigrationPathToCurrent = true,
        ),
        BackupSchemaContract(
            userVersion = 2,
            roomIdentityHash = "447de7d24582f27ee5bf5716f35b2777",
            expectedTables = coreTables + "listen_history",
            hasMigrationPathToCurrent = true,
        ),
        BackupSchemaContract(
            userVersion = 3,
            roomIdentityHash = "9eb7746b1677789626c64e6befbddb1f",
            expectedTables = coreTables + "listen_history",
            hasMigrationPathToCurrent = true,
        ),
        BackupSchemaContract(
            userVersion = 4,
            roomIdentityHash = "9eb7746b1677789626c64e6befbddb1f",
            expectedTables = coreTables + "listen_history",
            hasMigrationPathToCurrent = true,
        ),
        BackupSchemaContract(
            userVersion = 5,
            roomIdentityHash = "1237ac598986d9b545ce676959b1b3eb",
            expectedTables = coreTables + setOf("listen_history", "queue_items"),
            hasMigrationPathToCurrent = true,
        ),
        BackupSchemaContract(
            userVersion = 6,
            roomIdentityHash = "84fe42e20bd697d7e1cb2552f7703f3b",
            expectedTables = coreTables +
                setOf("listen_history", "queue_items", "queue_baseline_items"),
            hasMigrationPathToCurrent = true,
        ),
        BackupSchemaContract(
            userVersion = 7,
            roomIdentityHash = "4f31bd97f28e57843848298fd62f2976",
            expectedTables = coreTables + setOf("queue_items", "queue_baseline_items"),
            hasMigrationPathToCurrent = true,
        ),
        BackupSchemaContract(
            userVersion = 8,
            roomIdentityHash = "5c340ed398e096db822b28b067600167",
            expectedTables = coreTables + setOf("queue_items", "queue_baseline_items"),
            hasMigrationPathToCurrent = true,
        ),
        // 8_9 only adds songs.album_art_full_uri, so the managed table set is unchanged from 8
        // — only the Room identity hash moves.
        BackupSchemaContract(
            userVersion = 9,
            roomIdentityHash = "956df3c0e8aa04390ba812529e813c94",
            expectedTables = coreTables + setOf("queue_items", "queue_baseline_items"),
            hasMigrationPathToCurrent = true,
        ),
        // 9_10 adds the single-row playback_cursor table (see PlaybackCursorEntity).
        BackupSchemaContract(
            userVersion = 10,
            roomIdentityHash = "c85bf027c170ecf49cdb8ed79e908aad",
            expectedTables = coreTables +
                setOf("queue_items", "queue_baseline_items", "playback_cursor"),
            hasMigrationPathToCurrent = true,
        ),
        // 10_11 adds shuffle_enabled/repeat_mode to playback_cursor — managed
        // table set is unchanged from 10, only the Room identity hash moves.
        BackupSchemaContract(
            userVersion = 11,
            roomIdentityHash = "9c2e0a9da22d73e56293b497277fef53",
            expectedTables = coreTables +
                setOf("queue_items", "queue_baseline_items", "playback_cursor"),
            hasMigrationPathToCurrent = true,
        ),
        // 11_12 changes queue/cursor columns but keeps the same managed table set.
        BackupSchemaContract(
            userVersion = 12,
            roomIdentityHash = "630429cddc8bfc2e1fb033aff73f53e0",
            expectedTables = coreTables +
                setOf("queue_items", "queue_baseline_items", "playback_cursor"),
            hasMigrationPathToCurrent = true,
        ),
        // 12_13 adds raw palette columns to songs; managed tables are unchanged.
        BackupSchemaContract(
            userVersion = 13,
            roomIdentityHash = "bedc7519ead944e2cf36a52bbe4af509",
            expectedTables = coreTables +
                setOf("queue_items", "queue_baseline_items", "playback_cursor"),
            hasMigrationPathToCurrent = true,
        ),
        // 13_14 adds art_hue/art_structure_seed to playlists; managed tables are unchanged.
        BackupSchemaContract(
            userVersion = 14,
            roomIdentityHash = "0c6e349e42c3acb1c0d2fb907a1706df",
            expectedTables = coreTables +
                setOf("queue_items", "queue_baseline_items", "playback_cursor"),
            hasMigrationPathToCurrent = true,
        ),
        // 14_15 adds pending_cleanups — a new managed table, so it joins the set.
        BackupSchemaContract(
            userVersion = 15,
            roomIdentityHash = "3e0e2f38ca17807335cfa847b095f2fd",
            expectedTables = coreTables +
                setOf(
                    "queue_items",
                    "queue_baseline_items",
                    "playback_cursor",
                    "pending_cleanups",
                ),
            hasMigrationPathToCurrent = true,
        ),
        // 15_16 changes albums.title collation only. Room's identity model does not include
        // column collation, so the exported identity hash and managed table set are unchanged.
        BackupSchemaContract(
            userVersion = 16,
            roomIdentityHash = "3e0e2f38ca17807335cfa847b095f2fd",
            expectedTables = coreTables +
                setOf(
                    "queue_items",
                    "queue_baseline_items",
                    "playback_cursor",
                    "pending_cleanups",
                ),
            hasMigrationPathToCurrent = true,
        ),
        // 16_17 adds columns to queue_items and playback_cursor only; the managed table set is unchanged.
        BackupSchemaContract(
            userVersion = 17,
            roomIdentityHash = "4df39be18f034e6a63912bd16eefc96d",
            expectedTables = coreTables +
                setOf(
                    "queue_items",
                    "queue_baseline_items",
                    "playback_cursor",
                    "pending_cleanups",
                ),
            hasMigrationPathToCurrent = true,
        ),
        // 17_18 adds two columns to playback_cursor only; the managed table set is unchanged.
        BackupSchemaContract(
            userVersion = 18,
            roomIdentityHash = "42ff5d3f63069f191542dbfd4701700f",
            expectedTables = coreTables +
                setOf(
                    "queue_items",
                    "queue_baseline_items",
                    "playback_cursor",
                    "pending_cleanups",
                ),
            hasMigrationPathToCurrent = true,
        ),
        // 18_19 adds listen_history and two playback_cursor columns.
        BackupSchemaContract(
            userVersion = 19,
            roomIdentityHash = "4d8dfe15691bcb732970f05ef9e7775c",
            expectedTables = coreTables +
                setOf(
                    "queue_items",
                    "queue_baseline_items",
                    "playback_cursor",
                    "pending_cleanups",
                    "listen_history",
                ),
            hasMigrationPathToCurrent = true,
        ),
        // 19_20 adds listen_history's delivery_id column, its unique imported-play index and the delivery index.
        BackupSchemaContract(
            userVersion = 20,
            roomIdentityHash = "0c3b1b42535ecb50a862d37c748f11ae",
            expectedTables = coreTables +
                setOf(
                    "queue_items",
                    "queue_baseline_items",
                    "playback_cursor",
                    "pending_cleanups",
                    "listen_history",
                ),
            hasMigrationPathToCurrent = true,
        ),
    ).associateBy { it.userVersion }

    val current: BackupSchemaContract
        get() = checkNotNull(contracts[SynthXDatabase.VERSION]) {
            "No backup schema contract for current database version ${SynthXDatabase.VERSION}"
        }

    fun forVersion(userVersion: Int): BackupSchemaContract? = contracts[userVersion]
}
