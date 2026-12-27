// Host test for glass::PcmPump (reader thread + drop-oldest ring buffer).
#include <atomic>
#include <mutex>
// Build: see run.sh
#include "glass_pcm_pump.h"
#include "glass_comfort_noise.h"

#include <algorithm>
#include <cmath>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <thread>
#include <unistd.h>
#include <vector>

using glass::PcmPump;
using Clock = std::chrono::steady_clock;

static int g_fail = 0;
#define CHECK(cond, ...)                                   \
    do {                                                   \
        if (!(cond)) {                                     \
            ++g_fail;                                      \
            std::printf("  FAIL: " __VA_ARGS__);           \
            std::printf("\n");                             \
        }                                                  \
    } while (0)

static double us_since(Clock::time_point t0) {
    return std::chrono::duration<double, std::micro>(Clock::now() - t0).count();
}
static double ms_since(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

// 48kHz mono S16
static constexpr int kSr = 48000;
static constexpr int kCh = 1;
static constexpr int kFrameBytes = 2;
static constexpr int kFramesPerCb = kSr * 20 / 1000;          // 20ms callback
static constexpr int kBytesPerCb = kFramesPerCb * kFrameBytes; // 1920
static double bytes_to_ms(size_t b) { return b * 1000.0 / (kSr * kFrameBytes * kCh); }

static int pipe_backlog(int fd) {
    int n = 0;
    ioctl(fd, FIONREAD, &n);
    return n;
}

static int count_fds() {
    int c = 0;
    for (int fd = 0; fd < 4096; ++fd) if (fcntl(fd, F_GETFD) != -1) ++c;
    return c;
}
static void list_fds(const char* tag) {
    std::printf("  fds %s:", tag);
    for (int fd = 0; fd < 4096; ++fd) if (fcntl(fd, F_GETFD) != -1) {
        char path[64], buf[256] = {0};
        std::snprintf(path, sizeof path, "/proc/self/fd/%d", fd);
        ssize_t n = readlink(path, buf, sizeof buf - 1);
        std::printf(" %d(%s)", fd, n > 0 ? buf : "?");
    }
    std::printf("\n");
}

// 檢查一段 S16 是否為舒適噪音：非全 0、每個樣本 |v| <= ±8。
static bool is_comfort_s16(const uint8_t* p, size_t samples) {
    bool any = false;
    for (size_t i = 0; i < samples; ++i) {
        int16_t v; std::memcpy(&v, p + i * 2, 2);
        if (v < -glass::kComfortAmplitude || v > glass::kComfortAmplitude) return false;
        if (v != 0) any = true;
    }
    return any;
}

// ---------------- Scenario A ----------------
// uplink 每秒停頓 300ms，callback 每 20ms 取一次。比較舊 read_full 與新 pump。
static void scenario_a() {
    std::printf("[A] uplink stalls 300ms every 1s, 20ms callback period\n");
    const int kSeconds = 10;

    // ---- baseline: old blocking read_full in the callback ----
    {
        int p[2];
        pipe(p);
        std::atomic<bool> stop{false};
        std::thread prod([&] {
            std::vector<uint8_t> chunk(kSr * kFrameBytes / 100, 1);  // 10ms
            auto start = Clock::now();
            int tick = 0;
            while (!stop.load()) {
                int in_sec = tick % 100;  // 10ms ticks
                if (in_sec >= 70) {       // 300ms stall per second
                } else {
                    ssize_t w = write(p[1], chunk.data(), chunk.size());
                    (void)w;
                }
                ++tick;
                std::this_thread::sleep_until(start + std::chrono::milliseconds(10 * tick));
            }
        });
        std::vector<double> durs;
        std::vector<uint8_t> buf(kBytesPerCb);
        auto start = Clock::now();
        for (int i = 0; i < kSeconds * 50; ++i) {
            std::this_thread::sleep_until(start + std::chrono::milliseconds(20 * (i + 1)));
            auto t0 = Clock::now();
            // old read_full
            int got = 0;
            while (got < kBytesPerCb) {
                ssize_t r = read(p[0], buf.data() + got, kBytesPerCb - got);
                if (r > 0) got += (int)r; else break;
            }
            durs.push_back(us_since(t0));
        }
        stop = true;
        prod.join();
        close(p[0]); close(p[1]);
        double mx = *std::max_element(durs.begin(), durs.end());
        int over = (int)std::count_if(durs.begin(), durs.end(), [](double d) { return d > 20000; });
        std::printf("  baseline old read_full: callbacks=%zu max=%.1f us, >20ms: %d\n",
                    durs.size(), mx, over);
    }

    // ---- new pump ----
    {
        int p[2];
        pipe(p);
        PcmPump pump;
        pump.set_fd(p[0], kSr, kCh);
        std::atomic<bool> stop{false};
        std::thread prod([&] {
            std::vector<uint8_t> chunk(kSr * kFrameBytes / 100, 1);
            auto start = Clock::now();
            int tick = 0;
            while (!stop.load()) {
                int in_sec = tick % 100;
                if (in_sec < 70) {
                    ssize_t w = write(p[1], chunk.data(), chunk.size());
                    (void)w;
                }
                ++tick;
                std::this_thread::sleep_until(start + std::chrono::milliseconds(10 * tick));
            }
        });
        std::vector<double> durs;
        std::vector<uint8_t> buf(kBytesPerCb);
        int underruns = 0, partial = 0, full = 0;
        bool zero_ok = true;
        auto start = Clock::now();
        for (int i = 0; i < kSeconds * 50; ++i) {
            std::this_thread::sleep_until(start + std::chrono::milliseconds(20 * (i + 1)));
            std::memset(buf.data(), 0xAA, buf.size());
            auto t0 = Clock::now();
            size_t got = pump.pop_nonblocking(buf.data(), buf.size());
            // 與 glass_aaudio.cpp fill_pcm_impl 相同：缺的部分補舒適噪音（S16）。
            if (got < buf.size()) {
                size_t frames_got = got / kFrameBytes;
                glass::fill_comfort_noise(buf.data() + frames_got * kFrameBytes, glass::ComfortFmt::I16,
                                          kCh, (int32_t)(kFramesPerCb - frames_got));
            }
            durs.push_back(us_since(t0));
            if (got == 0) {
                ++underruns;
                if (!is_comfort_s16(buf.data(), kFramesPerCb * kCh)) zero_ok = false;
            } else if (got < buf.size()) {
                ++partial;
                size_t frames_got = got / kFrameBytes;
                if (frames_got < (size_t)kFramesPerCb &&
                    !is_comfort_s16(buf.data() + frames_got * kFrameBytes, (kFramesPerCb - frames_got) * kCh)) zero_ok = false;
            }
            else ++full;
        }
        double mx = *std::max_element(durs.begin(), durs.end());
        std::vector<double> sorted = durs;
        std::sort(sorted.begin(), sorted.end());
        double p99 = sorted[(size_t)(sorted.size() * 0.99)];
        int over = (int)std::count_if(durs.begin(), durs.end(), [](double d) { return d > 20000; });
        std::printf("  new pump nonblocking: callbacks=%zu max=%.1f us p99=%.1f us, >20ms: %d, full=%d partial=%d underrun(comfort-noise)=%d\n",
                    durs.size(), mx, p99, over, full, partial, underruns);
        CHECK(over == 0, "new callback exceeded 20ms");
        CHECK(mx < 2000, "new callback max %.1f us too large", mx);
        CHECK(zero_ok, "underrun/partial buffer not filled with comfort noise");
        CHECK(underruns > 0, "expected some underruns during 300ms stalls");
        stop = true;
        prod.join();
        pump.set_fd(-1, 0, 0);
        close(p[1]);
    }
}

// ---------------- Scenario B ----------------
// 突發生產：producer 以 4x 實時速率灌 2 秒（模擬上游積壓後突發），然後回到實時。
// 量測 callback 讀到的資料「年齡」= 已生產時長 - 該樣本的生產時長。
struct SeqWriter {
    int fd;
    uint32_t next = 0;  // sample index
    std::vector<double>* wtime = nullptr;  // write time (ms since start) per sample index
    std::mutex* wmu = nullptr;
    Clock::time_point start;
    void write_frames(size_t frames) {
        std::vector<int16_t> v(frames);
        for (size_t i = 0; i < frames; ++i) v[i] = (int16_t)((next + i) & 0x7fff);
        size_t off = 0;
        while (off < frames * 2) {
            ssize_t w = write(fd, (uint8_t*)v.data() + off, frames * 2 - off);
            if (w > 0) off += w; else std::this_thread::yield();
        }
        if (wtime) {
            double t = ms_since(start);
            std::lock_guard<std::mutex> g(*wmu);
            for (size_t i = 0; i < frames; ++i) wtime->push_back(t);
        }
        next += frames;
    }
};

static void scenario_b() {
    std::printf("[B] burst production (4x realtime for 2s), then realtime; measure sample age\n");

    auto run = [&](bool use_pump) {
        int p[2];
        pipe(p);
        // enlarge? default 64KB pipe on Linux
        PcmPump pump;
        if (use_pump) pump.set_fd(p[0], kSr, kCh);
        std::atomic<bool> stop{false};
        std::atomic<uint32_t> produced{0};
        std::vector<double> wtime;
        std::mutex wtime_mu;
        std::thread prod([&] {
            SeqWriter sw{p[1]};
            sw.wtime = &wtime;
            sw.wmu = &wtime_mu;
            sw.start = Clock::now();
            auto start = Clock::now();
            int tick = 0;
            while (!stop.load()) {
                // 10ms tick: burst phase 0..2s => 40ms of audio per tick (4x), then 10ms
                double t = 10.0 * tick;
                size_t frames = (t < 2000.0) ? (kSr * 40 / 1000) : (kSr * 10 / 1000);
                sw.write_frames(frames);
                produced.store(sw.next);
                ++tick;
                std::this_thread::sleep_until(start + std::chrono::milliseconds(10 * tick));
            }
        });
        std::vector<uint8_t> buf(kBytesPerCb);
        double max_age_burst = 0, max_age_after = 0;
        double max_buf_burst = 0, max_buf_after = 0;
        int max_pipe_backlog = 0;
        size_t max_ring = 0;
        auto start = Clock::now();
        int last_seq = -1;
        bool newest_ok = true;
        for (int i = 0; i < 5 * 50; ++i) {
            std::this_thread::sleep_until(start + std::chrono::milliseconds(20 * (i + 1)));
            double now_ms = ms_since(start);
            size_t got;
            if (use_pump) {
                got = pump.pop_nonblocking(buf.data(), buf.size());
                max_ring = std::max(max_ring, pump.buffered_bytes());
            } else {
                int g = 0;
                while (g < kBytesPerCb) {
                    ssize_t r = read(p[0], buf.data() + g, kBytesPerCb - g);
                    if (r > 0) g += (int)r; else break;
                }
                got = g;
            }
            max_pipe_backlog = std::max(max_pipe_backlog, pipe_backlog(p[0]));
            {
                size_t queued = (size_t)pipe_backlog(p[0]) + (use_pump ? pump.buffered_bytes() : 0);
                double qms = bytes_to_ms(queued);
                if (now_ms <= 2000.0) max_buf_burst = std::max(max_buf_burst, qms);
                else max_buf_after = std::max(max_buf_after, qms);
            }
            if (got >= 2) {
                // oldest sample delivered in this callback = first frame
                int16_t s = 0;
                std::memcpy(&s, buf.data(), 2);
                int seq = s & 0x7fff;
                uint32_t prod_total = produced.load();
                // unwrap seq relative to produced
                int64_t seq_abs = seq;
                while (seq_abs + 0x4000 < (int64_t)prod_total) seq_abs += 0x8000;
                double sample_time_ms;
                {
                    std::lock_guard<std::mutex> g(wtime_mu);
                    sample_time_ms = (seq_abs >= 0 && (size_t)seq_abs < wtime.size()) ? wtime[(size_t)seq_abs] : now_ms;
                }
                double age = now_ms - sample_time_ms;
                if (now_ms <= 2000.0) max_age_burst = std::max(max_age_burst, age);
                else max_age_after = std::max(max_age_after, age);
                if (last_seq >= 0 && use_pump) {
                    // 讀到的序號必須持續前進（允許丟舊造成的跳號，不允許倒退）
                    int diff = (seq - last_seq) & 0x7fff;
                    if (diff == 0 || diff > 0x4000) newest_ok = false;
                }
                last_seq = seq;
            }
        }
        double end_residual;
        {
            int backlog = pipe_backlog(p[0]);
            size_t ring = use_pump ? pump.buffered_bytes() : 0;
            end_residual = bytes_to_ms(backlog + ring);
        }
        stop = true;
        prod.join();
        if (use_pump) pump.set_fd(-1, 0, 0);
        close(p[0]); close(p[1]);
        std::printf("  %s: max queued delay during burst=%.1f ms, after burst=%.1f ms; delivered-sample age during burst=%.1f ms, after=%.1f ms; end residual=%.1f ms,\n     ",
                    use_pump ? "new pump" : "baseline old read_full",
                    max_buf_burst, max_buf_after, max_age_burst, max_age_after, end_residual);
        std::printf("max pipe backlog=%d B (%.1f ms), max ring=%zu B (%.1f ms)%s\n",
                    max_pipe_backlog, bytes_to_ms(max_pipe_backlog),
                    max_ring, bytes_to_ms(max_ring),
                    use_pump ? (newest_ok ? ", sequence monotonic" : ", SEQUENCE WENT BACKWARDS") : "");
        return std::make_tuple(max_age_burst, max_age_after, end_residual, newest_ok);
    };

    run(false);
    auto [mb, ma, er, mono] = run(true);
    CHECK(mb <= 100.0, "burst age %.1f ms > 100ms", mb);
    CHECK(ma <= 100.0, "post-burst age %.1f ms > 100ms", ma);
    CHECK(er <= 100.0, "end residual %.1f ms > 100ms", er);
    CHECK(mono, "sequence went backwards");
}

// ---------------- Scenario C ----------------
static void scenario_c() {
    std::printf("[C] fd switch, EOF, close/reopen, lifecycle\n");
    int fds_before = count_fds();
    list_fds("before");
    {
        PcmPump pump;
        std::vector<uint8_t> buf(kBytesPerCb);

        // open #1, feed constant 0x11
        int a[2]; pipe(a);
        pump.set_fd(a[0], kSr, kCh);
        std::vector<uint8_t> ones(kBytesPerCb * 4, 0x11);
        write(a[1], ones.data(), ones.size());
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
        size_t got = pump.pop_nonblocking(buf.data(), buf.size());
        CHECK(got == buf.size() && buf[0] == 0x11, "fd#1 data not read (got=%zu)", got);

        // switch to #2 while #1 reader is idle (blocked in poll)
        int b[2]; pipe(b);
        auto t0 = Clock::now();
        pump.set_fd(b[0], kSr, kCh);
        double sw = ms_since(t0);
        CHECK(sw < 200, "fd switch took %.1f ms", sw);
        CHECK(fcntl(a[0], F_GETFD) == -1, "old fd#1 not closed after switch");
        close(a[1]);
        got = pump.pop_nonblocking(buf.data(), buf.size());
        CHECK(got == 0, "ring not cleared on fd switch (got=%zu)", got);
        std::vector<uint8_t> twos(kBytesPerCb * 2, 0x22);
        write(b[1], twos.data(), twos.size());
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
        got = pump.pop_nonblocking(buf.data(), buf.size());
        CHECK(got == buf.size() && buf[0] == 0x22 && buf[got - 1] == 0x22, "fd#2 data wrong");

        // writer closes -> EOF; remaining ring data still readable, then empty
        close(b[1]);
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        CHECK(pump.source_eof(), "EOF not observed after writer close");
        got = pump.pop_nonblocking(buf.data(), buf.size());
        CHECK(got == buf.size(), "remaining data after EOF lost (got=%zu)", got);
        t0 = Clock::now();
        got = pump.pop_blocking(buf.data(), buf.size(), 1000);
        double w = ms_since(t0);
        CHECK(got == 0 && w < 50, "blocking pop after EOF should return immediately (got=%zu, %.1f ms)", got, w);

        // clear
        t0 = Clock::now();
        pump.set_fd(-1, 0, 0);
        CHECK(ms_since(t0) < 200, "clear took too long");
        CHECK(!pump.has_source(), "still has source after clear");
        CHECK(fcntl(b[0], F_GETFD) == -1, "fd#2 not closed on clear");
        got = pump.pop_nonblocking(buf.data(), buf.size());
        CHECK(got == 0, "pop after clear returned data");

        list_fds("before rapid reopen");
        // rapid switch/reopen loop
        for (int i = 0; i < 50; ++i) {
            int c[2]; pipe(c);
            std::printf("  iter %d pipe %d/%d\n", i, c[0], c[1]);
            pump.set_fd(c[0], kSr, kCh);
            uint8_t v = (uint8_t)(i + 1);
            std::vector<uint8_t> d(kBytesPerCb, v);
            write(c[1], d.data(), d.size());
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
            got = pump.pop_nonblocking(buf.data(), buf.size());
            if (!(got == buf.size() && buf[0] == v)) {
                CHECK(false, "rapid reopen iter %d got=%zu v=%d", i, got, buf[0]);
                break;
            }
            close(c[1]);
        }
        pump.set_fd(-1, 0, 0);
        list_fds("after rapid reopen");

        // format change: stereo 16k -> capacity recomputed
        int d[2]; pipe(d);
        pump.set_fd(d[0], 16000, 2);
        CHECK(pump.capacity_bytes() == PcmPump::capacity_for(16000, 2), "stereo capacity wrong");
        pump.set_fd(-1, 0, 0);
        close(d[1]);
        list_fds("after format change");

        // concurrent consumer + switching
        std::atomic<bool> run{true};
        std::thread consumer([&] {
            std::vector<uint8_t> cb(kBytesPerCb);
            while (run.load()) {
                pump.pop_nonblocking(cb.data(), cb.size());
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
        });
        for (int i = 0; i < 30; ++i) {
            int e[2]; pipe(e);
            pump.set_fd(e[0], kSr, kCh);
            std::vector<uint8_t> d(kBytesPerCb * 3, 0x33);
            write(e[1], d.data(), d.size());
            std::this_thread::sleep_for(std::chrono::milliseconds(3));
            close(e[1]);
        }
        pump.set_fd(-1, 0, 0);
        run = false;
        consumer.join();
        list_fds("after concurrent");
    }
    list_fds("after pump destroyed");
    int fds_after = count_fds();
    list_fds("after");
    std::printf("  fd count before=%d after=%d\n", fds_before, fds_after);
    CHECK(fds_after <= fds_before, "fd leak: before=%d after=%d", fds_before, fds_after);
    std::printf("  ring capacity 48k mono = %zu B (%.1f ms); 48k stereo = %zu B; 16k mono = %zu B\n",
                PcmPump::capacity_for(48000, 1), bytes_to_ms(PcmPump::capacity_for(48000, 1)),
                PcmPump::capacity_for(48000, 2), PcmPump::capacity_for(16000, 1));
    CHECK(bytes_to_ms(PcmPump::capacity_for(48000, 1)) >= 60 && bytes_to_ms(PcmPump::capacity_for(48000, 1)) <= 100,
          "ring capacity outside 60-100ms");
}

// ---------------- Scenario D ----------------
// 舒適噪音：各格式振幅、非全 0；部分資料補位只改尾段；填充耗時。
static void scenario_d() {
    std::printf("[D] comfort noise fill on underrun / partial (all PCM formats)\n");
    const int frames = kFramesPerCb, ch = 2;
    const size_t samples = (size_t)frames * ch;
    {
        std::vector<int16_t> b(samples, 0x5555);
        auto t0 = Clock::now();
        glass::fill_comfort_noise(b.data(), glass::ComfortFmt::I16, ch, frames);
        double us = us_since(t0);
        int nz = 0, mx = 0; for (auto v : b) { if (v) ++nz; mx = std::max(mx, std::abs((int)v)); }
        std::printf("  I16: nonzero=%d/%zu max|v|=%d fill=%.1f us\n", nz, samples, mx, us);
        CHECK(nz > 0 && mx <= glass::kComfortAmplitude && mx > 0, "I16 comfort noise invalid");
    }
    {
        std::vector<float> b(samples, 1.0f);
        glass::fill_comfort_noise(b.data(), glass::ComfortFmt::FLOAT, ch, frames);
        int nz = 0; float mx = 0; for (auto v : b) { if (v != 0) ++nz; mx = std::max(mx, std::fabs(v)); }
        std::printf("  FLOAT: nonzero=%d/%zu max|v|=%.7f (limit %.7f)\n", nz, samples, mx, glass::kComfortAmplitude / 32768.0f);
        CHECK(nz > 0 && mx <= glass::kComfortAmplitude / 32768.0f && mx > 0, "FLOAT comfort noise invalid");
    }
    {
        std::vector<int32_t> b(samples, 0x12345678);
        glass::fill_comfort_noise(b.data(), glass::ComfortFmt::I32, ch, frames);
        int nz = 0, ok = 1; int32_t mx = 0;
        for (auto v : b) { if (v) ++nz; if ((v & 0xFFFF) != 0) ok = 0; mx = std::max(mx, std::abs(v >> 16)); }
        std::printf("  I32: nonzero=%d/%zu max|v>>16|=%d low16clean=%d\n", nz, samples, mx, ok);
        CHECK(nz > 0 && ok && mx <= glass::kComfortAmplitude && mx > 0, "I32 comfort noise invalid");
    }
    {
        std::vector<uint8_t> b(samples * 3, 0x77);
        glass::fill_comfort_noise(b.data(), glass::ComfortFmt::I24_PACKED, ch, frames);
        int nz = 0, ok = 1, mx = 0;
        for (size_t i = 0; i < samples; ++i) {
            if (b[i*3] != 0) ok = 0;
            int32_t v = (int32_t)b[i*3] | ((int32_t)b[i*3+1] << 8) | ((int32_t)b[i*3+2] << 16);
            if (v & 0x800000) v -= 0x1000000;
            if (v) ++nz;
            mx = std::max(mx, std::abs(v >> 8));
        }
        std::printf("  I24: nonzero=%d/%zu max|v>>8|=%d lowbyte0=%d\n", nz, samples, mx, ok);
        CHECK(nz > 0 && ok && mx <= glass::kComfortAmplitude && mx > 0, "I24 comfort noise invalid");
    }
    {
        std::vector<int16_t> b(samples, 1000);
        const int filled = frames / 3;
        glass::fill_comfort_noise(b.data() + (size_t)filled * ch, glass::ComfortFmt::I16, ch, frames - filled);
        bool head_ok = true; for (int i = 0; i < filled * ch; ++i) if (b[i] != 1000) head_ok = false;
        bool tail_ok = is_comfort_s16((uint8_t*)(b.data() + (size_t)filled * ch), (frames - filled) * ch);
        std::printf("  partial: head preserved=%d tail comfort=%d\n", head_ok, tail_ok);
        CHECK(head_ok && tail_ok, "partial fill broke head or tail");
    }
    {
        std::vector<int16_t> b(samples);
        std::vector<double> d;
        for (int i = 0; i < 2000; ++i) {
            auto t0 = Clock::now();
            glass::fill_comfort_noise(b.data(), glass::ComfortFmt::I16, ch, frames);
            d.push_back(us_since(t0));
        }
        std::sort(d.begin(), d.end());
        std::printf("  fill timing 20ms stereo: median=%.2f us max=%.2f us\n", d[d.size()/2], d.back());
        CHECK(d.back() < 2000, "comfort fill too slow");
    }
}

// ---------------- Scenario E ----------------
// 開錄清舊資料：fd/pipe 與 ring 內先塞入「舊」樣本 0x1111，呼叫 discard_stale 後
// 再寫入「新」樣本 0x2222；之後讀到的不可含舊樣本，且 callback 仍非阻塞。
static void scenario_e() {
    std::printf("[E] discard stale buffered audio when a new recording starts\n");
    int p[2]; pipe(p);
    PcmPump pump;
    pump.set_fd(p[0], kSr, kCh);
    std::vector<int16_t> oldv(kSr * 3, 0x1111);  // 3 秒舊音訊
    size_t off = 0;
    while (off < oldv.size() * 2) {
        ssize_t w = write(p[1], (uint8_t*)oldv.data() + off, oldv.size() * 2 - off);
        if (w > 0) off += w; else std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(100));
    size_t before = pump.buffered_bytes();
    int pipe_before = pipe_backlog(p[0]);
    std::vector<uint8_t> buf(kBytesPerCb);
    // 確認舊資料確實在 ring 裡
    size_t got0 = pump.pop_nonblocking(buf.data(), buf.size());
    bool old_present = false;
    for (size_t i = 0; i + 1 < got0; i += 2) { int16_t v; std::memcpy(&v, buf.data() + i, 2); if (v == 0x1111) old_present = true; }
    std::printf("  before: ring=%zu B, pipe backlog=%d B, old sample present=%d\n", before, pipe_before, old_present);

    auto t0 = Clock::now();
    pump.discard_stale();
    double discard_us = us_since(t0);
    // discard 尚未完成前，pop 不可交出舊資料
    size_t got_pending = pump.pop_nonblocking(buf.data(), buf.size());
    std::this_thread::sleep_for(std::chrono::milliseconds(60));  // 等 reader 丟掉 fd 內資料
    int pipe_after = pipe_backlog(p[0]);
    size_t ring_after = pump.buffered_bytes();

    std::vector<int16_t> newv(kFramesPerCb * 5, 0x2222);
    ssize_t w = write(p[1], newv.data(), newv.size() * 2); (void)w;
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
    int old_seen = 0, new_seen = 0, other = 0;
    double max_us = 0;
    for (int i = 0; i < 5; ++i) {
        std::memset(buf.data(), 0, buf.size());
        auto t1 = Clock::now();
        size_t got = pump.pop_nonblocking(buf.data(), buf.size());
        max_us = std::max(max_us, us_since(t1));
        for (size_t k = 0; k + 1 < got; k += 2) {
            int16_t v; std::memcpy(&v, buf.data() + k, 2);
            if (v == 0x1111) ++old_seen; else if (v == 0x2222) ++new_seen; else ++other;
        }
    }
    std::printf("  discard_stale call=%.1f us, pop while pending=%zu B, after: pipe backlog=%d B ring=%zu B; read old=%d new=%d other=%d, pop max=%.1f us\n",
                discard_us, got_pending, pipe_after, ring_after, old_seen, new_seen, other, max_us);
    CHECK(old_present, "setup: old samples not buffered");
    CHECK(got_pending == 0, "pop returned data while discard pending");
    CHECK(pipe_after == 0, "pipe still holds stale data");
    CHECK(old_seen == 0, "stale samples delivered after discard");
    CHECK(new_seen > 0, "new samples not delivered after discard");
    CHECK(max_us < 2000, "pop after discard too slow");
    pump.set_fd(-1, 0, 0);
    close(p[1]);
}

int main() {
    scenario_a();
    scenario_b();
    scenario_c();
    scenario_d();
    scenario_e();
    std::printf(g_fail ? "RESULT: %d FAILED\n" : "RESULT: ALL PASSED\n", g_fail);
    return g_fail ? 1 : 0;
}
