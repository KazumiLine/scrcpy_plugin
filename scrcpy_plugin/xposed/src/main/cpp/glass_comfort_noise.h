#pragma once

// 極低音量舒適噪音（comfort noise），header-only，不依賴 Android，可在 host 上直接測試。
// 舒适噪声幅度：±8 LSB ≈ -72 dBFS，人耳不可闻，但足以让下游 App 的 VAD 判定"有信号"。
// 与 Kotlin 侧 io.mo.glassmic.core.audio.ComfortNoise / app 侧 ComfortNoiseSource 保持一致。
// 纯数字 0 是"死麦"特征，微信等录音端持续读到全 0 会判"无音频输入/麦克风被占用"而中断录音；
// 因此 SILENCE 決策與 FILE 注入時的 underrun / 部分資料補位都改填舒適噪音。

#include <cstdint>
#include <cstring>

namespace glass {

enum class ComfortFmt : int32_t {
    I16 = 0,
    FLOAT = 1,
    I32 = 2,
    I24_PACKED = 3,
    UNKNOWN = 4,
};

static constexpr int32_t kComfortAmplitude = 8;

// 轻量 xorshift32，仅用于生成极低电平噪声，无需密码学质量。每线程独立种子。
inline int32_t next_comfort_sample() {
    static thread_local uint32_t s =
        0x9E3779B9u ^ static_cast<uint32_t>(reinterpret_cast<uintptr_t>(&s));
    s ^= s << 13; s ^= s >> 17; s ^= s << 5;
    return static_cast<int32_t>(s % (2u * kComfortAmplitude + 1u)) - kComfortAmplitude;
}

inline int32_t comfort_bytes_per_sample(ComfortFmt fmt) {
    switch (fmt) {
        case ComfortFmt::I16:        return 2;
        case ComfortFmt::FLOAT:      return 4;
        case ComfortFmt::I32:        return 4;
        case ComfortFmt::I24_PACKED: return 3;
        default:                     return 2;
    }
}

// 用舒适噪声填满 numFrames 帧（channels 聲道）。
// 按各 PCM 格式把 16bit 域的低电平样本换算写入（换算方式与 convert_and_write 一致）。
// 無鎖、無 I/O、無配置，耗時與樣本數成正比（微秒級）。
inline void fill_comfort_noise(
    void* buffer, ComfortFmt fmt, int32_t channels, int32_t numFrames
) {
    if (!buffer || numFrames <= 0 || channels <= 0) return;
    const int64_t samples = static_cast<int64_t>(numFrames) * channels;
    switch (fmt) {
        case ComfortFmt::I16: {
            auto* d = static_cast<int16_t*>(buffer);
            for (int64_t i = 0; i < samples; ++i) *d++ = static_cast<int16_t>(next_comfort_sample());
            break;
        }
        case ComfortFmt::FLOAT: {
            auto* d = static_cast<float*>(buffer);
            constexpr float kScale = 1.0f / 32768.0f;
            for (int64_t i = 0; i < samples; ++i) *d++ = next_comfort_sample() * kScale;
            break;
        }
        case ComfortFmt::I32: {
            auto* d = static_cast<int32_t*>(buffer);
            for (int64_t i = 0; i < samples; ++i) *d++ = next_comfort_sample() * 65536;  // 等同 << 16，避免負值左移
            break;
        }
        case ComfortFmt::I24_PACKED: {
            auto* d = static_cast<uint8_t*>(buffer);
            for (int64_t i = 0; i < samples; ++i) {
                int32_t v = next_comfort_sample() * 256;  // 等同 << 8，避免負值左移
                *d++ = static_cast<uint8_t>(v & 0xFF);
                *d++ = static_cast<uint8_t>((v >> 8) & 0xFF);
                *d++ = static_cast<uint8_t>((v >> 16) & 0xFF);
            }
            break;
        }
        default:
            std::memset(buffer, 0,
                        static_cast<size_t>(numFrames) * channels * comfort_bytes_per_sample(fmt));
            break;
    }
}

}  // namespace glass
