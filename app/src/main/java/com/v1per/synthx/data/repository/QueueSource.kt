package com.v1per.synthx.data.repository

/** Where a queue was started from, recorded on every play of it. [storedValue] is the stored text. */
enum class PlaySource(val storedValue: String, val hasSourceId: Boolean) {
    PLAYLIST("playlist", hasSourceId = true),
    ALBUM("album", hasSourceId = true),
    ARTIST("artist", hasSourceId = true),
    SONGS("songs", hasSourceId = false),
    STARRED("starred", hasSourceId = false),
    RECENTLY_ADDED("recently_added", hasSourceId = false),
    ;

    companion object {
        fun fromStored(value: String?): PlaySource? = entries.firstOrNull { it.storedValue == value }
    }
}

/**
 * A queue's source: [sourceId] is the playlist, album or artist id for those three sources and always
 * null for the others; [of] drops an id the source does not take.
 */
data class QueueSource(val source: PlaySource, val sourceId: String?) {
    init {
        require(source.hasSourceId || sourceId == null) { "${source.storedValue} takes no source id, got $sourceId" }
    }

    companion object {
        fun of(source: PlaySource, sourceId: String? = null): QueueSource =
            QueueSource(source, sourceId.takeIf { source.hasSourceId })

        fun playlist(id: String) = of(PlaySource.PLAYLIST, id)
        fun album(id: String) = of(PlaySource.ALBUM, id)
        fun artist(id: String) = of(PlaySource.ARTIST, id)
        val SONGS = of(PlaySource.SONGS)
        val STARRED = of(PlaySource.STARRED)
        val RECENTLY_ADDED = of(PlaySource.RECENTLY_ADDED)

        /** The source a stored cursor row holds, or null when it has none or an unknown value. */
        fun fromStored(playSource: String?, sourceId: String?): QueueSource? =
            PlaySource.fromStored(playSource)?.let { of(it, sourceId) }
    }
}

/** What a unified queue write does with the saved queue's source: keep it, or set it (a fresh play). */
sealed interface QueueSourceWrite {
    data object Keep : QueueSourceWrite

    data class Set(val source: QueueSource?) : QueueSourceWrite
}
