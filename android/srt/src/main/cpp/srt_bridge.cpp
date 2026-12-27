// Puente nativo de SRT para Android.
//
// SRT es un transporte: no define códec ni contenedor. Este puente envuelve el
// H.264/AAC que codifica MediaCodec en MPEG-TS (el contenedor que usan VLC,
// FFmpeg, OBS y los decodificadores de hardware) y lo mueve por un socket SRT.
// En recepción hace lo inverso: demultiplexa el TS y entrega unidades de acceso
// al decodificador de Android.

#include <jni.h>
#include <android/log.h>

#include <srt.h>
#include <arpa/inet.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <functional>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "SrtBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int TS_PACKET = 188;
constexpr int PID_PAT = 0x0000;
constexpr int PID_PMT = 0x1000;
constexpr int PID_VIDEO = 0x0100;
constexpr int PID_AUDIO = 0x0101;
constexpr int STREAM_H264 = 0x1B;
constexpr int STREAM_AAC = 0x0F;

int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

uint32_t crc32Mpeg(const uint8_t* data, size_t len) {
    static uint32_t table[256];
    static bool ready = false;
    if (!ready) {
        for (uint32_t i = 0; i < 256; i++) {
            uint32_t c = i << 24;
            for (int k = 0; k < 8; k++) {
                c = (c & 0x80000000u) ? (c << 1) ^ 0x04C11DB7u : (c << 1);
            }
            table[i] = c;
        }
        ready = true;
    }
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; i++) {
        crc = (crc << 8) ^ table[((crc >> 24) ^ data[i]) & 0xFF];
    }
    return crc;
}

// --------------------------------------------------------------- URL de SRT --

struct SrtUrl {
    std::string host = "0.0.0.0";
    int port = 9000;
    bool listener = false;
    int latencyMs = 120;
    std::string passphrase;
    std::string streamId;
};

std::string lower(std::string value) {
    for (char& c : value) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
    return value;
}

SrtUrl parseUrl(const std::string& raw) {
    SrtUrl url;
    std::string rest = raw;
    const std::string scheme = "srt://";
    if (rest.rfind(scheme, 0) == 0) rest = rest.substr(scheme.size());
    std::string query;
    size_t q = rest.find('?');
    if (q != std::string::npos) {
        query = rest.substr(q + 1);
        rest = rest.substr(0, q);
    }
    size_t slash = rest.find('/');
    if (slash != std::string::npos) rest = rest.substr(0, slash);
    size_t colon = rest.rfind(':');
    if (colon != std::string::npos) {
        url.host = rest.substr(0, colon);
        url.port = atoi(rest.substr(colon + 1).c_str());
    } else if (!rest.empty()) {
        url.host = rest;
    }
    if (url.host.empty()) url.host = "0.0.0.0";
    if (url.port <= 0 || url.port > 65535) url.port = 9000;

    size_t start = 0;
    while (start <= query.size()) {
        size_t amp = query.find('&', start);
        std::string pair = query.substr(
                start, amp == std::string::npos ? std::string::npos : amp - start);
        size_t eq = pair.find('=');
        std::string key = lower(pair.substr(0, eq));
        std::string value = eq == std::string::npos ? "" : pair.substr(eq + 1);
        if (key == "mode") {
            url.listener = lower(value) == "listener";
        } else if (key == "latency") {
            int valueMs = atoi(value.c_str());
            if (valueMs > 0) url.latencyMs = valueMs;
        } else if (key == "passphrase") {
            url.passphrase = value;
        } else if (key == "streamid") {
            url.streamId = value;
        }
        if (amp == std::string::npos) break;
        start = amp + 1;
    }
    return url;
}

void configureSocket(SRTSOCKET sock, const SrtUrl& url) {
    int live = SRTT_LIVE;
    srt_setsockflag(sock, SRTO_TRANSTYPE, &live, sizeof(live));
    int latency = url.latencyMs;
    srt_setsockflag(sock, SRTO_LATENCY, &latency, sizeof(latency));
    int timeout = 500;
    srt_setsockflag(sock, SRTO_RCVTIMEO, &timeout, sizeof(timeout));
    srt_setsockflag(sock, SRTO_SNDTIMEO, &timeout, sizeof(timeout));
    if (!url.passphrase.empty()) {
        srt_setsockflag(sock, SRTO_PASSPHRASE, url.passphrase.c_str(),
                        static_cast<int>(url.passphrase.size()));
    }
    if (!url.streamId.empty()) {
        srt_setsockflag(sock, SRTO_STREAMID, url.streamId.c_str(),
                        static_cast<int>(url.streamId.size()));
    }
}

int sampleRateIndex(int rate) {
    switch (rate) {
        case 96000: return 0;
        case 88200: return 1;
        case 64000: return 2;
        case 48000: return 3;
        case 44100: return 4;
        case 32000: return 5;
        case 24000: return 6;
        case 22050: return 7;
        case 16000: return 8;
        case 12000: return 9;
        case 11025: return 10;
        case 8000: return 11;
        default: return 3;
    }
}

// ------------------------------------------------------------ multiplexor --

class TsMux {
public:
    void setAudioFormat(int sampleRate, int channels) {
        sampleRate_ = sampleRate > 0 ? sampleRate : 48000;
        channels_ = channels > 0 ? channels : 2;
    }

