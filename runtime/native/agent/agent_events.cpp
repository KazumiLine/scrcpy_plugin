#include "glass_log.h"
#include "glass_aaudio.h"

#include <arpa/inet.h>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

namespace {

constexpr int kPcmFanoutPort = 27189;
constexpr int kEventsPort = 27188;

std::atomic<bool> g_pcm_connected{false};
std::atomic<bool> g_mic_event_sent{false};

int connect_tcp(int port) {
    int fd = ::socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        ::close(fd);
        return -1;
    }
    return fd;
}

void send_event_json(const char* json) {
    int fd = connect_tcp(kEventsPort);
    if (fd < 0) {
        LOGW("event connect failed: %s", strerror(errno));
        return;
    }
    int len = static_cast<int>(strlen(json));
    uint32_t be = htonl(static_cast<uint32_t>(len));
    (void)::send(fd, &be, sizeof(be), 0);
    (void)::send(fd, json, len, 0);
    ::close(fd);
}

} // namespace

void connect_pcm_fanout(int32_t sample_rate, int32_t channels) {
    if (g_pcm_connected.exchange(true)) return;

    int fd = connect_tcp(kPcmFanoutPort);
    if (fd < 0) {
        LOGW("pcm fanout connect failed: %s", strerror(errno));
        g_pcm_connected.store(false);
        return;
    }

    uint32_t sr_be = htonl(static_cast<uint32_t>(sample_rate));
    uint32_t ch_be = htonl(static_cast<uint32_t>(channels));
    (void)::send(fd, &sr_be, sizeof(sr_be), 0);
    (void)::send(fd, &ch_be, sizeof(ch_be), 0);

    glass::set_pcm_fd(fd, sample_rate, channels > 0 ? channels : 1);
    LOGI("pcm fanout connected sr=%d ch=%d fd=%d", sample_rate, channels, fd);
}

void emit_mic_open_once() {
    if (g_mic_event_sent.exchange(true)) return;
    send_event_json(
        "{\"v\":1,\"type\":\"mic\",\"action\":\"open\",\"package\":\"runtime.agent\",\"ts\":0}"
    );
    LOGI("mic.open event sent");
}

static std::atomic<bool> g_cam_event_sent{false};

void emit_camera_open_once() {
    if (g_cam_event_sent.exchange(true)) return;
    send_event_json(
        "{\"v\":1,\"type\":\"camera\",\"action\":\"open\",\"package\":\"runtime.agent\",\"ts\":0}"
    );
    LOGI("camera.open event sent");
}
