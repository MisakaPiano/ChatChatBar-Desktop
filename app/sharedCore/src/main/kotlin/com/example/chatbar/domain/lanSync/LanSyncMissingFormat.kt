package com.example.chatbar.domain.lanSync

/** A retained local dangling reference is never an admissible source version. */
internal object LanSyncMissingFormat {
    const val CODE = "SYNC_GROUP_LOCAL_FORMAT_MISSING"

    fun references(snapshot: LanSyncSnapshot): Map<String, String> {
        val formats = snapshot.records.filter { it.type == "format_cards" }.mapTo(hashSetOf()) { it.id }
        return snapshot.records.filter { it.type == "chat_sessions" }.mapNotNull { session ->
            session.text("formatCardId")?.takeUnless(formats::contains)?.let { session.key to it }
        }.toMap()
    }

    fun units(snapshot: LanSyncSnapshot): Set<String> {
        val keys = references(snapshot).keys
        return snapshot.units().filterValues { records -> records.any { it.key in keys } }.keys
    }

    fun validateLocal(snapshot: LanSyncSnapshot) = LanSyncScope.validateGraph(snapshot,
        allowLocalMissingImages = true, retainedMissingFormats = references(snapshot))

    fun requireRetained(before: LanSyncSnapshot, after: LanSyncSnapshot) {
        val retained = references(before)
        require(references(after).all { (key, format) -> retained[key] == format }) { "SYNC_MISSING_FORMAT" }
        val beforeHashes = before.hashes()
        val afterHashes = after.hashes()
        require(units(after).all { beforeHashes[it] == afterHashes[it] }) { CODE }
    }
}
