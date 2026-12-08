// Puente JNI entre Kotlin y el SDK de NDI para Android.
// Envia video RGBA y audio PCM float intercalado, descubre fuentes y recibe
// video/audio de cualquier fuente NDI de la red.

#include <jni.h>
#include <android/log.h>

#include <chrono>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "Processing.NDI.Lib.h"
#include "Processing.NDI.utilities.h"

#define TAG "NdiBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

std::once_flag g_init_once;
bool g_init_ok = false;

struct Sender {
    NDIlib_send_instance_t instance;
    // Envío asíncrono: el SDK necesita que el cuadro siga vivo hasta el próximo
    // envío. Con dos búferes nativos alternos se copia una vez (sin dejar el
    // array de Java fijado por el GC) y nunca se bloquea el hilo de la cámara
    // esperando al reloj de NDI.
    std::vector<uint8_t> buffers[2];
    int slot = 0;
    std::mutex mutex;
};

struct Receiver {
    NDIlib_recv_instance_t instance;
};

struct Finder {
    NDIlib_find_instance_t instance;
    // La lista de IPs extra se guarda mientras viva el finder: el SDK la lee al
    // crear la instancia y así el puntero nunca queda colgando.
    std::string extra_ips;
};

void ensureInit() {
    std::call_once(g_init_once, []() {
        g_init_ok = NDIlib_initialize();
        LOGI("NDIlib_initialize -> %d (v%s)", g_init_ok ? 1 : 0, NDIlib_version());
    });
}

