package com.v1per.synthx.data.sxmic

/** The services whose plays a delivery may hold (PROTOCOL.md 7.16), in the protocol's order. */
enum class SxmicPlayService(val wire: String) {
    SPOTIFY("spotify"),
    APPLE_MUSIC("apple_music"),
    TIDAL("tidal"),
    ;

    companion object {
        /** What this phone takes, advertised in every ping (section 7.0). */
        val WIRE: List<String> = entries.map { it.wire }

        fun fromWire(value: String): SxmicPlayService? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * The key that says which play a delivered play is, for good (PROTOCOL.md 7.16): a Spotify track's URI, or `apple:` or
 * `tidal:` and the play's start in Unix milliseconds. It is stored in listen_history's track column. Nothing else is a
 * key.
 */
internal object SxmicPlayKeys {
    private val SPOTIFY = Regex("spotify:track:[0-9A-Za-z]{22}")
    private val STARTED = Regex("(apple|tidal):([1-9][0-9]{0,17})")

    /** The service of a well-formed [key], else null. */
    fun serviceOf(key: String): SxmicPlayService? = when {
        SPOTIFY.matches(key) -> SxmicPlayService.SPOTIFY
        !STARTED.matches(key) -> null
        key.startsWith("apple:") -> SxmicPlayService.APPLE_MUSIC
        else -> SxmicPlayService.TIDAL
    }

    /** Whether [key] may name a play that ended at [endedAt]: well-formed, and its start neither too early nor after the end. */
    fun isValid(key: String, endedAt: Long?): Boolean = when (serviceOf(key)) {
        null -> false

        SxmicPlayService.SPOTIFY -> true

        else ->
            endedAt != null &&
                key.substringAfter(':').toLong() in SxmicHistoryRows.EARLIEST_ENDED_AT..endedAt
    }
}
