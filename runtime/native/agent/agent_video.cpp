#include "agent_video.h"
#include "glass_log.h"

#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include <arpa/inet.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <netinet/in.h>
#include <pthread.h>
#include <sys/socket.h>
#include <unistd.h>
#include <vector>

namespace {

constexpr int kVideoFanoutPort = 27186;
constexpr int kHeaderSize = 12;
constexpr uint64_t kFlagConfig = 1ULL << 62;
constexpr uint64_t kFlagKeyFrame = 1ULL << 61;
constexpr uint64_t kFlagSession = 1ULL << 63;
constexpr uint64_t kPtsMask = (1ULL << 61) - 1;

std::atomic<bool> g_running{false};
pthread_t g_thread{};
ANativeWindow* g_window = nullptr;
int g_sock = -1;

uint32_t read_u32_be(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
}

uint64_t read_u64_be(const uint8_t* p) {
    return (uint64_t(read_u32_be(p)) << 32) | read_u32_be(p + 4);
}

bool read_full(int fd, uint8_t* buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = ::recv(fd, buf + off, len - off, 0);
        if (n <= 0) return false;
        off += static_cast<size_t>(n);
    }
    return true;
}

int connect_fanout() {
    int fd = ::socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(kVideoFanoutPort));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        ::close(fd);
        return -1;
    }
    return fd;
}

std::vector<uint8_t> g_sps;
std::vector<uint8_t> g_pps;

void remember_param_sets(const uint8_t* data, size_t len) {
    for (size_t i = 0; i + 4 < len; ++i) {
        if (data[i] == 0 && data[i + 1] == 0 && (data[i + 2] == 1 || (data[i + 2] == 0 && data[i + 3] == 1))) {
            size_t start = (data[i + 2] == 1) ? i + 3 : i + 4;
            if (start >= len) continue;
            uint8_t nal_type = data[start] & 0x1f;
            size_t j = start + 1;
            while (j + 3 < len) {
                if (data[j] == 0 && data[j + 1] == 0 && (data[j + 2] == 1 || (data[j + 2] == 0 && data[j + 3] == 1))) break;
                ++j;
            }
            std::vector<uint8_t> nal(data + start, data + j);
            if (nal_type == 7) g_sps = std::move(nal);
            if (nal_type == 8) g_pps = std::move(nal);
        }
    }
}

AMediaCodec* configure_codec(int width, int height) {
    AMediaCodec* codec = AMediaCodec_createDecoderByType("video/avc");
    if (!codec) return nullptr;
    AMediaFormat* fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "video/avc");
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, width);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, height);
    if (!g_sps.empty()) {
        AMediaFormat_setBuffer(fmt, "csd-0", g_sps.data(), g_sps.size());
    }
    if (!g_pps.empty()) {
        AMediaFormat_setBuffer(fmt, "csd-1", g_pps.data(), g_pps.size());
    }
    media_status_t st = AMediaCodec_configure(codec, fmt, g_window, nullptr, 0);
    AMediaFormat_delete(fmt);
    if (st != AMEDIA_OK) {
        AMediaCodec_delete(codec);
        return nullptr;
    }
    if (AMediaCodec_start(codec) != AMEDIA_OK) {
        AMediaCodec_delete(codec);
        return nullptr;
    }
    LOGI("video decoder configured %dx%d", width, height);
    return codec;
}

void* decode_thread(void*) {
    int fd = connect_fanout();
    if (fd < 0) {
        LOGW("video fanout connect failed");
        g_running.store(false);
        return nullptr;
    }
    g_sock = fd;

    uint8_t meta[kHeaderSize];
    if (!read_full(fd, meta, kHeaderSize)) {
        LOGW("video meta read failed");
        ::close(fd);
        g_sock = -1;
        g_running.store(false);
        return nullptr;
    }
    int width = static_cast<int>(read_u32_be(meta + 4));
    int height = static_cast<int>(read_u32_be(meta + 8));
    LOGI("video fanout meta %dx%d", width, height);

    AMediaCodec* codec = nullptr;
    bool configured = false;
    bool saw_key = false;

    while (g_running.load()) {
        uint8_t hdr[kHeaderSize];
        if (!read_full(fd, hdr, kHeaderSize)) break;
        uint64_t flags = read_u64_be(hdr);
        if (flags & kFlagSession) continue;
        uint32_t size = read_u32_be(hdr + 8);
        if (size == 0 || size > 4'000'000) break;
        std::vector<uint8_t> payload(size);
        if (!read_full(fd, payload.data(), size)) break;

        bool is_config = (flags & kFlagConfig) != 0;
        bool is_key = (flags & kFlagKeyFrame) != 0;

        if (is_config) {
            remember_param_sets(payload.data(), payload.size());
            if (codec) {
                AMediaCodec_stop(codec);
                AMediaCodec_delete(codec);
                codec = nullptr;
                configured = false;
                saw_key = false;
            }
            continue;
        }

        if (!configured) {
            if (g_sps.empty()) {
                remember_param_sets(payload.data(), payload.size());
            }
            if (g_sps.empty()) continue;
            codec = configure_codec(width, height);
            if (!codec) continue;
            configured = true;
            saw_key = false;
        }

        if (!saw_key) {
            uint8_t nal_type = payload.empty() ? 0 : (payload[0] & 0x1f);
            if (!is_key && nal_type != 5) continue;
            saw_key = true;
        }

        ssize_t in_idx = AMediaCodec_dequeueInputBuffer(codec, 10'000);
        if (in_idx < 0) continue;
        size_t cap = 0;
        uint8_t* in = AMediaCodec_getInputBuffer(codec, in_idx, &cap);
        if (!in || cap < payload.size()) {
            AMediaCodec_queueInputBuffer(codec, in_idx, 0, 0, 0, 0);
            continue;
        }
        std::memcpy(in, payload.data(), payload.size());
        AMediaCodec_queueInputBuffer(codec, in_idx, 0, payload.size(), 0, 0);

        AMediaCodecBufferInfo info{};
        ssize_t out_idx = AMediaCodec_dequeueOutputBuffer(codec, &info, 10'000);
        while (out_idx >= 0) {
            AMediaCodec_releaseOutputBuffer(codec, out_idx, info.size != 0);
            out_idx = AMediaCodec_dequeueOutputBuffer(codec, &info, 0);
        }
    }

    if (codec) {
        AMediaCodec_stop(codec);
        AMediaCodec_delete(codec);
    }
    if (g_sock >= 0) {
        ::close(g_sock);
        g_sock = -1;
    }
    g_running.store(false);
    LOGI("video decode thread exit");
    return nullptr;
}

} // namespace

void agent_video_start(ANativeWindow* window) {
    if (!window) return;
    if (g_running.exchange(true)) return;
    g_window = window;
    g_sps.clear();
    g_pps.clear();
    if (pthread_create(&g_thread, nullptr, decode_thread, nullptr) != 0) {
        g_running.store(false);
        LOGW("video thread create failed");
        return;
    }
    pthread_detach(g_thread);
    LOGI("video decoder started");
}

void agent_video_stop() {
    if (!g_running.exchange(false)) return;
    if (g_sock >= 0) ::shutdown(g_sock, SHUT_RDWR);
}
