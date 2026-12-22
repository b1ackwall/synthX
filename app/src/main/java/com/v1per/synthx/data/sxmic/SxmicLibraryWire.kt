package com.v1per.synthx.data.sxmic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The JSON of PROTOCOL.md section 7.18, field for field: the library fingerprint and where it is sent.

/**
 * An opaque value that changes when a new library information fetch would bring something else. [version] names the
 * way it is computed ([com.v1per.synthx.data.sxmic.sync.SxmicLibraryState]); the PC never compares two versions.
 */
@Serializable
internal data class LibraryFingerprintWire(val version: Int, val value: String)

/** The fingerprints from just before and just after one of the PC's writes on this phone, and nothing else changed. */
@Serializable
internal data class LibraryChangeWire(val before: LibraryFingerprintWire, val after: LibraryFingerprintWire)

/** `POST .../requests/{request}/library_check` body. */
@Serializable
internal data class LibraryCheckBody(@SerialName("library_fingerprint") val libraryFingerprint: LibraryFingerprintWire)

@Serializable
internal data class LibraryCheckAnswer(val state: String = "")
