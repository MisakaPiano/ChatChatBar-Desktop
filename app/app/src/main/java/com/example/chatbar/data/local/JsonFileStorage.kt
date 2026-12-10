package com.example.chatbar.data.local

import android.content.Context
import com.example.chatbar.domain.chat.SaveSlotRestoreJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.io.Reader
import java.io.Writer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import com.example.chatbar.domain.image.NovelAiInlinePayloadStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/**
 * 通用JSON文件存储 - 将可序列化实体保存为JSON文件
 *
 * 目录结构: filesDir/entities/<entityType>/<id>.json
 * 单例文件: filesDir/entities/<entityType>.json
 */
class JsonFileStorage(private val context: Context) {
    internal val playerAvatarMedia by lazy {
        com.example.chatbar.domain.chat.PlayerAvatarMediaRetention(this, File(context.filesDir, "images"))
    }
    internal fun canonicalMediaPath(path: String): String? =
        com.example.chatbar.domain.backup.BackupDataRegistry.canonicalLocalMediaPath(context.filesDir, path)

    internal fun canonicalCharacterMediaPath(path: String): String? {
        val canonical = canonicalMediaPath(path) ?: return null
        val target = File(canonical).toPath()
        val root = context.filesDir.canonicalFile.toPath()
        return canonical.takeIf { listOf("images", "documents").any { directory ->
            val owner = root.resolve(directory)
            target != owner && target.startsWith(owner)
        } }
    }

    internal suspend fun deleteUnreferencedRegisteredMedia(
        candidates: Set<String>,
        types: Set<String>,
        guard: suspend (suspend () -> Boolean) -> Boolean = { it() },
        delete: (String) -> Unit
    ) = deleteRegisteredMediaChecked(candidates, types, guard, delete) { }

    internal suspend fun deleteUnreferencedRegisteredMediaInBackground(
        candidates: Set<String>, types: Set<String>, delete: (String) -> Unit
    ) {
        val caller = currentCoroutineContext()
        deleteRegisteredMediaChecked(candidates, types, { it() }, delete) {
            com.example.chatbar.domain.backup.LocalDataMaintenance.checkBackgroundAccess()
            caller.ensureActive()
        }
    }

    private suspend fun deleteRegisteredMediaChecked(
        candidates: Set<String>, types: Set<String>,
        guard: suspend (suspend () -> Boolean) -> Boolean,
        delete: (String) -> Unit, checkActive: () -> Unit
    ) = com.example.chatbar.domain.backup.LocalDataMaintenance.access {
        checkActive()
        if (candidates.isEmpty()) return@access
        val locks = types.sorted().map(::mutexFor)
        suspend fun <T> withLocks(index: Int, action: suspend () -> T): T =
            if (index == locks.size) action()
            else locks[index].withStorageAccess { withLocks(index + 1, action) }

        repeat(3) {
            checkActive()
            val revisions = withLocks(0) { types.associateWith(::entityWriteRevision) }
            val unreferenced = candidates.toMutableSet()
            var scanError: Exception? = null
            try {
                withContext(Dispatchers.IO) {
                    com.example.chatbar.domain.backup.BackupDataRegistry.retainReferencedMedia(
                        context.filesDir, unreferenced, types, checkActive
                    )
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                scanError = error
            }
            val settled = guard {
                withLocks(0) {
                    checkActive()
                    if (revisions.any { (type, revision) -> entityWriteRevision(type) != revision }) {
                        false
                    } else {
                        scanError?.let { throw it }
                        withContext(Dispatchers.IO) {
                            unreferenced.forEach { path ->
                                checkActive()
                                val held = com.example.chatbar.domain.chat.PlayerAvatarMediaRetention.deleteOrHold(
                                    File(context.filesDir, "images"), path
                                ) { delete(path) }
                                if (held != null) {
                                    // Transfer a skipped image to durable cleanup before its last live pin can end.
                                    try {
                                        withContext(kotlinx.coroutines.NonCancellable) { playerAvatarMedia.registerCandidates(listOf(path)) }
                                    } finally { held.close() }
                                }
                            }
                        }
                        true
                    }
                }
            }
            if (settled) return@access
        }
        throw IOException("附件引用正在变化，清理将在重试时继续")
    }


    data class FileSetSignature(
        val count: Int,
        val fingerprint: Long
    )

    companion object {
        private const val ENTITIES_DIR = "entities"
    }

    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val entityMutexes = ConcurrentHashMap<String, Mutex>()
    private val entityWriteRevisions = ConcurrentHashMap<String, Long>()
    private val _singletonReadFailures = MutableStateFlow<Map<String, SingletonReadException>>(emptyMap())
    val singletonReadFailures = _singletonReadFailures.asStateFlow()
    private val failedSingletonReaders = ConcurrentHashMap<String, suspend () -> Unit>()
    private val validatedSingletons = ConcurrentHashMap<String, Pair<KSerializer<*>, FileStamp>>()
    private val entityWriteSignals = ConcurrentHashMap<String, MutableStateFlow<EntityWriteSignal>>()
    private val inlinePayloads by lazy { NovelAiInlinePayloadStore(context.filesDir) }

    internal data class EntityWriteSignal(
        val revision: Long = 0,
        val recovery: Long = 0,
        val changedIds: Set<String>? = null
    )
    internal data class FileStamp(val size: Long, val modified: FileTime, val key: Any?)
    internal data class DirectoryFingerprint(val lastModified: String, val fileCount: Int, val namesHash: Long)
    internal data class EntityDirectorySnapshot(val fingerprint: DirectoryFingerprint, val ids: List<String>)

    internal fun observeEntityWriteRevision(entityType: String) = writeSignal(entityType).asStateFlow()

    private fun writeSignal(entityType: String) =
        entityWriteSignals.computeIfAbsent(entityType) { MutableStateFlow(EntityWriteSignal()) }

    sealed interface SingletonReadResult<out T> {
        data object Missing : SingletonReadResult<Nothing>
        data class Valid<T>(val value: T) : SingletonReadResult<T>
        data class Corrupt(val cause: Exception) : SingletonReadResult<Nothing>
        data class ReadError(val cause: IOException) : SingletonReadResult<Nothing>
    }

    class SingletonReadException(
        val entityType: String,
        val corrupt: Boolean,
        cause: Exception
    ) : IOException(
        if (corrupt) "本地数据无法解析：$entityType。原文件已保留，未重置为默认值。"
        else "本地数据读取失败：$entityType。原文件已保留，请检查存储后重试。",
        cause
    )

    // 每种实体类型的内存缓存 + Flow通知
    private val cacheFlows = ConcurrentHashMap<String, MutableStateFlow<Map<String, Any>>>()

    private fun mutexFor(entityType: String): Mutex =
        entityMutexes.computeIfAbsent(entityType) { Mutex() }

    private suspend inline fun <T> Mutex.withStorageAccess(block: () -> T): T =
        com.example.chatbar.domain.backup.LocalDataMaintenance.access { withLock { block() } }

    internal fun entityWriteRevision(entityType: String): Long = entityWriteRevisions[entityType] ?: 0L

    internal fun invalidateRecoveredEntities(entityTypes: Set<String>) {
        entityTypes.forEach { type ->
            cacheFlows[type]?.value = emptyMap()
            validatedSingletons.remove(type)
            entityWriteRevisions[type] = entityWriteRevision(type) + 1
            writeSignal(type).update { EntityWriteSignal(it.revision + 1, it.recovery + 1) }
        }
    }

    private suspend inline fun <T> mutateEntities(
        entityType: String,
        changedIds: () -> Set<String>? = { null },
        block: () -> T
    ): T =
        mutexFor(entityType).withStorageAccess {
            entityWriteRevisions[entityType] = entityWriteRevision(entityType) + 1
            try {
                block()
            } finally {
                // Publish after the write so observers cannot snapshot an unfinished replacement.
                entityWriteSignals[entityType]?.let { signal ->
                    val ids = changedIds()
                    signal.update { it.copy(revision = it.revision + 1, changedIds = ids) }
                }
            }
        }

    internal suspend fun entityDirectorySnapshot(entityType: String): EntityDirectorySnapshot =
        mutexFor(entityType).withStorageAccess {
            withContext(Dispatchers.IO) {
                val dir = entityDir(entityType)
                val names = dir.list { _, name -> name.endsWith(".json") }
                    ?: throw IOException("无法读取 $entityType 文件目录")
                val attrs = Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java)
                names.sort()
                val namesHash = names.fold(1L) { hash, name -> hash * 31 + name.hashCode() }
                EntityDirectorySnapshot(
                    DirectoryFingerprint("${attrs.lastModifiedTime()}:${attrs.fileKey()}", names.size, namesHash),
                    names.map { it.removeSuffix(".json") }
                )
            }
        }

