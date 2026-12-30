// Native OpenGL ES 2.0 Live2D Cubism 4 renderer for Echo Show 5 (armeabi-v7a).
// Uses stencil-buffer clipping masks and premultiplied-alpha blending with zero FBO overhead.
#include <GLES2/gl2.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <jni.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <algorithm>
#include <vector>

#include "Live2DCubismCore.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "KohakuL2D", __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "KohakuL2D", __VA_ARGS__)

namespace {

const char *kVertSrc = R"(
attribute vec2 aPos;
attribute vec2 aUv;
uniform vec2 uScale;
uniform vec2 uOffset;
varying vec2 vUv;
void main() {
    vUv = vec2(aUv.x, 1.0 - aUv.y);
    gl_Position = vec4(aPos * uScale + uOffset, 0.0, 1.0);
}
)";

const char *kFragSrc = R"(
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform float uOpacity;
uniform vec4 uMultColor;
uniform vec4 uScreenColor;
void main() {
    vec4 tex = texture2D(uTex, vUv);
    if (tex.a <= 0.001) discard;
    // Texture is premultiplied alpha. Un-premultiply to apply multiply/screen color accurately.
    vec3 rgb = tex.rgb / max(tex.a, 0.001);
    rgb = rgb * uMultColor.rgb;
    rgb = rgb + uScreenColor.rgb - rgb * uScreenColor.rgb;
    float a = tex.a * uOpacity;
    gl_FragColor = vec4(rgb * a, a);
}
)";

const char *kMaskFragSrc = R"(
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
void main() {
    float a = texture2D(uTex, vUv).a;
    if (a < 0.08) discard;
    gl_FragColor = vec4(1.0);
}
)";

GLuint compileShader(GLenum type, const char *src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        LOGE("Shader compile failed: %s", log);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

GLuint linkProgram(const char *vs, const char *fs) {
    GLuint v = compileShader(GL_VERTEX_SHADER, vs);
    GLuint f = compileShader(GL_FRAGMENT_SHADER, fs);
    if (!v || !f) {
        if (v) glDeleteShader(v);
        if (f) glDeleteShader(f);
        return 0;
    }
    GLuint p = glCreateProgram();
    glAttachShader(p, v);
    glAttachShader(p, f);
    glBindAttribLocation(p, 0, "aPos");
    glBindAttribLocation(p, 1, "aUv");
    glLinkProgram(p);
    glDeleteShader(v);
    glDeleteShader(f);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetProgramInfoLog(p, sizeof(log), nullptr, log);
        LOGE("Program link failed: %s", log);
        glDeleteProgram(p);
        return 0;
    }
    return p;
}

void *alignedAlloc(size_t alignment, size_t size) {
    void *ptr = nullptr;
    if (posix_memalign(&ptr, alignment, size) != 0) return nullptr;
    return ptr;
}

struct Live2DContext {
    void *mocBuf = nullptr;
    void *modelBuf = nullptr;
    csmMoc *moc = nullptr;
    csmModel *model = nullptr;

    GLuint progMain = 0;
    GLuint progMask = 0;
    GLint locScale = -1, locOffset = -1, locTex = -1, locOpacity = -1, locMult = -1, locScreen = -1;
    GLint locMaskScale = -1, locMaskOffset = -1, locMaskTex = -1;

    GLuint textureId = 0;
    int viewW = 960;
    int viewH = 480;
    float canvasW = 2.0f;
    float canvasH = 2.0f;

    std::vector<int> sortedOrder;

    void releaseGl() {
        if (progMain) { glDeleteProgram(progMain); progMain = 0; }
        if (progMask) { glDeleteProgram(progMask); progMask = 0; }
        textureId = 0;
    }

    ~Live2DContext() {
        releaseGl();
        free(modelBuf);
        free(mocBuf);
    }