    void writePat(std::vector<uint8_t>& out) {
        uint8_t section[16];
        section[0] = 0x00;
        section[1] = 0xB0;
        section[2] = 0x0D;
        section[3] = 0x00;
        section[4] = 0x01;
        section[5] = 0xC1;
        section[6] = 0x00;
        section[7] = 0x00;
        section[8] = 0x00;
        section[9] = 0x01;
        section[10] = static_cast<uint8_t>(0xE0 | ((PID_PMT >> 8) & 0x1F));
        section[11] = static_cast<uint8_t>(PID_PMT & 0xFF);
        uint32_t crc = crc32Mpeg(section, 12);
        section[12] = (crc >> 24) & 0xFF;
        section[13] = (crc >> 16) & 0xFF;
        section[14] = (crc >> 8) & 0xFF;
        section[15] = crc & 0xFF;
        psi(out, PID_PAT, section, 16, ccPat_);
    }

    void writePmt(std::vector<uint8_t>& out) {
        uint8_t section[32];
        int i = 0;
        section[i++] = 0x02;
        int lengthAt = i;
        section[i++] = 0xB0;
        section[i++] = 0x00;
        section[i++] = 0x00;
        section[i++] = 0x01;
        section[i++] = 0xC1;
        section[i++] = 0x00;
        section[i++] = 0x00;
        section[i++] = static_cast<uint8_t>(0xE0 | ((PID_VIDEO >> 8) & 0x1F));
        section[i++] = static_cast<uint8_t>(PID_VIDEO & 0xFF);
        section[i++] = 0xF0;
        section[i++] = 0x00;
        section[i++] = STREAM_H264;
        section[i++] = static_cast<uint8_t>(0xE0 | ((PID_VIDEO >> 8) & 0x1F));
        section[i++] = static_cast<uint8_t>(PID_VIDEO & 0xFF);
        section[i++] = 0xF0;
        section[i++] = 0x00;
        section[i++] = STREAM_AAC;
        section[i++] = static_cast<uint8_t>(0xE0 | ((PID_AUDIO >> 8) & 0x1F));
        section[i++] = static_cast<uint8_t>(PID_AUDIO & 0xFF);
        section[i++] = 0xF0;
        section[i++] = 0x00;
        int length = i - 3 + 4;
        section[lengthAt] = static_cast<uint8_t>(0xB0 | ((length >> 8) & 0x0F));
        section[lengthAt + 1] = static_cast<uint8_t>(length & 0xFF);
        uint32_t crc = crc32Mpeg(section, i);
        section[i++] = (crc >> 24) & 0xFF;
        section[i++] = (crc >> 16) & 0xFF;
        section[i++] = (crc >> 8) & 0xFF;
        section[i++] = crc & 0xFF;
        psi(out, PID_PMT, section, i, ccPmt_);
    }

    void video(std::vector<uint8_t>& out, const uint8_t* data, size_t len, int64_t ptsUs,
               bool key) {
        if (len == 0) return;
        std::vector<uint8_t> pes;
        pesHeader(pes, 0xE0, len, ptsUs);
        pes.insert(pes.end(), data, data + len);
        uint64_t pcr = ptsUs > 0
                ? ((static_cast<uint64_t>(ptsUs) * 9 / 100) * 300) & 0x1FFFFFFFFULL
                : 0;
        packets(out, PID_VIDEO, pes.data(), pes.size(), true,
                ptsUs > 0, pcr, key, ccVideo_);
    }

    void audio(std::vector<uint8_t>& out, const uint8_t* data, size_t len, int64_t ptsUs) {
        if (len == 0) return;
        std::vector<uint8_t> adts = adtsHeader(static_cast<int>(len));
        std::vector<uint8_t> pes;
        pesHeader(pes, 0xC0, adts.size() + len, ptsUs);
        pes.insert(pes.end(), adts.begin(), adts.end());
        pes.insert(pes.end(), data, data + len);
        packets(out, PID_AUDIO, pes.data(), pes.size(), true, false, 0, false, ccAudio_);
    }

private:
    int sampleRate_ = 48000;
    int channels_ = 2;
    uint8_t ccPat_ = 0;
    uint8_t ccPmt_ = 0;
    uint8_t ccVideo_ = 0;
    uint8_t ccAudio_ = 0;

    std::vector<uint8_t> adtsHeader(int payload) {
        int profile = 2;   // AAC LC (objeto 2)
        int index = sampleRateIndex(sampleRate_);
        int frameLength = payload + 7;
        std::vector<uint8_t> h(7);
        h[0] = 0xFF;
        h[1] = 0xF1;   // MPEG-4, capa 0, sin CRC
        h[2] = static_cast<uint8_t>(((profile - 1) << 6) | (index << 2) |
                ((channels_ >> 2) & 0x01));
        h[3] = static_cast<uint8_t>(((channels_ & 0x03) << 6) | ((frameLength >> 11) & 0x03));
        h[4] = static_cast<uint8_t>((frameLength >> 3) & 0xFF);
        h[5] = static_cast<uint8_t>(((frameLength & 0x07) << 5) | 0x1F);
        h[6] = 0xFC;
        return h;
    }

    void pesHeader(std::vector<uint8_t>& out, int streamId, size_t payload, int64_t ptsUs) {
        long long pts = (static_cast<long long>(ptsUs) * 9) / 100;
        pts &= 0x1FFFFFFFFLL;
        out.push_back(0x00);
        out.push_back(0x00);
        out.push_back(0x01);
        out.push_back(static_cast<uint8_t>(streamId));
        size_t length = payload + 8;
        if (streamId == 0xE0 || length > 0xFFFF) {
            out.push_back(0);
            out.push_back(0);
        } else {
            out.push_back(static_cast<uint8_t>((length >> 8) & 0xFF));
            out.push_back(static_cast<uint8_t>(length & 0xFF));
        }
        out.push_back(0x84);
        out.push_back(0x80);
        out.push_back(0x05);
        out.push_back(static_cast<uint8_t>(0x21 | ((pts >> 29) & 0x0E)));
        out.push_back(static_cast<uint8_t>((pts >> 22) & 0xFF));
        out.push_back(static_cast<uint8_t>(0x01 | ((pts >> 14) & 0xFE)));
        out.push_back(static_cast<uint8_t>((pts >> 7) & 0xFF));
        out.push_back(static_cast<uint8_t>(0x01 | ((pts << 1) & 0xFE)));
    }

