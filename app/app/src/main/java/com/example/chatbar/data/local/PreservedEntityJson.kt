package com.example.chatbar.data.local

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.IdentityHashMap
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
                    serializer: KSerializer<T>, json: Json, checkActive: () -> Unit = {}) {
        checkActive()
        val before = json.encodeToJsonElement(serializer, current)
        val after = json.encodeToJsonElement(serializer, planned)
        val node = Parser(source, json, checkActive).use { it.root(serializer.descriptor) }
        RandomAccessFile(source, "r").use { file ->
            val render = Renderer(file, output, json, checkActive)
            render.copy(0, node.start)
            render.value(node, serializer.descriptor, before, after)
            render.copy(node.end, file.length())
        }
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
        private fun skip(depth: Int) {
            require(depth <= 128); spaces()
            when (next) {
                '{'.code -> {
                    take(); spaces()
                    if (next != '}'.code) while (true) {
                        string(false); spaces(); expect(':'); skip(depth + 1); spaces()
                        if (next != ','.code) break
                        take(); spaces()
                    }
                    expect('}')
                }
                '['.code -> {
                    take(); spaces()
                    if (next != ']'.code) while (true) {
                        skip(depth + 1); spaces()
                        if (next != ','.code) break
                        take(); spaces()
                    }
                    expect(']')
                }
                '"'.code -> string(false)
                't'.code -> literal("true")
                'f'.code -> literal("false")
                'n'.code -> literal("null")
                else -> number()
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
            skip(depth); return Node(start, position)
        }
        fun root(descriptor: SerialDescriptor): Node {
            val result = node(descriptor, 0); spaces()
            require(next == -1 && utf8Remaining == 0)
            return result
        }
    }

    private class Renderer(val file: RandomAccessFile, val output: OutputStream, val json: Json,
                           val checkActive: () -> Unit = {}) {
        private val buffer = ByteArray(65536)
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
        fun value(node: Node, descriptor: SerialDescriptor, before: JsonElement?, after: JsonElement) {
            if (before == after) { copy(node.start, node.end); return }
            if (node.members != null && before is JsonObject && after is JsonObject) {
                output.write('{'.code); var count = 0; val seen = mutableSetOf<String>()
                fun comma() { if (count++ > 0) output.write(','.code) }
                for (member in node.members) {
                    val key = member.logical
                    if (key == null) { comma(); copy(member.keyStart, member.value.end); continue }
                    seen += key
                    val oldValue = before[key]; val newValue = after[key]
                    if (oldValue == newValue) { comma(); copy(member.keyStart, member.value.end) }
                    else if (newValue != null) {
                        comma(); copy(member.keyStart, member.keyEnd); output.write(':'.code)
                        value(member.value, requireNotNull(member.descriptor), oldValue, newValue)
                    }
                }
                for ((key, newValue) in after) if (key !in seen && before[key] != newValue) {
                    comma(); literal(JsonPrimitive(key)); output.write(':'.code); literal(newValue)
                }
                output.write('}'.code); return
            }
            if (node.items != null && before is JsonArray && after is JsonArray) {
                require(node.items.size == before.size)
                val itemDescriptor = descriptor.getElementDescriptor(0)
                val identifiable = itemDescriptor.kind in listOf(StructureKind.CLASS, StructureKind.OBJECT) &&
                    (0 until itemDescriptor.elementsCount).any { itemDescriptor.getElementName(it) == "id" }
                val byId = if (identifiable) before.indices.groupBy { (before[it] as? JsonObject)?.get("id") } else emptyMap()
                output.write('['.code); val used = mutableSetOf<Int>()
                after.forEachIndexed { index, item ->
                    if (index > 0) output.write(','.code)
                    val id = (item as? JsonObject)?.get("id")
                    val candidates = if (identifiable && id != null) byId[id].orEmpty() else before.indices.toList()
                    val exact = candidates.filter { it !in used && before[it] == item }
                    val match = if (identifiable && candidates.size == 1 && candidates.single() !in used)
                        candidates.single() else exact.singleOrNull()
                    if (match != null) {
                        used += match; value(node.items[match], itemDescriptor, before[match], item)
                    } else {
                        require(candidates.none { node.items[it].hasUnknown() }) {
                            "无法证明条目与原扩展字段的归属，原记录已保留"
                        }
                        literal(item)
                    }
                }
                output.write(']'.code); return
            }
            literal(after)
        }
    }
}
