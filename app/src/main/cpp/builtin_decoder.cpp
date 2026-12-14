//
// 内置解码器 JNI 实现。
//
// 系统 MediaCodec 解不了的格式（典型：m4a 里的 ALAC）由这里兜底。
// 只负责"压缩数据 -> float PCM"，输出交给上层 PcmEngine 的既有通道。
//
// 四种解码器：
//   - ALAC：Apple 官方 Apache-2.0 实现，逐帧（demux 由 Java MediaExtractor 做）
//   - MP3 ：minimp3（public domain），整文件流式
//   - Vorbis：stb_vorbis（public domain），整文件流式
//   - WAV ：dr_wav（public domain），整文件流式
//
#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <vector>

#define LOG_TAG "SkeuoBuiltin"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---- 单文件库：只在一个 TU 里开实现 ----
#define MINIMP3_IMPLEMENTATION
#define MINIMP3_ONLY_MP3
#include "third_party/minimp3.h"

#define DR_WAV_IMPLEMENTATION
#include "third_party/dr_wav.h"

// stb_vorbis.c 单独编译实现，这里只声明 API
extern "C" {
typedef struct stb_vorbis stb_vorbis;
typedef struct {
    int sample_rate;
    int channels;
    int setup_memory_required;
    int setup_temp_memory_required;
    int temp_memory_required;
    int max_frame_size;
} stb_vorbis_info;
stb_vorbis * stb_vorbis_open_file(FILE *f, int close_on_close, int *error, const void *alloc);
stb_vorbis_info stb_vorbis_get_info(stb_vorbis *f);
int stb_vorbis_get_samples_float_interleaved(stb_vorbis *f, int channels, float *buffer, int num_floats);
void stb_vorbis_close(stb_vorbis *f);
void stb_vorbis_seek_start(stb_vorbis *f);
}

#include "third_party/alac/ALACDecoder.h"
#include "third_party/alac/ALACBitUtilities.h"

using namespace std;

// ============ 统一句柄 ============
enum CtxKind : int { CK_MP3 = 0, CK_VORBIS = 1, CK_WAV = 2, CK_ALAC = 3 };

struct Ctx {
    CtxKind kind;
    int rate;
    int ch;
    int bits;
    long long total;          // 总帧数，-1 未知

    // mp3
    mp3dec_t mp3;
    vector<uint8_t> bytes;
    size_t pos;
    mp3dec_frame_info_t finfo;

    // vorbis
    stb_vorbis *vorbis;
    FILE *vfp;

    // wav
    drwav wav;
    bool wavOpen;

    // alac
    ALACDecoder *alac;
    uint32_t alacFrameLen;

    Ctx() : kind(CK_MP3), rate(0), ch(0), bits(16), total(-1),
            pos(0), vorbis(NULL), vfp(NULL), wavOpen(false),
            alac(NULL), alacFrameLen(0) {
        memset(&finfo, 0, sizeof(finfo));
        memset(&mp3, 0, sizeof(mp3));
        memset(&wav, 0, sizeof(wav));
    }
};

static inline Ctx* asCtx(jlong h) { return reinterpret_cast<Ctx*>(h); }

// ============ 整文件：MP3 ============
static void openMp3(Ctx *c, int fd) {
    c->kind = CK_MP3;
    // 先把整个文件读进内存（本地歌曲几 MB，可接受；也便于 seek 从头重解）
    FILE *f = fdopen(dup(fd), "rb");
    if (!f) return;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz > 0) {
        c->bytes.resize((size_t)sz);
        size_t got = fread(c->bytes.data(), 1, (size_t)sz, f);
        c->bytes.resize(got);
    }
    fclose(f);
    mp3dec_init(&c->mp3);
    // 先解一帧拿采样率/声道
    int samples = mp3dec_decode_frame(&c->mp3, c->bytes.data(), (int)c->bytes.size(), NULL, &c->finfo);
    if (c->finfo.channels > 0 && c->finfo.hz > 0) {
        c->ch = c->finfo.channels;
        c->rate = c->finfo.hz;
    }
    c->bits = 16;
    c->pos = 0;
    LOGE("openMp3 rate=%d ch=%d bytes=%zu", c->rate, c->ch, c->bytes.size());
}

// ============ 整文件：Vorbis ============
static void openVorbis(Ctx *c, int fd) {
    c->kind = CK_VORBIS;
    c->vfp = fdopen(dup(fd), "rb");
    if (!c->vfp) return;
    int err = 0;
    c->vorbis = stb_vorbis_open_file(c->vfp, 0, &err, NULL);
    if (!c->vorbis) {
        LOGE("stb_vorbis_open_file failed err=%d", err);
        return;
    }
    stb_vorbis_info info = stb_vorbis_get_info(c->vorbis);
    c->rate = info.sample_rate;
    c->ch = info.channels;
    c->bits = 16;
    c->total = -1;
    LOGE("openVorbis rate=%d ch=%d", c->rate, c->ch);
}