    void psi(std::vector<uint8_t>& out, int pid, const uint8_t* section, size_t len,
             uint8_t& counter) {
        std::vector<uint8_t> payload;
        payload.push_back(0x00);
        payload.insert(payload.end(), section, section + len);
        packets(out, pid, payload.data(), payload.size(), true, false, 0, false, counter);
    }

    void packets(std::vector<uint8_t>& out, int pid, const uint8_t* data, size_t len,
                 bool pusi, bool withPcr, uint64_t pcrBase, bool randomAccess,
                 uint8_t& counter) {
        size_t offset = 0;
        bool first = true;
        do {
            size_t remaining = len - offset;
            size_t content = 0;
            if (first && (withPcr || randomAccess)) {
                content = 1;
                if (withPcr) content += 6;
            }
            bool needAf = content > 0 || remaining < 184;
            size_t afLength = 0;
            size_t payloadSpace = 184;
            if (needAf) {
                afLength = content;
                if (remaining < 183 - content) afLength = 183 - remaining;
                payloadSpace = 183 - afLength;
            }
            uint8_t packet[TS_PACKET];
            memset(packet, 0xFF, sizeof(packet));
            packet[0] = 0x47;
            packet[1] = static_cast<uint8_t>(((pusi && first) ? 0x40 : 0x00) |
                    ((pid >> 8) & 0x1F));
            packet[2] = static_cast<uint8_t>(pid & 0xFF);
            packet[3] = static_cast<uint8_t>(((needAf ? 3 : 1) << 4) | (counter & 0x0F));
            counter = static_cast<uint8_t>((counter + 1) & 0x0F);
            size_t payloadAt = 4;
            if (needAf) {
                packet[4] = static_cast<uint8_t>(afLength);
                size_t at = 5;
                if (afLength > 0) {
                    uint8_t flags = 0;
                    if (first && withPcr) flags |= 0x10;
                    if (first && randomAccess) flags |= 0x40;
                    packet[at++] = flags;
                    if (first && withPcr) {
                        packet[at++] = static_cast<uint8_t>((pcrBase >> 25) & 0xFF);
                        packet[at++] = static_cast<uint8_t>((pcrBase >> 17) & 0xFF);
                        packet[at++] = static_cast<uint8_t>((pcrBase >> 9) & 0xFF);
                        packet[at++] = static_cast<uint8_t>((pcrBase >> 1) & 0xFF);
                        packet[at++] = static_cast<uint8_t>(((pcrBase & 0x1) << 7) | 0x7E);
                        packet[at++] = 0x00;
                    }
                }
                payloadAt = 5 + afLength;
            }
            size_t copy = remaining < payloadSpace ? remaining : payloadSpace;
            if (copy > TS_PACKET - payloadAt) copy = TS_PACKET - payloadAt;
            if (copy > 0) memcpy(packet + payloadAt, data + offset, copy);
            out.insert(out.end(), packet, packet + TS_PACKET);
            offset += copy;
            pusi = false;
            first = false;
        } while (offset < len);
    }
};

// ---------------------------------------------------------- demultiplexor --

struct TsFrame {
    int type = 0;   // 1 vídeo, 2 audio
    int64_t ptsUs = 0;
    bool key = false;
    std::vector<uint8_t> bytes;
};

class TsDemux {
public:
    void feed(const uint8_t* data, size_t len, const std::function<void(TsFrame&&)>& sink) {
        // SRT entrega bloques de tamaño arbitrario: el sobrante de un bloque se
        // guarda y se une al siguiente. Sin esto se pierde el alineamiento de los
        // paquetes de 188 bytes y la imagen sale cortada y con rayas.
        rest_.insert(rest_.end(), data, data + len);
        size_t offset = 0;
        while (rest_.size() - offset >= TS_PACKET) {
            if (rest_[offset] != 0x47) {
                // Resincroniza: busca un 0x47 que además tenga otro 188 bytes después.
                size_t next = offset + 1;
                while (next < rest_.size()) {
                    if (rest_[next] == 0x47 &&
                            (rest_.size() - next < TS_PACKET || rest_[next + TS_PACKET] == 0x47)) {
                        break;
                    }
                    next++;
                }
                offset = next;
                continue;
            }
            parsePacket(rest_.data() + offset, sink);
            offset += TS_PACKET;
        }
        if (offset > 0) rest_.erase(rest_.begin(), rest_.begin() + offset);
    }

private:
    std::vector<uint8_t> rest_;

    int pmtPid_ = -1;
    int videoPid_ = -1;
    int audioPid_ = -1;
    int audioRate_ = 48000;
    std::map<int, std::vector<uint8_t>> pending_;

    static int64_t readPts(const uint8_t* p) {
        int64_t pts = ((static_cast<int64_t>(p[0]) & 0x0E) << 29) |
                ((static_cast<int64_t>(p[1]) & 0xFF) << 22) |
                ((static_cast<int64_t>(p[2]) & 0xFE) << 14) |
                ((static_cast<int64_t>(p[3]) & 0xFF) << 7) |
                ((static_cast<int64_t>(p[4]) & 0xFE) >> 1);
        return pts;
    }

