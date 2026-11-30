package com.example.chatbar.data.local

import com.example.chatbar.data.operation.AppDataOperationGate
import com.example.chatbar.data.operation.NoOpAppDataOperationGate
import com.example.chatbar.domain.image.NovelAiInlinePayloadStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

/**
 * 通用JSON文件存储 - 将可序列化实体保存为JSON文件
 *
 * 目录结构: appDataRoot/entities/<entityType>/<id>.json
 * 单例文件: appDataRoot/entities/<entityType>.json
 */
class JsonFileStorage(
    private val appDataRoot: Path,
    private val operationGate: AppDataOperationGate = NoOpAppDataOperationGate,
) {

    data class FileSetSignature(
        val count: Int,
        val fingerprint: Long
    )

    companion object {
        private const val ENTITIES_DIR = "entities"
        private val COMPACT_STUDIO_TYPES = setOf("novelai_generation_history", "novelai_studio_draft",
            "novelai_studio_history_undo", "novelai_studio_guidance_checkpoint")
    }

    private val studioPayloads by lazy { NovelAiInlinePayloadStore(appDataRoot.toFile()) }

    /** Desktop history keeps the same content-addressed references as the current Studio draft. */
    fun retainStudioPayload(value: String): String = studioPayloads.retain(value)

    private fun openJsonInput(entityType: String, file: File, checkActive: () -> Unit = {}): InputStream {
        val source = Files.newInputStream(file.toPath())
        return if (entityType in COMPACT_STUDIO_TYPES) studioPayloads.compactJson(source, checkActive) else source.buffered()
    }

    private fun rethrowReadFailure(entityType: String, error: Throwable) {
        if (error is java.util.concurrent.CancellationException) throw error
        if (entityType in COMPACT_STUDIO_TYPES) {
            val failure = generateSequence(error as Throwable?) { it.cause }.take(16)
                .firstOrNull { it is IOException || it is SecurityException }
            if (failure != null) throw IOException("生图工作室记录读取失败，请检查资源目录后重试", failure)
        }
    }

    /** Keep the existing corrupt-file skip policy, but never disguise derived IO as absence. */
    private inline fun <T> readOrNull(entityType: String, read: () -> T): T? = try {
        read()
    } catch (error: Exception) {
        rethrowReadFailure(entityType, error)
        null
    }

    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val entityMutexes = ConcurrentHashMap<String, OperationMutex>()
    private val _singletonReadFailures = MutableStateFlow<Map<String, SingletonReadException>>(emptyMap())
    val singletonReadFailures = _singletonReadFailures.asStateFlow()
    private val failedSingletonReaders = ConcurrentHashMap<String, suspend () -> Unit>()

    sealed interface SingletonReadResult<out T> {
        data object Missing : SingletonReadResult<Nothing>
        data class Valid<T>(val value: T) : SingletonReadResult<T>
        data class Corrupt(val cause: Exception) : SingletonReadResult<Nothing>
        data class ReadError(val cause: IOException) : SingletonReadResult<Nothing>
    }

    /** Strict, read-only evidence for one known entity ID; unlike loadEntity, errors are not Missing. */
    sealed interface EntityReadResult<out T> {
        data object Missing : EntityReadResult<Nothing>
        data class Valid<T>(val value: T) : EntityReadResult<T>
        data class Corrupt(val cause: Exception) : EntityReadResult<Nothing>
        data class ReadError(val cause: Exception) : EntityReadResult<Nothing>
    }

    /** Opt-in, uncached evidence for every JSON file of one entity type. */
    data class EntityFileRead<T>(val storageId: String, val result: EntityReadResult<T>)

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

    internal suspend fun <T> withNormalOperation(operation: suspend () -> T): T =
        operationGate.withNormalOperation(operation)

    private fun mutexFor(entityType: String): OperationMutex =
        entityMutexes.computeIfAbsent(entityType) { OperationMutex() }

    // Gate admission 必须位于 per-entity mutex 外层：maintenance pending 后的新调用不能先占住
    // entity mutex；已经登记的 normal operation 则可以完整完成并安全 drain。
    private inner class OperationMutex {
        private val mutex = Mutex()

        suspend fun <T> withLock(operation: suspend () -> T): T = withNormalOperation {
            mutex.withLock { operation() }
        }
    }

    private fun entityDir(entityType: String): File {
        return File(appDataRoot.toFile(), "$ENTITIES_DIR/$entityType").also {
            if (!it.exists()) it.mkdirs()
        }
    }

    private fun entityFile(entityType: String, id: String): File {
        return File(entityDir(entityType), "$id.json")
    }

    private fun singletonFile(entityType: String): File {
        return File(appDataRoot.toFile(), "$ENTITIES_DIR/$entityType.json").also {
            it.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun <T : Any> writeJsonFile(file: File, entity: T, serializer: KSerializer<T>) {
        val tempFile = File(file.parentFile, ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            tempFile.outputStream().buffered().use { output ->
                json.encodeToStream(serializer, entity, output)
            }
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
        } finally {
            tempFile.delete()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> getCacheFlow(entityType: String): MutableStateFlow<Map<String, T>> {
        return cacheFlows.computeIfAbsent(entityType) {
            MutableStateFlow(emptyMap())
        } as MutableStateFlow<Map<String, T>>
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
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            writeJsonFile(file, entity, serializer)

            // 更新缓存
            val flow = getCacheFlow<T>(entityType)
            flow.value = flow.value + (id to entity)
        }
    }

    /** Opt-in callback runs inside IO immediately after the durable rename, before cache publication. */
    suspend fun <T : Any> saveEntityObserved(
        entityType: String,
        id: String,
        entity: T,
        serializer: KSerializer<T>,
        onCommitted: () -> Unit,
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            writeJsonFile(entityFile(entityType, id), entity, serializer)
            onCommitted()
            val flow = getCacheFlow<T>(entityType)
            flow.value = flow.value + (id to entity)
        }
    }

    /** No directory creation and no permissive null on corrupt/unreadable bytes. */
    suspend fun <T : Any> readEntityStrict(
        entityType: String,
        id: String,
        serializer: KSerializer<T>,
    ): EntityReadResult<T> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            readEntityStrictLocked(entityType, id, serializer)
        }
    }

    private suspend fun <T : Any> readEntityStrictLocked(
        entityType: String,
        id: String,
        serializer: KSerializer<T>,
        rejectUnknownFields: Boolean = false,
    ): EntityReadResult<T> {
        require(!rejectUnknownFields || entityType !in COMPACT_STUDIO_TYPES)
        if (entityType in COMPACT_STUDIO_TYPES) return readCompactJsonFile(
            appDataRoot.resolve(ENTITIES_DIR).resolve(entityType).resolve("$id.json").toFile(), serializer)
        val file = appDataRoot.resolve(ENTITIES_DIR).resolve(entityType).resolve("$id.json")
        val content = try {
            Files.newInputStream(file).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: NoSuchFileException) {
            return EntityReadResult.Missing
        } catch (error: IOException) {
            return EntityReadResult.ReadError(error)
        } catch (error: SecurityException) {
            return EntityReadResult.ReadError(error)
        }
        return try {
            EntityReadResult.Valid((if (rejectUnknownFields) Json(json) { ignoreUnknownKeys = false } else json)
                .decodeFromString(serializer, content))
        } catch (error: SerializationException) {
            EntityReadResult.Corrupt(error)
        } catch (error: IllegalArgumentException) {
            EntityReadResult.Corrupt(error)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun <T : Any> readCompactJsonFile(file: File, serializer: KSerializer<T>): EntityReadResult<T> {
        // Only the original source open is allowed to produce Missing. Later NoSuchFile failures
        // can refer to derived payloads and must not permit default singleton replacement.
        val source = try { Files.newInputStream(file.toPath()) }
        catch (_: NoSuchFileException) { return EntityReadResult.Missing }
        catch (error: IOException) { return EntityReadResult.ReadError(error) }
        catch (error: SecurityException) { return EntityReadResult.ReadError(error) }
        val context = currentCoroutineContext()
        return try {
            source.use { raw -> studioPayloads.compactJson(raw) { context.ensureActive() }.use { input ->
                EntityReadResult.Valid(json.decodeFromStream(serializer, input))
            } }
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (error: Exception) {
            val io = generateSequence(error as Throwable?) { it.cause }.take(16)
                .firstOrNull { it is IOException || it is SecurityException }
            when {
                io is Exception -> EntityReadResult.ReadError(io)
                error is SerializationException || error is IllegalArgumentException -> EntityReadResult.Corrupt(error)
                else -> throw error
            }
        }
    }

    /** Strict read/transform/replace shares the ordinary writer lock and publishes cache once.
     * Reuses the streaming replacement rollback; it is not a process-crash transaction journal. */
    suspend fun <T : Any> mutateEntitiesAtomically(
        entityType: String,
        ids: Set<String>,
        serializer: KSerializer<T>,
        transform: (Map<String, EntityReadResult<T>>) -> Map<String, T?>,
    ): Map<String, T?> = mutateEntitiesAtomicallyImpl(entityType, ids, serializer, false, transform)

    /** Metadata maintenance may opt into refusing unknown source fields before a complete typed rewrite. */
    suspend fun <T : Any> mutateEntitiesAtomicallyStrictFields(entityType: String, ids: Set<String>, serializer: KSerializer<T>,
        transform: (Map<String, EntityReadResult<T>>) -> Map<String, T?>): Map<String, T?> =
        mutateEntitiesAtomicallyImpl(entityType, ids, serializer, true, transform)

    private suspend fun <T : Any> mutateEntitiesAtomicallyImpl(entityType: String, ids: Set<String>, serializer: KSerializer<T>,
        rejectUnknownFields: Boolean, transform: (Map<String, EntityReadResult<T>>) -> Map<String, T?>): Map<String, T?> = mutexFor(entityType).withLock {
        require(ids.isNotEmpty())
        withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            val directory = appDataRoot.resolve(ENTITIES_DIR).resolve(entityType).toFile().canonicalFile
            ids.forEach { id ->
                require(id.isNotBlank() && File(directory, "$id.json").canonicalFile.parentFile == directory)
            }
            val originals = ids.associateWith { readEntityStrictLocked(entityType, it, serializer, rejectUnknownFields) }
            val changes = transform(originals).toMap()
            require(changes.keys.all { it in ids })
            if (changes.isEmpty()) return@withContext changes
            replaceMatchingFilesStreamingLocked(
                entityType, serializer,
                currentMatches = { it.nameWithoutExtension in changes },
                producer = { emit -> changes.forEach { (id, value) -> if (value != null) emit(id, value) } },
            )
            val flow = getCacheFlow<T>(entityType)
            val next = flow.value.toMutableMap()
            changes.forEach { (id, value) -> if (value == null) next.remove(id) else next[id] = value }
            flow.value = next
            changes
        }
    }

    /** Unlike loadAll, a corrupt/unreadable file remains visible and directory enumeration errors fail. */
    suspend fun <T : Any> scanEntitiesStrict(
        entityType: String,
        serializer: KSerializer<T>,
    ): List<EntityFileRead<T>> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val directory = appDataRoot.resolve(ENTITIES_DIR).resolve(entityType)
            if (Files.notExists(directory)) return@withContext emptyList()
            Files.newDirectoryStream(directory).use { entries ->
                entries.filter { it.fileName.toString().endsWith(".json") }
                    .sortedBy { it.fileName.toString() }
                    .map { path ->
                        val storageId = path.fileName.toString().removeSuffix(".json")
                        if (entityType in COMPACT_STUDIO_TYPES) return@map EntityFileRead(storageId,
                            readCompactJsonFile(path.toFile(), serializer))
                        val content = try {
                            Files.newInputStream(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        } catch (error: IOException) {
                            return@map EntityFileRead(storageId, EntityReadResult.ReadError(error))
                        } catch (error: SecurityException) {
                            return@map EntityFileRead(storageId, EntityReadResult.ReadError(error))
                        }
                        val decoded = try {
                            EntityReadResult.Valid(json.decodeFromString(serializer, content))
                        } catch (error: SerializationException) {
                            EntityReadResult.Corrupt(error)
                        } catch (error: IllegalArgumentException) {
                            EntityReadResult.Corrupt(error)
                        }
                        EntityFileRead(storageId, decoded)
                    }
            }
        }
    }

    /** Opt-in bounded, uncached read-only inventory. No directory creation, recovery or skipped files.
     * The caller validates storage identity/relationships; exceptions invalidate the entire proof.
     * One file is retained at a time. Unknown fields and interrupted/foreign directory entries fail.
     */
    /** Bounded durable single-record proof. Never creates a directory or repairs an index. */
    suspend fun <T : Any> readEntityBoundedStrict(entityType: String, id: String, serializer: KSerializer<T>,
        maximumFileBytes: Int = 8 * 1024 * 1024, validatePath: (Path) -> Unit = {}): EntityReadResult<T> =
        mutexFor(entityType).withLock {
            require(entityType.matches(Regex("[a-z_]+")))
            require(id.isNotBlank() && id.length <= 256 && id !in setOf(".", "..") && id.none { it == '/' || it == '\\' || it.code < 32 })
            require(maximumFileBytes in 1..8 * 1024 * 1024)
            withContext(Dispatchers.IO) {
                try {
                    val checkedPath: (Path) -> Unit = { path ->
                        try { validatePath(path) }
                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (error: Exception) { throw IOException("Path verification failed", error) }
                    }
                    val directory = strictInventoryDirectory(entityType, checkedPath) ?: return@withContext EntityReadResult.Missing
                    val path = directory.resolve("$id.json")
                    check(path.parent == directory && path.fileName.toString() == "$id.json") { "Unsafe entity identity" }
                    EntityReadResult.Valid(decodeStrictInventoryRecord(path, serializer,
                        Json(json) { ignoreUnknownKeys = false }, maximumFileBytes, checkedPath))
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: NoSuchFileException) { EntityReadResult.Missing }
                catch (error: SerializationException) { EntityReadResult.Corrupt(error) }
                catch (error: IllegalArgumentException) { EntityReadResult.Corrupt(error) }
                catch (error: Exception) { EntityReadResult.ReadError(error) }
            }
        }

    suspend fun <T : Any> visitEntitiesStrict(
        entityType: String,
        serializer: KSerializer<T>,
        maximumFileBytes: Int = 8 * 1024 * 1024,
        validatePath: (Path) -> Unit = {},
        onEntryRead: (String) -> Unit = {},
        visit: suspend (String, T) -> Unit,
    ): Long = mutexFor(entityType).withLock {
        require(entityType.matches(Regex("[a-z_]+")))
        require(maximumFileBytes in 1..8 * 1024 * 1024)
        withContext(Dispatchers.IO) {
            val strictJson = Json(json) { ignoreUnknownKeys = false }
            val directory = strictInventoryDirectory(entityType, validatePath) ?: return@withContext 0L
            var count = 0L
            Files.newDirectoryStream(directory).use { entries ->
                for (path in entries) {
                    currentCoroutineContext().ensureActive()
                    val name = path.fileName.toString()
                    // Diagnostic identity only: all original path/record checks still follow.
                    onEntryRead(name.removeSuffix(".json"))
                    val value = decodeStrictInventoryRecord(path, serializer, strictJson, maximumFileBytes, validatePath)
                    visit(name.removeSuffix(".json"), value)
                    count++
                }
            }
            count
        }
    }

    private fun strictInventoryDirectory(entityType: String, validatePath: (Path) -> Unit): Path? {
        val directory = appDataRoot.toAbsolutePath().normalize().resolve(ENTITIES_DIR).resolve(entityType)
        var ancestor = directory.root
        for (part in directory) {
            ancestor = ancestor.resolve(part)
            val attributes = try { Files.readAttributes(ancestor, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
                catch (_: NoSuchFileException) { return null }
            if (!attributes.isDirectory || attributes.isSymbolicLink || attributes.isOther) throw IOException("Unsafe inventory directory")
            validatePath(ancestor)
        }
        return directory
    }

    private fun <T : Any> decodeStrictInventoryRecord(path: Path, serializer: KSerializer<T>, strictJson: Json,
        maximumFileBytes: Int, validatePath: (Path) -> Unit): T {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isRegularFile || attributes.isSymbolicLink || attributes.isOther) throw IOException("Unsafe inventory entry")
        validatePath(path)
        val name = path.fileName.toString()
        if (!name.endsWith(".json") || name.length == 5 || attributes.size() > maximumFileBytes)
            throw IOException("Unknown or oversized inventory entry")
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(maximumFileBytes + 1) }
        if (bytes.size > maximumFileBytes) throw IOException("Inventory entry exceeded read budget")
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        var depth = 0; var quoted = false; var escaped = false
        for (character in text) {
            if (quoted) {
                if (escaped) escaped = false else if (character == '\\') escaped = true else if (character == '"') quoted = false
            } else when (character) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > 64) throw IOException("Inventory nesting exceeded read budget")
                '}', ']' -> depth--
            }
        }
        return strictJson.decodeFromString(serializer, text)
    }

    /**
     * 加载单个实体
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> loadEntity(
        entityType: String,
        id: String,
        serializer: KSerializer<T>
    ): T? = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val readContext = currentCoroutineContext()
            val file = entityFile(entityType, id)
            if (!file.exists()) return@withContext null
            try {
                openJsonInput(entityType, file) { readContext.ensureActive() }.use { input ->
                    json.decodeFromStream(serializer, input)
                }
            } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled
            } catch (e: Exception) {
                rethrowReadFailure(entityType, e)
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
        serializer: KSerializer<T>
    ): List<T> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val readContext = currentCoroutineContext()
            val dir = entityDir(entityType)
            val entities = mutableMapOf<String, T>()
            dir.listFiles { f -> f.extension == "json" }?.forEach { file ->
                try {
                    val entity = openJsonInput(entityType, file) { readContext.ensureActive() }.use { input ->
                        json.decodeFromStream(serializer, input)
                    }
                    entities[file.nameWithoutExtension] = entity
                } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled
                } catch (error: Exception) { rethrowReadFailure(entityType, error) /* skip corrupt files */ }
            }

            // 初始化缓存
            val flow = getCacheFlow<T>(entityType)
            readContext.ensureActive()
            flow.value = entities

            entities.values.toList()
        }
    }

    /** 逐文件映射，不把完整实体放入通用缓存。适合大型实体列表摘要。 */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any, R> loadAllMapped(
        entityType: String,
        serializer: KSerializer<T>,
        transform: (T) -> R
    ): List<R> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .mapNotNull { file ->
                    readOrNull(entityType) {
                        openJsonInput(entityType, file).use { input ->
                            transform(json.decodeFromStream(serializer, input))
                        }
                    }
                }
        }
    }

    /** 流式读取原始 JSON 文件；调用方可只提取摘要，避免反序列化大型内联资源。 */
    suspend fun <R> mapRawFilesUncached(
        entityType: String,
        transform: (storageId: String, input: InputStream) -> R?
    ): List<R> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .mapNotNull { file ->
                    runCatching {
                        file.inputStream().buffered().use { input ->
                            transform(file.nameWithoutExtension, input)
                        }
                    }.getOrNull()
                }
        }
    }

    /** 原样复制一个实体文件；用于旧版大型传输格式，避免先反序列化内联资源。 */
    suspend fun copyEntityRawUncached(
        entityType: String,
        id: String,
        output: OutputStream
    ) = mutexFor(entityType).withLock {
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
    ): List<T> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val matches = mutableListOf<T>()
            entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .forEach { file ->
                    val entity = try {
                        openJsonInput(entityType, file).use { input ->
                            json.decodeFromStream(serializer, input)
                        }
                    } catch (error: Exception) {
                        rethrowReadFailure(entityType, error)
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
        action: suspend (T) -> Unit
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .forEach { file ->
                    val entity = readOrNull(entityType) {
                        openJsonInput(entityType, file).use { input ->
                            @OptIn(ExperimentalSerializationApi::class)
                            json.decodeFromStream(serializer, input)
                        }
                    } ?: return@forEach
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
    ): List<R> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            entityDir(entityType)
                .listFiles { file ->
                    file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
                }
                .orEmpty()
                .mapNotNull { file ->
                    readOrNull(entityType) {
                        openJsonInput(entityType, file).use { input ->
                            transform(json.decodeFromStream(serializer, input))
                        }
                    }
                }
        }
    }

    /** Selected-prefix mutation proof: no index repair, skipped corrupt records, new directory or file-size cap. */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> readEntitiesByPrefixStrict(entityType: String, prefix: String, serializer: KSerializer<T>,
        validate: (String, T) -> Unit = { _, _ -> }): List<T> =
        mapEntitiesByPrefixStrict(entityType, prefix, serializer, validate) { it }

    /** Project one strict record at a time without retaining every decoded body or repairing indexes. */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any, R> mapEntitiesByPrefixStrict(entityType: String, prefix: String, serializer: KSerializer<T>,
        validate: (String, T) -> Unit = { _, _ -> }, transform: (T) -> R): List<R> =
        mutexFor(entityType).withLock {
            require(entityType.matches(Regex("[a-z_]+")) && prefix.isNotBlank() && prefix.none { it == '/' || it == '\\' || it.code < 32 })
            withContext(Dispatchers.IO) {
                val directory = strictInventoryDirectory(entityType, {}) ?: return@withContext emptyList()
                val strict = Json(json) { ignoreUnknownKeys = false }
                Files.newDirectoryStream(directory).use { entries ->
                    entries.filter { it.fileName.toString().endsWith(".json") && it.fileName.toString().startsWith(prefix) }
                        .sortedBy { it.fileName.toString() }.map { path ->
                            currentCoroutineContext().ensureActive()
                            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                            require(attributes.isRegularFile && !attributes.isSymbolicLink && !attributes.isOther)
                            val value = Files.newInputStream(path).buffered().use { strict.decodeFromStream(serializer, it) }
                            validate(path.fileName.toString().removeSuffix(".json"), value)
                            transform(value)
                        }
                }
            }
        }

    /** Decode one candidate at a time; a filename prefix is only a search bound, never owner proof. */
    @OptIn(ExperimentalSerializationApi::class)
    internal suspend fun <T : Any, R : Any> mapByIdPrefixKeyedUncachedStrict(
        entityType: String, prefix: String, serializer: KSerializer<T>, transform: (String, T) -> R?
    ): List<R> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val directory = strictInventoryDirectory(entityType, {}) ?: return@withContext emptyList()
            val strict = Json(json) { ignoreUnknownKeys = false }
            Files.newDirectoryStream(directory).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".json") && it.fileName.toString().startsWith(prefix) }
                    .sortedBy { it.fileName.toString() }.mapNotNull { path ->
                        currentCoroutineContext().ensureActive()
                        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        check(attributes.isRegularFile && !attributes.isSymbolicLink && !attributes.isOther)
                        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).buffered().use { input ->
                            transform(path.fileName.toString().removeSuffix(".json"), strict.decodeFromStream(serializer, input))
                        }
                    }
            }
        }
    }

    /** 按明确存储 ID 读取一批实体；结果顺序与 ids 一致。 */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun <T : Any> loadByIdsUncached(
        entityType: String,
        ids: List<String>,
        serializer: KSerializer<T>,
        validate: ((String, T) -> Unit)? = null,
    ): List<T> = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            ids.mapNotNull { id ->
                val file = entityFile(entityType, id)
                if (validate != null) {
                    val value = readGuardedExisting(file, entityType, serializer)
                    check(value != null) { "Indexed entity is missing" }
                    validate(id, value)
                    value
                } else {
                    if (!file.isFile) return@mapNotNull null
                    readOrNull(entityType) {
                        openJsonInput(entityType, file).use { input -> json.decodeFromStream(serializer, input) }
                    }
                }
            }
        }
    }

    /** 文件集合轻量签名。只读文件元数据，不反序列化正文。 */
    suspend fun fileSetSignatureByIdPrefix(
        entityType: String,
        prefix: String
    ): FileSetSignature = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val files = checkNotNull(entityDir(entityType)
                .listFiles { file ->
                    file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
                }) { "无法完整读取消息目录" }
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
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            writeJsonFile(entityFile(entityType, id), entity, serializer)
        }
    }

    /** 批量保存大型实体，但不把完整对象放入通用缓存。 */
    suspend fun <T : Any> saveAllUncached(
        entityType: String,
        entities: Map<String, T>,
        serializer: KSerializer<T>
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            entities.forEach { (id, entity) ->
                writeJsonFile(entityFile(entityType, id), entity, serializer)
            }
        }
    }

    /** Preflight the whole key set under its original type lock; writes stay per-file atomic. */
    internal suspend fun <T : Any> saveAllUncachedGuarded(
        entityType: String, entities: Map<String, T>, serializer: KSerializer<T>,
        acceptsExisting: (String, T, T) -> Boolean
    ) = mutexFor(entityType).withLock {
        val replacements = entities.toMap()
        if (replacements.isEmpty()) return@withLock
        withContext(Dispatchers.IO) {
            val directory = entityDir(entityType).canonicalFile
            val targets = replacements.keys.associateWith { id ->
                val leaf = try { Path.of("$id.json") }
                catch (_: java.nio.file.InvalidPathException) { error("非法实体存储 ID") }
                require(id.isNotBlank() && !leaf.isAbsolute && leaf.nameCount == 1 && leaf.fileName.toString() == "$id.json") { "非法实体存储 ID" }
                File(directory, "$id.json").also { file ->
                    require(file.canonicalFile.parentFile == directory) { "非法实体存储 ID" }
                }
            }
            require(targets.values.map { it.canonicalFile.toPath() }.toSet().size == targets.size) { "RAG 批次包含重复物理目标，未覆盖原件" }
            replacements.forEach { (id, replacement) ->
                val existing = readGuardedExisting(targets.getValue(id), entityType, serializer)
                check(existing == null || acceptsExisting(id, existing, replacement)) { "RAG 存储键属于其它来源，未覆盖原件" }
            }
            replacements.forEach { (id, replacement) ->
                writeJsonFile(targets.getValue(id), replacement, serializer)
            }
        }
    }

    /** Only an explicitly absent leaf authorizes creation; existing bytes must decode and match the owner. */
    @OptIn(ExperimentalSerializationApi::class)
    private fun <T : Any> readGuardedExisting(file: File, entityType: String, serializer: KSerializer<T>): T? {
        try {
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            check(attributes.isRegularFile && !attributes.isSymbolicLink && !attributes.isOther) { "Unsafe entity target" }
            return openJsonInput(entityType, file).use { Json(json) { ignoreUnknownKeys = false }.decodeFromStream(serializer, it) }
        } catch (error: NoSuchFileException) {
            if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
            throw error
        }
    }

    internal suspend fun <T : Any> saveEntityUncachedGuarded(
        entityType: String, id: String, value: T, serializer: KSerializer<T>, requireExisting: Boolean = false, acceptsExisting: (T) -> Boolean
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            val existing = readGuardedExisting(file, entityType, serializer)
            check(!requireExisting || existing != null) { "原记录已不存在，未改动存储" }
            check(existing == null || acceptsExisting(existing)) { "消息存储键属于其他记录，未覆盖原件" }
            writeJsonFile(file, value, serializer)
        }
    }

    internal suspend fun <T : Any> deleteEntityUncachedGuarded(
        entityType: String, id: String, serializer: KSerializer<T>, requireExisting: Boolean = false, acceptsExisting: (T) -> Boolean
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            val existing = readGuardedExisting(file, entityType, serializer)
            check(!requireExisting || existing != null) { "原记录已不存在，未改动存储" }
            check(existing == null || acceptsExisting(existing)) { "消息存储键属于其他记录，未删除原件" }
            if (existing != null) Files.delete(file.toPath())
        }
    }

    /** Read all candidates before the first deletion; foreign rows never become rollback authority. */
    @OptIn(ExperimentalSerializationApi::class)
    internal suspend fun <T : Any> deleteWhereKeyedUncachedStrict(
        entityType: String, serializer: KSerializer<T>, predicate: (String, T) -> Boolean
    ): Int = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val files = checkNotNull(entityDir(entityType).listFiles { it.extension == "json" }) { "无法完整读取记录目录" }
            val selected = files.filter { file ->
                val value = checkNotNull(readGuardedExisting(file, entityType, serializer))
                predicate(file.nameWithoutExtension, value)
            }
            selected.count { Files.deleteIfExists(it.toPath()) }
        }
    }

    /** Selection and replacement-key authority share the original storage mutex and publication journal. */
    internal suspend fun <T : Any> replaceWhereKeyedStreamingUncachedStrict(
        entityType: String, serializer: KSerializer<T>, predicate: (String, T) -> Boolean,
        producer: suspend (emit: suspend (String, T) -> Unit) -> Unit
    ): Int = mutexFor(entityType).withLock {
        replaceMatchingFilesStreamingLocked(entityType, serializer, { file ->
            predicate(file.nameWithoutExtension, checkNotNull(readGuardedExisting(file, entityType, serializer)))
        }, producer)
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
    ): Int = mutexFor(entityType).withLock {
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
    ): Int = mutexFor(entityType).withLock {
        replaceMatchingFilesStreamingLocked(
            entityType = entityType,
            serializer = serializer,
            currentMatches = { file ->
                readOrNull(entityType) {
                    openJsonInput(entityType, file).use { input ->
                        @OptIn(ExperimentalSerializationApi::class)
                        predicate(json.decodeFromStream(serializer, input))
                    }
                } ?: false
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

            // Validate the complete prepared set before any original is moved aside.
            val stagedFiles = checkNotNull(staging.listFiles()) { "无法完整读取实体暂存目录" }
            check(stagedFiles.map { it.name }.toSet() == emittedIds.map { "$it.json" }.toSet() && stagedFiles.size == emittedIds.size) {
                "实体暂存文件不完整，未替换原件"
            }
            stagedFiles.forEach { file ->
                val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                check(attributes.isRegularFile && !attributes.isSymbolicLink && !attributes.isOther) { "实体暂存文件类型无效" }
            }
            val currentFiles = checkNotNull(directory.listFiles { file -> file.extension == "json" && currentMatches(file) }) {
                "无法完整读取替换目录"
            }
            val currentNames = currentFiles.mapTo(hashSetOf()) { it.name }
            // Refuse a key belonging to an unselected owner before moving any old file.
            emittedIds.forEach { id ->
                val target = File(directory, "$id.json")
                if (!Files.notExists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    check(target.name in currentNames) { "替换键属于其他记录，未覆盖原件" }
                }
            }
            check(backup.mkdirs()) { "无法创建实体备份目录" }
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
                    checkNotNull(backup.listFiles()) { "无法读取回滚记录" }.forEach { file ->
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

    /** 删除未进入通用缓存的大型实体。 */
    suspend fun deleteEntityUncached(entityType: String, id: String, requireSuccessfulDelete: Boolean = false) =
        mutexFor(entityType).withLock {
            withContext(Dispatchers.IO) {
                val file = entityFile(entityType, id)
                if (requireSuccessfulDelete) Files.deleteIfExists(file.toPath()) else file.delete()
            }
        }

    /** 逐文件删除大型实体，不创建或更新通用缓存。 */
    suspend fun <T : Any> deleteWhereUncached(
        entityType: String,
        serializer: KSerializer<T>,
        predicate: (T) -> Boolean
    ): Int = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .count { file ->
                    val matches = readOrNull(entityType) {
                        openJsonInput(entityType, file).use { input ->
                            @OptIn(ExperimentalSerializationApi::class)
                            predicate(json.decodeFromStream(serializer, input))
                        }
                    } ?: false
                    matches && file.delete()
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
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val file = entityFile(entityType, id)
            val deleted = file.delete()
            if (requireSuccess && !deleted && file.exists()) {
                throw java.io.IOException("删除本地记录失败")
            }

            // 更新缓存
            val flow = getCacheFlow<T>(entityType)
            flow.value = flow.value - id
        }
    }

    /** 按存储 ID 前缀批量删除，不反序列化实体。 */
    suspend fun <T : Any> deleteByIdPrefix(entityType: String, prefix: String): Int =
        mutexFor(entityType).withLock {
            withContext(Dispatchers.IO) {
                val deletedIds = entityDir(entityType)
                    .listFiles { file ->
                        file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
                    }
                    .orEmpty()
                    .mapNotNull { file -> file.nameWithoutExtension.takeIf { file.delete() } }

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
    ): Int = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            val deletedIds = entityDir(entityType)
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .mapNotNull { file ->
                    val matches = readOrNull(entityType) {
                        openJsonInput(entityType, file).use { input ->
                            @OptIn(ExperimentalSerializationApi::class)
                            predicate(json.decodeFromStream(serializer, input))
                        }
                    } ?: false
                    file.nameWithoutExtension.takeIf { matches && file.delete() }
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
        withNormalOperation {
            withContext(Dispatchers.IO) {
                entityFile(entityType, id).exists()
            }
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
    ) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            // 拒绝用默认值或尚未加载的编辑状态覆盖损坏/暂不可读的旧文件。
            readSingletonOrThrow(entityType, serializer)
            writeJsonFile(singletonFile(entityType), entity, serializer)
        }
    }

    /**
     * 加载单例实体。仅文件不存在时返回 null；损坏和读取失败显式抛出并保留原文件。
     */
    suspend fun <T : Any> loadSingleton(
        entityType: String,
        serializer: KSerializer<T>
    ): T? = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            readSingletonOrThrow(entityType, serializer)
        }
    }

    private suspend fun <T : Any> readSingletonOrThrow(entityType: String, serializer: KSerializer<T>): T? {
        val result = readSingleton(singletonFile(entityType), serializer)
        val failure = when (result) {
            is SingletonReadResult.Corrupt -> SingletonReadException(entityType, true, result.cause)
            is SingletonReadResult.ReadError -> SingletonReadException(entityType, false, result.cause)
            else -> null
        }
        if (failure != null) {
            failedSingletonReaders[entityType] = {
                loadSingleton(entityType, serializer)
                Unit
            }
            _singletonReadFailures.update { it + (entityType to failure) }
            throw failure
        }
        _singletonReadFailures.update { it - entityType }
        failedSingletonReaders.remove(entityType)
        return (result as? SingletonReadResult.Valid)?.value
    }

    private suspend fun <T : Any> readSingleton(file: File, serializer: KSerializer<T>): SingletonReadResult<T> {
        if (file.nameWithoutExtension in COMPACT_STUDIO_TYPES) return when (val result = readCompactJsonFile(file, serializer)) {
            EntityReadResult.Missing -> SingletonReadResult.Missing
            is EntityReadResult.Valid -> SingletonReadResult.Valid(result.value)
            is EntityReadResult.Corrupt -> SingletonReadResult.Corrupt(result.cause)
            is EntityReadResult.ReadError -> SingletonReadResult.ReadError(
                result.cause as? IOException ?: IOException("无法访问本地文件", result.cause))
        }
        val content = try {
            Files.newInputStream(file.toPath()).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: NoSuchFileException) {
            return SingletonReadResult.Missing
        } catch (error: IOException) {
            return SingletonReadResult.ReadError(error)
        } catch (error: SecurityException) {
            return SingletonReadResult.ReadError(IOException("无法访问本地文件", error))
        }
        return try {
            SingletonReadResult.Valid(json.decodeFromString(serializer, content))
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
        mutexFor(entityType).withLock {
            withContext(Dispatchers.IO) {
                entityDir(entityType)
                    .listFiles { file ->
                        file.extension == "json" && file.nameWithoutExtension.startsWith(prefix)
                    }
                    .orEmpty()
                    .count(File::delete)
            }
        }

    /** 删除不再使用的单例派生数据。 */
    suspend fun deleteSingleton(entityType: String): Boolean = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            singletonFile(entityType).delete().also { deleted ->
                if (deleted) {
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
    ) = mutexFor(entityType).withLock {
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
    suspend fun <T : Any> deleteAll(entityType: String) = mutexFor(entityType).withLock {
        withContext(Dispatchers.IO) {
            entityDir(entityType).listFiles()?.forEach { it.delete() }
            val flow = getCacheFlow<T>(entityType)
            flow.value = emptyMap()
        }
    }
}
