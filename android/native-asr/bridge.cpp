// JNI shim for the immutable, uncompressed model packaged by build-apk.sh.
#include <android/asset_manager_jni.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

extern "C" int32_t kohaku_recognize(const uint8_t *model, size_t model_len,
                                  const int16_t *pcm, size_t count,
                                  uint8_t *utf8_out, size_t out_capacity);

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
    // Android ABIs use little endian. Copy rather than pinning the Java heap
    // for the duration of inference. GGUF float32 tensors require alignment.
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
