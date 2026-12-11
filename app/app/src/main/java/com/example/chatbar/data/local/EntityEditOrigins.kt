package com.example.chatbar.data.local

/** The exact representation read under the storage lock, not a DTO hash. */
internal data class EntityEditSource(
    val entityType: String,
    val id: String,
    val rawSha256: String,
    /** Null is a whole entity; a declared editor payload is rooted in its draft record. */
    val payloadField: String? = null,
    /** Process-local captured representation; never a persisted field or caller path. */
    val retained: RetainedEntitySource? = null
)

internal data class EntityEditRecord<T>(val value: T, val source: EntityEditSource,
    /** Optional in-memory row witnesses read under the same source lock. */
    val itemWitnesses: Map<String, List<String>> = emptyMap(),
    val unownedFingerprint: String? = null,
    /** Declared payload + remaining wrapper, witnessed under the same raw lock. */
    val payloadWitnesses: Map<String, EntityPayloadWitness> = emptyMap())

internal data class EntityPayloadWitness(val unownedFingerprint: String, val wrapperUnownedFingerprint: String)

/** Each output item names its original index; null denotes a genuinely new item.
 * UI/draft callers must preserve actual operation provenance. Matching contents
 * or IDs is not a way to manufacture these indices after an edit.
 */
internal data class EntityItemOrigins(
    val source: EntityEditSource,
    val arrays: Map<String, List<Int?>>
) {
    fun snapshot(): EntityItemOrigins = copy(arrays = arrays.mapValues { it.value.toList() })
}
