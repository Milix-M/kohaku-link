// JNI shim for immutable, uncompressed chibi-asr, chibi-yomi, and chibi-tts GGUF models.
#include <android/asset_manager_jni.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

extern "C" int32_t kohaku_recognize(const uint8_t *model, size_t model_len,
                                    const int16_t *pcm, size_t count,
                                    uint8_t *utf8_out, size_t out_capacity);

extern "C" int32_t kohaku_tts_init(const uint8_t *yomi, size_t yomi_len,
                                   const uint8_t *dict, size_t dict_len,
                                   const uint8_t *tts, size_t tts_len);

extern "C" int32_t kohaku_tts_speak(const uint8_t *utf8, size_t len, int32_t voice,
                                    const uint8_t *extra, size_t extra_len,
                                    int16_t **out_ptr, size_t *out_samples);

extern "C" void kohaku_tts_free(int16_t *ptr, size_t len);

namespace {
pthread_mutex_t g_tts_lock = PTHREAD_MUTEX_INITIALIZER;
bool g_tts_ready = false;
AAsset *g_yomi_asset = nullptr;
AAsset *g_dict_asset = nullptr;
AAsset *g_tts_asset = nullptr;

bool ensure_tts_locked(AAssetManager *manager) {
    if (g_tts_ready) return true;
    AAsset *yomi = AAssetManager_open(manager, "chibi/models/chibi-yomi/chibi-runtime/chibi-yomi-int4.gguf",
                                      AASSET_MODE_BUFFER);
    AAsset *dict = AAssetManager_open(manager, "chibi/models/chibi-yomi/words.tsv",
                                      AASSET_MODE_BUFFER);
    AAsset *tts = AAssetManager_open(manager, "chibi/models/chibi-tts/chibi-runtime/chibi-tts-int4.gguf",
                                     AASSET_MODE_BUFFER);
    if (!yomi || !dict || !tts) {
        if (yomi) AAsset_close(yomi);
        if (dict) AAsset_close(dict);
        if (tts) AAsset_close(tts);
        return false;
    }
    const auto *y_buf = static_cast<const uint8_t *>(AAsset_getBuffer(yomi));
    const auto *d_buf = static_cast<const uint8_t *>(AAsset_getBuffer(dict));
    const auto *t_buf = static_cast<const uint8_t *>(AAsset_getBuffer(tts));
    const auto y_len = AAsset_getLength64(yomi);
    const auto d_len = AAsset_getLength64(dict);
    const auto t_len = AAsset_getLength64(tts);
    if (!y_buf || !d_buf || !t_buf || y_len <= 0 || d_len <= 0 || t_len <= 0 ||
        kohaku_tts_init(y_buf, size_t(y_len), d_buf, size_t(d_len), t_buf, size_t(t_len)) != 0) {
        AAsset_close(yomi);
        AAsset_close(dict);
        AAsset_close(tts);
        return false;
    }
    g_yomi_asset = yomi;
    g_dict_asset = dict;
    g_tts_asset = tts;
    g_tts_ready = true;
    return true;
}
} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_jp_kohaku_roomlink_LocalSpeech_recognize(JNIEnv *env, jclass, jobject assets, jbyteArray audio) {
    if (!assets || !audio) return nullptr;
    const jsize bytes = env->GetArrayLength(audio);
    if (bytes <= 0 || bytes > 16000 * 8 * 2 || bytes % 2) return nullptr;
    AAssetManager *manager = AAssetManager_fromJava(env, assets);
    if (!manager) return nullptr;
    AAsset *asset = AAssetManager_open(manager, "chibi/models/chibi-asr/chibi-runtime/chibi-asr-int4.gguf",
                                       AASSET_MODE_BUFFER);
    if (!asset) return nullptr;
    const auto *model = static_cast<const uint8_t *>(AAsset_getBuffer(asset));
    const auto length = AAsset_getLength64(asset);
    uint8_t text[4096];
    int32_t size = -1;
    if (model && reinterpret_cast<uintptr_t>(model) % 4 == 0 && length > 0 && uint64_t(length) <= SIZE_MAX) {
        auto *samples = static_cast<int16_t *>(malloc(bytes));
        if (samples) {
            env->GetByteArrayRegion(audio, 0, bytes, reinterpret_cast<jbyte *>(samples));
            if (!env->ExceptionCheck())
                size = kohaku_recognize(model, size_t(length), samples, bytes / 2, text, sizeof(text));
            free(samples);
        }
    }
    AAsset_close(asset);
    if (size < 0 || size > int32_t(sizeof(text))) return nullptr;
    jbyteArray result = env->NewByteArray(size);
    if (result && size)
        env->SetByteArrayRegion(result, 0, size, reinterpret_cast<const jbyte *>(text));
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_jp_kohaku_roomlink_LocalSpeech_warmTts(JNIEnv *env, jclass, jobject assets) {
    if (!assets) return JNI_FALSE;
    AAssetManager *manager = AAssetManager_fromJava(env, assets);
    if (!manager) return JNI_FALSE;
    pthread_mutex_lock(&g_tts_lock);
    bool ok = ensure_tts_locked(manager);
    pthread_mutex_unlock(&g_tts_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_jp_kohaku_roomlink_LocalSpeech_synthesize(JNIEnv *env, jclass, jobject assets, jbyteArray utf8, jint voice) {
    if (!assets || !utf8) return nullptr;
    const jsize len = env->GetArrayLength(utf8);
    if (len <= 0 || len > 2048) return nullptr;
    AAssetManager *manager = AAssetManager_fromJava(env, assets);
    if (!manager) return nullptr;
    auto *text = static_cast<uint8_t *>(malloc(len));
    if (!text) return nullptr;
    env->GetByteArrayRegion(utf8, 0, len, reinterpret_cast<jbyte *>(text));
    if (env->ExceptionCheck()) {
        free(text);
        return nullptr;
    }
    int16_t *pcm = nullptr;
    size_t samples = 0;
    // Only map the selected optional voice. Rust borrows these weights for one call.
    static const char *const paths[] = {
        nullptr, nullptr, "chibi/mimi.gguf", "chibi/shitora.gguf", "chibi/maid.gguf"
    };
    if (voice < 0 || size_t(voice) >= sizeof(paths) / sizeof(paths[0])) {
        free(text);
        return nullptr;
    }
    AAsset *extra = paths[voice] ? AAssetManager_open(manager, paths[voice], AASSET_MODE_BUFFER) : nullptr;
    const auto *model = extra ? static_cast<const uint8_t *>(AAsset_getBuffer(extra)) : nullptr;
    const auto bytes = extra ? AAsset_getLength64(extra) : 0;
    pthread_mutex_lock(&g_tts_lock);
    bool ok = ensure_tts_locked(manager) &&
              kohaku_tts_speak(text, size_t(len), voice, model, size_t(bytes), &pcm, &samples) == 0;
    pthread_mutex_unlock(&g_tts_lock);
    if (extra) AAsset_close(extra);
    free(text);
    if (!ok || !pcm || samples == 0 || samples > 24000 * 60) {
        if (pcm) kohaku_tts_free(pcm, samples);
        return nullptr;
    }
    jshortArray out = env->NewShortArray(jsize(samples));
    if (out) env->SetShortArrayRegion(out, 0, jsize(samples), pcm);
    kohaku_tts_free(pcm, samples);
    return out;
}