    internal suspend fun entityFileStamps(entityType: String, ids: List<String>): Map<String, FileStamp> =
        withContext(Dispatchers.IO) {
            val dir = entityDir(entityType)
            // The caller brackets this scan with directory snapshots and write revisions.
            // Per-record decoding still takes the normal storage lock.
            buildMap {
                ids.forEach { id ->
                    ensureActive()
                    fileStamp(File(dir, "$id.json"))?.let { put(id, it) }
                }
            }
        }

    internal suspend fun entityFileStamp(entityType: String, id: String): FileStamp? =
        mutexFor(entityType).withStorageAccess {
            withContext(Dispatchers.IO) { fileStamp(entityFile(entityType, id)) }
        }

    internal suspend fun <T : Any> loadEntityWithStamp(
        entityType: String, id: String, serializer: KSerializer<T>
    ): Pair<T, FileStamp>? = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            try {
                val value = decodeStoredJson(file, serializer)
                fileStamp(file)?.let { value to it }
            } catch (_: NoSuchFileException) {
                null
            }
        }
    }

    private fun fileStamp(file: File): FileStamp? = try {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (attrs.isRegularFile) FileStamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey()) else null
    } catch (_: NoSuchFileException) {
        null
    }

    internal fun createWorldBookEditSourceOwner() =
        RetainedEntitySource.Owner(context.filesDir, context.noBackupFilesDir, "world_books")

    internal suspend fun <T : Any> loadEntityForEdit(
        entityType: String, id: String, serializer: KSerializer<T>,
        arrayWitnesses: Set<String> = emptySet(), captureUnownedFingerprint: Boolean = false,
        retainedSourceOwner: RetainedEntitySource.Owner? = null,
        identityOf: (T) -> String
    ): EntityEditRecord<T>? {
        retainedSourceOwner?.requireStorage(context.filesDir, entityType)
        var retained: RetainedEntitySource? = null
        var delivered = false
        try {
            val result = mutexFor(entityType).withStorageAccess {
                withContext(Dispatchers.IO) {
                    val caller = currentCoroutineContext()
                    val file = entityFile(entityType, id)
                    try {
                        val source = if (retainedSourceOwner == null) null else {
                            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                            val original = EntityEditSource(entityType, id,
                                PreservedEntityJson.rawHash(file) { caller.ensureActive() })
                            retained = retainedSourceOwner.capture(file, original) { caller.ensureActive() }
                            original.copy(retained = retained)
                        }
                        // Decode every witness from the same immutable bytes when
                        // retaining a source; an external replacement cannot mix versions.
                        val pin = source?.let { checkNotNull(it.retained).pin(it, context.filesDir) }
                        try {
                            val input = if (source == null) file else checkNotNull(pin).file(source, context.filesDir)
                            val value = decodeStoredJson(input, serializer)
                            if (identityOf(value) != id) throw IOException("编辑来源身份不一致")
                            val witnesses = arrayWitnesses.associateWith { field ->
                                PreservedEntityJson.unownedArrayItemFingerprints(input, field, serializer.descriptor, json) { caller.ensureActive() }
                            }
                            EntityEditRecord(value, source ?: EntityEditSource(entityType, id,
                                PreservedEntityJson.rawHash(input) { caller.ensureActive() }), witnesses,
                                if (captureUnownedFingerprint) PreservedEntityJson.unownedFingerprint(input, serializer.descriptor, json) { caller.ensureActive() } else null)
                        } finally { pin?.close() }
                    } catch (error: NoSuchFileException) {
                        if (retained != null) throw error
                        null
                    }
                }
            }
            delivered = true
            return result
        } finally {
            // Includes prompt cancellation when an IO result never reaches the caller.
            if (!delivered) retained?.release()
        }
    }

    internal suspend fun listEntityIdsUncached(entityType: String): List<String> =
        mutexFor(entityType).withStorageAccess {
            withContext(Dispatchers.IO) {
                val files = entityDir(entityType).listFiles { file -> file.extension == "json" }
                    ?: throw IOException("无法读取 $entityType 文件目录")
                files.map { it.nameWithoutExtension }
            }
        }

    /** Each record gets a short read lock, so a full-file scan does not exclude writers. */
    internal suspend fun <T : Any> scanEntityRecords(
        entityType: String,
        serializer: KSerializer<T>,
        skipMalformedRecords: Boolean = false,
        action: suspend (T) -> Unit
    ) {
        for (id in listEntityIdsUncached(entityType)) {
            val record = try {
                loadEntity(entityType, id, serializer, requireReadable = true)
            } catch (error: IOException) {
                if (skipMalformedRecords && error.cause is SerializationException) continue
                throw error
            }
            if (record != null) action(record)
        }
    }

    private fun entityDir(entityType: String): File {
        return File(context.filesDir, "$ENTITIES_DIR/$entityType").also {
            if (!it.exists()) it.mkdirs()
        }
    }

    private fun entityFile(entityType: String, id: String): File {
        return File(entityDir(entityType), "$id.json")
    }

    private fun singletonFile(entityType: String): File {
        return File(context.filesDir, "$ENTITIES_DIR/$entityType.json").also {
            it.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun <T : Any> writeJsonFile(
        file: File, entity: T, serializer: KSerializer<T>, representationFrom: T? = null,
        representationFile: File = file, checkActive: () -> Unit = {},
        remappedItemIds: Map<String, List<Pair<String, String>>> = emptyMap(),
        preserveAllUnowned: Boolean = false,
        itemOrigins: EntityItemOrigins? = null,
        onPublished: ((T) -> Unit)? = null,
        serializationPlan: T = entity,
        rawFieldFiles: Map<String, File> = emptyMap(),
        onPublishedRaw: ((T, String, String?, RetainedEntitySource?) -> Unit)? = null,
        validatePrepared: () -> Unit = {},
        captureUnownedFingerprint: Boolean = false,
        capturePreparedSource: ((File, String) -> RetainedEntitySource)? = null,
        serializedRewrite: ((OutputStream) -> Unit)? = null
    ) {
        require(serializedRewrite == null || (representationFrom == null && rawFieldFiles.isEmpty()))
        // Android's backup rules exclude the settings file and its interrupted writes.
        val stagingDir = if (file.name == "app_settings.json" && file.parentFile?.name == ENTITIES_DIR) {
            File(file.parentFile, ".app-settings-staging").also { it.mkdirs() }
        } else file.parentFile
        val tempFile = File(stagingDir, ".${file.name}.${UUID.randomUUID()}.tmp")
        var retained: RetainedEntitySource? = null
        var committed = false
        try {
            tempFile.outputStream().buffered().use { output ->
                if (serializedRewrite != null) serializedRewrite(output)
                else if (representationFrom == null) json.encodeToStream(serializer, serializationPlan, output)
                else PreservedEntityJson.rewriteWithRemappedItemIds(representationFile, output, representationFrom,
                    serializationPlan, serializer, json, remappedItemIds, materializeAbsentFields = true,
                    itemOrigins = itemOrigins, checkActive = checkActive)
            }
            for ((field, raw) in rawFieldFiles) {
                val replaced = File(stagingDir, ".${file.name}.${UUID.randomUUID()}.payload.tmp")
                try {
                    replaced.outputStream().buffered().use { output ->
                        PreservedEntityJson.replaceField(tempFile, field, serializer.descriptor,
                            raw, output, json, checkActive)
                    }
                    Files.move(replaced.toPath(), tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally { replaced.delete() }
            }
            if (serializedRewrite != null) {
                check(decodeStoredJson(tempFile, serializer) == entity) {
                    "Migration changed fields outside the admitted plan; original retained"
                }
            }
            if (representationFrom != null || rawFieldFiles.isNotEmpty() || capturePreparedSource != null) {
                val staged = tempFile.inputStream().buffered().use { json.decodeFromStream(serializer, it) }
                if (staged != entity) throw IOException("扩展字段保全后的已建模数据不一致，原记录未修改")
                if (preserveAllUnowned &&
                    PreservedEntityJson.unownedFingerprint(representationFile, serializer.descriptor, json, checkActive) !=
                    PreservedEntityJson.unownedFingerprint(tempFile, serializer.descriptor, json, checkActive)) {
                    throw IOException("迁移暂存结果未完整保留原扩展字段，原记录未修改")
                }
            }
            validatePrepared()
            val publishedUnowned = if (onPublishedRaw != null && captureUnownedFingerprint)
                PreservedEntityJson.unownedFingerprint(tempFile, serializer.descriptor, json, checkActive) else null
            val publishedRawHash = if (onPublishedRaw == null && capturePreparedSource == null) null
                else PreservedEntityJson.rawHash(tempFile, checkActive)
            retained = capturePreparedSource?.invoke(tempFile, checkNotNull(publishedRawHash))
            checkActive()
            SaveSlotRestoreJournal.captureEntityChange(file)
            try {
                Files.move(
                    tempFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            committed = true
            // The filesystem is committed. Publish the repository projection
            // synchronously, before any storage observer can cancel this caller.
            onPublishedRaw?.invoke(entity, checkNotNull(publishedRawHash), publishedUnowned, retained)
            onPublished?.invoke(entity)
        } finally {
            if (!committed) retained?.release()
            tempFile.delete()
        }
    }

    /** Startup owns only selected name tokens. Once admitted, finish the atomic
     * publication even if its caller is cancelled; signal after the projection. */
    internal suspend fun <T : Any> rewriteEntityIfUnchanged(
        entityType: String, id: String, expected: T, planned: T, serializer: KSerializer<T>,
        checkAdmission: () -> Unit, onObserved: ((T) -> Unit)? = null,
        onRemoved: (() -> Unit)? = null, rewrite: (Reader, Writer) -> Unit
    ): Boolean = mutateEntities(entityType, changedIds = { setOf(id) }) {
        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            checkAdmission()
            val directory = entityDir(entityType).canonicalFile
            val file = entityFile(entityType, id)
            require(id.isNotBlank() && file.name == "$id.json" && file.canonicalFile.parentFile == directory) {
                "非法实体存储 ID：$id"
            }
            if (Files.notExists(file.toPath())) {
                val flow = getCacheFlow<T>(entityType)
                onRemoved?.invoke()
                flow.value = flow.value - id
                return@withContext false
            }
            val current = decodeStoredJson(file, serializer)
            if (current != expected) {
                val flow = getCacheFlow<T>(entityType)
                onObserved?.invoke(current)
                flow.value = flow.value + (id to current)
                return@withContext false
            }
            checkAdmission()
            writeJsonFile(file, planned, serializer, onPublished = onObserved, serializedRewrite = { output ->
                openSerializedInput(file).use { input ->
                    val decoder = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    java.io.InputStreamReader(input, decoder).buffered().use { reader ->
                        java.io.OutputStreamWriter(output, Charsets.UTF_8).buffered().also { writer ->
                            rewrite(reader, writer)
                            writer.flush()
                        }
                    }
                }
            })
            val flow = getCacheFlow<T>(entityType)
            flow.value = flow.value + (id to planned)
            true
        }
    }

    private fun deleteFile(file: File, requireSuccess: Boolean = false): Boolean {
        SaveSlotRestoreJournal.captureEntityChange(file)
        return if (requireSuccess || SaveSlotRestoreJournal.recording) Files.deleteIfExists(file.toPath()) else file.delete()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> getCacheFlow(entityType: String): MutableStateFlow<Map<String, T>> {
        return cacheFlows.computeIfAbsent(entityType) {
            MutableStateFlow(emptyMap())
        } as MutableStateFlow<Map<String, T>>
    }

    private fun <T : Any> freezeForPublication(entity: T, serializer: KSerializer<T>): T = try {
        json.decodeFromJsonElement(serializer, json.encodeToJsonElement(serializer, entity)).also {
            if (it != entity) throw IOException("无法冻结待发布内容，未修改文件")
        }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        throw IOException("无法冻结待发布内容，未修改文件", error)
    }

    /**
     * 保存实体到JSON文件
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> saveEntity(
        entityType: String,
        id: String,
        entity: T,
        serializer: KSerializer<T>
    ) = saveEntityWithPublication(entityType, id, entity, serializer)

    internal suspend fun <T : Any> saveEntityWithPublication(
        entityType: String, id: String, entity: T, serializer: KSerializer<T>,
        onPublished: ((T) -> Unit)? = null
    ) {
        val planned = if (onPublished == null) entity else freezeForPublication(entity, serializer)
        mutateEntities(entityType) {
            withContext(Dispatchers.IO) {
                val caller = currentCoroutineContext()
                caller.ensureActive()
                val file = entityFile(entityType, id)
                writeJsonFile(file, planned, serializer,
                    checkActive = { caller.ensureActive() }, onPublished = onPublished)
                val flow = getCacheFlow<T>(entityType)
                flow.value = flow.value + (id to planned)
            }
        }
    }

    /** Hold the participating type locks in the same stable order used by
     * maintenance. Scope methods never reenter repository/storage locks. */
    internal suspend fun <T> withEntityRepresentations(
        types: Set<String>, action: suspend LockedEntityRepresentations.() -> T
    ): T = com.example.chatbar.domain.backup.LocalDataMaintenance.access {
        val ordered = types.sorted()
        suspend fun locked(index: Int): T = if (index < ordered.size) {
            mutexFor(ordered[index]).withLock { locked(index + 1) }
        } else withContext(Dispatchers.IO) {
            val caller = currentCoroutineContext()
            val scope = LockedEntityRepresentations(types) { caller.ensureActive() }
            try { scope.action() } finally { scope.finish() }
        }
        locked(0)
    }

    @OptIn(ExperimentalSerializationApi::class)
    internal inner class LockedEntityRepresentations internal constructor(
        private val allowed: Set<String>, private val checkActive: () -> Unit
    ) {
        private var open = true
        private val changed = linkedMapOf<String, MutableSet<String>>()
        private val temporary = mutableListOf<File>()
        private val capturedOrigins = mutableMapOf<File, Pair<EntityEditSource, String>>()
        private val retainedPins = mutableMapOf<RetainedEntitySource, RetainedEntitySource.Pin>()
        // A rendered file is usable only in this locked operation, for its
        // declared source/version and serializer, with unchanged output bytes.
        private val renderedOrigins = mutableMapOf<File, Triple<EntityEditSource, String, String>>()

        private fun checked(type: String) {
            check(open && type in allowed)
            checkActive()
        }

        fun file(type: String, id: String): File {
            checked(type)
            return entityFile(type, id)
        }

        fun <T : Any> read(type: String, id: String, serializer: KSerializer<T>): T? {
            val file = file(type, id)
            return try { decodeStoredJson(file, serializer) }
            catch (_: NoSuchFileException) { null }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                throw IOException("无法读取原记录，迁移未覆盖原件", error)
            }
        }

        fun <T : Any> captureField(
            type: String, id: String, field: String, serializer: KSerializer<T>
        ): File {
            val original = file(type, id)
            val dir = File(context.filesDir, ".entity-representation-staging")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建迁移暂存目录")
            val copy = File.createTempFile("inline-", ".tmp", dir)
            temporary += copy
            copy.outputStream().buffered().use {
                PreservedEntityJson.copyField(original, field, serializer.descriptor, it, json, checkActive)
            }
            return copy
        }

        fun <T : Any> fingerprint(file: File, serializer: KSerializer<T>): String {
            check(open); checkActive()
            return PreservedEntityJson.unownedFingerprint(file, serializer.descriptor, json, checkActive)
        }

        fun <T : Any> publish(
            type: String, id: String, planned: T, serializer: KSerializer<T>,
            source: File, current: T,
            remappedItemIds: Map<String, List<Pair<String, String>>> = emptyMap(),
            requireMissing: Boolean = false, preserveAllUnowned: Boolean = false,
            onPublished: ((T) -> Unit)? = null,
            onPublishedEdit: ((EntityEditRecord<T>) -> Unit)? = null,
            retainedSourceOwner: RetainedEntitySource.Owner? = null,
            checkCommitAllowed: () -> Unit = {}
        ) {
            // Validate before write revision, staged output, projection or publication.
            retainedSourceOwner?.requireStorage(context.filesDir, type)
            val captured = if (onPublished == null && onPublishedEdit == null) planned else freezeForPublication(planned, serializer)
            checkCommitAllowed()
            val destination = file(type, id)
            if (requireMissing) {
                try {
                    Files.readAttributes(destination.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    throw IOException("目标已存在，未覆盖原记录")
                } catch (_: NoSuchFileException) { }
            }
            // Callers read the source under these same locks. Do not decode it
            // again to compare DTOs: absent time defaults can legitimately be
            // evaluated at a different instant. Staged output is fully decoded
            // and checked against planned before any publication instead.
            changed.getOrPut(type) {
                entityWriteRevisions[type] = entityWriteRevision(type) + 1
                linkedSetOf()
            } += id
            writeJsonFile(destination, captured, serializer, representationFrom = current,
                representationFile = source, checkActive = { checkActive(); checkCommitAllowed() },
                remappedItemIds = remappedItemIds, preserveAllUnowned = preserveAllUnowned, onPublished = onPublished,
                captureUnownedFingerprint = onPublishedEdit != null,
                capturePreparedSource = retainedSourceOwner?.let { owner -> { staged, hash ->
                    owner.capture(staged, EntityEditSource(type, id, hash)) { checkActive(); checkCommitAllowed() }
                } },
                onPublishedRaw = onPublishedEdit?.let { callback -> { value, raw, fingerprint, retained ->
                    callback(EntityEditRecord(value, EntityEditSource(type, id, raw, retained = retained), unownedFingerprint = fingerprint))
                } })
            val flow = getCacheFlow<T>(type)
            flow.value = flow.value + (id to captured)
        }

        fun sourceFile(source: EntityEditSource): File {
            checked(source.entityType)
            val original = source.retained?.let { retained ->
                retainedPins.getOrPut(retained) { retained.pin(source, context.filesDir) }.file(source, context.filesDir)
            } ?: entityFile(source.entityType, source.id)
            if (PreservedEntityJson.rawHash(original, checkActive) != source.rawSha256) {
                throw IOException("编辑来源已变化，原件未修改")
            }
            return original
        }

        fun <T : Any> captureEditField(source: EntityEditSource, containerSerializer: KSerializer<T>): File {
            sourceFile(source)
            val field = requireNotNull(source.payloadField)
            require(containerSerializer.descriptor.getElementIndex(field) >= 0) {
                "编辑原文必须来自已声明的字段"
            }
            val captured = captureField(source.entityType, source.id, field, containerSerializer)
            sourceFile(source)
            capturedOrigins[captured] = source to PreservedEntityJson.rawHash(captured, checkActive)
            return captured
        }

        fun <T : Any> renderEditedRepresentation(
            source: File, current: T, planned: T, serializer: KSerializer<T>,
            origins: EntityItemOrigins
        ): File {
            val proof = origins.snapshot()
            val before = freezeForPublication(current, serializer)
            val after = freezeForPublication(planned, serializer)
            check(open); checkActive()
            val root = sourceFile(proof.source)
            if (proof.source.payloadField == null) {
                require(source.canonicalFile == root.canonicalFile) { "原文文件与来源不一致" }
            } else {
                val captured = requireNotNull(capturedOrigins[source]) { "嵌入原文没有验证来源" }
                require(captured.first == proof.source && captured.second ==
                    PreservedEntityJson.rawHash(source, checkActive)) { "嵌入原文不属于此已验证来源" }
            }
            val directory = File(context.filesDir, ".entity-representation-staging")
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建原文暂存目录")
            val output = File.createTempFile("edited-", ".tmp", directory)
            temporary += output
            val effective = proof.copy(source = proof.source.copy(
                rawSha256 = PreservedEntityJson.rawHash(source, checkActive), payloadField = null))
            output.outputStream().buffered().use {
                PreservedEntityJson.rewriteWithRemappedItemIds(source, it, before, after,
                    serializer, json, emptyMap(), materializeAbsentFields = true,
                    itemOrigins = effective, checkActive = checkActive)
            }
            val decoded = output.inputStream().buffered().use { json.decodeFromStream(serializer, it) }
            if (decoded != after) throw IOException("暂存原文与编辑计划不一致，原件未修改")
            renderedOrigins[output] = Triple(proof.source,
                PreservedEntityJson.rawHash(output, checkActive), serializer.descriptor.serialName)
            return output
        }

        fun <T : Any> publishWithRawFields(
            type: String, id: String, planned: T, serializer: KSerializer<T>,
            sourceFile: File?, current: T?, serializationPlan: T,
            fields: Map<String, File>, onPublished: ((T) -> Unit)? = null,
            fieldSources: Map<String, EntityEditSource> = emptyMap(),
            containerSource: EntityEditSource? = null,
            checkCommitAllowed: () -> Unit = {},
            requireMissing: Boolean = false
        ): EntityEditRecord<T> {
            val rawFields = fields.toMap()
            val declaredSources = fieldSources.toMap()
            val captured = freezeForPublication(planned, serializer)
            val plan = freezeForPublication(serializationPlan, serializer)
            val previous = current?.let { freezeForPublication(it, serializer) }
            val destination = file(type, id)
            require(rawFields.isNotEmpty() && rawFields.keys == declaredSources.keys) {
                "每个原文字段都必须声明其实际编辑来源"
            }
            // Existing wrappers are same-identity edits with an exact version.
            // A new wrapper must still be absent; copying a source payload is
            // explicit in declaredSources rather than inferred from DTO equality.
            require((sourceFile == null) == (current == null))
            fun validateSources() {
                checkCommitAllowed()
                if (sourceFile == null || requireMissing) {
                    if (sourceFile == null) require(containerSource == null)
                    try {
                        Files.readAttributes(destination.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        throw IOException("目标已存在，未覆盖原记录")
                    } catch (_: NoSuchFileException) { }
                }
                if (sourceFile != null) {
                    val proof = requireNotNull(containerSource) { "原草稿缺少版本凭据" }
                    require(proof.entityType == type && (proof.id == id || requireMissing) && proof.payloadField == null)
                    val verified = this.sourceFile(proof)
                    require(sourceFile.canonicalFile == verified.canonicalFile)
                }
                for ((field, raw) in rawFields) {
                    val index = serializer.descriptor.getElementIndex(field)
                    require(index >= 0) { "目标原文字段未声明" }
                    val proof = requireNotNull(renderedOrigins[raw]) { "原文字段没有已验证的渲染凭据" }
                    require(proof.first == declaredSources.getValue(field)) { "原文渲染与声明来源不一致" }
                    this.sourceFile(proof.first)
                    require(proof.second == PreservedEntityJson.rawHash(raw, checkActive)) { "渲染原文已变化" }
                    require(serializer.descriptor.getElementDescriptor(index).serialName.removeSuffix("?") == proof.third) {
                        "原文渲染与目标声明类型不一致"
                    }
                }
            }
            validateSources()
            changed.getOrPut(type) {
                entityWriteRevisions[type] = entityWriteRevision(type) + 1
                linkedSetOf()
            } += id
            var receipt: EntityEditRecord<T>? = null
            writeJsonFile(destination, captured, serializer, representationFrom = previous,
                representationFile = sourceFile ?: destination, checkActive = { checkActive(); checkCommitAllowed() },
                onPublished = onPublished, serializationPlan = plan,
                onPublishedRaw = { value, raw, _, _ -> receipt = EntityEditRecord(value, EntityEditSource(type, id, raw)) },
                rawFieldFiles = rawFields, validatePrepared = ::validateSources)
            val flow = getCacheFlow<T>(type)
            flow.value = flow.value + (id to captured)
            return checkNotNull(receipt)
        }

        /** A first draft has no prior representation to inherit. Never overwrite. */
        fun <T : Any> publishNew(
            type: String, id: String, planned: T, serializer: KSerializer<T>,
            onPublished: ((T) -> Unit)? = null, checkCommitAllowed: () -> Unit = {}
        ): EntityEditRecord<T> {
            val captured = freezeForPublication(planned, serializer)
            val destination = file(type, id)
            try {
                Files.readAttributes(destination.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                throw IOException("目标已存在，未覆盖原记录")
            } catch (_: NoSuchFileException) { }
            checkCommitAllowed()
            changed.getOrPut(type) { entityWriteRevisions[type] = entityWriteRevision(type) + 1; linkedSetOf() } += id
            var receipt: EntityEditRecord<T>? = null
            writeJsonFile(destination, captured, serializer, checkActive = { checkActive(); checkCommitAllowed() },
                onPublished = onPublished,
                onPublishedRaw = { value, raw, _, _ -> receipt = EntityEditRecord(value, EntityEditSource(type, id, raw)) })
            val flow = getCacheFlow<T>(type)
            flow.value = flow.value + (id to captured)
            return checkNotNull(receipt)
        }

        /** The caller has checked its exact source and snapshot under these locks. */
        fun <T : Any> deletePublished(type: String, id: String, onRemoved: (String) -> Unit): Boolean {
            val target = file(type, id)
            try { Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
            catch (_: NoSuchFileException) { return false }
            checkActive()
            SaveSlotRestoreJournal.captureEntityChange(target)
            Files.delete(target.toPath())
            changed.getOrPut(type) { entityWriteRevisions[type] = entityWriteRevision(type) + 1; linkedSetOf() } += id
            onRemoved(id)
            val flow = getCacheFlow<T>(type)
            flow.value = flow.value - id
            return true
        }

        internal fun finish() {
            open = false
            try {
                temporary.forEach { it.delete() }
                changed.forEach { (type, ids) ->
                    entityWriteSignals[type]?.update { it.copy(revision = it.revision + 1, changedIds = ids.toSet()) }
                }
            } finally {
                retainedPins.values.forEach { it.close() }
                retainedPins.clear()
            }
        }
    }


    /** Ordinary edit of this identity. Explicit replacement keeps saveEntity semantics. */
    @OptIn(ExperimentalSerializationApi::class)
    internal suspend fun <T : Any> saveEntityPreservingRepresentation(
        entityType: String, id: String, entity: T, serializer: KSerializer<T>,
        itemOrigins: EntityItemOrigins? = null,
        onPublished: ((T) -> Unit)? = null,
        checkCommitAllowed: () -> Unit = {},
        captureUnownedFingerprint: Boolean = false,
        retainedSourceOwner: RetainedEntitySource.Owner? = null,
        identityOf: (T) -> String
    ): EntityEditRecord<T> {
      retainedSourceOwner?.requireStorage(context.filesDir, entityType)
      // Freeze caller-owned lists before waiting for the storage lock.
      val origins = itemOrigins?.snapshot()
      val planned = if (origins == null && onPublished == null) entity else try {
          json.decodeFromJsonElement(serializer, json.encodeToJsonElement(serializer, entity)).also {
              if (it != entity) throw IOException("编辑计划无法完整冻结，未修改文件")
          }
      } catch (error: Exception) {
          if (error is CancellationException) throw error
          throw IOException("无法冻结编辑计划及其来源，未修改文件", error)
      }
      return mutateEntities(entityType, changedIds = { setOf(id) }) {
        withContext(Dispatchers.IO) {
            val caller = currentCoroutineContext()
            caller.ensureActive()
            checkCommitAllowed()
            require(identityOf(planned) == id)
            val file = entityFile(entityType, id)
            val current = try {
                decodeStoredJson(file, serializer)
            } catch (_: NoSuchFileException) {
                null
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                throw IOException("无法读取待编辑的原记录，未修改文件；明确覆盖请使用替换入口", error)
            }
            if (current != null && identityOf(current) != id) {
                throw IOException("原记录身份与待编辑对象不一致，未修改文件")
            }
            if (origins != null && (current == null || origins.source.payloadField != null || origins.source.entityType != entityType ||
                    origins.source.id != id)) {
                throw IOException("编辑来源不存在或不属于当前记录，未修改文件")
            }
            var receipt: EntityEditRecord<T>? = null
            try {
                writeJsonFile(file, planned, serializer, representationFrom = current,
                    itemOrigins = origins, onPublished = onPublished,
                    captureUnownedFingerprint = captureUnownedFingerprint,
                    capturePreparedSource = retainedSourceOwner?.let { owner -> { staged, hash ->
                        owner.capture(staged, EntityEditSource(entityType, id, hash)) { caller.ensureActive(); checkCommitAllowed() }
                    } },
                    onPublishedRaw = { value, raw, fingerprint, retained ->
                        receipt = EntityEditRecord(value, EntityEditSource(entityType, id, raw, retained = retained), unownedFingerprint = fingerprint)
                    }, checkActive = { caller.ensureActive(); checkCommitAllowed() })
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (error is IOException) throw error
                throw IOException("无法安全保留原记录扩展字段，未修改文件", error)
            }
            val flow = getCacheFlow<T>(entityType)
            flow.value = flow.value + (id to planned)
            checkNotNull(receipt)
        }
      }
    }

    /**
     * 加载单个实体
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> loadEntity(
        entityType: String,
        id: String,
        serializer: KSerializer<T>,
        requireReadable: Boolean = false
    ): T? = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            if (!requireReadable && !file.exists()) return@withContext null
            try {
                decodeStoredJson(file, serializer)
            } catch (_: NoSuchFileException) {
                null
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (requireReadable) throw IOException("无法读取本地记录", error)
                null
            }
        }
    }

    /**
     * 加载所有同类实体
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> loadAll(
        entityType: String,
        serializer: KSerializer<T>,
        requireComplete: Boolean = false
    ): List<T> = loadAllById(entityType, serializer, requireComplete).values.toList()

    @OptIn(ExperimentalSerializationApi::class)
    internal suspend fun <T : Any> loadAllById(
        entityType: String,
        serializer: KSerializer<T>,
        requireComplete: Boolean = false
    ): Map<String, T> = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val dir = entityDir(entityType)
            val entities = mutableMapOf<String, T>()
            val files = dir.listFiles { f -> f.extension == "json" }
            if (requireComplete && files == null) throw IOException("无法读取全部本地记录")
            files?.forEach { file ->
                try {
                    val entity = decodeStoredJson(file, serializer)
                    entities[file.nameWithoutExtension] = entity
                } catch (error: Exception) {
                    if (requireComplete) throw IOException("无法读取全部本地记录", error)
                }
            }

            // 初始化缓存
            val flow = getCacheFlow<T>(entityType)
            flow.value = entities

            entities
        }
    }

    /** 逐文件映射，不把完整实体放入通用缓存。适合大型实体列表摘要。 */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any, R> loadAllMapped(
        entityType: String,
        serializer: KSerializer<T>,
        transform: (T) -> R
    ): List<R> = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .mapNotNull { file ->
                    runCatching {
                        openSerializedInput(file).use { input ->
                            transform(json.decodeFromStream(serializer, input))
                        }
                    }.getOrNull()
                }
        }
    }

    /** 流式读取原始 JSON 文件；调用方可只提取摘要，避免反序列化大型内联资源。 */
    suspend fun <R> mapRawFilesUncached(
        entityType: String,
        requireComplete: Boolean = false,
        transform: (storageId: String, input: InputStream) -> R?
    ): List<R> = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val files = entityDir(entityType).listFiles { file -> file.extension == "json" }
            if (requireComplete && files == null) throw IOException("无法读取全部本地记录")
            files.orEmpty().mapNotNull { file ->
                try {
                    val result = openSerializedInput(file).use { input -> transform(file.nameWithoutExtension, input) }
                    if (requireComplete && result == null) throw IOException("本地记录内容不完整")
                    result
                } catch (error: Exception) {
                    if (requireComplete || error is kotlinx.coroutines.CancellationException) throw error
                    null
                }
            }
        }
    }

    /** 原样复制一个实体文件；用于旧版大型传输格式，避免先反序列化内联资源。 */
    suspend fun copyEntityRawUncached(
        entityType: String,
        id: String,
        output: OutputStream
    ) = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            require(file.isFile) { "实体文件不存在：$entityType/$id" }
            file.inputStream().buffered().use { input -> input.copyTo(output, 64 * 1024) }
            output.flush()
        }
    }

    /** 逐文件筛选，不把完整实体集合放入通用缓存。适合大型实体查询。 */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> queryUncached(
        entityType: String,
        serializer: KSerializer<T>,
        predicate: (T) -> Boolean
    ): List<T> = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val matches = mutableListOf<T>()
            entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .forEach { file ->
                    val entity = try {
                        openSerializedInput(file).use { input ->
                            json.decodeFromStream(serializer, input)
                        }
                    } catch (_: Exception) {
                        return@forEach
                    }
                    if (predicate(entity)) matches.add(entity)
                }
            matches
        }
    }

    /** 逐文件处理大型实体，不构造结果列表。action 不得回调同 entityType 的存储方法。 */
    suspend fun <T : Any> forEachUncached(
        entityType: String,
        serializer: KSerializer<T>,
        predicate: (T) -> Boolean = { true },
        requireCompleteRead: Boolean = false,
        skipMalformedRecords: Boolean = false,
        action: suspend (T) -> Unit
    ) = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val files = entityDir(entityType).listFiles { file -> file.extension == "json" }
            check(!requireCompleteRead || files != null) { "无法读取 $entityType 文件目录" }
            for (file in files.orEmpty()) {
                val entity = try {
                    openSerializedInput(file).use { input ->
                        @OptIn(ExperimentalSerializationApi::class)
                        json.decodeFromStream(serializer, input)
                    }
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    if (requireCompleteRead && !(skipMalformedRecords && error is SerializationException)) throw error
                    continue
                }
                if (predicate(entity)) action(entity)
            }
        }
    }

    /** 先按存储 ID 前缀筛文件，再逐个反序列化；不建立通用缓存。 */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any, R> mapByIdPrefixUncached(
        entityType: String,
        prefix: String,
        serializer: KSerializer<T>,
        transform: (T) -> R
    ): List<R> = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            entityDir(entityType)
                .listFiles { file ->
                    file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
                }
                .orEmpty()
                .mapNotNull { file ->
                    runCatching {
                        openSerializedInput(file).use { input ->
                            transform(json.decodeFromStream(serializer, input))
                        }
                    }.getOrNull()
                }
        }
    }

    /** 按明确存储 ID 读取一批实体；结果顺序与 ids 一致。 */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> loadByIdsUncached(
        entityType: String,
        ids: List<String>,
        serializer: KSerializer<T>
    ): List<T> = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            ids.mapNotNull { id ->
                val file = entityFile(entityType, id)
                if (!file.isFile) return@mapNotNull null
                runCatching {
                    decodeStoredJson(file, serializer)
                }.getOrNull()
            }
        }
    }

    /** 文件集合轻量签名。只读文件元数据，不反序列化正文。 */
    suspend fun fileSetSignatureByIdPrefix(
        entityType: String,
        prefix: String
    ): FileSetSignature = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            val files = entityDir(entityType)
                .listFiles { file ->
                    file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
                }
                .orEmpty()
                .sortedBy { it.name }
            var fingerprint = 1_125_899_906_842_597L
            files.forEach { file ->
                fingerprint = fingerprint * 31L + file.name.hashCode().toLong()
                fingerprint = fingerprint * 31L + file.length()
                fingerprint = fingerprint * 31L + file.lastModified()
            }
            FileSetSignature(files.size, fingerprint)
        }
    }

    /** 保存大型实体，但不长期保留其完整对象。 */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> saveEntityUncached(
        entityType: String,
        id: String,
        entity: T,
        serializer: KSerializer<T>
    ) = mutateEntities(entityType, changedIds = { setOf(id) }) {
        withContext(Dispatchers.IO) {
            writeJsonFile(entityFile(entityType, id), entity, serializer)
        }
    }

    /** 批量保存大型实体，但不把完整对象放入通用缓存。 */
    suspend fun <T : Any> saveAllUncached(
        entityType: String,
        entities: Map<String, T>,
        serializer: KSerializer<T>
    ) = mutateEntities(entityType, changedIds = { entities.keys.toSet() }) {
        withContext(Dispatchers.IO) {
            entities.forEach { (id, entity) ->
                writeJsonFile(entityFile(entityType, id), entity, serializer)
            }
        }
    }

    /** 暂存并切换一批实体，失败时恢复旧文件；成功后只发布一次缓存变更。null 表示删除。 */
    suspend fun <T : Any> applyEntityChanges(
        entityType: String,
        changes: Map<String, T?>,
        serializer: KSerializer<T>,
        cache: Boolean = true
    ) = mutateEntities(entityType, changedIds = { changes.keys.toSet() }) {
        if (changes.isEmpty()) return@mutateEntities
        val mutations = changes.toMap()
        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            val directory = entityDir(entityType).canonicalFile
            mutations.keys.forEach { id ->
                require(id.isNotBlank() && File(directory, "$id.json").canonicalFile.parentFile == directory) {
                    "非法实体存储 ID：$id"
                }
            }
            replaceMatchingFilesStreamingLocked(
                entityType = entityType,
                serializer = serializer,
                currentMatches = { file -> file.nameWithoutExtension in mutations },
                producer = { emit ->
                    mutations.forEach { (id, entity) -> if (entity != null) emit(id, entity) }
                }
            )
            if (cache) {
                val flow = getCacheFlow<T>(entityType)
                val next = flow.value.toMutableMap()
                mutations.forEach { (id, entity) ->
                    if (entity == null) next.remove(id) else next[id] = entity
                }
                flow.value = next
            }
        }
    }

    /** Transform selected large records one at a time, then atomically switch their files. */
    internal suspend fun <T : Any> transformEntitiesStreamingUncached(
        entityType: String,
        ids: Set<String>,
        serializer: KSerializer<T>,
        transform: (id: String, current: T?) -> T?
    ) = mutateEntities(entityType, changedIds = { ids.toSet() }) {
        val directory = entityDir(entityType).canonicalFile
        replaceMatchingFilesStreamingLocked(
            entityType, serializer, currentMatches = { it.nameWithoutExtension in ids },
            producer = { emit ->
                for (id in ids) {
                    val file = File(directory, "$id.json").canonicalFile
                    require(id.isNotBlank() && file.parentFile == directory) { "非法实体存储 ID：$id" }
                    val current = try {
                        decodeStoredJson(file, serializer)
                    } catch (_: NoSuchFileException) {
                        null
                    }
                    transform(id, current)?.let { emit(id, it) }
                }
            }
        )
    }

    /**
     * 先把替代实体逐条写入暂存目录，再一次切换指定前缀的文件。
     * 生产或切换失败时保留原文件，不在内存中构造完整实体 Map。
     */
    suspend fun <T : Any> replaceByIdPrefixStreamingUncached(
        entityType: String,
        prefix: String,
        serializer: KSerializer<T>,
        producer: suspend (emit: suspend (storageId: String, entity: T) -> Unit) -> Unit
    ): Int = mutateEntities(entityType) {
        replaceMatchingFilesStreamingLocked(
            entityType = entityType,
            serializer = serializer,
            currentMatches = { file -> file.nameWithoutExtension.startsWith(prefix) },
            producer = producer
        )
    }

    /** 与前缀替换相同，但旧文件按实体内容筛选；适合 ID 不带会话前缀的数据。 */
    suspend fun <T : Any> replaceWhereStreamingUncached(
        entityType: String,
        serializer: KSerializer<T>,
        predicate: (T) -> Boolean,
        producer: suspend (emit: suspend (storageId: String, entity: T) -> Unit) -> Unit
    ): Int = mutateEntities(entityType) {
        replaceMatchingFilesStreamingLocked(
            entityType = entityType,
            serializer = serializer,
            currentMatches = { file ->
                try {
                    file.inputStream().buffered().use { input ->
                        @OptIn(ExperimentalSerializationApi::class)
                        predicate(json.decodeFromStream(serializer, input))
                    }
                } catch (error: Exception) {
                    if (SaveSlotRestoreJournal.recording || error is kotlinx.coroutines.CancellationException) throw error
                    false
                }
            },
            producer = producer
        )
    }

    private suspend fun <T : Any> replaceMatchingFilesStreamingLocked(
        entityType: String,
        serializer: KSerializer<T>,
        currentMatches: (File) -> Boolean,
        producer: suspend (emit: suspend (storageId: String, entity: T) -> Unit) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val directory = entityDir(entityType).canonicalFile
        val transactionId = UUID.randomUUID().toString()
        val staging = File(directory, ".replace-$transactionId").canonicalFile
        val backup = File(directory, ".backup-$transactionId").canonicalFile
        require(staging.parentFile == directory && backup.parentFile == directory)
        SaveSlotRestoreJournal.recordEntityStaging(staging)
        SaveSlotRestoreJournal.recordEntityStaging(backup)
        check(staging.mkdirs()) { "无法创建实体暂存目录" }
        val emittedIds = mutableSetOf<String>()
        var count = 0
        var preserveBackup = false
        try {
            producer { storageId, entity ->
                require(storageId.isNotBlank()) { "实体存储 ID 不能为空" }
                check(emittedIds.add(storageId)) { "实体存储 ID 重复：$storageId" }
                val target = File(staging, "$storageId.json").canonicalFile
                require(target.parentFile == staging) { "非法实体存储 ID：$storageId" }
                writeJsonFile(target, entity, serializer)
                count++
            }

            val existing = directory.listFiles { file -> file.isFile && file.extension == "json" && currentMatches(file) }
            if (SaveSlotRestoreJournal.recording && existing == null) throw IOException("无法读取 $entityType 文件目录")
            val currentFiles = existing.orEmpty()
            check(backup.mkdirs()) { "无法创建实体备份目录" }
            val stagedFiles = requireNotNull(staging.listFiles { file -> file.isFile && file.extension == "json" })
            if (SaveSlotRestoreJournal.recording) {
                val replacedNames = currentFiles.mapTo(hashSetOf(), File::getName)
                check(stagedFiles.none { file ->
                    file.name !in replacedNames && !Files.notExists(File(directory, file.name).toPath(), LinkOption.NOFOLLOW_LINKS)
                }) { "读档实体 ID 与其他记录冲突" }
            }
            currentFiles.forEach(SaveSlotRestoreJournal::captureEntityChange)
            stagedFiles.forEach { SaveSlotRestoreJournal.captureEntityChange(File(directory, it.name)) }
            val installed = mutableListOf<File>()
            try {
                currentFiles.forEach { file ->
                    Files.move(file.toPath(), File(backup, file.name).toPath())
                }
                stagedFiles.forEach { file ->
                    val target = File(directory, file.name)
                    Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    installed += target
                }
            } catch (error: Throwable) {
                installed.forEach(File::delete)
                try {
                    backup.listFiles().orEmpty().forEach { file ->
                        Files.move(file.toPath(), File(directory, file.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                } catch (restoreError: Throwable) {
                    preserveBackup = true
                    error.addSuppressed(restoreError)
                }
                throw error
            }
            backup.deleteRecursively()
            count
        } finally {
            staging.deleteRecursively()
            if (!preserveBackup) backup.deleteRecursively()
        }
    }

    /** Only return true when the path is known to be absent. */
    suspend fun isEntityFileMissing(entityType: String, id: String): Boolean =
        mutexFor(entityType).withStorageAccess {
            withContext(Dispatchers.IO) {
                Files.notExists(entityFile(entityType, id).toPath(), LinkOption.NOFOLLOW_LINKS)
            }
        }

    /** 删除未进入通用缓存的大型实体。 */
    suspend fun deleteEntityUncached(entityType: String, id: String, requireSuccessfulDelete: Boolean = false) =
        mutateEntities(entityType, changedIds = { setOf(id) }) {
            withContext(Dispatchers.IO) {
                deleteFile(entityFile(entityType, id), requireSuccessfulDelete)
            }
        }

    @OptIn(ExperimentalSerializationApi::class)
    internal suspend fun <T : Any> deleteUncachedIfUnchanged(
        entityType: String, id: String, expected: T, serializer: KSerializer<T>
    ) = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            val current = try {
                openSerializedInput(file).use { json.decodeFromStream(serializer, it) }
            } catch (_: NoSuchFileException) {
                return@withContext
            }
            if (current == expected) deleteFile(file, requireSuccess = true)
        }
    }

    /** 逐文件删除大型实体，不创建或更新通用缓存。 */
    suspend fun <T : Any> deleteWhereUncached(
        entityType: String,
        serializer: KSerializer<T>,
        requireSuccessfulDelete: Boolean = false,
        predicate: (T) -> Boolean
    ): Int = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            val files = entityDir(entityType).listFiles { file -> file.extension == "json" }
            val strict = requireSuccessfulDelete || SaveSlotRestoreJournal.recording
            check(!strict || files != null) { "无法读取 $entityType 文件目录" }
            files
                .orEmpty()
                .count { file ->
                    val matches = try {
                        openSerializedInput(file).use { input ->
                            @OptIn(ExperimentalSerializationApi::class)
                            predicate(json.decodeFromStream(serializer, input))
                        }
                    } catch (error: Exception) {
                        if (strict || error is kotlinx.coroutines.CancellationException) throw error
                        false
                    }
                    matches && deleteFile(file, strict)
                }
        }
    }

    /**
     * 删除实体
     */
    suspend fun <T : Any> deleteEntity(
        entityType: String,
        id: String,
        requireSuccess: Boolean = false
    ) = deleteEntityWithPublication<T>(entityType, id, requireSuccess)

    internal suspend fun <T : Any> deleteEntityWithPublication(
        entityType: String, id: String, requireSuccess: Boolean = true,
        onRemoved: (() -> Unit)? = null
    ) = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            try {
                deleteFile(file, requireSuccess)
            } catch (error: IOException) {
                throw IOException("删除本地记录失败", error)
            }

            onRemoved?.invoke()
            // 更新缓存
            val flow = getCacheFlow<T>(entityType)
            flow.value = flow.value - id
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    internal suspend fun <T : Any> deleteEntityWhen(
        entityType: String, id: String, serializer: KSerializer<T>, matches: (T) -> Boolean,
        onRemoved: (() -> Unit)? = null
    ): Boolean = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            val value = try {
                openSerializedInput(file).use { json.decodeFromStream(serializer, it) }
            } catch (_: NoSuchFileException) {
                null
            }
            if (value != null && !matches(value)) return@withContext false
            if (value != null) deleteFile(file, requireSuccess = true)
            onRemoved?.invoke()
            val flow = getCacheFlow<T>(entityType)
            flow.value = flow.value - id
            true
        }
    }

    /** 按存储 ID 前缀批量删除，不反序列化实体。 */
    suspend fun <T : Any> deleteByIdPrefix(entityType: String, prefix: String): Int =
        mutateEntities(entityType) {
            withContext(Dispatchers.IO) {
                val deletedIds = entityDir(entityType)
                    .listFiles { file ->
                        file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
                    }
                    .orEmpty()
                    .mapNotNull { file -> file.nameWithoutExtension.takeIf { deleteFile(file) } }

                if (deletedIds.isNotEmpty()) {
                    val flow = getCacheFlow<T>(entityType)
                    flow.value = flow.value - deletedIds.toSet()
                }
                deletedIds.size
            }
        }

    /** 单次扫描、单次缓存更新地批量删除匹配实体。 */
    suspend fun <T : Any> deleteWhere(
        entityType: String,
        serializer: KSerializer<T>,
        predicate: (T) -> Boolean
    ): Int = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            val deletedIds = entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .mapNotNull { file ->
                    val matches = try {
                        file.inputStream().buffered().use { input ->
                            @OptIn(ExperimentalSerializationApi::class)
                            predicate(json.decodeFromStream(serializer, input))
                        }
                    } catch (error: Exception) {
                        if (SaveSlotRestoreJournal.recording || error is kotlinx.coroutines.CancellationException) throw error
                        false
                    }
                    file.nameWithoutExtension.takeIf { matches && deleteFile(file) }
                }

            if (deletedIds.isNotEmpty()) {
                val flow = getCacheFlow<T>(entityType)
                flow.value = flow.value - deletedIds.toSet()
            }
            deletedIds.size
        }
    }

    /**
     * 检查实体是否存在
     */
    suspend fun exists(entityType: String, id: String): Boolean =
        withContext(Dispatchers.IO) {
            entityFile(entityType, id).exists()
        }

    /**
     * 获取实体列表的响应式Flow
     * 仅观察内存缓存；调用方须通过 loadAll 显式加载完整磁盘数据。
     * 首次加载前缓存可能为空，或仅包含本次进程已保存的实体。
     */
    fun <T : Any> observeAll(
        entityType: String,
        serializer: KSerializer<T>
    ): Flow<List<T>> {
        val flow = getCacheFlow<T>(entityType)
        return flow.map { it.values.toList() }
    }

    /**
     * 保存单例实体（如AppSettings、PlayerSetting）
     */
    suspend fun <T : Any> saveSingleton(
        entityType: String,
        entity: T,
        serializer: KSerializer<T>
    ) = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            val file = singletonFile(entityType)
            val validated = validatedSingletons[entityType]
            val canReuse = validated?.first === serializer && try {
                validated.second == fileStamp(file) &&
                    Files.newInputStream(file.toPath()).use { true }
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
            // First write and externally changed files must pass the existing typed read guard.
            if (!canReuse) readSingletonOrThrow(entityType, serializer)
            writeJsonFile(file, entity, serializer)
            rememberValidatedSingleton(entityType, file, serializer)
        }
    }

    /**
     * 加载单例实体。仅文件不存在时返回 null；损坏和读取失败显式抛出并保留原文件。
     */
    suspend fun <T : Any> loadSingleton(
        entityType: String,
        serializer: KSerializer<T>
    ): T? = mutexFor(entityType).withStorageAccess {
        withContext(Dispatchers.IO) {
            readSingletonOrThrow(entityType, serializer)
        }
    }

    private fun <T : Any> readSingletonOrThrow(entityType: String, serializer: KSerializer<T>): T? {
        val file = singletonFile(entityType)
        val result = readSingleton(file, serializer)
        val failure = when (result) {
            is SingletonReadResult.Corrupt -> SingletonReadException(entityType, true, result.cause)
            is SingletonReadResult.ReadError -> SingletonReadException(entityType, false, result.cause)
            else -> null
        }
        if (failure != null) {
            validatedSingletons.remove(entityType)
            failedSingletonReaders[entityType] = {
                loadSingleton(entityType, serializer)
                Unit
            }
            _singletonReadFailures.update { it + (entityType to failure) }
            throw failure
        }
        _singletonReadFailures.update { it - entityType }
        failedSingletonReaders.remove(entityType)
        if (result is SingletonReadResult.Valid) rememberValidatedSingleton(entityType, file, serializer)
        else validatedSingletons.remove(entityType)
        return (result as? SingletonReadResult.Valid)?.value
    }

    private fun rememberValidatedSingleton(entityType: String, file: File, serializer: KSerializer<*>) {
        val stamp = runCatching { fileStamp(file) }.getOrNull()
        if (stamp == null) validatedSingletons.remove(entityType)
        else validatedSingletons[entityType] = serializer to stamp
    }

    private fun openSerializedInput(file: File): InputStream {
        val largeStudioData = file.parentFile?.name == "novelai_generation_history" ||
            file.nameWithoutExtension in setOf("novelai_studio_draft", "novelai_studio_history_undo", "novelai_studio_guidance_checkpoint")
        return if (largeStudioData && file.isFile) {
            inlinePayloads.openCompactJson(file)
        } else Files.newInputStream(file.toPath()).buffered()
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun <T : Any> decodeStoredJson(file: File, serializer: KSerializer<T>): T =
        openSerializedInput(file).use { input ->
            val value = json.decodeFromStream(serializer, input)
            if (input is NovelAiInlinePayloadStore.CompactInput && !SaveSlotRestoreJournal.recording) {
                try {
                    input.install()
                } catch (error: IOException) {
                    System.err.println("Studio legacy Vibe migration: ${error.message}")
                }
            }
            value
        }

    @OptIn(ExperimentalSerializationApi::class)
    private fun <T : Any> readSingleton(file: File, serializer: KSerializer<T>): SingletonReadResult<T> {
        return try {
            SingletonReadResult.Valid(decodeStoredJson(file, serializer))
        } catch (_: NoSuchFileException) {
            return SingletonReadResult.Missing
        } catch (error: IOException) {
            return SingletonReadResult.ReadError(error)
        } catch (error: SecurityException) {
            return SingletonReadResult.ReadError(IOException("无法访问本地文件", error))
        } catch (error: SerializationException) {
            SingletonReadResult.Corrupt(error)
        } catch (error: IllegalArgumentException) {
            SingletonReadResult.Corrupt(error)
        }
    }

    /** 重新读取发生过错误的文件；不会删除、修复或重置它们。 */
    suspend fun retryFailedSingletonReads() {
        failedSingletonReaders.values.toList().forEach { read -> read() }
    }

    /** 按存储 ID 前缀删除大型实体，不创建或更新通用缓存。 */
    suspend fun deleteByIdPrefixUncached(entityType: String, prefix: String): Int =
        mutateEntities(entityType) {
            withContext(Dispatchers.IO) {
            val files = entityDir(entityType).listFiles { file ->
                file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
            } ?: throw IOException("无法读取 $entityType 文件目录")
            files.count { deleteFile(it, requireSuccess = true) }
            }
        }

    /** 删除不再使用的单例派生数据。 */
    suspend fun deleteSingleton(entityType: String): Boolean = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            singletonFile(entityType).delete().also { deleted ->
                if (deleted) {
                    validatedSingletons.remove(entityType)
                    failedSingletonReaders.remove(entityType)
                    _singletonReadFailures.update { it - entityType }
                }
            }
        }
    }

    /**
     * 按条件查询实体
     */
    suspend fun <T : Any> query(
        entityType: String,
        serializer: KSerializer<T>,
        predicate: (T) -> Boolean
    ): List<T> {
        return loadAll(entityType, serializer).filter(predicate)
    }

    /**
     * 逐文件保存实体，不承诺整批事务。失败时保留已完成的写入并同步其缓存；
     * 需要跨文件提交/恢复的调用方必须使用业务层 journal。
     */
    suspend fun <T : Any> saveAll(
        entityType: String,
        entities: Map<String, T>,
        serializer: KSerializer<T>
    ) = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            val saved = mutableMapOf<String, T>()
            try {
                entities.forEach { (id, entity) ->
                    writeJsonFile(entityFile(entityType, id), entity, serializer)
                    saved[id] = entity
                }
            } finally {
                if (saved.isNotEmpty()) {
                    val flow = getCacheFlow<T>(entityType)
                    flow.value = flow.value + saved
                }
            }
        }
    }

    /**
     * 删除某类型全部实体
     */
    suspend fun <T : Any> deleteAll(entityType: String) = mutateEntities(entityType) {
        withContext(Dispatchers.IO) {
            entityDir(entityType).listFiles()?.forEach { it.delete() }
            val flow = getCacheFlow<T>(entityType)
            flow.value = emptyMap()
        }
    }
}