    void parsePacket(const uint8_t* packet, const std::function<void(TsFrame&&)>& sink) {
        int pid = ((packet[1] & 0x1F) << 8) | packet[2];
        bool pusi = (packet[1] & 0x40) != 0;
        int afc = (packet[3] >> 4) & 0x03;
        if (!(afc & 0x01)) return;
        size_t offset = 4;
        if (afc & 0x02) {
            size_t af = packet[4];
            offset = 5 + af;
            if (offset >= TS_PACKET) return;
        }
        const uint8_t* payload = packet + offset;
        size_t size = TS_PACKET - offset;

        if (pid == PID_PAT) {
            parsePat(payload, size);
            return;
        }
        if (pid == pmtPid_) {
            parsePmt(payload, size);
            return;
        }
        if (pid != videoPid_ && pid != audioPid_) return;
        if (pusi) {
            flush(pid, sink);
            pending_[pid].clear();
        }
        auto& buffer = pending_[pid];
        buffer.insert(buffer.end(), payload, payload + size);
    }

    void parsePat(const uint8_t* payload, size_t size) {
        if (size < 9) return;
        size_t at = 1 + payload[0];
        if (at + 12 > size) return;
        const uint8_t* section = payload + at;
        int length = ((section[1] & 0x0F) << 8) | section[2];
        for (int i = 8; i + 4 <= length + 3 - 4; i += 4) {
            int program = (section[i] << 8) | section[i + 1];
            if (program == 0) continue;
            pmtPid_ = ((section[i + 2] & 0x1F) << 8) | section[i + 3];
        }
    }

    void parsePmt(const uint8_t* payload, size_t size) {
        if (size < 13) return;
        size_t at = 1 + payload[0];
        if (at + 12 > size) return;
        const uint8_t* section = payload + at;
        int length = ((section[1] & 0x0F) << 8) | section[2];
        int infoLength = ((section[10] & 0x0F) << 8) | section[11];
        int end = 3 + length - 4;
        int i = 12 + infoLength;
        while (i + 5 <= end) {
            int type = section[i];
            int pid = ((section[i + 1] & 0x1F) << 8) | section[i + 2];
            int esLength = ((section[i + 3] & 0x0F) << 8) | section[i + 4];
            if (type == STREAM_H264 || type == 0x24) videoPid_ = pid;
            else if (type == STREAM_AAC || type == 0x11) audioPid_ = pid;
            i += 5 + esLength;
        }
    }

    void flush(int pid, const std::function<void(TsFrame&&)>& sink) {
        auto it = pending_.find(pid);
        if (it == pending_.end() || it->second.size() < 9) return;
        const std::vector<uint8_t>& pes = it->second;
        if (pes[0] != 0 || pes[1] != 0 || pes[2] != 1) return;
        int flags = pes[7];
        int headerLength = pes[8];
        size_t payloadAt = 9 + headerLength;
        if (payloadAt > pes.size()) return;
        int64_t pts = 0;
        if (flags & 0x80) pts = readPts(&pes[9]);
        if (pid == videoPid_) {
            TsFrame frame;
            frame.type = 1;
            frame.ptsUs = pts * 100 / 9;
            frame.bytes.assign(pes.begin() + payloadAt, pes.end());
            if (!frame.bytes.empty()) sink(std::move(frame));
        } else if (pid == audioPid_) {
            size_t at = payloadAt;
            int64_t framePts = pts;
            while (at + 7 <= pes.size()) {
                if (pes[at] != 0xFF || (pes[at + 1] & 0xF0) != 0xF0) break;
                int protectionAbsent = pes[at + 1] & 0x01;
                int header = protectionAbsent ? 7 : 9;
                size_t frameLength = ((static_cast<size_t>(pes[at + 3]) & 0x03) << 11) |
                        (static_cast<size_t>(pes[at + 4]) << 3) |
                        ((pes[at + 5] & 0xE0) >> 5);
                if (frameLength < static_cast<size_t>(header) || at + frameLength > pes.size())
                    break;
                TsFrame frame;
                frame.type = 2;
                frame.ptsUs = framePts * 100 / 9;
                frame.bytes.assign(pes.begin() + at, pes.begin() + at + frameLength);
                sink(std::move(frame));
                at += frameLength;
                framePts += (1024LL * 90000) / audioRate_;
            }
        }
    }
};

// -------------------------------------------------------------- emisor --

bool hasParameterSets(const uint8_t* data, size_t len) {
    size_t i = 0;
    bool sps = false;
    bool pps = false;
    while (i + 3 < len) {
        if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
            int type = data[i + 3] & 0x1F;
            if (type == 7) sps = true;
            if (type == 8) pps = true;
            i += 3;
        } else {
            i++;
        }
    }
    return sps && pps;
}

class Sender {
public:
    explicit Sender(const SrtUrl& parsed) : url(parsed) {}

    SrtUrl url;
    std::atomic<bool> closed{false};
    std::mutex queueMutex;
    std::condition_variable queueCv;
    std::deque<TsFrame> queue;
    std::thread muxThread;
    std::thread acceptThread;
    std::thread connectThread;
    std::mutex clientsMutex;
    std::vector<SRTSOCKET> clients;
    std::atomic<int> clientCount{0};
    std::mutex statsMutex;
    int rttMs = 0;
    int lossPermille = 0;
    int kbps = 0;
    TsMux mux;
    std::mutex paramMutex;
    std::vector<uint8_t> parameterSets;
    std::string error;
    int listenPort = 0;

    ~Sender() {
        closed = true;
        queueCv.notify_all();
        if (muxThread.joinable()) muxThread.join();
        if (acceptThread.joinable()) acceptThread.join();
        if (connectThread.joinable()) connectThread.join();
        {
            std::lock_guard<std::mutex> lock(clientsMutex);
            for (SRTSOCKET sock : clients) srt_close(sock);
            clients.clear();
        }
    }