    bool loadMoc(AAssetManager *mgr, const char *assetPath) {
        AAsset *asset = AAssetManager_open(mgr, assetPath, AASSET_MODE_BUFFER);
        if (!asset) {
            LOGE("Failed to open %s", assetPath);
            return false;
        }
        const auto len = AAsset_getLength64(asset);
        if (len <= 0 || len > 32 * 1024 * 1024) {
            AAsset_close(asset);
            return false;
        }
        mocBuf = alignedAlloc(csmAlignofMoc, size_t(len));
        if (!mocBuf) {
            AAsset_close(asset);
            return false;
        }
        const int64_t rd = AAsset_read(asset, mocBuf, size_t(len));
        AAsset_close(asset);
        if (rd != len) return false;

        if (!csmHasMocConsistency(mocBuf, unsigned(len))) {
            LOGE("Moc consistency check failed");
            return false;
        }
        moc = csmReviveMocInPlace(mocBuf, unsigned(len));
        if (!moc) {
            LOGE("csmReviveMocInPlace failed");
            return false;
        }
        const unsigned modelSize = csmGetSizeofModel(moc);
        modelBuf = alignedAlloc(csmAlignofModel, modelSize);
        if (!modelBuf) return false;
        model = csmInitializeModelInPlace(moc, modelBuf, modelSize);
        if (!model) {
            LOGE("csmInitializeModelInPlace failed");
            return false;
        }
        csmVector2 sizePx{}, originPx{};
        float ppu = 1.0f;
        csmReadCanvasInfo(model, &sizePx, &originPx, &ppu);
        if (ppu > 0.0f) {
            canvasW = sizePx.X / ppu;
            canvasH = sizePx.Y / ppu;
        }
        int drawables = csmGetDrawableCount(model);
        sortedOrder.resize(drawables);
        LOGI("Loaded Live2D moc3: params=%d drawables=%d canvas=%.2fx%.2f",
             csmGetParameterCount(model), drawables, canvasW, canvasH);
        return true;
    }

    bool initGl(GLuint texId) {
        releaseGl();
        textureId = texId;
        progMain = linkProgram(kVertSrc, kFragSrc);
        progMask = linkProgram(kVertSrc, kMaskFragSrc);
        if (!progMain || !progMask) return false;
        locScale = glGetUniformLocation(progMain, "uScale");
        locOffset = glGetUniformLocation(progMain, "uOffset");
        locTex = glGetUniformLocation(progMain, "uTex");
        locOpacity = glGetUniformLocation(progMain, "uOpacity");
        locMult = glGetUniformLocation(progMain, "uMultColor");
        locScreen = glGetUniformLocation(progMain, "uScreenColor");
        locMaskScale = glGetUniformLocation(progMask, "uScale");
        locMaskOffset = glGetUniformLocation(progMask, "uOffset");
        locMaskTex = glGetUniformLocation(progMask, "uTex");
        return true;
    }

