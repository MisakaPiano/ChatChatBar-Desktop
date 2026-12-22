package com.example.chatbar.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight

@Composable
internal fun DesktopSessionTextSearchPanel(controller: DesktopSessionTextSearchController,
    openResult: suspend (DesktopChatSearchNavigation) -> Boolean) {
    val state by controller.state.collectAsState()
    if (!state.open) return
    DesktopModalSurface { Column(Modifier.fillMaxSize().semantics { testTag = "desktop-session-text-search" }.background(DesktopBootstrapColors.overlay).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            SessionTextSearchHeading("搜索会话资料")
            BootstrapButton("关闭搜索", secondary = true) { controller.close() }
        }
        ActionRow {
            if (state.currentSessionId != null) BootstrapButton("当前会话", secondary = state.allSessions,
                enabled = !state.navigating) { controller.useAllSessions(false) }
            BootstrapButton("全部会话", secondary = !state.allSessions,
                enabled = !state.navigating) { controller.useAllSessions(true) }
        }
        StudioField("资料关键字", state.query, controller::editQuery)
        BootstrapButton(if (state.searching) "正在搜索…" else "搜索资料",
            enabled = !state.searching && !state.navigating) { controller.submit() }
        StatusText("搜索题名、来源角色卡、玩家名与设定，以及可见的会话文本配置；结果只打开对应会话。")
        state.error?.let { StatusText(it, DesktopBootstrapColors.destructive) }
        state.result?.let { result ->
            StatusText("${if (result.failedSessionTitles.isEmpty()) "共" else "已读取部分共"} ${result.totalMatches} 个会话匹配；显示最近 ${result.hits.size} 个会话")
            if (result.failedSessionTitles.isNotEmpty()) StatusText("${result.failedSessionTitles.size} 个会话未能完整读取，结果不完整，请重试", DesktopBootstrapColors.warning)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(result.hits, key = { it.sessionId }) { hit ->
                    Column(Modifier.fillMaxWidth().background(DesktopBootstrapColors.card).padding(10.dp)) {
                        SessionTextSearchHeading(hit.title)
                        hit.fields.forEach { field -> StatusText("${field.label}：${field.excerpt}") }
                        BootstrapButton("打开会话", secondary = true, enabled = !state.navigating) {
                            controller.navigate(hit, openResult)
                        }
                    }
                }
            }
        }
    } }
}

@Composable
private fun SessionTextSearchHeading(text: String) = BasicText(text, style = TextStyle(
    color = DesktopBootstrapColors.foreground, fontSize = 17.sp, fontWeight = FontWeight.SemiBold))