// ============ 整文件：WAV ============
static void openWav(Ctx *c, int fd) {
    c->kind = CK_WAV;
    FILE *f = fdopen(dup(fd), "rb");
    if (!f) return;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz > 0) {
        c->bytes.resize((size_t)sz);
        size_t got = fread(c->bytes.data(), 1, (size_t)sz, f);
        c->bytes.resize(got);
    }
    fclose(f);
    // dr_wav 从内存读（bytes 必须活到 close，见 Ctx::bytes）
    c->wavOpen = drwav_init_memory(&c->wav, c->bytes.data(), c->bytes.size(), NULL) != 0;
    if (!c->wavOpen) {
        LOGE("drwav_init_memory failed");
        return;
    }
    c->rate = (int)c->wav.sampleRate;
    c->ch = (int)c->wav.channels;
    c->bits = (int)c->wav.bitsPerSample;
    c->total = (long long)c->wav.totalPCMFrameCount;
    LOGE("openWav rate=%d ch=%d bits=%d", c->rate, c->ch, c->bits);
}

// ============ ALAC 逐帧 ============
static void openAlac(Ctx *c, const uint8_t *cookie, int len) {
    c->kind = CK_ALAC;
    c->alac = new ALACDecoder();
    int32_t st = c->alac->Init((void*)cookie, (uint32_t)len);
    if (st != 0) {
        LOGE("ALAC Init failed st=%d len=%d", st, len);
        delete c->alac; c->alac = NULL;
        return;
    }
    c->rate = (int)c->alac->mConfig.sampleRate;
    c->ch = (int)c->alac->mConfig.numChannels;
    c->bits = (int)c->alac->mConfig.bitDepth;
    c->alacFrameLen = c->alac->mConfig.frameLength;
    LOGE("openAlac rate=%d ch=%d bits=%d frameLen=%u", c->rate, c->ch, c->bits, c->alacFrameLen);
}

