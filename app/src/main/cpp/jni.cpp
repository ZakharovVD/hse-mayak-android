#include <jni.h>
#include <ggwave/ggwave.h>
#include <array>
#include <algorithm>
#include <cmath>
#include <memory>
#include <mutex>
#include <vector>

namespace {
std::mutex modemMutex;
constexpr int maxDataPacket = 100; // 80 bytes of data plus the Mayak frame header and CRC
constexpr int maxRecoveryPacket = maxDataPacket + 2; // recovery packets include the tail length
constexpr int quietHeader = 3;
constexpr int quietPacket = maxDataPacket + quietHeader;
constexpr int shortTextPacket = 33; // MYS1, session, length, 16 text bytes, CRC32
constexpr std::array<unsigned char, 4> shortTextTag {'M', 'Y', 'S', '1'};
constexpr std::array<unsigned char, 4> chatControlTag {'M', 'Y', 'C', '1'};
constexpr auto quietProtocol = GGWAVE_PROTOCOL_CUSTOM_0;
constexpr unsigned char quietTagFirst = 0x4d;
constexpr unsigned char quietTagSecond = 0x51;
constexpr int legacyBin = 384;
constexpr int ultraBin = 440; // 20,625 Hz at 48 kHz / 1024
constexpr int highBin = 472;  // 22,125–22,828.125 Hz on the same grid
struct FixedBand {
    std::unique_ptr<GGWave> full;
    std::unique_ptr<GGWave> compact;
};
struct FixedReceivers {
    FixedBand legacy, ultra, ultraHalfWindow, high, highHalfWindow;
};
std::array<FixedReceivers, GGWAVE_MAX_INSTANCES> fixedModems;

bool validHandle(int handle) { return handle >= 0 && handle < GGWAVE_MAX_INSTANCES; }

// The fixed-size mono-tone carrier uses 16 FFT bins at 48 kHz / 1024 samples.
// The original packet length travels inside the fixed frame so Mayak's CRC remains intact.
std::unique_ptr<GGWave> createQuiet(bool receive, int wireSize, int firstBin) {
    auto &rx = GGWave::Protocols::rx();
    auto &tx = GGWave::Protocols::tx();
    const auto savedRx = rx;
    const auto savedTx = tx;
    const GGWave::Protocol profile { "Mayak mono", static_cast<int16_t>(firstBin), 3, 1, 2, true };
    rx.data[quietProtocol] = profile;
    tx.data[quietProtocol] = profile;
    rx.only(quietProtocol);
    tx.only(quietProtocol);
    auto parameters = GGWave::getDefaultParameters();
    parameters.payloadLength = wireSize;
    parameters.sampleFormatInp = GGWAVE_SAMPLE_FORMAT_I16;
    parameters.sampleFormatOut = GGWAVE_SAMPLE_FORMAT_I16;
    parameters.operatingMode = (receive ? GGWAVE_OPERATING_MODE_RX | GGWAVE_OPERATING_MODE_MONO_BAND_RX
                                        : GGWAVE_OPERATING_MODE_TX) |
                               GGWAVE_OPERATING_MODE_USE_DSS;
    auto modem = std::make_unique<GGWave>();
    if (!receive && firstBin != legacyBin) parameters.operatingMode |= GGWAVE_OPERATING_MODE_TX_ONLY_TONES;
    const bool ready = modem->prepare(parameters);
    rx = savedRx;
    tx = savedTx;
    return ready ? std::move(modem) : nullptr;
}

// Constant-envelope FSK inside a packet. Smooth frequency changes keep phase and
// amplitude continuous at symbol boundaries; only packet ends fade to silence.
jshortArray ultrasonicPcm(JNIEnv *env, const GGWave::Tones &tones, int level, int firstBin) {
    constexpr int symbol = 3 * 1024, transition = 192, fade = 480;
    constexpr double pi = 3.14159265358979323846;
    if (tones.size() <= 0 || tones.size() > 286) return nullptr;
    const int total = tones.size() * symbol;
    auto wave = env->NewShortArray(total);
    if (!wave) return nullptr;
    std::array<jshort, symbol> block{};
    double phase = 0, previous = firstBin + tones[0];
    for (int s = 0; s < tones.size(); ++s) {
        if (tones[s] < 0 || tones[s] >= 16) return nullptr;
        const double target = firstBin + tones[s];
        for (int i = 0; i < symbol; ++i) {
            double bin = target;
            if (i < transition && target != previous) {
                double blend = .5 - .5 * std::cos(pi * i / (transition - 1));
                bin = previous + (target - previous) * blend;
            }
            int pos = s * symbol + i;
            int edge = std::min(pos, total - 1 - pos);
            double gain = edge < fade ? .5 - .5 * std::cos(pi * edge / (fade - 1)) : 1;
            block[i] = static_cast<jshort>(std::lround(std::sin(phase) * (32767.0 * level / 100) * gain));
            phase += 2 * pi * bin / 1024;
            if (phase >= 2 * pi) phase -= 2 * pi;
        }
        env->SetShortArrayRegion(wave, s * symbol, symbol, block.data());
        if (env->ExceptionCheck()) return nullptr;
        previous = target;
    }
    return wave;
}

jshortArray encodeQuiet(JNIEnv *env, jint handle, jbyteArray data, int level, bool compact, int firstBin) {
    if (!validHandle(handle) || !data) return nullptr;
    const int length = env->GetArrayLength(data);
    if (length < 1 || length > maxDataPacket || (compact && length != shortTextPacket)) return nullptr;
    std::array<jbyte, quietPacket> packet{};
    if (!compact) {
        packet[0] = quietTagFirst;
        packet[1] = quietTagSecond;
        packet[2] = static_cast<jbyte>(length);
    }
    const int wireSize = compact ? shortTextPacket : quietPacket;
    env->GetByteArrayRegion(data, 0, length, packet.data() + (compact ? 0 : quietHeader));
    std::lock_guard<std::mutex> lock(modemMutex);
    auto &banks = fixedModems[handle];
    auto &band = firstBin == highBin ? banks.high : (firstBin == ultraBin ? banks.ultra : banks.legacy);
    auto &modem = compact ? band.compact : band.full;
    if (!modem) modem = createQuiet(false, wireSize, firstBin);
    if (!modem || !modem->init(wireSize, reinterpret_cast<const char *>(packet.data()), quietProtocol, level)) {
        return nullptr;
    }
    const auto bytes = modem->encode();
    if (firstBin != legacyBin) return bytes ? ultrasonicPcm(env, modem->txTones(), level, firstBin) : nullptr;
    if (bytes == 0 || bytes % sizeof(jshort) || bytes > 2 * 48000 * 32) return nullptr;
    const auto count = static_cast<jsize>(bytes / sizeof(jshort));
    auto wave = env->NewShortArray(count);
    if (wave) env->SetShortArrayRegion(wave, 0, count, static_cast<const jshort *>(modem->txWaveform()));
    return wave;
}

jshortArray encodePacket(JNIEnv *env, jint handle, jbyteArray data, ggwave_ProtocolId protocol, int level = 18) {
    if (!validHandle(handle) || !data) return nullptr;
    const int length = env->GetArrayLength(data);
    const int capacity = protocol == GGWAVE_PROTOCOL_AUDIBLE_FASTEST ? maxRecoveryPacket : maxDataPacket;
    if (length < 1 || length > capacity) return nullptr;
    std::array<jbyte, maxRecoveryPacket> packet{};
    env->GetByteArrayRegion(data, 0, length, packet.data());
    std::lock_guard<std::mutex> lock(modemMutex);
    const int bytes = ggwave_encode(handle, packet.data(), length, protocol, level, nullptr, 1);
    if (bytes <= 0 || bytes % sizeof(jshort) != 0 || bytes > 2 * 48000 * 20) return nullptr;
    std::vector<jshort> pcm(bytes / sizeof(jshort));
    const int written = ggwave_encode(handle, packet.data(), length, protocol, level, pcm.data(), 0);
    if (written <= 0 || written > bytes || written % sizeof(jshort) != 0) return nullptr;
    const auto samples = static_cast<jsize>(written / sizeof(jshort));
    jshortArray waveform = env->NewShortArray(samples);
    if (waveform) env->SetShortArrayRegion(waveform, 0, samples, pcm.data());
    return waveform;
}
}

