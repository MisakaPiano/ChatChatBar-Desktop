package com.example.chatbar.domain.lanSync

/** Local retained evidence only. Incoming records and prepared unit payloads remain strict. */
internal object LanSyncLocalCapture {
    const val MEMORY_WAITING = "SYNC_GROUP_LOCAL_MEMORY_WAITING"
    private val memoryStatuses = listOf("memoryUpdateStatus", "memoryArchiveStatus", "memoryHeadStatus")

    fun waitingUnits(snapshot: LanSyncSnapshot): Set<String> {
        val waiting = snapshot.records.filter { record -> record.type == "chat_sessions" &&
            memoryStatuses.any { record.text(it) == "WAITING_FOR_NETWORK" } }.mapTo(hashSetOf()) { it.key }
        return snapshot.units().filterValues { records -> records.any { it.key in waiting } }.keys
    }

    fun blockedUnits(snapshot: LanSyncSnapshot): Set<String> =
        LanSyncMissingFormat.units(snapshot) + waitingUnits(snapshot)

    fun validate(snapshot: LanSyncSnapshot) = LanSyncScope.validateGraph(snapshot,
        allowLocalMissingImages = true, retainedMissingFormats = LanSyncMissingFormat.references(snapshot),
        allowLocalWaitingMemory = true)

    fun requireRetained(before: LanSyncSnapshot, after: LanSyncSnapshot) {
        LanSyncMissingFormat.requireRetained(before, after)
        val beforeWaiting = waitingUnits(before)
        val afterWaiting = waitingUnits(after)
        require(afterWaiting.all(beforeWaiting::contains)) { MEMORY_WAITING }
        val beforeHashes = before.hashes(); val afterHashes = after.hashes()
        require((beforeWaiting + afterWaiting).all { beforeHashes[it] == afterHashes[it] }) { MEMORY_WAITING }
    }
}
