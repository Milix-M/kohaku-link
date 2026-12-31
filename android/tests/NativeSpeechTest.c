// Run with qemu-arm from the staged chibi asset directory. No audio or transcripts on disk.
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "../native-asr/speech.h"

typedef struct {
    uint8_t *bytes;
    size_t size;
} Model;

static Model load(const char *path) {
    FILE *file = fopen(path, "rb");
    assert(file && fseek(file, 0, SEEK_END) == 0);
    long size = ftell(file);
    assert(size > 0);
    rewind(file);
    uint8_t *bytes = malloc(size);
    assert(bytes && fread(bytes, 1, size, file) == (size_t)size);
    fclose(file);
    return (Model){bytes, (size_t)size};
}

static void recognize(const int16_t *audio, size_t count) {
    // Linear resampling from 24 to 16 kHz, with 250 ms of silence on each side.
    size_t length = 2 * (count / 3) + 8000;
    int16_t *pcm = calloc(length, sizeof(*pcm));
    assert(pcm);
    for (size_t i = 0, j = 4000; i + 2 < count; i += 3) {
        pcm[j++] = audio[i];
        pcm[j++] = (audio[i + 1] + audio[i + 2]) / 2;
    }
    Model asr = load("models/chibi-asr/chibi-runtime/chibi-asr-int4.gguf");
    char result[4096] = {0};
    int n = kohaku_recognize(asr.bytes, asr.size, pcm, length, (uint8_t *)result, sizeof(result) - 1);
    assert(n > 0 && (strstr(result, "何時") || strstr(result, "なんじ") || strstr(result, "ナンジ")));
    free(pcm);
    free(asr.bytes);
}

int main(void) {
    // The native TTS state borrows these three buffers for its entire lifetime.
    Model yomi = load("models/chibi-yomi/chibi-runtime/chibi-yomi-int4.gguf");
    Model dict = load("models/chibi-yomi/words.tsv");
    Model tts = load("models/chibi-tts/chibi-runtime/chibi-tts-int4.gguf");
    assert(kohaku_tts_init(yomi.bytes, yomi.size, dict.bytes, dict.size, tts.bytes, tts.size) == 0);
    const uint8_t text[] = "今何時？";
    const char *extra[] = {NULL, NULL, "mimi.gguf", "shitora.gguf", "maid.gguf"};
    enum { VOICES = sizeof(extra) / sizeof(extra[0]) };
    int16_t *audio[VOICES] = {0};
    size_t lengths[VOICES] = {0};
    // An absent checkpoint must not silently play a different voice.
    assert(kohaku_tts_speak(text, sizeof(text) - 1, 2, NULL, 0, audio, lengths) < 0);
    for (int v = 0; v < VOICES; v++) {
        Model model = extra[v] ? load(extra[v]) : (Model){0};
        assert(kohaku_tts_speak(text, sizeof(text) - 1, v, model.bytes, model.size,
                                &audio[v], &lengths[v]) == 0);
        free(model.bytes);
        assert(audio[v] && lengths[v] > 0 && lengths[v] < 24000 * 7);
        int peak = 0;
        for (size_t i = 0; i < lengths[v]; i++) {
            int level = abs(audio[v][i]);
            if (level > peak) peak = level;
        }
        assert(peak > 327 && peak < 32767);
        for (int prev = 0; prev < v; prev++) {
            assert(lengths[v] != lengths[prev] ||
                   memcmp(audio[v], audio[prev], lengths[v] * sizeof(int16_t)) != 0);
        }
    }
    recognize(audio[0], lengths[0]);
    for (int v = 0; v < VOICES; v++) kohaku_tts_free(audio[v], lengths[v]);
    puts("PASS  five distinct ARM voices, missing model and offline TTS/ASR round trip");
    return 0;
}