extern "C" JNIEXPORT jint JNICALL
Java_app_mayak_transfer_SoundModem_create(JNIEnv *, jclass, jboolean receive) {
    std::lock_guard<std::mutex> lock(modemMutex);
    auto p = ggwave_getDefaultParameters();
    p.sampleRateInp = 48000;
    p.sampleRateOut = 48000;
    p.sampleFormatInp = GGWAVE_SAMPLE_FORMAT_I16;
    p.sampleFormatOut = GGWAVE_SAMPLE_FORMAT_I16;
    p.operatingMode = (receive ? GGWAVE_OPERATING_MODE_RX : GGWAVE_OPERATING_MODE_TX) |
                      GGWAVE_OPERATING_MODE_USE_DSS;
    const int handle = ggwave_init(p);
    if (receive && validHandle(handle)) {
        auto &bands = fixedModems[handle];
        auto prepare = [](FixedBand &band, int bin, bool halfWindow) {
            band = {createQuiet(true, quietPacket, bin), createQuiet(true, shortTextPacket, bin)};
            if (!band.full || !band.compact) return false;
            // Shift the second FFT grid to recover tones that straddle a window in a room with echoes.
            if (halfWindow) {
                const std::array<jshort, 512> silence{};
                band.full->decode(silence.data(), sizeof(silence));
                band.compact->decode(silence.data(), sizeof(silence));
            }
            return true;
        };
        if (!prepare(bands.legacy, legacyBin, false) || !prepare(bands.ultra, ultraBin, false) ||
                !prepare(bands.ultraHalfWindow, ultraBin, true) || !prepare(bands.high, highBin, false) ||
                !prepare(bands.highHalfWindow, highBin, true)) {
            bands = {};
            ggwave_free(handle);
            return -1;
        }
    }
    return handle;
}

