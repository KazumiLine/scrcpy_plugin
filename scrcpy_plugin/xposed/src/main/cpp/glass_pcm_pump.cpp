#include "glass_pcm_pump.h"

#include <cerrno>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <unistd.h>

namespace glass {

namespace {

void set_nonblocking(int fd) {
    int flags = ::fcntl(fd, F_GETFL, 0);
    if (flags >= 0) ::fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

}  // namespace

size_t PcmPump::capacity_for(int32_t sample_rate, int32_t channels, int32_t ms) {
    if (sample_rate <= 0) sample_rate = 48000;
    if (channels <= 0) channels = 1;
    if (ms <= 0) ms = kRingMs;
    const size_t frame = static_cast<size_t>(channels) * 2u;  // PCM S16 source
    size_t frames = static_cast<size_t>(sample_rate) * static_cast<size_t>(ms) / 1000u;
    if (frames == 0) frames = 1;
    return frames * frame;
}

PcmPump::~PcmPump() {
    std::lock_guard<std::mutex> ctl(control_mutex_);
    stop_reader_locked();
    if (fd_ >= 0) {
        ::close(fd_);
        fd_ = -1;
    }
}

void PcmPump::reset_ring_locked(int32_t sample_rate, int32_t channels) {
    if (sample_rate <= 0) sample_rate = 48000;
    if (channels <= 0) channels = 1;
    sample_rate_ = sample_rate;
    channels_ = channels;
    frame_bytes_ = static_cast<size_t>(channels) * 2u;
    ring_.assign(capacity_for(sample_rate, channels), 0);
    head_ = 0;
    size_ = 0;
    partial_.clear();
}

size_t PcmPump::frame_bytes_locked() const {
    return frame_bytes_ > 0 ? frame_bytes_ : 2;
}

void PcmPump::stop_reader_locked() {
    stop_.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(ring_mutex_);
        active_.store(false, std::memory_order_release);
    }
    ring_cv_.notify_all();
    if (reader_.joinable()) reader_.join();
    reader_running_.store(false, std::memory_order_release);
}

void PcmPump::set_fd(int fd, int32_t sample_rate, int32_t channels) {
    std::lock_guard<std::mutex> ctl(control_mutex_);

    if (fd >= 0 && fd == fd_ && reader_.joinable()) {
        // 同一個 fd 重複設定：只更新格式，必要時重建 ring。
        std::lock_guard<std::mutex> lk(ring_mutex_);
        if ((sample_rate > 0 && sample_rate != sample_rate_) ||
            (channels > 0 && channels != channels_)) {
            reset_ring_locked(sample_rate > 0 ? sample_rate : sample_rate_,
                              channels > 0 ? channels : channels_);
        }
        return;
    }

    stop_reader_locked();
    if (fd_ >= 0 && fd_ != fd) {
        ::close(fd_);
    }
    fd_ = -1;
    ++generation_;

    {
        std::lock_guard<std::mutex> lk(ring_mutex_);
        reset_ring_locked(sample_rate, channels);
        eof_.store(false, std::memory_order_release);
    }

    if (fd < 0) {
        ring_cv_.notify_all();
        return;
    }

    fd_ = fd;
    set_nonblocking(fd);
    stop_.store(false, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(ring_mutex_);
        active_.store(true, std::memory_order_release);
    }
    const uint64_t gen = generation_.load(std::memory_order_acquire);
    reader_running_.store(true, std::memory_order_release);
    reader_ = std::thread([this, fd, gen] { reader_loop(fd, gen); });
}

PcmPump::Format PcmPump::format() const {
    std::lock_guard<std::mutex> lk(ring_mutex_);
    return Format{sample_rate_, channels_};
}

// 寫入 ring；超過容量時丟最舊（frame 對齊）。
void PcmPump::push_locked(const uint8_t* src, size_t n) {
    const size_t cap = ring_.size();
    if (cap == 0 || n == 0) return;
    const size_t fb = frame_bytes_locked();
    n -= n % fb;
    if (n == 0) return;

    if (n >= cap) {
        // 新資料本身就超過容量：只保留最新的 cap bytes。
        dropped_bytes_.fetch_add(size_ + (n - cap), std::memory_order_relaxed);
        std::memcpy(ring_.data(), src + (n - cap), cap);
        head_ = 0;
        size_ = cap;
        return;
    }

    const size_t free_bytes = cap - size_;
    if (n > free_bytes) {
        size_t drop = n - free_bytes;
        // frame 對齊（容量與 n 皆為 frame 倍數，drop 自然對齊）
        if (drop % fb) drop += fb - (drop % fb);
        if (drop > size_) drop = size_;
        head_ = (head_ + drop) % cap;
        size_ -= drop;
        dropped_bytes_.fetch_add(drop, std::memory_order_relaxed);
    }

    const size_t tail = (head_ + size_) % cap;
    const size_t first = std::min(n, cap - tail);
    std::memcpy(ring_.data() + tail, src, first);
    if (n > first) std::memcpy(ring_.data(), src + first, n - first);
    size_ += n;
}

size_t PcmPump::pop_locked(uint8_t* dst, size_t want_bytes) {
    const size_t cap = ring_.size();
    if (cap == 0 || size_ == 0 || want_bytes == 0) return 0;
    const size_t fb = frame_bytes_locked();
    size_t n = std::min(want_bytes, size_);
    n -= n % fb;
    if (n == 0) return 0;
    const size_t first = std::min(n, cap - head_);
    std::memcpy(dst, ring_.data() + head_, first);
    if (n > first) std::memcpy(dst + first, ring_.data(), n - first);
    head_ = (head_ + n) % cap;
    size_ -= n;
    return n;
}

size_t PcmPump::pop_nonblocking(uint8_t* dst, size_t want_bytes) {
    if (!dst || want_bytes == 0) return 0;
    if (!active_.load(std::memory_order_acquire)) return 0;
    std::unique_lock<std::mutex> lk(ring_mutex_, std::try_to_lock);
    if (!lk.owns_lock()) return 0;  // 鎖被占用：本次當作 underrun，絕不等待
    if (!active_.load(std::memory_order_relaxed)) return 0;
    // 開錄清舊資料尚未完成：本次當作 underrun（補舒適噪音），不交出舊資料。
    if (discard_fd_requested_.load(std::memory_order_acquire)) return 0;
    return pop_locked(dst, want_bytes);
}

size_t PcmPump::pop_blocking(uint8_t* dst, size_t want_bytes, int32_t max_wait_ms) {
    if (!dst || want_bytes == 0) return 0;
    if (!active_.load(std::memory_order_acquire)) return 0;
    if (max_wait_ms > kMaxBlockingWaitMs) max_wait_ms = kMaxBlockingWaitMs;
    std::unique_lock<std::mutex> lk(ring_mutex_);
    if (discard_fd_requested_.load(std::memory_order_acquire)) return 0;
    if (size_ == 0 && max_wait_ms > 0 && active_.load(std::memory_order_relaxed) &&
        !eof_.load(std::memory_order_relaxed)) {
        const uint64_t gen = generation_.load(std::memory_order_relaxed);
        ring_cv_.wait_for(lk, std::chrono::milliseconds(max_wait_ms), [&] {
            return size_ > 0 || !active_.load(std::memory_order_relaxed) ||
                   eof_.load(std::memory_order_relaxed) || gen != generation_.load(std::memory_order_relaxed);
        });
    }
    if (!active_.load(std::memory_order_relaxed)) return 0;
    return pop_locked(dst, want_bytes);
}

void PcmPump::discard_stale() {
    {
        std::lock_guard<std::mutex> lk(ring_mutex_);
        if (size_ > 0) dropped_bytes_.fetch_add(size_, std::memory_order_relaxed);
        head_ = 0;
        size_ = 0;
    }
    discard_fd_requested_.store(true, std::memory_order_release);
}

size_t PcmPump::buffered_bytes() const {
    std::lock_guard<std::mutex> lk(ring_mutex_);
    return size_;
}

size_t PcmPump::capacity_bytes() const {
    std::lock_guard<std::mutex> lk(ring_mutex_);
    return ring_.size();
}

void PcmPump::reader_loop(int fd, uint64_t generation) {
    uint8_t buf[8192];
    {
        std::lock_guard<std::mutex> lk(ring_mutex_);
        partial_.clear();
    }
    auto drain_discard = [&]() {
        if (!discard_fd_requested_.load(std::memory_order_acquire)) return;
        uint8_t junk[8192];
        for (;;) {
            ssize_t r = ::read(fd, junk, sizeof(junk));
            if (r > 0) continue;
            if (r < 0 && errno == EINTR) continue;
            break;
        }
        std::lock_guard<std::mutex> lk(ring_mutex_);
        if (size_ > 0) dropped_bytes_.fetch_add(size_, std::memory_order_relaxed);
        head_ = 0;
        size_ = 0;
        partial_.clear();
        discard_fd_requested_.store(false, std::memory_order_release);
    };
    while (!stop_.load(std::memory_order_acquire)) {
        drain_discard();
        pollfd pfd{};
        pfd.fd = fd;
        pfd.events = POLLIN;
        int pr = ::poll(&pfd, 1, kPollTimeoutMs);
        if (stop_.load(std::memory_order_acquire)) break;
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) continue;
        drain_discard();

        bool end = false;
        // 把目前可讀的資料全部抽空，避免 pipe 積壓。
        for (;;) {
            ssize_t r = ::read(fd, buf, sizeof(buf));
            if (r > 0) {
                std::lock_guard<std::mutex> lk(ring_mutex_);
                if (generation != generation_.load(std::memory_order_acquire)) { end = true; break; }
                const size_t fb = frame_bytes_locked();
                const uint8_t* p = buf;
                size_t n = static_cast<size_t>(r);
                if (!partial_.empty()) {
                    while (!partial_.empty() && partial_.size() < fb && n > 0) {
                        partial_.push_back(*p++);
                        --n;
                    }
                    if (partial_.size() >= fb) {
                        push_locked(partial_.data(), fb);
                        partial_.clear();
                    }
                }
                size_t whole = n - (n % fb);
                if (whole > 0) push_locked(p, whole);
                for (size_t i = whole; i < n; ++i) partial_.push_back(p[i]);
                ring_cv_.notify_all();
                continue;
            }
            if (r == 0) { end = true; break; }  // EOF
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                // 已抽空；若同時有 HUP 且沒有剩餘資料，視為結束。
                if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) end = true;
                break;
            }
            end = true;  // 其他錯誤
            break;
        }
        if (end) break;
    }

    {
        std::lock_guard<std::mutex> lk(ring_mutex_);
        if (generation == generation_.load(std::memory_order_acquire)) eof_.store(true, std::memory_order_release);
    }
    ring_cv_.notify_all();
    reader_running_.store(false, std::memory_order_release);
}

}  // namespace glass
