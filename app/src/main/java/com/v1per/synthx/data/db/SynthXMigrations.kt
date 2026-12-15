package com.v1per.synthx.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// MIGRATION_8_9 onward, reached only through SynthXDatabase.ALL_MIGRATIONS.

// Adds songs.album_art_full_uri, holding the untouched-original-bytes full-resolution
// art copy alongside the existing compressed album_art_uri. Additive, same shape as
// 7_8's ADD COLUMN — no backfill possible since the original bytes for already-scanned
// songs were never retained, so existing rows simply keep this column NULL until a
// fresh scan re-extracts art for them.
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // Default NULL must match SongEntity's @ColumnInfo(defaultValue = "NULL")
        // exactly or Room's open-time schema validation throws.
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN album_art_full_uri TEXT DEFAULT NULL",
        )
    }
}

// Adds the single-row playback_cursor table (see PlaybackCursorEntity's kdoc) so the
// resume cursor can be committed in the same transaction as queue_items instead of
// living independently in SharedPreferences. Purely additive, same shape as 4_5/5_6:
// nothing to migrate into a brand-new table.
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playback_cursor (
                id INTEGER NOT NULL,
                queue_index INTEGER NOT NULL,
                position_ms INTEGER NOT NULL,
                PRIMARY KEY(id)
            )
            """.trimIndent(),
        )
    }
}

// Adds shuffle_enabled/repeat_mode to the single-row playback_cursor table (see
// PlaybackCursorEntity's kdoc): both previously lived in SharedPreferences,
// which a restore never touches, so a restored queue could end up paired with a
// shuffle/repeat mode left over from the pre-restore install. Additive ADD COLUMN,
// same shape as 7_8/8_9 — defaults must match PlaybackCursorEntity's
// @ColumnInfo(defaultValue = ...) exactly or Room's open-time schema validation throws.
val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE playback_cursor ADD COLUMN shuffle_enabled INTEGER NOT NULL DEFAULT 0",
        )
        db.execSQL(
            "ALTER TABLE playback_cursor ADD COLUMN repeat_mode INTEGER NOT NULL DEFAULT 0",
        )
    }
}

// Queue occurrences gain their own stable identity. There is no meaningful value to
// backfill for old rows because song_id identifies content, not an occurrence, so the
// two transient queue-order tables are deliberately recreated empty. The cursor table
// is rebuilt to replace its ambiguous raw queue index with an exact nullable slot id;
// playback position and the independent shuffle/repeat preferences are retained.
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS queue_items")
        db.execSQL("DROP TABLE IF EXISTS queue_baseline_items")

        db.execSQL(
            """
            CREATE TABLE queue_items (
                slot_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                song_id TEXT NOT NULL,
                PRIMARY KEY(slot_id),
                FOREIGN KEY(song_id) REFERENCES songs(id)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX index_queue_items_position ON queue_items(position)",
        )
        db.execSQL(
            "CREATE INDEX index_queue_items_song_id ON queue_items(song_id)",
        )

        db.execSQL(
            """
            CREATE TABLE queue_baseline_items (
                slot_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                song_id TEXT NOT NULL,
                PRIMARY KEY(slot_id),
                FOREIGN KEY(song_id) REFERENCES songs(id)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX index_queue_baseline_items_position " +
                "ON queue_baseline_items(position)",
        )
        db.execSQL(
            "CREATE INDEX index_queue_baseline_items_song_id " +
                "ON queue_baseline_items(song_id)",
        )

        db.execSQL(
            """
            CREATE TABLE playback_cursor_new (
                id INTEGER NOT NULL,
                current_slot_id TEXT,
                position_ms INTEGER NOT NULL,
                shuffle_enabled INTEGER NOT NULL DEFAULT 0,
                repeat_mode INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(id)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO playback_cursor_new (
                id, current_slot_id, position_ms, shuffle_enabled, repeat_mode
            )
            SELECT id, NULL, position_ms, shuffle_enabled, repeat_mode
            FROM playback_cursor
            """.trimIndent(),
        )
        db.execSQL("DROP TABLE playback_cursor")
        db.execSQL("ALTER TABLE playback_cursor_new RENAME TO playback_cursor")
    }
}

// Raw artwork swatches only. Nothing in the app writes or reads these columns, so
// their values stay unused (see the note above swatch1_hue in SongEntity).
val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch1_hue REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch1_saturation REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch1_lightness REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch2_hue REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch2_saturation REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch2_lightness REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch3_hue REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch3_saturation REAL DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN swatch3_lightness REAL DEFAULT NULL",
        )
    }
}

// Playlist art hue + structure seed. Existing rows stay NULL until the startup backfill routine runs.
val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE playlists ADD COLUMN art_hue INTEGER DEFAULT NULL",
        )
        db.execSQL(
            "ALTER TABLE playlists ADD COLUMN art_structure_seed INTEGER DEFAULT NULL",
        )
    }
}

// Adds pending_cleanups (see PendingCleanupEntity's kdoc): a durable record of a
// destructive operation's post-commit physical cleanup, so an interruption between the
// DB commit and file cleanup (delete/replace) or between source deletion and the DB
// commit (graduation) can be reconciled on next launch. Purely additive, same shape as
// 4_5/5_6/9_10: a brand-new table with nothing to migrate into it. Deliberately no
// foreign key to songs — see the entity's kdoc for why.
val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_cleanups (
                operation_id TEXT NOT NULL PRIMARY KEY,
                song_id TEXT NOT NULL,
                operation_type TEXT NOT NULL,
                file_path TEXT,
                published_path TEXT,
                phase TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }
}

/**
 * Makes album identity's case-insensitive title comparison index-backed. Before the
 * rebuild, confidently equivalent rows (same NOCASE title and derived primary artist)
 * are folded into the lexicographically first id and every song is repointed first.
 * A survivor missing its year or art takes it from the lowest-id duplicate that has one.
 */
val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // Rebuilding albums with foreign keys on would set every songs.album_id to NULL.
        // Room runs migrations with them off; a caller that did not fails here, not silently.
        val foreignKeysOn = db.query("PRAGMA foreign_keys").use { it.moveToFirst() && it.getInt(0) == 1 }
        check(!foreignKeysOn) {
            "MIGRATION_15_16 must run with PRAGMA foreign_keys = OFF; refusing to rebuild albums " +
                "because that would set songs.album_id to NULL for every song"
        }
        db.execSQL(
            """
            CREATE TEMP TABLE album_case_identity AS
            SELECT albums.id, albums.title,
                COALESCE((
                    SELECT artists.name_normalized
                    FROM songs
                    INNER JOIN song_artists ON song_artists.song_id = songs.id
                        AND song_artists.position = 0
                    INNER JOIN artists ON artists.id = song_artists.artist_id
                    WHERE songs.album_id = albums.id
                    ORDER BY songs.track_number IS NULL, songs.track_number, songs.rowid
                    LIMIT 1
                ), '') AS primary_artist
            FROM albums
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TEMP TABLE album_case_merges AS
            SELECT identity.id AS duplicate_id, grouped.survivor_id
            FROM album_case_identity AS identity
            INNER JOIN (
                SELECT title COLLATE NOCASE AS title_key, primary_artist, MIN(id) AS survivor_id
                FROM album_case_identity
                GROUP BY title COLLATE NOCASE, primary_artist
                HAVING COUNT(*) > 1
            ) AS grouped
            ON identity.title = grouped.title_key COLLATE NOCASE
                AND identity.primary_artist = grouped.primary_artist
            WHERE identity.id != grouped.survivor_id
            """.trimIndent(),
        )
        db.execSQL(
            """
            UPDATE songs SET album_id = (
                SELECT survivor_id FROM album_case_merges
                WHERE duplicate_id = songs.album_id
            )
            WHERE album_id IN (SELECT duplicate_id FROM album_case_merges)
            """.trimIndent(),
        )
        db.execSQL(
            """
            UPDATE albums SET
                year = COALESCE(year, (
                    SELECT duplicate.year FROM albums AS duplicate
                    INNER JOIN album_case_merges AS merge
                        ON merge.duplicate_id = duplicate.id
                    WHERE merge.survivor_id = albums.id AND duplicate.year IS NOT NULL
                    ORDER BY duplicate.id
                    LIMIT 1
                )),
                album_art_uri = COALESCE(album_art_uri, (
                    SELECT duplicate.album_art_uri FROM albums AS duplicate
                    INNER JOIN album_case_merges AS merge
                        ON merge.duplicate_id = duplicate.id
                    WHERE merge.survivor_id = albums.id
                        AND duplicate.album_art_uri IS NOT NULL
                    ORDER BY duplicate.id
                    LIMIT 1
                ))
            WHERE id IN (SELECT survivor_id FROM album_case_merges)
            """.trimIndent(),
        )
        db.execSQL(
            "DELETE FROM albums WHERE id IN (SELECT duplicate_id FROM album_case_merges)",
        )
        db.execSQL("DROP TABLE album_case_merges")
        db.execSQL("DROP TABLE album_case_identity")

        db.execSQL(
            """
            CREATE TABLE albums_new (
                id TEXT NOT NULL PRIMARY KEY,
                title TEXT COLLATE NOCASE NOT NULL,
                year INTEGER,
                album_art_uri TEXT
            )
            """.trimIndent(),
        )
        db.execSQL(
            "INSERT INTO albums_new (id, title, year, album_art_uri) " +
                "SELECT id, title, year, album_art_uri FROM albums",
        )
        db.execSQL("DROP TABLE albums")
        db.execSQL("ALTER TABLE albums_new RENAME TO albums")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_albums_title ON albums(title)",
        )
    }
}

/**
 * Adds the shuffle session-extra tags to the live queue rows and the shuffle reorder flag
 * to the cursor. Additive only: saved rows come out untagged and the flag starts at 0.
 */
val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE queue_items ADD COLUMN extra_kind INTEGER")
        db.execSQL("ALTER TABLE queue_items ADD COLUMN extra_sequence INTEGER")
        db.execSQL("ALTER TABLE playback_cursor ADD COLUMN shuffle_reordered INTEGER NOT NULL DEFAULT 0")
    }
}

/**
 * Adds the customised-queue flag and the current slot's queue position to the cursor.
 * Additive only: a saved queue reads as untouched until its next edit, and with no saved
 * position until its next save.
 */
val MIGRATION_17_18 = object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE playback_cursor ADD COLUMN queue_customized INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE playback_cursor ADD COLUMN current_queue_position INTEGER")
    }
}

/**
 * Adds the listen_history table (one row per play, no foreign key to songs) with its song_id and
 * ended_at indexes, and the saved queue's play source and source id to the cursor. Additive only:
 * history starts empty, and a saved queue reads as having no source until its next fresh play.
 * The listen_history dropped by MIGRATION_6_7 was a different, never-written table.
 */
val MIGRATION_18_19 = object : Migration(18, 19) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `listen_history` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `song_id` TEXT NOT NULL, " +
                "`ended_at` INTEGER NOT NULL, `ms_played` INTEGER NOT NULL, " +
                "`reason_start` TEXT NOT NULL, `reason_end` TEXT NOT NULL, " +
                "`shuffle` INTEGER NOT NULL, `skipped` INTEGER NOT NULL, " +
                "`spotify_track_uri` TEXT, `play_source` TEXT, `source_id` TEXT)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_listen_history_song_id` ON `listen_history` (`song_id`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_listen_history_ended_at` ON `listen_history` (`ended_at`)")
        db.execSQL("ALTER TABLE playback_cursor ADD COLUMN play_source TEXT")
        db.execSQL("ALTER TABLE playback_cursor ADD COLUMN source_id TEXT")
    }
}

/**
 * Lets listen_history hold plays imported from sXmic (PROTOCOL.md 7.16): each row's delivery ID, a unique
 * (song_id, spotify_track_uri, ended_at) index so an imported play is never added twice, and an index on the
 * delivery ID for its undo. Additive only: every row keeps its values and gets a null delivery ID. synthX's own
 * plays have a null Spotify track, and SQLite treats NULLs as distinct, so the unique index cannot fail on them.
 */
val MIGRATION_19_20 = object : Migration(19, 20) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE listen_history ADD COLUMN delivery_id TEXT")
        db.execSQL(
            "CREATE UNIQUE INDEX index_listen_history_song_id_spotify_track_uri_ended_at " +
                "ON listen_history (song_id, spotify_track_uri, ended_at)",
        )
        db.execSQL("CREATE INDEX index_listen_history_delivery_id ON listen_history (delivery_id)")
    }
}
