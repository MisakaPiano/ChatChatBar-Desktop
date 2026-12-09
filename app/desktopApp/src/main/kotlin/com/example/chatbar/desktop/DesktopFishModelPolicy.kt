package com.example.chatbar.desktop

import com.example.chatbar.domain.voice.FishAudioTtsModels
import java.time.LocalDate
import java.time.ZoneOffset

/** Exact model selection; errors and rate limits never change the selected billing tier. */
internal object DesktopFishModelPolicy {
    fun synthesis(modelId: String, today: LocalDate = LocalDate.now(ZoneOffset.UTC)): String {
        FishAudioTtsModels.requireKnown(modelId)
        require(modelId != FishAudioTtsModels.S2_1_PRO_FREE) {
            "旧 s2.1-pro-free 的当前价格未列明；原配置已保留，请明确选择 s3-pro-free 或付费模型"
        }
        require(modelId != FishAudioTtsModels.S1 || !today.isAfter(LocalDate.of(2026, 12, 31))) {
            "S1 已退役，服务端会转为付费 S3；请明确选择模型，未发送请求"
        }
        return modelId
    }

    fun label(modelId: String): String = when (modelId) {
        FishAudioTtsModels.S3_PRO_FREE -> "$modelId · 免费（公平使用限制）"
        FishAudioTtsModels.S2_1_PRO_FREE -> "$modelId · 旧配置，当前价格未列明"
        FishAudioTtsModels.S1 -> "$modelId · 付费，2026-12-31 退役"
        in FishAudioTtsModels.supported -> "$modelId · 付费"
        else -> "$modelId · 不可用"
    }

    fun notice(modelId: String): String = when (modelId) {
        FishAudioTtsModels.S3_PRO_FREE -> "官方免费开发档，受公平使用限制；限流或失败时不会改用付费模型。"
        FishAudioTtsModels.S2_1_PRO_FREE -> "旧 ID 仍列为 API 接受项，但当前价格未列明；配置未改写，请明确选择免费或付费档后再生成。"
        FishAudioTtsModels.S1 -> "S1 按量付费，退役后服务端会转为付费 S3；退役后本应用会停止请求，等待你明确选择。"
        in FishAudioTtsModels.supported -> "此档按量付费；聊天生成使用你保存的明确选择。音色库生成试听仅使用免费档，不自动切换。"
        else -> "模型为空或未知；不会发送请求或使用服务端默认模型，请重新选择。"
    }
}
