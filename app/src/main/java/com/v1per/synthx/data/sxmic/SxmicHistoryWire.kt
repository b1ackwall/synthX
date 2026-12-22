package com.v1per.synthx.data.sxmic

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The JSON of PROTOCOL.md sections 7.16 and 7.17, field for field: plays the PC delivers into the listening history,
// and the undo of a delivery. Both are asked every time; "Always allow for this PC" never covers them.

/** A `history` request's parameters (section 7.16), checked; the PC made every value. */
data class SxmicHistoryParams(
    val deliveryId: String,
    val plays: Int,
    val songs: Int,
    val chunks: Int,
    val chunkRows: Int,
    val maxChunkBytes: Int,
    val sha256: String,
)

/** A `history_undo` request's parameters (section 7.17): the delivery, its rows as the PC knows them, and its date. */
data class SxmicUndoParams(val deliveryId: String, val rows: Long, val createdAtSeconds: Long?)

/** `POST .../history/receipt` body (section 7.16). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class HistoryReceiptBody(
    @SerialName("delivery_id") val deliveryId: String,
    val added: Int,
    val present: Int,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("library_change")
    val libraryChange: LibraryChangeWire? = null,
)

@Serializable
internal data class HistoryReceiptAnswer(val state: String = "", val added: Int = 0, val present: Int = 0)

/** `POST .../history_undo/receipt` body (section 7.17). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class UndoReceiptBody(
    @SerialName("delivery_id") val deliveryId: String,
    val deleted: Int,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("library_change")
    val libraryChange: LibraryChangeWire? = null,
)

@Serializable
internal data class UndoReceiptAnswer(val state: String = "", val deleted: Int = 0)

/** One delivery the phone holds, as the library information's completion lists it (section 7.5). */
@Serializable
internal data class DeliveryCountWire(val id: String, val rows: Int)

/** A delivery's receipt as the PC stored it. */
data class SxmicHistoryReceipt(val added: Int, val present: Int)

/** The limits of sections 3.3, 7.5 and 7.16 the phone checks a delivery against. */
object SxmicHistoryLimits {
    const val CHUNK_ROWS = 500
    const val MAX_CHUNK_BYTES = 131_072

    /** The deliveries listed at a library information's completion. */
    const val MAX_DELIVERIES = 400

    /** More rows than this in one delivery is not a delivery the PC makes. */
    const val MAX_PLAYS = 10_000_000

    private const val ID_CHARS = 12
    private const val SHA256_HEX = 64

    /** `h_` plus 12 base64url characters. */
    fun isDeliveryId(id: String): Boolean = id.length == 2 + ID_CHARS &&
        id.startsWith("h_") &&
        id.substring(2).all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

    fun isSha256(hex: String): Boolean = hex.length == SHA256_HEX && hex.all { it in '0'..'9' || it in 'a'..'f' }
}

/** The `history` parameters, or null when one is missing or out of the protocol's range. */
internal fun RequestParamsWire.toHistoryParams(): SxmicHistoryParams? {
    val id = deliveryId?.takeIf(SxmicHistoryLimits::isDeliveryId) ?: return null
    val plays = plays?.takeIf { it in 1..SxmicHistoryLimits.MAX_PLAYS } ?: return null
    val chunkRows = chunkRows?.takeIf { it in 1..SxmicHistoryLimits.CHUNK_ROWS } ?: return null
    val chunks = chunks?.takeIf { it in 1..plays } ?: return null
    val maxBytes = maxChunkBytes?.takeIf { it in 1..SxmicHistoryLimits.MAX_CHUNK_BYTES } ?: return null
    val hash = sha256?.takeIf(SxmicHistoryLimits::isSha256) ?: return null
    val songs = songs?.takeIf { it in 1..plays.toLong() }?.toInt() ?: return null
    return SxmicHistoryParams(id, plays, songs, chunks, chunkRows, maxBytes, hash)
}

/** The `history_undo` parameters, or null when the delivery ID is missing or malformed. */
internal fun RequestParamsWire.toUndoParams(): SxmicUndoParams? {
    val id = deliveryId?.takeIf(SxmicHistoryLimits::isDeliveryId) ?: return null
    return SxmicUndoParams(id, (rows ?: 0).coerceAtLeast(0), createdAt?.takeIf { it > 0 })
}
