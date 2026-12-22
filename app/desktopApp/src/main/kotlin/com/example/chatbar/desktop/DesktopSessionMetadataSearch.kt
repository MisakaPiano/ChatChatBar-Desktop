package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.data.repository.*
import com.example.chatbar.domain.chat.PlayerRolePolicy
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class DesktopSessionTextMatch(val label: String, val excerpt: String)
internal data class DesktopSessionTextHit(val sessionId: String, val title: String,
    val fields: List<DesktopSessionTextMatch>, val fingerprint: String, val updatedAt: Long)
internal data class DesktopSessionTextSearchResult(val query: String, val hits: List<DesktopSessionTextHit>,
    val totalMatches: Long, val failedSessionTitles: List<String>)

/** Explicit visible text allowlist. Never inspects AppSettings, model credentials, extensions, paths or archives. */
internal class DesktopSessionMetadataSearch(private val chats: ChatRepository,
    private val characters: CharacterRepository, private val settings: SettingsRepository) {
    private data class Field(val label: String, val value: String)
    private suspend fun fields(session: ChatSession, player: PlayerSetting?): List<Field> {
        val card = when (val read = characters.readDurable(session.characterCardId)) {
            is JsonFileStorage.EntityReadResult.Valid -> read.value.also { require(it.id == session.characterCardId) }
            JsonFileStorage.EntityReadResult.Missing -> null
            else -> error("关联角色卡暂时无法完整读取")
        }
        return buildList {
            fun field(label: String, value: String?) { if (!value.isNullOrBlank()) add(Field(label, value)) }
            field("会话题名", session.title)
            field("会话显示题名", session.displayTitleOverride)
            field("来源角色卡", card?.name)
            field("角色卡助手名", card?.botName)
            field("角色卡作者", card?.creator)
            field("角色卡内容版本", card?.characterVersion)
            field("角色卡标签", card?.tags?.joinToString(" · "))
            field("玩家显示名", PlayerRolePolicy.name(session, card, player?.playerName))
            field("会话玩家设定", session.playerSetting)
            if (session.playerSetting.isNullOrBlank()) field("全局玩家设定", player?.globalPersona)
            field("回复语言", session.replyLanguage)
            field("扮演风格", session.roleplayStyle)
            field("补充设定", session.supplementarySetting)
            field("语音语言", session.voiceLanguage)
            field("会话图片要求", session.imagePromptPreference)
        }
    }
    private fun fingerprint(fields: List<Field>): String {
        val encoded = fields.joinToString("") { "${it.label.length}:${it.label}${it.value.length}:${it.value}" }
        return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
    private fun hit(session: ChatSession, query: String, fields: List<Field>): DesktopSessionTextHit? {
        val matching = fields.mapNotNull { field ->
            val index = field.value.indexOf(query, ignoreCase = true)
            if (index < 0) null else {
                DesktopSessionTextMatch(field.label, desktopSearchExcerpt(field.value, index, query.length, before = 35))
            }
        }
        return matching.takeIf { it.isNotEmpty() }?.let { DesktopSessionTextHit(session.id,
            session.displayTitleOverride?.takeIf(String::isNotBlank) ?: session.title, it, fingerprint(fields), session.updatedAt) }
    }
    suspend fun search(rawQuery: String, sessionId: String?): DesktopSessionTextSearchResult = withContext(Dispatchers.IO) {
        val query = rawQuery.trim()
        require(query.isNotEmpty())
        val sessions = if (sessionId == null) chats.getSessionsReadOnlyStrict() else {
            val read = chats.readSessionDurable(sessionId)
            require(read is JsonFileStorage.EntityReadResult.Valid && read.value.id == sessionId)
            listOf(read.value)
        }
        val player = settings.readExistingPlayerSetting()
        var total = 0L
        val failures = mutableListOf<String>()
        val hits = mutableListOf<DesktopSessionTextHit>()
        for (session in sessions) {
            currentCoroutineContext().ensureActive()
            try {
                hit(session, query, fields(session, player))?.let { found ->
                    total++
                    hits.add(found)
                    hits.sortWith(compareByDescending<DesktopSessionTextHit> { it.updatedAt }.thenBy { it.sessionId })
                    if (hits.size > DesktopChatBodySearch.DISPLAY_LIMIT) hits.removeAt(hits.lastIndex)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { failures.add(session.displayTitleOverride ?: session.title) }
        }
        DesktopSessionTextSearchResult(query, hits.toList(), total, failures)
    }
    suspend fun stillMatches(old: DesktopSessionTextHit, query: String): Boolean = withContext(Dispatchers.IO) {
        val read = chats.readSessionDurable(old.sessionId)
        if (read !is JsonFileStorage.EntityReadResult.Valid || read.value.id != old.sessionId) return@withContext false
        val current = hit(read.value, query, fields(read.value, settings.readExistingPlayerSetting()))
        current != null && current.fingerprint == old.fingerprint
    }
}
