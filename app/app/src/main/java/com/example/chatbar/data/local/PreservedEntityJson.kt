package com.example.chatbar.data.local

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.IdentityHashMap
import java.security.MessageDigest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.*

/** A representation edit, not a merge of a replacement into the previous object.
 * Caller must hold the record lock, stage output, decode it, then publish atomically.
 * Unknown values stay file spans: even a large unowned string/array is not buffered.
 */
@OptIn(ExperimentalSerializationApi::class)
internal object PreservedEntityJson {
    fun <T> rewrite(source: File, output: OutputStream, current: T, planned: T,
                    serializer: KSerializer<T>, json: Json, checkActive: () -> Unit = {}) =
        rewriteWithRemappedItemIds(source, output, current, planned, serializer, json, emptyMap(), checkActive = checkActive)

    fun <T> rewriteWithRemappedItemIds(source: File, output: OutputStream, current: T, planned: T,
                    serializer: KSerializer<T>, json: Json,
                    remappedItemIds: Map<String, List<Pair<String, String>>>,
                    materializeAbsentFields: Boolean = false,
                    itemOrigins: EntityItemOrigins? = null, checkActive: () -> Unit = {}) {
        checkActive()
        if (itemOrigins != null) require(rawHash(source, checkActive) == itemOrigins.source.rawSha256) {
            "编辑来源版本已变化，原记录已保留"
        }
        val before = json.encodeToJsonElement(serializer, current)
        val after = json.encodeToJsonElement(serializer, planned)
        val validationAfter = validationView(after, planned, serializer, json, itemOrigins?.arrays.orEmpty())
        val node = Parser(source, json, checkActive).use { it.root(serializer.descriptor) }
        RandomAccessFile(source, "r").use { file ->
            val render = Renderer(file, output, json, checkActive, remappedItemIds, materializeAbsentFields,
                itemOrigins?.arrays.orEmpty())
            render.validateOrigins(node, serializer.descriptor, before, validationAfter, after)
            render.copy(0, node.start)
            render.value(node, serializer.descriptor, before, after)
            render.copy(node.end, file.length())
        }
    }

    /** Compare unowned payload at declared structural paths, independently of
     * migration-owned IDs/timestamps. No field-name or embedded-string ID guesses. */
    fun unownedFingerprint(source: File, descriptor: SerialDescriptor, json: Json,
                           checkActive: () -> Unit = {}): String =
        unownedFingerprintIgnoringPaths(source, descriptor, json, emptySet(), checkActive)

    /** Keep the original callback/trailing-lambda API intact. Path exclusions are
     * an explicit separate operation used by declared payload wrapper witnesses. */
    fun unownedFingerprintIgnoringPaths(source: File, descriptor: SerialDescriptor, json: Json,
        ignoredPaths: Set<String>, checkActive: () -> Unit = {}): String {
        val root = Parser(source, json, checkActive).use { it.root(descriptor) }
        return unownedNodeFingerprint(root, source, json, checkActive, ignoredPaths)
    }

    /** Same unowned-byte contract, relative to each declared array item.
     * Parse once; no DTO/body matching and no buffering of opaque values. */
    fun unownedArrayItemFingerprints(source: File, field: String, descriptor: SerialDescriptor,
                                    json: Json, checkActive: () -> Unit = {}): List<String> {
        val index = descriptor.getElementIndex(field)
        require(index >= 0 && descriptor.getElementDescriptor(index).kind == StructureKind.LIST)
        val root = Parser(source, json, checkActive).use { it.root(descriptor) }
        val fields = requireNotNull(root.members).filter { it.logical == field }
        require(fields.size <= 1) { "来源数组字段不唯一" }
        val member = fields.singleOrNull() ?: return emptyList()
        return requireNotNull(member.value.items).map { unownedNodeFingerprint(it, source, json, checkActive) }
    }

