package com.v1per.synthx.data.sxmic

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The body of an accept (PROTOCOL.md 7.4): [acceptedBy] says who answered, for the computer's record only. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class AcceptBody(
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("accepted_by")
    val acceptedBy: String? = null,
)

/** Who accepted a request. */
enum class SxmicAcceptedBy(val wire: String) {
    /** The user pressed Accept. */
    USER("user"),

    /** "Always allow for this PC" did. */
    ALWAYS("always"),
}

/**
 * What a computer recorded of one of this phone's requests (PROTOCOL.md 7.19). Times are Unix seconds by its clock;
 * the counts are there after a success. Types, states and reasons stay strings: a newer computer may send others.
 */
@Serializable
internal data class TransactionWire(
    val id: String,
    val type: String = "",
    val state: String = "",
    val reason: String? = null,
    @SerialName("cancelled_by") val cancelledBy: String? = null,
    @SerialName("accepted_by") val acceptedBy: String? = null,
    @SerialName("asked_at") val askedAt: Long? = null,
    @SerialName("accepted_at") val acceptedAt: Long? = null,
    @SerialName("finished_at") val finishedAt: Long? = null,
    val songs: Int? = null,
    val missing: Int? = null,
    @SerialName("covers_sent") val coversSent: Int? = null,
    @SerialName("covers_held") val coversHeld: Int? = null,
    /** Of a transfer or a delivery of vectors only. */
    val counts: TransactionCountsWire? = null,
    /** The songs without a vector, a page at a time; [reasonsAfter] asks for the next one. */
    val reasons: List<TransactionReasonWire> = emptyList(),
    @SerialName("reasons_after") val reasonsAfter: String? = null,
)

/** How far a job got, counted from the computer's result of every song. */
@Serializable
internal data class TransactionCountsWire(
    val songs: Int = 0,
    @SerialName("to_receive") val toReceive: Int = 0,
    val received: Int = 0,
    /** Null from an sXmic that does not say it. */
    @SerialName("received_bytes") val receivedBytes: Long? = null,
    @SerialName("to_compute") val toCompute: Int = 0,
    val computed: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val unsent: Int = 0,
    val vectors: Int = 0,
    @SerialName("on_phone") val onPhone: Int = 0,
)

/** Why a song got no vector: [result] is `failed` or `skipped`. */
@Serializable
internal data class TransactionReasonWire(val id: String, val result: String = "", val reason: String? = null)
