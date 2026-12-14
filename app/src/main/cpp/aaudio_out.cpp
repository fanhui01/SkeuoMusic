#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <stdlib.h>
#include <stdint.h>

#define LOG_TAG "SkeuoAa"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/**
 * 极简 AAudio 输出封装。
 *
 * 关键点：SHARING_MODE_EXCLUSIVE + **PERFORMANCE_MODE_LOW_LATENCY** + 原生采样率。
 *
 * 注意：AAudio 的独占流只存在于 MMAP 低延迟通路里，性能模式必须是 LOW_LATENCY；
 * 之前用 PERFORMANCE_MODE_NONE 时系统会静默降级成共享流（sharing 恒为 1），
 * 于是"怎么开都是共享"。
 * 独占是否真的拿到，用 AAudioStream_getSharingMode 回读校验。
 */
struct Engine {
    AAudioStream *stream;
    int32_t rate;
    int32_t channels;
    int32_t isFloat;
    int32_t sharing;   // AAUDIO_SHARING_MODE_EXCLUSIVE / SHARED
    int32_t deviceId;  // 实际落到的输出设备
    int32_t performance;
};

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_skeuo_music_player_AaOut_open(JNIEnv *env, jobject thiz,
                                       jint deviceId, jint rate, jint channels,
                                       jint isFloat, jint bufferFrames) {
    AAudioStreamBuilder *builder = nullptr;
    aaudio_result_t r = AAudio_createStreamBuilder(&builder);
    if (r != AAUDIO_OK || builder == nullptr) {
        LOGE("createStreamBuilder failed: %d", r);
        return 0;
    }

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_EXCLUSIVE);
    // 独占（MMAP）只在低延迟模式下成立，否则会被静默降级为共享
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setFormat(builder, isFloat ? AAUDIO_FORMAT_PCM_FLOAT : AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setSampleRate(builder, rate);
    AAudioStreamBuilder_setChannelCount(builder, channels);
    if (deviceId > 0) {
        AAudioStreamBuilder_setDeviceId(builder, deviceId);
    }
    if (bufferFrames > 0) {
        AAudioStreamBuilder_setBufferCapacityInFrames(builder, bufferFrames);
    }

    AAudioStream *stream = nullptr;
    r = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (r != AAUDIO_OK || stream == nullptr) {
        LOGE("openStream failed: %d (device=%d rate=%d ch=%d)", r, deviceId, rate, channels);
        return 0;
    }

    Engine *e = (Engine *) calloc(1, sizeof(Engine));
    if (e == nullptr) {
        AAudioStream_close(stream);
        return 0;
    }
    e->stream = stream;
    e->rate = AAudioStream_getSampleRate(stream);
    e->channels = AAudioStream_getChannelCount(stream);
    e->isFloat = (AAudioStream_getFormat(stream) == AAUDIO_FORMAT_PCM_FLOAT) ? 1 : 0;
    e->sharing = AAudioStream_getSharingMode(stream);
    e->deviceId = AAudioStream_getDeviceId(stream);
    e->performance = AAudioStream_getPerformanceMode(stream);
    LOGI("opened rate=%d ch=%d float=%d sharing=%d device=%d perf=%d",
         e->rate, e->channels, e->isFloat, e->sharing, e->deviceId, e->performance);
    return (jlong) (intptr_t) e;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_sampleRate(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    return e ? e->rate : 0;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_channels(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    return e ? e->channels : 0;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_isFloat(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    return e ? e->isFloat : 0;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_sharing(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *)(intptr_t) h;
    return e ? e->sharing : -1;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_deviceId(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    return e ? e->deviceId : 0;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_performanceMode(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    return e ? e->performance : -1;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_start(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    if (!e) return -1;
    aaudio_stream_state_t st = AAudioStream_getState(e->stream);
    if (st == AAUDIO_STREAM_STATE_STARTED || st == AAUDIO_STREAM_STATE_STARTING) {
        return AAUDIO_OK;
    }
    /* requestPause 是异步的：若流还在 PAUSING，requestStart 会返回 INVALID_STATE。
     * 这里等状态落到 PAUSED（最多 50ms，一般 <1ms），避免首下播放被吞。 */
    if (st == AAUDIO_STREAM_STATE_PAUSING || st == AAUDIO_STREAM_STATE_STOPPING) {
        aaudio_stream_state_t next = st;
        AAudioStream_waitForStateChange(e->stream, st, &next, 50LL * 1000 * 1000);
        st = next;
        if (st == AAUDIO_STREAM_STATE_STARTED || st == AAUDIO_STREAM_STATE_STARTING) {
            return AAUDIO_OK;
        }
    }
    aaudio_result_t r = AAudioStream_requestStart(e->stream);
    if (r != AAUDIO_OK) {
        LOGE("AAudio requestStart failed: %d state=%d", r, st);
    }
    return (jint) r;
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_pause(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    if (!e) return -1;
    return (jint) AAudioStream_requestPause(e->stream);
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_flush(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    if (!e) return -1;
    return (jint) AAudioStream_requestFlush(e->stream);
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_AaOut_write(JNIEnv *env, jobject thiz, jlong h,
                                        jbyteArray data, jint off, jint size) {
    Engine *e = (Engine *) (intptr_t) h;
    if (!e || data == nullptr) return -1;

    jbyte *buf = env->GetByteArrayElements(data, nullptr);
    if (buf == nullptr) return -1;

    int32_t frameSize = e->channels * (e->isFloat ? 4 : 2);
    if (frameSize <= 0) {
        env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
        return -1;
    }
    int32_t frames = size / frameSize;
    if (frames <= 0) {
        env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
        return 0;
    }

    aaudio_result_t r = AAudioStream_write(e->stream, buf + off, frames, 1000000000LL);
    env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
    if (r < 0) return (jint) r;
    return (jint) (r * frameSize);
}

JNIEXPORT jlong JNICALL
Java_com_skeuo_music_player_AaOut_framesRead(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    if (!e) return 0;
    int64_t f = AAudioStream_getFramesRead(e->stream);
    return (jlong) (f < 0 ? 0 : f);
}

JNIEXPORT void JNICALL
Java_com_skeuo_music_player_AaOut_close(JNIEnv *env, jobject thiz, jlong h) {
    Engine *e = (Engine *) (intptr_t) h;
    if (!e) return;
    if (e->stream) {
        AAudioStream_requestStop(e->stream);
        AAudioStream_close(e->stream);
        e->stream = nullptr;
    }
    free(e);
}

} // extern "C"
