package io.github.nitsuya.aa.display.xposed.audio

import android.media.AudioFormat

/**
 * AAP 媒体音频的线格式。
 *
 * 采集侧（system_server [SystemAudioCapture]）与 App 侧（`AapAudioEgress` / `AudioPullRing`）
 * 都只读这里的数字，避免 SETUP 声明的格式与环里实际 PCM 漂移（漂移 = 车机静音）。
 *
 * 第一阶段只做 MEDIA：48 kHz stereo s16。GUIDANCE / SYSTEM 的独立通道后续再加。
 */
internal object AudioTapFormats {
    const val MEDIA_SAMPLE_RATE = 48_000
    const val MEDIA_CHANNEL_MASK = AudioFormat.CHANNEL_IN_STEREO
    const val MEDIA_CHANNELS = 2

    /** s16：每毫秒 48000 × 2 × 2 / 1000 = 192 字节。 */
    const val MEDIA_BYTES_PER_MS = MEDIA_SAMPLE_RATE * MEDIA_CHANNELS * 2 / 1000

    /** 采集环硬上限 ~200 ms；更久的内容只会变成固定 A/V 滞后。 */
    const val MEDIA_RING_BYTES = MEDIA_BYTES_PER_MS * 200

    /** drop-to-live 水位：超过 60 ms 积压就裁到 20 ms。 */
    const val LIVE_HIGH_MS = 60
    const val LIVE_LOW_MS = 20
    const val MEDIA_HIGH_WATERMARK_BYTES = MEDIA_BYTES_PER_MS * LIVE_HIGH_MS
    const val MEDIA_LOW_WATERMARK_BYTES = MEDIA_BYTES_PER_MS * LIVE_LOW_MS

    /** 一次读 20 ms。 */
    const val MEDIA_READ_BYTES = MEDIA_BYTES_PER_MS * 20
}