    void push(TsFrame&& frame) {
        {
            std::lock_guard<std::mutex> lock(queueMutex);
            size_t limit = frame.type == 1 ? 48 : 240;
            size_t count = 0;
            for (const auto& entry : queue) if (entry.type == frame.type) count++;
            if (count >= limit) {
                // Se descarta lo más viejo del mismo tipo: mantener el flujo vivo
                // importa más que entregar cada cuadro.
                for (auto it = queue.begin(); it != queue.end(); ++it) {
                    if (it->type == frame.type) {
                        queue.erase(it);
                        break;
                    }
                }
            }
            queue.push_back(std::move(frame));
        }
        queueCv.notify_one();
    }

    void start() {
        // En modo listener el emisor espera que el receptor llame; en modo caller
        // es el emisor el que llama y se reconecta si el receptor se cae.
        if (url.listener) acceptThread = std::thread([this] { acceptLoop(); });
        else connectThread = std::thread([this] { connectLoop(); });
        muxThread = std::thread([this] { muxLoop(); });
    }

    void connectLoop() {
        while (!closed) {
            SRTSOCKET sock = srt_create_socket();
            if (sock == SRT_INVALID_SOCK) {
                error = std::string("no se pudo crear el socket SRT: ") +
                        srt_getlasterror_str();
                std::this_thread::sleep_for(std::chrono::milliseconds(1000));
                continue;
            }
            configureSocket(sock, url);
            sockaddr_in address{};
            address.sin_family = AF_INET;
            address.sin_port = htons(static_cast<uint16_t>(url.port));
            if (inet_pton(AF_INET, url.host.c_str(), &address.sin_addr) != 1) {
                error = "dirección SRT inválida";
                srt_close(sock);
                std::this_thread::sleep_for(std::chrono::milliseconds(1000));
                continue;
            }
            if (srt_connect(sock, reinterpret_cast<sockaddr*>(&address),
                            sizeof(address)) == SRT_ERROR) {
                error = std::string("connect: ") + srt_getlasterror_str();
                srt_close(sock);
                std::this_thread::sleep_for(std::chrono::milliseconds(1000));
                continue;
            }
            error.clear();
            {
                std::lock_guard<std::mutex> lock(clientsMutex);
                clients.push_back(sock);
                clientCount = static_cast<int>(clients.size());
            }
            LOGI("Conectado al receptor SRT %s:%d", url.host.c_str(), url.port);
            while (!closed) {
                std::this_thread::sleep_for(std::chrono::milliseconds(400));
                std::lock_guard<std::mutex> lock(clientsMutex);
                if (std::find(clients.begin(), clients.end(), sock) == clients.end()) break;
            }
            {
                std::lock_guard<std::mutex> lock(clientsMutex);
                auto it = std::find(clients.begin(), clients.end(), sock);
                if (it != clients.end()) {
                    srt_close(sock);
                    clients.erase(it);
                }
                clientCount = static_cast<int>(clients.size());
            }
        }
    }

    void acceptLoop() {
        SRTSOCKET listener = srt_create_socket();
        if (listener == SRT_INVALID_SOCK) {
            error = "no se pudo crear el socket SRT";
            return;
        }
        configureSocket(listener, url);
        int yes = 1;
        srt_setsockflag(listener, SRTO_REUSEADDR, &yes, sizeof(yes));
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_port = htons(static_cast<uint16_t>(url.port));
        if (url.host.empty() || url.host == "0.0.0.0") {
            address.sin_addr.s_addr = INADDR_ANY;
        } else {
            inet_pton(AF_INET, url.host.c_str(), &address.sin_addr);
        }
        if (srt_bind(listener, reinterpret_cast<sockaddr*>(&address), sizeof(address)) ==
                SRT_ERROR) {
            error = std::string("bind: ") + srt_getlasterror_str();
            LOGI("Emisor: %s (puerto %d)", error.c_str(), url.port);
            srt_close(listener);
            return;
        }
        if (srt_listen(listener, 4) == SRT_ERROR) {
            error = std::string("listen: ") + srt_getlasterror_str();
            srt_close(listener);
            return;
        }
        listenPort = url.port;
        while (!closed) {
            sockaddr_storage peer{};
            int peerLength = sizeof(peer);
            SRTSOCKET client = srt_accept(listener, reinterpret_cast<sockaddr*>(&peer),
                                          &peerLength);
            if (client == SRT_INVALID_SOCK) {
                if (srt_getlasterror(nullptr) == SRT_EASYNCRCV) continue;
                continue;
            }
            configureSocket(client, url);
            {
                std::lock_guard<std::mutex> lock(clientsMutex);
                clients.push_back(client);
                clientCount = static_cast<int>(clients.size());
            }
            LOGI("Receptor SRT conectado (%zu)", clients.size());
        }
        srt_close(listener);
    }

