#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

int32_t kohaku_recognize(const uint8_t *model, size_t model_len,
                         const int16_t *pcm, size_t count,
                         uint8_t *utf8_out, size_t out_capacity);
int32_t kohaku_tts_init(const uint8_t *yomi, size_t yomi_len,
                        const uint8_t *dict, size_t dict_len,
                        const uint8_t *tts, size_t tts_len);
int32_t kohaku_tts_speak(const uint8_t *utf8, size_t len, int32_t voice,
                         const uint8_t *extra, size_t extra_len,
                         int16_t **out_ptr, size_t *out_samples);
void kohaku_tts_free(int16_t *ptr, size_t len);

#ifdef __cplusplus
}
#endif