int64_t now100ns() {
    using namespace std::chrono;
    const auto ns = duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count();
    return ns / 100;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_isSdkAvailable(JNIEnv *, jobject) {
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_sdkVersion(JNIEnv *env, jobject) {
    return env->NewStringUTF(NDIlib_version());
}

JNIEXPORT jboolean JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_init(JNIEnv *, jobject) {
    ensureInit();
    return g_init_ok ? JNI_TRUE : JNI_FALSE;
}

// ---------------------------------------------------------------- emisor ----

JNIEXPORT jlong JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_sendCreate(JNIEnv *env, jobject, jstring name) {
    ensureInit();
    if (!g_init_ok) return 0;

    const char *utf = env->GetStringUTFChars(name, nullptr);
    NDIlib_send_create_t desc{};
    desc.p_ndi_name = utf;
    desc.p_groups = nullptr;
    desc.clock_video = true;
    desc.clock_audio = false;

    NDIlib_send_instance_t instance = NDIlib_send_create(&desc);
    env->ReleaseStringUTFChars(name, utf);

    if (!instance) return 0;
    LOGI("Fuente NDI creada");
    return reinterpret_cast<jlong>(new Sender{instance});
}

JNIEXPORT void JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_sendVideo(JNIEnv *env, jobject, jlong handle,
                                               jbyteArray rgba, jint width, jint height,
                                               jint fps_num, jint fps_den) {
    auto *sender = reinterpret_cast<Sender *>(handle);
    if (!sender || !sender->instance || width <= 0 || height <= 0) return;
    if (env->GetArrayLength(rgba) < width * height * 4) return;

    const size_t needed = static_cast<size_t>(width) * height * 4;
    std::lock_guard<std::mutex> guard(sender->mutex);
    std::vector<uint8_t> &buffer = sender->buffers[sender->slot];
    if (buffer.size() < needed) buffer.resize(needed);
    env->GetByteArrayRegion(rgba, 0, static_cast<jsize>(needed),
                            reinterpret_cast<jbyte *>(buffer.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }

    NDIlib_video_frame_v2_t frame{};
    frame.xres = width;
    frame.yres = height;
    frame.FourCC = NDIlib_FourCC_video_type_RGBA;
    frame.frame_rate_N = fps_num > 0 ? fps_num : 30;
    frame.frame_rate_D = fps_den > 0 ? fps_den : 1;
    frame.picture_aspect_ratio = static_cast<float>(width) / static_cast<float>(height);
    frame.frame_format_type = NDIlib_frame_format_type_progressive;
    frame.timecode = now100ns();
    frame.p_data = buffer.data();
    frame.line_stride_in_bytes = width * 4;
    frame.p_metadata = nullptr;
    frame.timestamp = now100ns() * 100;  // nanosegundos

    NDIlib_send_send_video_async_v2(sender->instance, &frame);
    sender->slot ^= 1;
}

JNIEXPORT void JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_sendAudio(JNIEnv *env, jobject, jlong handle,
                                               jfloatArray pcm, jint samples,
                                               jint channels, jint sample_rate) {
    auto *sender = reinterpret_cast<Sender *>(handle);
    if (!sender || !sender->instance) return;
    if (samples <= 0 || channels <= 0 || sample_rate <= 0) return;
    if (env->GetArrayLength(pcm) < samples * channels) return;

    jfloat *data = env->GetFloatArrayElements(pcm, nullptr);
    if (!data) return;

    NDIlib_audio_frame_interleaved_32f_t frame{};
    frame.sample_rate = sample_rate;
    frame.no_channels = channels;
    frame.no_samples = samples;
    frame.timecode = now100ns();
    frame.p_data = data;

    NDIlib_util_send_send_audio_interleaved_32f(sender->instance, &frame);
    env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);
}

JNIEXPORT jint JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_sendConnections(JNIEnv *, jobject, jlong handle) {
    auto *sender = reinterpret_cast<Sender *>(handle);
    if (!sender || !sender->instance) return 0;
    return NDIlib_send_get_no_connections(sender->instance, 0);
}

JNIEXPORT void JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_sendDestroy(JNIEnv *, jobject, jlong handle) {
    auto *sender = reinterpret_cast<Sender *>(handle);
    if (!sender) return;
    if (sender->instance) {
        // Vacía el cuadro asíncrono pendiente antes de destruir la instancia.
        NDIlib_send_send_video_async_v2(sender->instance, nullptr);
        NDIlib_send_destroy(sender->instance);
    }
    delete sender;
}

// ----------------------------------------------------------- descubrir ----

JNIEXPORT jlong JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_findCreate(JNIEnv *env, jobject, jstring extra_ips) {
    ensureInit();
    if (!g_init_ok) return 0;

    // IPs separadas por coma que se consultan por unicast además de mDNS. Sirven
    // para equipos de otra subred o de otra placa de red que no se anuncian por
    // multicast, y para apuntar a un servidor NDI Discovery.
    std::string ips;
    if (extra_ips) {
        const char *utf = env->GetStringUTFChars(extra_ips, nullptr);
        if (utf) {
            ips = utf;
            env->ReleaseStringUTFChars(extra_ips, utf);
        }
    }

    NDIlib_find_create_t desc{};
    desc.show_local_sources = true;
    desc.p_groups = nullptr;
    desc.p_extra_ips = ips.empty() ? nullptr : ips.c_str();

    NDIlib_find_instance_t instance = NDIlib_find_create_v2(&desc);
    if (!instance) return 0;
    return reinterpret_cast<jlong>(new Finder{instance, ips});
}

JNIEXPORT jobjectArray JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_findSources(JNIEnv *env, jobject, jlong handle,
                                                 jint timeout_ms) {
    auto *finder = reinterpret_cast<Finder *>(handle);
    if (!finder || !finder->instance) return nullptr;

    NDIlib_find_wait_for_sources(finder->instance, static_cast<uint32_t>(timeout_ms));

    uint32_t count = 0;
    const NDIlib_source_t *sources = NDIlib_find_get_current_sources(finder->instance, &count);
    if (!sources || count == 0) return env->NewObjectArray(0, env->FindClass("java/lang/String"), nullptr);

    jclass string_class = env->FindClass("java/lang/String");
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(count), string_class, nullptr);
    if (!result) return nullptr;

    for (uint32_t i = 0; i < count; ++i) {
        const char *name = sources[i].p_ndi_name ? sources[i].p_ndi_name : "";
        const char *url = sources[i].p_url_address ? sources[i].p_url_address : "";
        std::string entry = std::string(name) + "\t" + url;
        jstring item = env->NewStringUTF(entry.c_str());
        env->SetObjectArrayElement(result, static_cast<jsize>(i), item);
        env->DeleteLocalRef(item);
    }
    return result;
}

JNIEXPORT void JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_findDestroy(JNIEnv *, jobject, jlong handle) {
    auto *finder = reinterpret_cast<Finder *>(handle);
    if (!finder) return;
    if (finder->instance) NDIlib_find_destroy(finder->instance);
    delete finder;
}

// ------------------------------------------------------------ receptor ----

JNIEXPORT jlong JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_recvCreate(JNIEnv *env, jobject, jstring name,
                                                jstring url, jboolean low_bandwidth) {
    ensureInit();
    if (!g_init_ok) return 0;

    const char *utf_name = env->GetStringUTFChars(name, nullptr);
    const char *utf_url = url ? env->GetStringUTFChars(url, nullptr) : nullptr;

    NDIlib_recv_create_v3_t desc{};
    desc.source_to_connect_to.p_ndi_name = utf_name;
    desc.source_to_connect_to.p_url_address = utf_url;
    desc.color_format = NDIlib_recv_color_format_RGBX_RGBA;
    desc.bandwidth = low_bandwidth ? NDIlib_recv_bandwidth_lowest
                                   : NDIlib_recv_bandwidth_highest;
    desc.allow_video_fields = false;
    desc.p_ndi_recv_name = "NDI App Monitor";

    NDIlib_recv_instance_t instance = NDIlib_recv_create_v3(&desc);

    env->ReleaseStringUTFChars(name, utf_name);
    if (utf_url) env->ReleaseStringUTFChars(url, utf_url);

    if (!instance) return 0;
    return reinterpret_cast<jlong>(new Receiver{instance});
}

JNIEXPORT jintArray JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_recvPoll(JNIEnv *env, jobject, jlong handle,
                                              jbyteArray rgba, jfloatArray pcm,
                                              jint timeout_ms) {
    auto *receiver = reinterpret_cast<Receiver *>(handle);
    if (!receiver || !receiver->instance) return nullptr;

    NDIlib_video_frame_v2_t video{};
    NDIlib_audio_frame_v2_t audio{};
    NDIlib_metadata_frame_t metadata{};

    const NDIlib_frame_type_e type = NDIlib_recv_capture_v2(
            receiver->instance, &video, &audio, &metadata, static_cast<uint32_t>(timeout_ms));

    int32_t out[6] = {static_cast<int32_t>(type), 0, 0, 0, 0, 0};

    if (type == NDIlib_frame_type_video) {
        const int width = video.xres;
        const int height = video.yres;
        const int stride = video.line_stride_in_bytes;
        // Siempre se informa el tamaño real del cuadro: si no entra en el búfer
        // de Kotlin se devuelve el tipo 7 para que lo agrande (4K incluido) en
        // vez de descartar el cuadro en silencio.
        out[1] = width;
        out[2] = height;
        const size_t needed = static_cast<size_t>(width) * height * 4;
        if (width > 0 && height > 0 && video.p_data &&
            static_cast<size_t>(env->GetArrayLength(rgba)) >= needed) {
            auto *dst = reinterpret_cast<uint8_t *>(env->GetPrimitiveArrayCritical(rgba, nullptr));
            if (dst) {
                for (int y = 0; y < height; ++y) {
                    std::memcpy(dst + static_cast<size_t>(y) * width * 4,
                                video.p_data + static_cast<size_t>(y) * stride,
                                static_cast<size_t>(width) * 4);
                }
                env->ReleasePrimitiveArrayCritical(rgba, dst, 0);
            } else {
                out[0] = 7;
            }
        } else if (width > 0 && height > 0) {
            out[0] = 7;
        }
        NDIlib_recv_free_video_v2(receiver->instance, &video);
    } else if (type == NDIlib_frame_type_audio) {
        const int channels = audio.no_channels;
        const int samples = audio.no_samples;
        if (channels > 0 && samples > 0 && audio.p_data &&
            env->GetArrayLength(pcm) >= channels * samples) {
            std::vector<float> interleaved(static_cast<size_t>(channels) * samples);
            NDIlib_audio_frame_interleaved_32f_t dst{};
            dst.sample_rate = audio.sample_rate;
            dst.no_channels = channels;
            dst.no_samples = samples;
            dst.timecode = audio.timecode;
            dst.p_data = interleaved.data();
            NDIlib_util_audio_to_interleaved_32f_v2(&audio, &dst);

            auto *target = reinterpret_cast<jfloat *>(env->GetPrimitiveArrayCritical(pcm, nullptr));
            if (target) {
                std::memcpy(target, interleaved.data(),
                            sizeof(float) * static_cast<size_t>(channels) * samples);
                env->ReleasePrimitiveArrayCritical(pcm, target, 0);
                out[3] = samples;
                out[4] = channels;
                out[5] = audio.sample_rate;
            }
        }
        NDIlib_recv_free_audio_v2(receiver->instance, &audio);
    } else if (type == NDIlib_frame_type_metadata) {
        NDIlib_recv_free_metadata(receiver->instance, &metadata);
    }

    jintArray result = env->NewIntArray(6);
    if (!result) return nullptr;
    env->SetIntArrayRegion(result, 0, 6, out);
    return result;
}

JNIEXPORT void JNICALL
Java_com_ndiapp_camera_ndi_NdiNative_recvDestroy(JNIEnv *, jobject, jlong handle) {
    auto *receiver = reinterpret_cast<Receiver *>(handle);
    if (!receiver) return;
    if (receiver->instance) NDIlib_recv_destroy(receiver->instance);
    delete receiver;
}

// ------------------------------------------------- YUV_420_888 -> RGBA ----

// La versión de Kotlin llamaba a ByteBuffer.get() tres veces por píxel (unos
// seis millones de llamadas por cuadro a 1080p) y tardaba ~570 ms: la vista
// previa se quedaba en 1,5 fps. Esto recorre los planos directamente y escribe
// el destino en orden, sin salpicar la memoria como hacía la rotación en Kotlin.
JNIEXPORT jintArray JNICALL
Java_com_ndiapp_camera_media_YuvNative_nativeToRgba(JNIEnv *env, jobject, jint src_w, jint src_h,
                                              jint rotation,
                                              jobject y_buf, jint y_row, jint y_step,
                                              jobject u_buf, jint u_row, jint u_step,
                                              jobject v_buf, jint v_row, jint v_step,
                                              jbyteArray out) {
    const auto *y = static_cast<const uint8_t *>(env->GetDirectBufferAddress(y_buf));
    const auto *u = static_cast<const uint8_t *>(env->GetDirectBufferAddress(u_buf));
    const auto *v = static_cast<const uint8_t *>(env->GetDirectBufferAddress(v_buf));
    if (!y || !u || !v || !out || src_w <= 0 || src_h <= 0) return nullptr;

    const bool swap = rotation == 90 || rotation == 270;
    const int dst_w = swap ? src_h : src_w;
    const int dst_h = swap ? src_w : src_h;
    if (env->GetArrayLength(out) < static_cast<jsize>(dst_w) * dst_h * 4) return nullptr;

    auto *dst = static_cast<uint8_t *>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (!dst) return nullptr;

    for (int dy = 0; dy < dst_h; ++dy) {
        uint8_t *row = dst + static_cast<size_t>(dy) * dst_w * 4;
        for (int dx = 0; dx < dst_w; ++dx) {
            int sx;
            int sy;
            switch (rotation) {
                case 90:
                    sx = dy;
                    sy = src_h - 1 - dx;
                    break;
                case 180:
                    sx = src_w - 1 - dx;
                    sy = src_h - 1 - dy;
                    break;
                case 270:
                    sx = src_w - 1 - dy;
                    sy = dx;
                    break;
                default:
                    sx = dx;
                    sy = dy;
                    break;
            }
            const int luma = y[static_cast<size_t>(sy) * y_row + static_cast<size_t>(sx) * y_step];
            const int cb = u[static_cast<size_t>(sy >> 1) * u_row +
                            static_cast<size_t>(sx >> 1) * u_step] - 128;
            const int cr = v[static_cast<size_t>(sy >> 1) * v_row +
                            static_cast<size_t>(sx >> 1) * v_step] - 128;
            const int c = luma < 16 ? 0 : luma - 16;
            int r = (298 * c + 409 * cr + 128) >> 8;
            int g = (298 * c - 100 * cb - 208 * cr + 128) >> 8;
            int b = (298 * c + 516 * cb + 128) >> 8;
            r = r < 0 ? 0 : (r > 255 ? 255 : r);
            g = g < 0 ? 0 : (g > 255 ? 255 : g);
            b = b < 0 ? 0 : (b > 255 ? 255 : b);
            uint8_t *pixel = row + static_cast<size_t>(dx) * 4;
            pixel[0] = static_cast<uint8_t>(r);
            pixel[1] = static_cast<uint8_t>(g);
            pixel[2] = static_cast<uint8_t>(b);
            pixel[3] = 255;
        }
    }

    env->ReleasePrimitiveArrayCritical(out, dst, 0);

    jintArray result = env->NewIntArray(2);
    if (!result) return nullptr;
    const jint dims[2] = {dst_w, dst_h};
    env->SetIntArrayRegion(result, 0, 2, dims);
    return result;
}

}  // extern "C"