    void muxLoop() {
        int64_t lastPsi = 0;
        std::vector<uint8_t> out;
        while (!closed) {
            TsFrame frame;
            bool hasFrame = false;
            {
                std::unique_lock<std::mutex> lock(queueMutex);
                queueCv.wait_for(lock, std::chrono::milliseconds(100), [this] {
                    return closed || !queue.empty();
                });
                if (closed) break;
                if (!queue.empty()) {
                    frame = std::move(queue.front());
                    queue.pop_front();
                    hasFrame = true;
                }
            }
            int64_t now = nowMs();
            out.clear();
            if (now - lastPsi >= 400) {
                mux.writePat(out);
                mux.writePmt(out);
                lastPsi = now;
            }
            if (hasFrame) {
                if (frame.type == 1) {
                    if (hasParameterSets(frame.bytes.data(), frame.bytes.size())) {
                        std::lock_guard<std::mutex> lock(paramMutex);
                        parameterSets = frame.bytes;
                    }
                    bool key = false;
                    for (size_t i = 0; i + 3 < frame.bytes.size(); i++) {
                        if (frame.bytes[i] == 0 && frame.bytes[i + 1] == 0 &&
                                frame.bytes[i + 2] == 1 && (frame.bytes[i + 3] & 0x1F) == 5) {
                            key = true;
                            break;
                        }
                    }
                    bool hasSlice = false;
                    for (size_t i = 0; i + 3 < frame.bytes.size(); i++) {
                        if (frame.bytes[i] == 0 && frame.bytes[i + 1] == 0 &&
                                frame.bytes[i + 2] == 1) {
                            int nalType = frame.bytes[i + 3] & 0x1F;
                            if (nalType == 1 || nalType == 5) hasSlice = true;
                        }
                    }
                    if (!hasSlice && hasParameterSets(frame.bytes.data(), frame.bytes.size())) {
                        continue;
                    }
                    const std::vector<uint8_t>* payload = &frame.bytes;
                    std::vector<uint8_t> withSets;
                    if (key) {
                        std::lock_guard<std::mutex> lock(paramMutex);
                        if (!parameterSets.empty() &&
                                !hasParameterSets(frame.bytes.data(), frame.bytes.size())) {
                            withSets = parameterSets;
                            withSets.insert(withSets.end(), frame.bytes.begin(),
                                            frame.bytes.end());
                            payload = &withSets;
                        }
                    }
                    mux.video(out, payload->data(), payload->size(), frame.ptsUs, key);
                } else if (frame.type == 2) {
                    mux.audio(out, frame.bytes.data(), frame.bytes.size(), frame.ptsUs);
                }
            }
            if (!out.empty()) broadcast(out);
        }
    }

    void broadcast(const std::vector<uint8_t>& data) {
        std::vector<SRTSOCKET> snapshot;
        {
            std::lock_guard<std::mutex> lock(clientsMutex);
            snapshot = clients;
        }
        if (snapshot.empty()) return;
        // SRT no parte los mensajes: hay que enviar trozos de como mucho el
        // tamaño de carga del socket (LIVE usa 1316 bytes). Un bloque MPEG-TS
        // completo supera ese límite y el envío fallaba sin mandar los cuadros.
        constexpr size_t maxChunk = 1316;
        std::vector<SRTSOCKET> failed;
        for (SRTSOCKET client : snapshot) {
            size_t offset = 0;
            while (offset < data.size()) {
                size_t chunk = std::min(maxChunk, data.size() - offset);
                int sent = srt_sendmsg(client,
                                       reinterpret_cast<const char*>(data.data()) + offset,
                                       static_cast<int>(chunk), -1, false);
                if (sent < 0) {
                    LOGI("Envío SRT falló (%zu de %zu bytes): %s", offset, data.size(),
                         srt_getlasterror_str());
                    failed.push_back(client);
                    break;
                }
                offset += static_cast<size_t>(sent);
            }
        }
        if (!failed.empty()) {
            std::lock_guard<std::mutex> lock(clientsMutex);
            for (SRTSOCKET sock : failed) {
                srt_close(sock);
                clients.erase(std::remove(clients.begin(), clients.end(), sock), clients.end());
            }
            clientCount = static_cast<int>(clients.size());
        }
        SRT_TRACEBSTATS stats{};
        SRTSOCKET sample = SRT_INVALID_SOCK;
        {
            std::lock_guard<std::mutex> lock(clientsMutex);
            if (!clients.empty()) sample = clients.front();
        }
        if (sample != SRT_INVALID_SOCK && srt_bstats(sample, &stats, 0) == 0) {
            std::lock_guard<std::mutex> lock(statsMutex);
            rttMs = static_cast<int>(stats.msRTT);
            kbps = static_cast<int>(stats.mbpsSendRate * 1000);
            int total = stats.pktSentTotal > 0 ? static_cast<int>(stats.pktSentTotal) : 0;
            lossPermille = total > 0
                    ? static_cast<int>(stats.pktSndLossTotal * 1000 / total)
                    : 0;
        }
    }
};

// ------------------------------------------------------------ receptor --

class Receiver {
public:
    explicit Receiver(const SrtUrl& parsed) : url(parsed) {}

    SrtUrl url;
    std::atomic<bool> closed{false};
    std::thread thread;
    std::mutex mutex;
    std::condition_variable cv;
    std::deque<TsFrame> queue;
    std::atomic<bool> connected{false};
    std::mutex statsMutex;
    int rttMs = 0;
    int lossPermille = 0;
    int kbps = 0;
    std::string error;

    ~Receiver() {
        closed = true;
        cv.notify_all();
        if (thread.joinable()) thread.join();
    }

    void start() { thread = std::thread([this] { run(); }); }

    void run() {
        TsDemux demux;
        while (!closed) {
            SRTSOCKET sock = open();
            if (sock == SRT_INVALID_SOCK) {
                std::this_thread::sleep_for(std::chrono::milliseconds(1000));
                continue;
            }
            connected = true;
            // Bloque amplio: srt_recvmsg trunca el mensaje si no cabe entero.
            std::vector<char> buffer(64 * 1024);
            int64_t lastStats = 0;
            while (!closed) {
                int read = srt_recvmsg(sock, buffer.data(), static_cast<int>(buffer.size()));
                if (read > 0) {
                    demux.feed(reinterpret_cast<const uint8_t*>(buffer.data()),
                               static_cast<size_t>(read),
                               [this](TsFrame&& frame) { push(std::move(frame)); });
                } else {
                    int code = srt_getlasterror(nullptr);
                    if (code == SRT_EASYNCRCV || code == SRT_ETIMEOUT) {
                        // Sin datos en este ciclo: sólo se mira el estado.
                    } else {
                        error = srt_getlasterror_str();
                        break;
                    }
                }
                int64_t now = nowMs();
                if (now - lastStats >= 500) {
                    lastStats = now;
                    SRT_TRACEBSTATS stats{};
                    if (srt_bstats(sock, &stats, 0) == 0) {
                        std::lock_guard<std::mutex> lock(statsMutex);
                        rttMs = static_cast<int>(stats.msRTT);
                        kbps = static_cast<int>(stats.mbpsRecvRate * 1000);
                        int total = stats.pktRecvTotal > 0
                                ? static_cast<int>(stats.pktRecvTotal) : 0;
                        lossPermille = total > 0
                                ? static_cast<int>(stats.pktRcvLossTotal * 1000 / total)
                                : 0;
                    }
                }
            }
            connected = false;
            srt_close(sock);
            if (!closed) std::this_thread::sleep_for(std::chrono::milliseconds(1000));
        }
    }

