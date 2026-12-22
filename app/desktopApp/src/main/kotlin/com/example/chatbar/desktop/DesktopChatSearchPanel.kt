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
import com.example.chatbar.data.local.entity.MessageRole

@Composable
internal fun DesktopChatSearchPanel(controller: DesktopChatSearchController,
    openResult: suspend (DesktopChatSearchNavigation) -> Boolean) {
    val state by controller.state.collectAsState()
    if (!state.open) return
    DesktopModalSurface { Column(Modifier.fillMaxSize().semantics { testTag = "desktop-saved-body-search" }.background(DesktopBootstrapColors.overlay).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            SearchHeading("搜索聊天正文")
            BootstrapButton("关闭搜索", secondary = true) { controller.close() }
        }
        ActionRow {
            if (state.currentSessionId != null) BootstrapButton("当前会话", secondary = state.allSessions,
                enabled = !state.navigating) { controller.useAllSessions(false) }
            BootstrapButton("全部会话", secondary = !state.allSessions,
                enabled = !state.navigating) { controller.useAllSessions(true) }
        }
        StudioField("正文关键字", state.query, controller::editQuery)
        BootstrapButton(if (state.searching) "正在搜索…" else "搜索正文",
            enabled = !state.searching && !state.navigating) { controller.submit() }
        StatusText("搜索已保存消息的当前显示版本，不包含草稿、生成中预览或存档。")
        state.error?.let { StatusText(it, DesktopBootstrapColors.destructive) }
        state.result?.let { result ->
            StatusText("${if (result.failedSessionTitles.isEmpty()) "共" else "已读取部分共"} ${result.totalMatches} 条匹配；显示最近 ${result.hits.size} 条")
            if (result.failedSessionTitles.isNotEmpty()) StatusText("${result.failedSessionTitles.size} 个会话未能完整读取，结果不完整，请重试", DesktopBootstrapColors.warning)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(result.hits, key = { it.sessionId to it.messageId }) { hit ->
                    Column(Modifier.fillMaxWidth().background(DesktopBootstrapColors.card).padding(10.dp)) {
                        SearchHeading(hit.sessionTitle)
                        StatusText(if (hit.role == MessageRole.USER) "用户消息" else "助手消息")
                        StatusText(hit.excerpt)
                        BootstrapButton("定位到消息", secondary = true, enabled = !state.navigating) {
                            controller.navigate(hit, openResult)
                        }
                    }
                }
            }
        }
    } }
}

@Composable
private fun SearchHeading(text: String) = BasicText(text, style = TextStyle(
    color = DesktopBootstrapColors.foreground, fontSize = 17.sp, fontWeight = FontWeight.SemiBold))
