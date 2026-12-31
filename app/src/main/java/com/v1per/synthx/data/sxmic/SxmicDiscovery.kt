package com.v1per.synthx.data.sxmic

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * An sXmic computer that announced itself on the network (PROTOCOL.md 4.2). Nothing of it is proven: anyone there can
 * announce anything, so it only says where to look, and the certificate check or a pairing code decides.
 */
data class SxmicFoundComputer(
    /** The first 8 hex characters of its certificate's fingerprint. */
    val shortId: String,
    /** Where it says it answers, at least one. */
    val endpoints: List<SxmicEndpoint>,
)

/** Finds sXmic computers on the local network. Faked in tests. */
interface SxmicDiscovery {
    /**
     * The computers that are announced now, one entry each, again whenever that changes. It searches for as long as it
     * is collected, and ends by itself when searching is not possible.
     */
    fun found(): Flow<List<SxmicFoundComputer>>
}

/** Finds nothing. */
object SxmicNoDiscovery : SxmicDiscovery {
    override fun found(): Flow<List<SxmicFoundComputer>> = emptyFlow()
}

/** What the announcement's ID is of a saved computer. */
val SxmicComputer.shortId: String get() = id.take(SxmicAnnouncement.SHORT_ID_CHARS)

/** Reads the announcement (PROTOCOL.md 4.2). */
internal object SxmicAnnouncement {
    const val SERVICE_TYPE = "_sxmic._tcp"
    const val SHORT_ID_CHARS = 8
    private const val VERSION_KEY = "v"
    private const val ID_KEY = "id"
    private const val VERSION = "1"

    /** More addresses than that are not looked at. */
    private const val MAX_ENDPOINTS = 8
    private val shortId = Regex("[0-9a-f]{$SHORT_ID_CHARS}")

    /** Null when it is of another format, has no valid ID, or names no address in a private range. */
    fun read(attributes: Map<String, String>, addresses: List<String>, port: Int): SxmicFoundComputer? {
        val id = attributes[ID_KEY]?.takeIf(shortId::matches) ?: return null
        if (attributes[VERSION_KEY] != VERSION) return null
        val endpoints = addresses.mapNotNull { SxmicEndpoint.parse("$it:$port") }.filterNot { it.isLoopback }
        return if (endpoints.isEmpty()) null else SxmicFoundComputer(id, endpoints)
    }

    /** One entry per computer, in the order they came, however many announcements carry its ID. */
    fun merge(found: Collection<SxmicFoundComputer>): List<SxmicFoundComputer> =
        found.groupBy { it.shortId }.map { (id, same) ->
            SxmicFoundComputer(id, same.flatMap { it.endpoints }.distinct().take(MAX_ENDPOINTS))
        }
}