    /** Declared scalar tokens which a representation-consuming migration must
     * retain. Field order/formatting is not identity; duplicate occurrences at
     * one declared path remain an ordered list, never last-value-wins. */
    fun retainedScalarFingerprints(source: File, descriptor: SerialDescriptor, json: Json,
                                   ignoredPaths: Set<String>, checkActive: () -> Unit = {}): Map<String, List<String>>? {
        val root = Parser(source, json, checkActive).use { it.root(descriptor) }
        // A logical path is proof only when every declared ancestor member is
        // unique. Unknown members remain opaque spans; repeated item IDs are
        // values at distinct array indices, not duplicate object members.
        fun unambiguous(node: Node): Boolean {
            checkActive()
            val seen = mutableSetOf<String>()
            node.members?.forEach { member ->
                member.logical?.let { key ->
                    if (!seen.add(key) || !unambiguous(member.value)) return false
                }
            }
            node.items?.forEach { if (!unambiguous(it)) return false }
            return true
        }
        if (!unambiguous(root)) return null
        val values = linkedMapOf<String, MutableList<String>>()
        RandomAccessFile(source, "r").use { file ->
            fun record(node: Node, path: String, emptyContainer: String? = null) {
                val digest = MessageDigest.getInstance("SHA-256")
                if (emptyContainer != null) digest.update(emptyContainer.toByteArray(Charsets.UTF_8))
                else {
                    val sink = object : OutputStream() {
                        override fun write(value: Int) { digest.update(value.toByte()) }
                        override fun write(bytes: ByteArray, offset: Int, length: Int) { digest.update(bytes, offset, length) }
                    }
                    Renderer(file, sink, json, checkActive).copy(node.start, node.end)
                }
                values.getOrPut(path) { mutableListOf() } += digest.digest().joinToString("") { "%02x".format(it) }
            }
            fun visit(node: Node, path: String) {
                checkActive()
                if (path in ignoredPaths) return
                val members = node.members
                val items = node.items
                if (members != null) {
                    if (members.isEmpty()) record(node, path, "empty-object")
                    else members.forEach { member ->
                        member.logical?.let { visit(member.value, path + "/" + pointer(it)) }
                    }
                } else if (items != null) {
                    if (items.isEmpty()) record(node, path, "empty-array")
                    else items.forEachIndexed { index, item -> visit(item, "$path/$index") }
                } else record(node, path)
            }
            visit(root, "")
        }
        return values.mapValues { it.value.toList() }
    }