    void drawDrawableGeometry(int idx, const csmVector2 **positions, const csmVector2 **uvs,
                              const int *indexCounts, const unsigned short **indices) {
        int ic = indexCounts[idx];
        if (ic <= 0) return;
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, positions[idx]);
        glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 0, uvs[idx]);
        glDrawElements(GL_TRIANGLES, ic, GL_UNSIGNED_SHORT, indices[idx]);
    }

    void render(float scale, float offsetX, float offsetY) {
        if (!model || !progMain || !textureId) return;
        csmUpdateModel(model);

        const int count = csmGetDrawableCount(model);
        const int *renderOrders = csmGetDrawableRenderOrders(model);
        const csmFlags *constFlags = csmGetDrawableConstantFlags(model);
        const csmFlags *dynFlags = csmGetDrawableDynamicFlags(model);
        const float *opacities = csmGetDrawableOpacities(model);
        const int *maskCounts = csmGetDrawableMaskCounts(model);
        const int **masks = csmGetDrawableMasks(model);
        const csmVector2 **positions = csmGetDrawableVertexPositions(model);
        const csmVector2 **uvs = csmGetDrawableVertexUvs(model);
        const int *indexCounts = csmGetDrawableIndexCounts(model);
        const unsigned short **indices = csmGetDrawableIndices(model);
        const csmVector4 *multColors = csmGetDrawableMultiplyColors(model);
        const csmVector4 *screenColors = csmGetDrawableScreenColors(model);

        for (int i = 0; i < count; i++) {
            int order = renderOrders[i];
            if (order >= 0 && order < count) sortedOrder[order] = i;
        }

        const float aspect = (viewH > 0) ? float(viewW) / float(viewH) : 2.0f;
        const float sx = scale / aspect;
        const float sy = scale;

        glDisable(GL_DEPTH_TEST);
        glDisable(GL_SCISSOR_TEST);
        glEnable(GL_BLEND);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, textureId);
        glEnableVertexAttribArray(0);
        glEnableVertexAttribArray(1);

        for (int order = 0; order < count; order++) {
            int idx = sortedOrder[order];
            if (!(dynFlags[idx] & csmIsVisible)) continue;
            float opacity = opacities[idx];
            if (opacity <= 0.001f) continue;

            csmFlags cf = constFlags[idx];
            if (cf & csmIsDoubleSided) glDisable(GL_CULL_FACE);
            else { glEnable(GL_CULL_FACE); glFrontFace(GL_CCW); glCullFace(GL_BACK); }

            int mc = maskCounts[idx];
            if (mc > 0) {
                glEnable(GL_STENCIL_TEST);
                glColorMask(GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
                glStencilMask(0xFF);
                glClearStencil(0);
                glClear(GL_STENCIL_BUFFER_BIT);
                glStencilFunc(GL_ALWAYS, 1, 0xFF);
                glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
                glDisable(GL_CULL_FACE);
                glUseProgram(progMask);
                glUniform2f(locMaskScale, sx, sy);
                glUniform2f(locMaskOffset, offsetX, offsetY);
                glUniform1i(locMaskTex, 0);
                for (int m = 0; m < mc; m++) {
                    int midx = masks[idx][m];
                    if (midx >= 0 && midx < count) {
                        drawDrawableGeometry(midx, positions, uvs, indexCounts, indices);
                    }
                }
                glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
                glStencilMask(0x00);
                bool inv = (cf & csmIsInvertedMask) != 0;
                glStencilFunc(GL_EQUAL, inv ? 0 : 1, 0xFF);
                glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
                if (!(cf & csmIsDoubleSided)) glEnable(GL_CULL_FACE);
            }

            glUseProgram(progMain);
            glUniform2f(locScale, sx, sy);
            glUniform2f(locOffset, offsetX, offsetY);
            glUniform1i(locTex, 0);
            glUniform1f(locOpacity, opacity);
            if (multColors) {
                glUniform4f(locMult, multColors[idx].X, multColors[idx].Y, multColors[idx].Z, multColors[idx].W);
            } else {
                glUniform4f(locMult, 1.0f, 1.0f, 1.0f, 1.0f);
            }
            if (screenColors) {
                glUniform4f(locScreen, screenColors[idx].X, screenColors[idx].Y, screenColors[idx].Z, screenColors[idx].W);
            } else {
                glUniform4f(locScreen, 0.0f, 0.0f, 0.0f, 0.0f);
            }

            if (cf & csmBlendAdditive) {
                glBlendFuncSeparate(GL_ONE, GL_ONE, GL_ZERO, GL_ONE);
            } else if (cf & csmBlendMultiplicative) {
                glBlendFuncSeparate(GL_DST_COLOR, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
            } else {
                glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            }

            drawDrawableGeometry(idx, positions, uvs, indexCounts, indices);

            if (mc > 0) glDisable(GL_STENCIL_TEST);
        }

        glDisableVertexAttribArray(0);
        glDisableVertexAttribArray(1);
        glDisable(GL_CULL_FACE);
        csmResetDrawableDynamicFlags(model);
    }
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_jp_kohaku_roomlink_Live2DNative_create(JNIEnv *env, jclass, jobject assets, jstring path) {
    if (!assets || !path) return 0;
    AAssetManager *mgr = AAssetManager_fromJava(env, assets);
    if (!mgr) return 0;
    const char *cpath = env->GetStringUTFChars(path, nullptr);
    auto *ctx = new Live2DContext();
    bool ok = ctx->loadMoc(mgr, cpath);
    env->ReleaseStringUTFChars(path, cpath);
    if (!ok) {
        delete ctx;
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_jp_kohaku_roomlink_Live2DNative_destroy(JNIEnv *, jclass, jlong handle) {
    delete reinterpret_cast<Live2DContext *>(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_jp_kohaku_roomlink_Live2DNative_initGl(JNIEnv *, jclass, jlong handle, jint texId, jint w, jint h) {
    auto *ctx = reinterpret_cast<Live2DContext *>(handle);
    if (!ctx) return JNI_FALSE;
    ctx->viewW = w;
    ctx->viewH = h;
    return ctx->initGl(GLuint(texId)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_jp_kohaku_roomlink_Live2DNative_resize(JNIEnv *, jclass, jlong handle, jint w, jint h) {
    auto *ctx = reinterpret_cast<Live2DContext *>(handle);
    if (!ctx) return;
    ctx->viewW = w;
    ctx->viewH = h;
}

extern "C" JNIEXPORT jint JNICALL
Java_jp_kohaku_roomlink_Live2DNative_findParam(JNIEnv *env, jclass, jlong handle, jstring name) {
    auto *ctx = reinterpret_cast<Live2DContext *>(handle);
    if (!ctx || !ctx->model || !name) return -1;
    const char *cname = env->GetStringUTFChars(name, nullptr);
    int n = csmGetParameterCount(ctx->model);
    const char **ids = csmGetParameterIds(ctx->model);
    int found = -1;
    for (int i = 0; i < n; i++) {
        if (strcmp(ids[i], cname) == 0) { found = i; break; }
    }
    env->ReleaseStringUTFChars(name, cname);
    return found;
}

extern "C" JNIEXPORT void JNICALL
Java_jp_kohaku_roomlink_Live2DNative_applyParams(JNIEnv *env, jclass, jlong handle,
                                                 jintArray indices, jfloatArray values) {
    auto *ctx = reinterpret_cast<Live2DContext *>(handle);
    if (!ctx || !ctx->model || !indices || !values) return;
    int count = csmGetParameterCount(ctx->model);
    float *dst = csmGetParameterValues(ctx->model);
    const float *defaults = csmGetParameterDefaultValues(ctx->model);
    const float *mins = csmGetParameterMinimumValues(ctx->model);
    const float *maxs = csmGetParameterMaximumValues(ctx->model);
    memcpy(dst, defaults, sizeof(float) * size_t(count));

    jsize n = env->GetArrayLength(indices);
    if (n <= 0 || n != env->GetArrayLength(values)) return;
    jint *idxPtr = env->GetIntArrayElements(indices, nullptr);
    jfloat *valPtr = env->GetFloatArrayElements(values, nullptr);
    for (jsize i = 0; i < n; i++) {
        int id = idxPtr[i];
        if (id >= 0 && id < count) {
            float v = valPtr[i];
            if (v < mins[id]) v = mins[id];
            if (v > maxs[id]) v = maxs[id];
            dst[id] = v;
        }
    }
    env->ReleaseIntArrayElements(indices, idxPtr, JNI_ABORT);
    env->ReleaseFloatArrayElements(values, valPtr, JNI_ABORT);
}

extern "C" JNIEXPORT void JNICALL
Java_jp_kohaku_roomlink_Live2DNative_render(JNIEnv *, jclass, jlong handle,
                                            jfloat scale, jfloat offsetX, jfloat offsetY) {
    auto *ctx = reinterpret_cast<Live2DContext *>(handle);
    if (!ctx) return;
    ctx->render(scale, offsetX, offsetY);
}