extern "C" JNIEXPORT void JNICALL
Java_app_mayak_transfer_SoundModem_destroy(JNIEnv *, jclass, jint handle) {
    std::lock_guard<std::mutex> lock(modemMutex);
    if (validHandle(handle)) {
        fixedModems[handle] = {};
        ggwave_free(handle);
    }
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_app_mayak_transfer_SoundModem_encode(JNIEnv *env, jclass, jint handle, jbyteArray data) {
    return encodePacket(env, handle, data, GGWAVE_PROTOCOL_AUDIBLE_FAST);
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_app_mayak_transfer_SoundModem_encodeFastest(JNIEnv *env, jclass, jint handle, jbyteArray data) {
    return encodePacket(env, handle, data, GGWAVE_PROTOCOL_AUDIBLE_FASTEST);
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_app_mayak_transfer_SoundModem_encodeWithProfile(JNIEnv *env, jclass, jint handle, jbyteArray data,
                                                     jint profile, jint level) {
    if (level < 6 || level > 30) return nullptr;
    switch (profile) {
        case 0: return encodePacket(env, handle, data, GGWAVE_PROTOCOL_AUDIBLE_FASTEST, level);
        case 1: return encodePacket(env, handle, data, GGWAVE_PROTOCOL_AUDIBLE_NORMAL, level);
        case 2: return encodeQuiet(env, handle, data, level, false, legacyBin);
        case 3: return encodeQuiet(env, handle, data, level, true, legacyBin);
        case 4: return encodeQuiet(env, handle, data, level, false, ultraBin);
        case 5: return encodeQuiet(env, handle, data, level, true, ultraBin);
        case 6: return encodeQuiet(env, handle, data, level, false, highBin);
        case 7: return encodeQuiet(env, handle, data, level, true, highBin);
        default: return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_mayak_transfer_SoundModem_decodeNative(JNIEnv *env, jclass, jint handle, jshortArray data, jint count) {
    if (!validHandle(handle) || !data || count < 1 || count > env->GetArrayLength(data)) return nullptr;
    jshort *samples = env->GetShortArrayElements(data, nullptr);
    if (!samples) return nullptr;
    std::array<jbyte, GGWave::kMaxLengthVariable> output{};
    int decoded;
    {
        std::lock_guard<std::mutex> lock(modemMutex);
        decoded = ggwave_ndecode(handle, samples, count * sizeof(jshort), output.data(),
                                 static_cast<int>(output.size()));
        auto &bands = fixedModems[handle];
        for (auto *band : {&bands.ultra, &bands.ultraHalfWindow, &bands.legacy, &bands.high, &bands.highHalfWindow}) {
            auto &quiet = band->full;
            if (quiet && quiet->decode(samples, count * sizeof(jshort))) {
                GGWave::TxRxData packet;
                const int received = quiet->rxTakeData(packet);
                if (decoded <= 0 && received == quietPacket &&
                    packet[0] == quietTagFirst && packet[1] == quietTagSecond &&
                    packet[2] > 0 && packet[2] <= maxDataPacket) {
                    decoded = packet[2];
                    std::copy_n(packet.data() + quietHeader, decoded, output.data());
                }
            }
            auto &shortText = band->compact;
            if (shortText && shortText->decode(samples, count * sizeof(jshort))) {
                GGWave::TxRxData packet;
                const int received = shortText->rxTakeData(packet);
                if (decoded <= 0 && received == shortTextPacket &&
                    (std::equal(shortTextTag.begin(), shortTextTag.end(), packet.data()) ||
                     std::equal(chatControlTag.begin(), chatControlTag.end(), packet.data()))) {
                    decoded = received;
                    std::copy_n(packet.data(), decoded, output.data());
                }
            }
        }
    }
    env->ReleaseShortArrayElements(data, samples, JNI_ABORT);
    if (decoded <= 0 || decoded > maxRecoveryPacket) return nullptr;
    jbyteArray packet = env->NewByteArray(decoded);
    if (packet) env->SetByteArrayRegion(packet, 0, decoded, output.data());
    return packet;
}