    private fun unownedNodeFingerprint(root: Node, source: File, json: Json, checkActive: () -> Unit,
        ignoredPaths: Set<String> = emptySet()): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val sink = object : OutputStream() {
            override fun write(value: Int) { digest.update(value.toByte()) }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { digest.update(bytes, offset, length) }
        }
        fun frame(value: Long) { for (shift in 56 downTo 0 step 8) digest.update((value ushr shift).toByte()) }
        RandomAccessFile(source, "r").use { file ->
            val renderer = Renderer(file, sink, json, checkActive)
            fun visit(node: Node, path: String) {
                checkActive()
                if (path in ignoredPaths) return
                node.members?.forEach { member ->
                    if (member.logical == null) {
                        val bytes = path.toByteArray(Charsets.UTF_8)
                        frame(bytes.size.toLong()); digest.update(bytes)
                        frame(member.keyEnd - member.keyStart); renderer.copy(member.keyStart, member.keyEnd)
                        frame(member.value.end - member.value.start); renderer.copy(member.value.start, member.value.end)
                    } else visit(member.value, path + "/" + pointer(member.logical))
                }
                node.items?.forEachIndexed { index, item -> visit(item, "$path/$index") }
            }
            visit(root, "")
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun pointer(value: String) = value.replace("~", "~0").replace("/", "~1")

    fun rawHash(source: File, checkActive: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        source.inputStream().buffered().use { input ->
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        checkActive()
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun copyField(source: File, field: String, descriptor: SerialDescriptor,
                  output: OutputStream, json: Json, checkActive: () -> Unit = {}) {
        checkActive()
        val root = Parser(source, json, checkActive).use { it.root(descriptor) }
        val fields = requireNotNull(root.members).filter { it.logical == field || it.name == field }
        require(fields.size == 1) { "原字段不唯一或缺失，原记录已保留" }
        RandomAccessFile(source, "r").use { file ->
            Renderer(file, output, json, checkActive).copy(fields.single().value.start, fields.single().value.end)
        }
    }

    /** Substitute one declared field with an already rendered representation.
     * Both inputs are parsed, opaque values remain bounded file copies, and the
     * caller still validates the complete staged DTO before atomic publication. */
    fun replaceField(source: File, field: String, descriptor: SerialDescriptor,
                     replacement: File, output: OutputStream, json: Json,
                     checkActive: () -> Unit = {}) {
        checkActive()
        val root = Parser(source, json, checkActive).use { it.root(descriptor) }
        val matches = requireNotNull(root.members).filter { it.logical == field }
        require(matches.size == 1) { "待替换字段不是唯一的已声明字段，原件未修改" }
        val member = matches.single()
        Parser(replacement, json, checkActive).use { it.root(requireNotNull(member.descriptor)) }
        RandomAccessFile(source, "r").use { file ->
            val renderer = Renderer(file, output, json, checkActive)
            renderer.copy(0, member.value.start)
            val buffer = ByteArray(65536)
            replacement.inputStream().buffered().use { input ->
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
            renderer.copy(member.value.end, file.length())
        }
        checkActive()
    }

    private data class Field(val logical: String, val descriptor: SerialDescriptor)
    private data class Member(val name: String?, val logical: String?, val keyStart: Long,
                              val keyEnd: Long, val descriptor: SerialDescriptor?, val value: Node)
    private data class Node(val start: Long, val end: Long,
                            val members: List<Member>? = null, val items: List<Node>? = null) {
        fun hasUnknown(): Boolean = members?.any { it.logical == null || it.value.hasUnknown() } == true ||
            items?.any { it.hasUnknown() } == true
    }

    private class Parser(source: File, val json: Json, val checkActive: () -> Unit = {}) : AutoCloseable {
        private val input: InputStream = BufferedInputStream(source.inputStream(), 65536)
        private var next = input.read()
        private var position = 0L
        private var utf8Remaining = 0
        private var utf8Min = 0x80
        private var utf8Max = 0xbf
        private val fields = IdentityHashMap<SerialDescriptor, Map<String, Field>>()
        override fun close() = input.close()
        private fun take(): Int {
            val b = next
            require(b >= 0) { "JSON 意外结束，原记录已保留" }
            if (utf8Remaining > 0) {
                require(b in utf8Min..utf8Max) { "JSON UTF-8 损坏，原记录已保留" }
                utf8Remaining--; utf8Min = 0x80; utf8Max = 0xbf
            } else when (b) {
                in 0..0x7f -> Unit
                in 0xc2..0xdf -> utf8Remaining = 1
                0xe0 -> { utf8Remaining = 2; utf8Min = 0xa0 }
                in 0xe1..0xec, in 0xee..0xef -> utf8Remaining = 2
                0xed -> { utf8Remaining = 2; utf8Max = 0x9f }
                0xf0 -> { utf8Remaining = 3; utf8Min = 0x90 }
                in 0xf1..0xf3 -> utf8Remaining = 3
                0xf4 -> { utf8Remaining = 3; utf8Max = 0x8f }
                else -> throw IllegalArgumentException("JSON UTF-8 损坏，原记录已保留")
            }
            next = input.read(); position++
            if (position % 65536L == 0L) checkActive()
            return b
        }
        private fun spaces() { while (next == 32 || next == 9 || next == 10 || next == 13) take() }
        private fun expect(c: Char) { require(next == c.code); take() }
        private fun field(descriptor: SerialDescriptor, name: String?): Field? {
            if (name == null) return null
            if (descriptor.kind == StructureKind.MAP) return Field(name, descriptor.getElementDescriptor(1))
            if (descriptor.kind != StructureKind.CLASS && descriptor.kind != StructureKind.OBJECT) return null
            val map = fields.getOrPut(descriptor) {
                buildMap {
                    for (i in 0 until descriptor.elementsCount) {
                        val logical = descriptor.getElementName(i)
                        val value = Field(logical, descriptor.getElementDescriptor(i))
                        put(logical, value)
                        descriptor.getElementAnnotations(i).filterIsInstance<JsonNames>().forEach { a ->
                            a.names.forEach { alias -> put(alias, value) }
                        }
                    }
                }
            }
            return map[name]
        }
        private fun string(capture: Boolean): String? {
            val bytes = if (capture) ByteArrayOutputStream() else null
            var bounded = capture
            fun consume(): Int = take().also { b ->
                if (bounded && bytes!!.size() < 65536) bytes.write(b) else bounded = false
            }
            require(next == '"'.code); consume()
            while (next != '"'.code) {
                require(next >= 32)
                if (consume() == '\\'.code) {
                    val escape = consume()
                    require(escape.toChar() in "\"\\/bfnrtu")
                    if (escape == 'u'.code) repeat(4) {
                        require(next.toChar().digitToIntOrNull(16) != null); consume()
                    }
                }
            }
            consume()
            return if (bounded) json.decodeFromString(String.serializer(), bytes!!.toString("UTF-8")) else null
        }
        private fun literal(s: String) { s.forEach { expect(it) } }
        private fun number() {
            if (next == '-'.code) take()
            if (next == '0'.code) take() else {
                require(next in '1'.code..'9'.code)
                while (next in '0'.code..'9'.code) take()
            }
            if (next == '.'.code) {
                take(); require(next in '0'.code..'9'.code)
                while (next in '0'.code..'9'.code) take()
            }
            if (next == 'e'.code || next == 'E'.code) {
                take(); if (next == '+'.code || next == '-'.code) take()
                require(next in '0'.code..'9'.code)
                while (next in '0'.code..'9'.code) take()
            }
        }
        private fun skip() {
            // Unknown payload may be deeply nested. Do not impose a new depth
            // limit or recurse on the JVM stack just to preserve its bytes.
            class Frame(val objectValue: Boolean, var state: Int = 0)
            val stack = ArrayDeque<Frame>()
            fun value() {
                spaces()
                when (next) {
                    '{'.code -> { take(); stack.addLast(Frame(true)) }
                    '['.code -> { take(); stack.addLast(Frame(false)) }
                    '"'.code -> string(false)
                    't'.code -> literal("true")
                    'f'.code -> literal("false")
                    'n'.code -> literal("null")
                    else -> number()
                }
            }
            value()
            while (stack.isNotEmpty()) {
                spaces()
                val frame = stack.last()
                val end = if (frame.objectValue) '}' else ']'
                if (frame.state == 1) {
                    if (next == ','.code) { take(); frame.state = 2 }
                    else { expect(end); stack.removeLast() }
                } else if (frame.state == 0 && next == end.code) {
                    take(); stack.removeLast()
                } else {
                    if (frame.objectValue) { string(false); spaces(); expect(':') }
                    frame.state = 1
                    value()
                }
            }
        }
        private fun node(descriptor: SerialDescriptor?, depth: Int): Node {
            require(depth <= 128); spaces(); val start = position
            if (next == '{'.code && descriptor != null && descriptor.kind in
                listOf(StructureKind.CLASS, StructureKind.OBJECT, StructureKind.MAP)) {
                take(); spaces(); val members = mutableListOf<Member>()
                if (next != '}'.code) while (true) {
                    val keyStart = position; val name = string(true); val keyEnd = position
                    spaces(); expect(':'); val field = field(descriptor, name)
                    val value = node(field?.descriptor, depth + 1)
                    members += Member(name, field?.logical, keyStart, keyEnd, field?.descriptor, value)
                    spaces(); if (next != ','.code) break
                    take(); spaces()
                }
                expect('}'); return Node(start, position, members = members)
            }
            if (next == '['.code && descriptor?.kind == StructureKind.LIST) {
                take(); spaces(); val items = mutableListOf<Node>()
                if (next != ']'.code) while (true) {
                    items += node(descriptor.getElementDescriptor(0), depth + 1)
                    spaces(); if (next != ','.code) break
                    take(); spaces()
                }
                expect(']'); return Node(start, position, items = items)
            }
            skip(); return Node(start, position)
        }
        fun root(descriptor: SerialDescriptor): Node {
            val result = node(descriptor, 0); spaces()
            require(next == -1 && utf8Remaining == 0)
            return result
        }
    }

    private class OriginBranch {
        var owns = false
        val children = linkedMapOf<String, OriginBranch>()
    }

    private fun originBranch(paths: Collection<String>): OriginBranch = OriginBranch().also { root ->
        for (path in paths) {
            require(path.isEmpty() || path.startsWith('/')) { "条目来源路径无效" }
            var branch = root
            val tokens = if (path.isEmpty()) emptyList() else path.substring(1).split('/')
            for (raw in tokens) {
                var index = 0
                while (index < raw.length) {
                    if (raw[index] == '~') {
                        require(index + 1 < raw.length && raw[index + 1] in "01") { "条目来源路径转义无效" }
                        index += 2
                    } else index++
                }
                val key = raw.replace("~1", "/").replace("~0", "~")
                branch = branch.children.getOrPut(key) { OriginBranch() }
            }
            branch.owns = true
        }
    }

    private fun declaredChild(descriptor: SerialDescriptor, key: String): SerialDescriptor =
        if (descriptor.kind == StructureKind.MAP) descriptor.getElementDescriptor(1)
        else {
            require(descriptor.kind in listOf(StructureKind.CLASS, StructureKind.OBJECT)) { "来源路径没有对应的声明字段" }
            val index = descriptor.getElementIndex(key)
            require(index >= 0) { "来源路径没有对应的声明字段" }
            descriptor.getElementDescriptor(index)
        }

    private fun arrayIndex(key: String, size: Int): Int {
        val index = key.toIntOrNull()
        require(index != null && index >= 0 && index.toString() == key && index < size) { "来源路径没有对应的计划条目" }
        return index
    }

    /** A validation-only view restores a logically empty optional array that an
     * EncodeDefault.NEVER serializer omitted. The original serializer must prove
     * that adding it changes no modeled value. The real output keeps its omission.
     */
    private fun <T> validationView(after: JsonElement, planned: T, serializer: KSerializer<T>,
                                   json: Json, origins: Map<String, List<Int?>>): JsonElement {
        val emptyPaths = origins.filterValues { it.isEmpty() }.keys
        if (emptyPaths.isEmpty()) return after
        val root = originBranch(emptyPaths)
        var inserted = false
        fun inject(descriptor: SerialDescriptor, value: JsonElement?, branch: OriginBranch): JsonElement? {
            var result = value
            if (branch.owns) {
                require(descriptor.kind == StructureKind.LIST) { "来源证明必须对应声明列表" }
                if (result == null) { result = JsonArray(emptyList()); inserted = true }
            }
            if (branch.children.isEmpty()) return result
            return when (descriptor.kind) {
                StructureKind.CLASS, StructureKind.OBJECT, StructureKind.MAP -> {
                    val objectValue = result as? JsonObject ?: if (result == null) JsonObject(emptyMap())
                        else throw IllegalArgumentException("来源路径没有对应的计划对象")
                    val fields = objectValue.toMutableMap()
                    for ((key, child) in branch.children) {
                        val next = inject(declaredChild(descriptor, key), objectValue[key], child)
                        if (next != null) fields[key] = next
                    }
                    JsonObject(fields)
                }
                StructureKind.LIST -> {
                    val array = result as? JsonArray ?: throw IllegalArgumentException("来源路径没有对应的计划列表")
                    val items = array.toMutableList()
                    for ((key, child) in branch.children) {
                        val index = arrayIndex(key, items.size)
                        items[index] = requireNotNull(inject(descriptor.getElementDescriptor(0), items[index], child))
                    }
                    JsonArray(items)
                }
                else -> throw IllegalArgumentException("来源路径不能穿过该声明值")
            }
        }
        val result = requireNotNull(inject(serializer.descriptor, after, root))
        if (inserted) require(json.decodeFromJsonElement(serializer, result) == planned) {
            "省略字段并非逻辑空列表，原记录已保留"
        }
        return result
    }

    /** Shared by validation and rendering; content equality is never evidence
     * for a changed unowned item without a declared stable ID or explicit origin.
     */
    private fun sourceIndices(nodes: List<Node>, descriptor: SerialDescriptor, before: JsonArray,
                              after: JsonArray, origins: List<Int?>?, checkActive: () -> Unit,
                              remapping: List<Pair<String, String>>? = null): List<Int?> {
        require(nodes.size == before.size) { "原列表与已建模来源不一致" }
        if (remapping != null) {
            require(origins == null && remapping.size == before.size && before.size == after.size) {
                "复制对应与条目来源意图不一致"
            }
            before.forEachIndexed { index, item ->
                checkActive()
                val old = item as? JsonObject ?: error("复制来源条目缺少身份")
                val next = after[index] as? JsonObject ?: error("复制目标条目缺少身份")
                val (from, to) = remapping[index]
                require(old["id"] == JsonPrimitive(from) && next["id"] == JsonPrimitive(to))
                require(old - "id" == next - "id") { "复制映射与已建模内容不符" }
            }
            return before.indices.map { it }
        }
        val identifiable = descriptor.kind in listOf(StructureKind.CLASS, StructureKind.OBJECT) &&
            (0 until descriptor.elementsCount).any { descriptor.getElementName(it) == "id" }
        if (origins != null) {
            require(origins.size == after.size) { "条目来源数量不一致" }
            val retained = origins.filterNotNull()
            require(retained.size == retained.distinct().size && retained.all { it in before.indices }) {
                "条目来源重复或越界，原记录已保留"
            }
            if (identifiable) origins.forEachIndexed { index, source ->
                checkActive()
                if (source != null) require((before[source] as? JsonObject)?.get("id") ==
                    (after[index] as? JsonObject)?.get("id")) { "编辑条目不能借用其他身份的来源" }
            }
            return origins
        }
        if (!identifiable && nodes.any { it.hasUnknown() }) {
            require(after.isEmpty() || before == after) { "无声明身份的条目来源无法确认，原记录已保留" }
            return after.indices.map { it }
        }
        val byId = if (identifiable) before.indices.groupBy { (before[it] as? JsonObject)?.get("id") } else emptyMap()
        val afterById = if (identifiable) after.groupBy { (it as? JsonObject)?.get("id") } else emptyMap()
        val unchangedGroups = byId.filter { (id, indices) ->
            val survivors = afterById[id].orEmpty()
            if ((indices.size < 2 && survivors.size < 2) || indices.none { nodes[it].hasUnknown() }) return@filter false
            require(survivors.isEmpty() || survivors == indices.map { before[it] }) { "重复身份条目的来源无法确认，原记录已保留" }
            survivors.isNotEmpty()
        }
        val offsets = mutableMapOf<JsonElement?, Int>()
        val used = mutableSetOf<Int>()
        return after.map { item ->
            checkActive()
            val id = (item as? JsonObject)?.get("id")
            val candidates = if (identifiable && id != null) byId[id].orEmpty() else before.indices.toList()
            val group = unchangedGroups[id]
            val match = if (group != null) {
                val offset = offsets.getOrDefault(id, 0); offsets[id] = offset + 1; group[offset]
            } else if (identifiable && candidates.size == 1 && candidates.single() !in used) candidates.single()
            else candidates.filter { it !in used && before[it] == item }.singleOrNull()
            if (match != null) used += match
            else require(candidates.none { nodes[it].hasUnknown() }) { "无法证明条目与原扩展字段的归属，原记录已保留" }
            match
        }
    }

    private class Renderer(val file: RandomAccessFile, val output: OutputStream, val json: Json,
                           val checkActive: () -> Unit = {},
                           val remappedItemIds: Map<String, List<Pair<String, String>>> = emptyMap(),
                           val materializeAbsentFields: Boolean = false,
                           val itemOrigins: Map<String, List<Int?>> = emptyMap()) {
        private val buffer = ByteArray(65536)
        private val originsTree = originBranch(itemOrigins.keys)
        private val originAncestors = buildSet {
            for (path in itemOrigins.keys) {
                add(path)
                var end = path.lastIndexOf('/')
                while (end >= 0) { add(path.substring(0, end)); end = path.lastIndexOf('/', end - 1) }
            }
        }
        fun validateOrigins(root: Node, descriptor: SerialDescriptor, before: JsonElement,
                            validationAfter: JsonElement, encodedAfter: JsonElement) {
            val validated = mutableSetOf<String>()
            fun visit(node: Node?, type: SerialDescriptor, old: JsonElement?, next: JsonElement,
                      encoded: JsonElement?, branch: OriginBranch, path: String) {
                checkActive()
                if (branch.owns) require(type.kind == StructureKind.LIST && next is JsonArray) { "来源证明必须对应计划中的声明列表" }
                if (!branch.owns && branch.children.isEmpty()) return
                when {
                    next is JsonObject && type.kind in listOf(StructureKind.CLASS, StructureKind.OBJECT, StructureKind.MAP) -> {
                        val fields = node?.members.orEmpty().filter { it.logical != null }.groupBy { it.logical }
                        for ((key, child) in branch.children) {
                            val matches = fields[key].orEmpty()
                            require(matches.size <= 1) { "原字段来源不唯一，原记录已保留" }
                            val value = next[key] ?: throw IllegalArgumentException("来源路径没有对应的计划字段")
                            visit(matches.singleOrNull()?.value, declaredChild(type, key), (old as? JsonObject)?.get(key),
                                value, (encoded as? JsonObject)?.get(key), child, path + "/" + pointer(key))
                        }
                    }
                    next is JsonArray && type.kind == StructureKind.LIST -> {
                        val previous = old as? JsonArray ?: JsonArray(emptyList())
                        val actual = encoded as? JsonArray ?: next
                        val indices = sourceIndices(node?.items.orEmpty(), type.getElementDescriptor(0), previous,
                            actual, itemOrigins[path], checkActive, remappedItemIds[path])
                        if (branch.owns) validated += path
                        for ((key, child) in branch.children) {
                            val index = arrayIndex(key, next.size)
                            val source = indices[index]
                            visit(source?.let { node?.items?.get(it) }, type.getElementDescriptor(0),
                                source?.let { previous[it] }, next[index], (encoded as? JsonArray)?.get(index),
                                child, "$path/$index")
                        }
                    }
                    else -> throw IllegalArgumentException("来源路径没有对应的声明容器")
                }
            }
            if (itemOrigins.isNotEmpty()) visit(root, descriptor, before, validationAfter, encodedAfter, originsTree, "")
            require(validated == itemOrigins.keys) { "部分条目来源没有对应的已建模列表，原记录已保留" }
        }
        fun copy(start: Long, end: Long) {
            file.seek(start); var remaining = end - start
            require(remaining >= 0)
            while (remaining > 0) {
                checkActive()
                val count = file.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                require(count > 0) { "原文件在改写期间变化，未发布结果" }
                output.write(buffer, 0, count); remaining -= count
            }
        }
        private fun literal(value: JsonElement) {
            checkActive()
            json.encodeToStream(JsonElement.serializer(), value, output)
        }

        fun value(node: Node, descriptor: SerialDescriptor, before: JsonElement?, after: JsonElement, path: String = "") {
            if (path !in originAncestors && before == after &&
                (!materializeAbsentFields || (node.members == null && node.items == null))) {
                copy(node.start, node.end); return
            }
            if (node.members != null && before is JsonObject && after is JsonObject) {
                output.write('{'.code); var count = 0; val seen = mutableSetOf<String>()
                fun comma() { if (count++ > 0) output.write(','.code) }
                for (member in node.members) {
                    val key = member.logical
                    if (key == null) { comma(); copy(member.keyStart, member.value.end); continue }
                    seen += key
                    val oldValue = before[key]; val newValue = after[key]
                    if (path + "/" + pointer(key) !in originAncestors &&
                        oldValue == newValue && (!materializeAbsentFields || newValue == null)) {
                        comma(); copy(member.keyStart, member.value.end)
                    }
                    else if (newValue != null) {
                        comma(); copy(member.keyStart, member.keyEnd); output.write(':'.code)
                        value(member.value, requireNotNull(member.descriptor), oldValue, newValue, path + "/" + pointer(key))
                    }
                }
                for ((key, newValue) in after) if (key !in seen && (materializeAbsentFields || before[key] != newValue)) {
                    comma(); literal(JsonPrimitive(key)); output.write(':'.code); literal(newValue)
                }
                output.write('}'.code); return
            }
            if (node.items != null && before is JsonArray && after is JsonArray) {
                require(node.items.size == before.size)
                val itemDescriptor = descriptor.getElementDescriptor(0)
                val indices = sourceIndices(node.items, itemDescriptor, before, after,
                    itemOrigins[path], checkActive, remappedItemIds[path])
                output.write('['.code)
                after.forEachIndexed { index, item ->
                    if (index > 0) output.write(','.code)
                    val source = indices[index]
                    if (source == null) literal(item)
                    else value(node.items[source], itemDescriptor, before[source], item, "$path/$index")
                }
                output.write(']'.code); return
            }
            literal(after)
        }
    }
}