// ============ JNI 导出 ============
extern "C" {

JNIEXPORT jlong JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_openFile(JNIEnv *env, jobject thiz, jint fd, jint kind) {
    Ctx *c = new Ctx();
    switch (kind) {
        case 0: openMp3(c, fd); break;
        case 1: openVorbis(c, fd); break;
        case 2: openWav(c, fd); break;
        default: break;
    }
    if (c->rate <= 0) { delete c; return 0; }
    return reinterpret_cast<jlong>(c);
}

JNIEXPORT jlong JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_openAlac(JNIEnv *env, jobject thiz, jbyteArray cookie) {
    jsize n = env->GetArrayLength(cookie);
    vector<uint8_t> buf((size_t)n);
    env->GetByteArrayRegion(cookie, 0, n, (jbyte*)buf.data());
    Ctx *c = new Ctx();
    openAlac(c, buf.data(), (int)buf.size());
    if (!c->alac) { delete c; return 0; }
    return reinterpret_cast<jlong>(c);
}

JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_sampleRate(JNIEnv *env, jobject thiz, jlong h) {
    Ctx *c = asCtx(h); return c ? c->rate : 0;
}
JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_channels(JNIEnv *env, jobject thiz, jlong h) {
    Ctx *c = asCtx(h); return c ? c->ch : 0;
}
JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_bitsPerSample(JNIEnv *env, jobject thiz, jlong h) {
    Ctx *c = asCtx(h); return c ? c->bits : 16;
}
JNIEXPORT jlong JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_totalSamples(JNIEnv *env, jobject thiz, jlong h) {
    Ctx *c = asCtx(h); return c ? (jlong)c->total : -1;
}

// 整文件流式：写交错 float。返回帧数（每帧 ch 个 float），-1 结束，-2 错误
JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_decodeStream(JNIEnv *env, jobject thiz, jlong h, jfloatArray outArr) {
    Ctx *c = asCtx(h);
    if (!c) return -2;
    jsize capFloats = env->GetArrayLength(outArr);
    if (capFloats <= 0) return -2;
    jfloat *out = env->GetFloatArrayElements(outArr, NULL);
    int written = 0;

    switch (c->kind) {
        case CK_MP3: {
            // minimp3 每次解一帧，最多 1152 采样/声道
            short pcm[1152 * 2];
            int frames = 0;
            while (written + 1152 <= capFloats / c->ch) {
                if (c->pos >= c->bytes.size()) break;
                int n = mp3dec_decode_frame(&c->mp3, c->bytes.data() + c->pos,
                                            (int)(c->bytes.size() - c->pos), pcm, &c->finfo);
                int bytesUsed = c->finfo.frame_bytes ? c->finfo.frame_bytes : 0;
                if (bytesUsed <= 0) break;
                c->pos += bytesUsed;
                if (n <= 0) continue; // 跳 ID3/垃圾帧
                for (int i = 0; i < n * c->finfo.channels; ++i) {
                    out[written++] = (float)pcm[i] / 32768.0f;
                }
                frames += n;
                if (frames > 8192) break; // 一次调用别解太多
            }
            break;
        }
        case CK_VORBIS: {
            if (!c->vorbis) { written = -2; break; }
            int want = capFloats;
            int got = stb_vorbis_get_samples_float_interleaved(c->vorbis, c->ch, out, want);
            if (got <= 0) written = -1;
            else written = got / c->ch; // 转成帧数
            break;
        }
        case CK_WAV: {
            if (!c->wavOpen) { written = -2; break; }
            int wantFrames = capFloats / c->ch;
            // dr_wav 统一读成 float
            size_t got = drwav_read_pcm_frames_f32(&c->wav, (size_t)wantFrames, (float*)out);
            if (got == 0) written = -1;
            else written = (int)got;
            break;
        }
        default: written = -2; break;
    }

    env->ReleaseFloatArrayElements(outArr, out, written < 0 ? JNI_ABORT : 0);
    return written;
}

// ALAC 逐帧：frame 已去掉 4 字节长度前缀
JNIEXPORT jint JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_decodeAlacFrame(JNIEnv *env, jobject thiz, jlong h,
        jbyteArray frameArr, jint len, jfloatArray outArr) {
    Ctx *c = asCtx(h);
    if (!c || !c->alac || len <= 0) return -2;
    jsize capFloats = env->GetArrayLength(outArr);
    int maxFrames = capFloats / c->ch;
    if (maxFrames <= 0) return -2;

    vector<uint8_t> frame((size_t)len);
    env->GetByteArrayRegion(frameArr, 0, len, (jbyte*)frame.data());

    // Apple ALACDecoder 的 sampleBuffer 布局随位深而变（见 ALACDecoder.cpp 的输出 switch）：
    //   16bit：交错 int16（每样本 2 字节）
    //   20/24bit：每样本 3 字节 packed 交错流（copyPredictorTo20/24，op += stride*3），不是 int32！
    //   32bit：交错 int32（每样本 4 字节）
    // 缓冲区按最大 4 字节/样本分配，足够容纳以上所有布局。
    // outNumSamples 返回的是"每声道帧数"，总 float 数 = 帧数 * 声道。
    vector<int32_t> pcm32((size_t)maxFrames * c->ch);
    BitBuffer bb;
    BitBufferInit(&bb, frame.data(), (uint32_t)len);

    uint32_t outSamples = 0;
    int32_t st = c->alac->Decode(&bb, (uint8_t*)pcm32.data(), c->alacFrameLen, c->ch, &outSamples);
    if (st != 0) {
        LOGE("ALAC Decode st=%d", st);
        return -2;
    }

    jfloat *out = env->GetFloatArrayElements(outArr, NULL);
    int frames = (int)outSamples;           // 每声道帧数
    if (frames > maxFrames) frames = maxFrames;
    int n = frames * c->ch;
    int bits = c->bits;
    if (bits <= 16) {
        // 16bit：Apple 库写交错 int16（每样本 2 字节）
        int16_t *s16 = (int16_t*)pcm32.data();
        for (int i = 0; i < n; ++i) out[i] = (float)s16[i] / 32768.0f;
    } else if (bits <= 24) {
        // 20/24bit：Apple 库写的是每样本 3 字节 packed 交错流（不是 int32）。
        // 小端布局为 [低,中,高]（matrix_dec.c: LBYTE=0/MBYTE=1/HBYTE=2），
        // 按 3 字节步进拼回 24bit 有符号值并符号扩展到 32bit，再归一化。
        // 20bit 样本已被库左对齐到 24bit 缓冲（copyPredictorTo20），同一读法即可。
        const uint8_t *p = (const uint8_t*)pcm32.data();
        for (int i = 0; i < n; ++i) {
            const uint8_t *s = p + (size_t)i * 3;
            int32_t v = (int32_t)s[0] | ((int32_t)s[1] << 8) | ((int32_t)s[2] << 16);
            if (v & 0x800000) v |= 0xFF000000;   // 24 -> 32 符号扩展
            out[i] = (float)v / 8388608.0f;
        }
    } else {
        // 32bit：Apple 库写交错 int32（每样本 4 字节）
        for (int i = 0; i < n; ++i) out[i] = (float)((int32_t*)pcm32.data())[i] / 2147483648.0f;
    }
    env->ReleaseFloatArrayElements(outArr, out, 0);
    return frames;
}

JNIEXPORT void JNICALL
Java_com_skeuo_music_player_BuiltinDecoder_close(JNIEnv *env, jobject thiz, jlong h) {
    Ctx *c = asCtx(h);
    if (!c) return;
    switch (c->kind) {
        case CK_VORBIS:
            if (c->vorbis) stb_vorbis_close(c->vorbis);
            if (c->vfp) fclose(c->vfp);
            break;
        case CK_WAV:
            if (c->wavOpen) drwav_uninit(&c->wav);
            break;
        case CK_ALAC:
            if (c->alac) delete c->alac;
            break;
        default: break;
    }
    delete c;
}

} // extern "C"
