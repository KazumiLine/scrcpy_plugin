#pragma once

// PCM 注入泵：獨立 reader 線程把 pipe/socket fd 讀空，寫入容量約 80ms 的 ring buffer，
// 滿時丟最舊（frame 對齊）。音訊 callback 只做非阻塞讀取；AAudio 阻塞 read 路徑
// 可選擇等待資料，但等待上限受 timeout 與 kMaxBlockingWaitMs 限制。
//
// 本檔不依賴 Android / shadowhook，可在 host 上直接編譯測試。

#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <thread>
#include <vector>

namespace glass {

class PcmPump {
public:
    // ring buffer 目標長度（毫秒），規格 60–100ms。
    static constexpr int32_t kRingMs = 80;
    // 阻塞 read 路徑最多等待多久（毫秒）。
    static constexpr int32_t kMaxBlockingWaitMs = 100;
    // reader poll 逾時（毫秒），決定 stop 的最長反應時間。
    static constexpr int32_t kPollTimeoutMs = 20;

    struct Format {
        int32_t sample_rate = 48000;
        int32_t channels = 1;
    };

    PcmPump() = default;
    ~PcmPump();
    PcmPump(const PcmPump&) = delete;
    PcmPump& operator=(const PcmPump&) = delete;

    /**
     * 設定 PCM 來源 fd。pump 接手 fd 的所有權：舊 fd 會在舊 reader 線程完全退出後 close。
     * fd < 0 表示清除來源。相同 fd 重複設定只更新格式。
     * 只能由控制線程呼叫（不可從音訊 callback 呼叫）。
     */
    void set_fd(int fd, int32_t sample_rate, int32_t channels);

    /** 目前是否有來源 fd。 */
    bool has_source() const { return active_.load(std::memory_order_acquire); }

    Format format() const;

    /**
     * 非阻塞取出最多 want_bytes（會向下對齊 frame）。
     * 回傳實際取出的 bytes；沒有資料、來源不存在、或鎖被占用時回 0。
     * 絕不等待、不做 I/O。
     */
    size_t pop_nonblocking(uint8_t* dst, size_t want_bytes);

    /**
     * 阻塞 read 路徑用：ring 為空時最多等待 max_wait_ms，直到有資料、來源結束或被切換。
     * 回傳取出的 bytes（可能少於 want_bytes）。
     */
    size_t pop_blocking(uint8_t* dst, size_t want_bytes, int32_t max_wait_ms);

    /**
     * 開錄清舊資料：丟掉 ring 內所有已緩衝資料，並要求 reader 線程把 fd 內
     * 目前可讀的資料也丟掉（reader 在下一輪 poll 前完成，通常 < 1ms）。
     * 不阻塞呼叫端。
     */
    void discard_stale();

    // ---- 測試/診斷用 ----
    size_t buffered_bytes() const;
    size_t capacity_bytes() const;
    uint64_t dropped_bytes() const { return dropped_bytes_.load(std::memory_order_relaxed); }
    bool reader_running() const { return reader_running_.load(std::memory_order_acquire); }
    bool source_eof() const { return eof_.load(std::memory_order_acquire); }

    static size_t capacity_for(int32_t sample_rate, int32_t channels, int32_t ms = kRingMs);

private:
    void stop_reader_locked();          // 需持有 control_mutex_
    void reader_loop(int fd, uint64_t generation);
    size_t frame_bytes_locked() const;
    void push_locked(const uint8_t* src, size_t n);
    size_t pop_locked(uint8_t* dst, size_t want_bytes);
    void reset_ring_locked(int32_t sample_rate, int32_t channels);

    mutable std::mutex control_mutex_;  // 序列化 set_fd / reader 生命週期
    std::thread reader_;
    std::atomic<bool> stop_{false};
    std::atomic<bool> reader_running_{false};
    std::atomic<bool> active_{false};
    std::atomic<bool> eof_{false};
    std::atomic<uint64_t> generation_{0};
    int fd_ = -1;

    mutable std::mutex ring_mutex_;
    std::condition_variable ring_cv_;
    std::vector<uint8_t> ring_;
    size_t head_ = 0;
    size_t size_ = 0;
    size_t frame_bytes_ = 2;
    int32_t sample_rate_ = 48000;
    int32_t channels_ = 1;
    std::vector<uint8_t> partial_;       // reader 專用：不足一個 frame 的尾巴

    std::atomic<uint64_t> dropped_bytes_{0};
    std::atomic<bool> discard_fd_requested_{false};
};

}  // namespace glass