    SRTSOCKET open() {
        SRTSOCKET sock = srt_create_socket();
        if (sock == SRT_INVALID_SOCK) {
            error = "no se pudo crear el socket SRT";
            return SRT_INVALID_SOCK;
        }
        configureSocket(sock, url);
        if (url.listener) {
            int yes = 1;
            srt_setsockflag(sock, SRTO_REUSEADDR, &yes, sizeof(yes));
            sockaddr_in address{};
            address.sin_family = AF_INET;
            address.sin_port = htons(static_cast<uint16_t>(url.port));
            if (url.host.empty() || url.host == "0.0.0.0") {
                address.sin_addr.s_addr = INADDR_ANY;
            } else {
                inet_pton(AF_INET, url.host.c_str(), &address.sin_addr);
            }
            if (srt_bind(sock, reinterpret_cast<sockaddr*>(&address), sizeof(address)) ==
                    SRT_ERROR || srt_listen(sock, 1) == SRT_ERROR) {
                error = srt_getlasterror_str();
                srt_close(sock);
                return SRT_INVALID_SOCK;
            }
            sockaddr_storage peer{};
            int peerLength = sizeof(peer);
            SRTSOCKET client = srt_accept(sock, reinterpret_cast<sockaddr*>(&peer),
                                          &peerLength);
            srt_close(sock);
            if (client == SRT_INVALID_SOCK) {
                error = srt_getlasterror_str();
                return SRT_INVALID_SOCK;
            }
            configureSocket(client, url);
            return client;
        }
        int timeout = 3000;
        srt_setsockflag(sock, SRTO_RCVTIMEO, &timeout, sizeof(timeout));
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_port = htons(static_cast<uint16_t>(url.port));
        if (inet_pton(AF_INET, url.host.c_str(), &address.sin_addr) == SRT_ERROR) {
            error = "dirección SRT inválida";
            srt_close(sock);
            return SRT_INVALID_SOCK;
        }
        if (srt_connect(sock, reinterpret_cast<sockaddr*>(&address), sizeof(address)) ==
                SRT_ERROR) {
            error = srt_getlasterror_str();
            srt_close(sock);
            return SRT_INVALID_SOCK;
        }
        return sock;
    }

    void push(TsFrame&& frame) {
        {
            std::lock_guard<std::mutex> lock(mutex);
            if (queue.size() > 180) queue.pop_front();
            queue.push_back(std::move(frame));
        }
        cv.notify_one();
    }

    bool read(TsFrame& out, int timeoutMs) {
        std::unique_lock<std::mutex> lock(mutex);
        if (!cv.wait_for(lock, std::chrono::milliseconds(timeoutMs),
                         [this] { return closed || !queue.empty(); })) {
            return false;
        }
        if (queue.empty()) return false;
        out = std::move(queue.front());
        queue.pop_front();
        return true;
    }
};

std::mutex registryMutex;
std::map<jlong, Sender*> senders;
std::map<jlong, Receiver*> receivers;
jlong nextHandle = 1;

Sender* senderFor(jlong handle) {
    std::lock_guard<std::mutex> lock(registryMutex);
    auto it = senders.find(handle);
    return it == senders.end() ? nullptr : it->second;
}

Receiver* receiverFor(jlong handle) {
    std::lock_guard<std::mutex> lock(registryMutex);
    auto it = receivers.find(handle);
    return it == receivers.end() ? nullptr : it->second;
}

