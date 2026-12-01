#include <jni.h>
#include <ggwave/ggwave.h>
#include <array>
#include <mutex>
#include <vector>

namespace {
std::mutex modemMutex;
constexpr int maxDataPacket = 100; // 80 bytes of data plus the Mayak frame header and CRC
constexpr int maxRecoveryPacket = maxDataPacket + 2; // recovery packets include the tail length

jshortArray encodePacket(JNIEnv *env, jint handle, jbyteArray data, ggwave_ProtocolId protocol) {
    if (handle < 0 || !data) return nullptr;
    const int length = env->GetArrayLength(data);
    const int capacity = protocol == GGWAVE_PROTOCOL_AUDIBLE_FASTEST ? maxRecoveryPacket : maxDataPacket;
    if (length < 1 || length > capacity) return nullptr;
    std::array<jbyte, maxRecoveryPacket> packet{};
    env->GetByteArrayRegion(data, 0, length, packet.data());
    std::lock_guard<std::mutex> lock(modemMutex);
    const int bytes = ggwave_encode(handle, packet.data(), length, protocol, 18, nullptr, 1);
    if (bytes <= 0 || bytes % sizeof(jshort) != 0 || bytes > 2 * 48000 * 20) return nullptr;
    std::vector<jshort> pcm(bytes / sizeof(jshort));
    const int written = ggwave_encode(handle, packet.data(), length, protocol, 18, pcm.data(), 0);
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
    return ggwave_init(p);
}

extern "C" JNIEXPORT void JNICALL
Java_app_mayak_transfer_SoundModem_destroy(JNIEnv *, jclass, jint handle) {
    std::lock_guard<std::mutex> lock(modemMutex);
    if (handle >= 0) ggwave_free(handle);
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_app_mayak_transfer_SoundModem_encode(JNIEnv *env, jclass, jint handle, jbyteArray data) {
    return encodePacket(env, handle, data, GGWAVE_PROTOCOL_AUDIBLE_FAST);
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_app_mayak_transfer_SoundModem_encodeFastest(JNIEnv *env, jclass, jint handle, jbyteArray data) {
    return encodePacket(env, handle, data, GGWAVE_PROTOCOL_AUDIBLE_FASTEST);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_mayak_transfer_SoundModem_decode(JNIEnv *env, jclass, jint handle, jshortArray data, jint count) {
    if (handle < 0 || count < 1 || count > env->GetArrayLength(data)) return nullptr;
    jshort *samples = env->GetShortArrayElements(data, nullptr);
    if (!samples) return nullptr;
    std::array<jbyte, GGWave::kMaxLengthVariable> output{};
    int decoded;
    {
        std::lock_guard<std::mutex> lock(modemMutex);
        decoded = ggwave_ndecode(handle, samples, count * sizeof(jshort), output.data(),
                                 static_cast<int>(output.size()));
    }
    env->ReleaseShortArrayElements(data, samples, JNI_ABORT);
    if (decoded <= 0 || decoded > maxRecoveryPacket) return nullptr;
    jbyteArray packet = env->NewByteArray(decoded);
    if (packet) env->SetByteArrayRegion(packet, 0, decoded, output.data());
    return packet;
}