std::string fromJava(JNIEnv* env, jstring value) {
    if (value == nullptr) return "";
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars == nullptr ? "" : chars;
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return result;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_srtapp_camera_srt_SrtNative_init(JNIEnv*, jobject) {
    static std::once_flag once;
    static bool ok = false;
    std::call_once(once, [] {
        if (srt_startup() == 0) {
            srt_setloglevel(LOG_WARNING);
            ok = true;
        }
    });
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_srtapp_camera_srt_SrtNative_version(JNIEnv* env, jobject) {
    return env->NewStringUTF(SRT_VERSION_STRING);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_srtapp_camera_srt_SrtNative_lastError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(registryMutex);
    std::string message = srt_getlasterror_str();
    return env->NewStringUTF(message.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_srtapp_camera_srt_SrtNative_senderCreate(JNIEnv* env, jobject, jstring url) {
    std::string text = fromJava(env, url);
    LOGI("senderCreate url=%s", text.c_str());
    SrtUrl parsed = parseUrl(text);
    LOGI("senderCreate host=%s port=%d listener=%d latency=%d", parsed.host.c_str(),
         parsed.port, parsed.listener ? 1 : 0, parsed.latencyMs);
    auto* sender = new Sender(parsed);
    {
        std::lock_guard<std::mutex> lock(registryMutex);
        jlong handle = nextHandle++;
        senders[handle] = sender;
        sender->start();
        return handle;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_srtapp_camera_srt_SrtNative_senderAudioFormat(JNIEnv*, jobject, jlong handle,
                                                       jint sampleRate, jint channels) {
    Sender* sender = senderFor(handle);
    if (sender == nullptr) return;
    std::lock_guard<std::mutex> lock(sender->queueMutex);
    sender->mux.setAudioFormat(sampleRate, channels);
}

extern "C" JNIEXPORT void JNICALL
Java_com_srtapp_camera_srt_SrtNative_sendVideo(JNIEnv* env, jobject, jlong handle,
                                               jbyteArray data, jint length, jlong ptsUs,
                                               jboolean) {
    Sender* sender = senderFor(handle);
    if (sender == nullptr || data == nullptr || length <= 0) return;
    TsFrame frame;
    frame.type = 1;
    frame.ptsUs = ptsUs;
    frame.bytes.resize(static_cast<size_t>(length));
    env->GetByteArrayRegion(data, 0, length,
                            reinterpret_cast<jbyte*>(frame.bytes.data()));
    sender->push(std::move(frame));
}

extern "C" JNIEXPORT void JNICALL
Java_com_srtapp_camera_srt_SrtNative_sendAudio(JNIEnv* env, jobject, jlong handle,
                                               jbyteArray data, jint length, jlong ptsUs) {
    Sender* sender = senderFor(handle);
    if (sender == nullptr || data == nullptr || length <= 0) return;
    TsFrame frame;
    frame.type = 2;
    frame.ptsUs = ptsUs;
    frame.bytes.resize(static_cast<size_t>(length));
    env->GetByteArrayRegion(data, 0, length,
                            reinterpret_cast<jbyte*>(frame.bytes.data()));
    sender->push(std::move(frame));
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_srtapp_camera_srt_SrtNative_senderStats(JNIEnv* env, jobject, jlong handle) {
    jint values[5] = {0, 0, 0, 0, 0};
    Sender* sender = senderFor(handle);
    if (sender != nullptr) {
        values[0] = sender->clientCount.load();
        values[1] = sender->clientCount.load() > 0 ? 1 : 0;
        std::lock_guard<std::mutex> lock(sender->statsMutex);
        values[2] = sender->rttMs;
        values[3] = sender->lossPermille;
        values[4] = sender->kbps;
    }
    jintArray result = env->NewIntArray(5);
    env->SetIntArrayRegion(result, 0, 5, values);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_srtapp_camera_srt_SrtNative_senderConnections(JNIEnv*, jobject, jlong handle) {
    Sender* sender = senderFor(handle);
    return sender == nullptr ? 0 : sender->clientCount.load();
}

extern "C" JNIEXPORT void JNICALL
Java_com_srtapp_camera_srt_SrtNative_senderDestroy(JNIEnv*, jobject, jlong handle) {
    Sender* sender = nullptr;
    {
        std::lock_guard<std::mutex> lock(registryMutex);
        auto it = senders.find(handle);
        if (it == senders.end()) return;
        sender = it->second;
        senders.erase(it);
    }
    delete sender;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_srtapp_camera_srt_SrtNative_recvCreate(JNIEnv* env, jobject, jstring url) {
    SrtUrl parsed = parseUrl(fromJava(env, url));
    auto* receiver = new Receiver(parsed);
    std::lock_guard<std::mutex> lock(registryMutex);
    jlong handle = nextHandle++;
    receivers[handle] = receiver;
    receiver->start();
    return handle;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_srtapp_camera_srt_SrtNative_recvRead(JNIEnv* env, jobject, jlong handle,
                                              jbyteArray data, jint timeoutMs) {
    jint values[4] = {0, 0, 0, 0};
    Receiver* receiver = receiverFor(handle);
    if (receiver != nullptr) {
        TsFrame frame;
        if (receiver->read(frame, timeoutMs > 0 ? timeoutMs : 100)) {
            jsize capacity = env->GetArrayLength(data);
            jsize length = static_cast<jsize>(frame.bytes.size());
            if (length > capacity) length = capacity;
            env->SetByteArrayRegion(data, 0, length,
                                    reinterpret_cast<const jbyte*>(frame.bytes.data()));
            values[0] = frame.type;
            values[1] = length;
            values[2] = static_cast<jint>(frame.ptsUs / 1000);
            values[3] = frame.type == 1 ? 1 : 0;
        }
    }
    jintArray result = env->NewIntArray(4);
    env->SetIntArrayRegion(result, 0, 4, values);
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_srtapp_camera_srt_SrtNative_recvStats(JNIEnv* env, jobject, jlong handle) {
    jint values[4] = {0, 0, 0, 0};
    Receiver* receiver = receiverFor(handle);
    if (receiver != nullptr) {
        values[0] = receiver->connected.load() ? 1 : 0;
        std::lock_guard<std::mutex> lock(receiver->statsMutex);
        values[1] = receiver->rttMs;
        values[2] = receiver->lossPermille;
        values[3] = receiver->kbps;
    }
    jintArray result = env->NewIntArray(4);
    env->SetIntArrayRegion(result, 0, 4, values);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_srtapp_camera_srt_SrtNative_recvError(JNIEnv* env, jobject, jlong handle) {
    Receiver* receiver = receiverFor(handle);
    std::string message = receiver == nullptr ? "" : receiver->error;
    return env->NewStringUTF(message.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_srtapp_camera_srt_SrtNative_recvDestroy(JNIEnv*, jobject, jlong handle) {
    Receiver* receiver = nullptr;
    {
        std::lock_guard<std::mutex> lock(registryMutex);
        auto it = receivers.find(handle);
        if (it == receivers.end()) return;
        receiver = it->second;
        receivers.erase(it);
    }
    delete receiver;
}
