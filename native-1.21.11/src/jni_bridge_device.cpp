// JNI bridge for the persistent D3D11 device layer.
//
// Symbol names must match com.xgdt.dx11.dx11.Dx11Native exactly.
//
// Handles are opaque pointers to the structs in dx11_device.h.  Byte data is
// passed as raw addresses (MemoryUtil.memAddress on the Java side) so this
// file does not have to deal with ByteBuffer positions.

#include <jni.h>

#include "dx11_build.h"
#include "dx11_device.h"
#include "dx11_spirv_opt.h"

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <limits>
#include <string>
#include <vector>

using namespace dx11mc;

namespace {

void throwByName(JNIEnv* env, const char* name, const std::string& message) {
    jclass clazz = env->FindClass(name);
    if (clazz) {
        env->ThrowNew(clazz, message.c_str());
        env->DeleteLocalRef(clazz);
    }
}

void throwIllegalState(JNIEnv* env, const std::string& message) {
    throwByName(env, "java/lang/IllegalStateException", message);
}

template <typename T>
T* fromHandle(jlong handle) {
    return reinterpret_cast<T*>(static_cast<intptr_t>(handle));
}

template <typename T>
jlong toHandle(T* pointer) {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(pointer));
}

std::string toString(JNIEnv* env, jstring value) {
    if (!value) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars ? chars : "";
    if (chars) {
        env->ReleaseStringUTFChars(value, chars);
    }
    return result;
}

std::vector<jint> readIntArray(JNIEnv* env, jintArray array) {
    std::vector<jint> result;
    if (!array) {
        return result;
    }
    const jsize length = env->GetArrayLength(array);
    result.resize(static_cast<size_t>(length));
    if (length > 0) {
        env->GetIntArrayRegion(array, 0, length, result.data());
    }
    return result;
}

std::vector<jlong> readLongArray(JNIEnv* env, jlongArray array) {
    std::vector<jlong> result;
    if (!array) {
        return result;
    }
    const jsize length = env->GetArrayLength(array);
    result.resize(static_cast<size_t>(length));
    if (length > 0) {
        env->GetLongArrayRegion(array, 0, length, result.data());
    }
    return result;
}

std::vector<std::string> readStringArray(JNIEnv* env, jobjectArray array) {
    std::vector<std::string> result;
    if (!array) {
        return result;
    }
    const jsize length = env->GetArrayLength(array);
    result.reserve(static_cast<size_t>(length));
    for (jsize i = 0; i < length; ++i) {
        jstring element = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        result.push_back(toString(env, element));
        if (element) {
            env->DeleteLocalRef(element);
        }
    }
    return result;
}

jboolean check(JNIEnv* env, bool ok, const std::string& error) {
    if (!ok) {
        throwIllegalState(env, error);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

}  // namespace

extern "C" {

// ---------------------------------------------------------------------------
// ABI handshake
// ---------------------------------------------------------------------------
// Bump when the Java/native surface changes incompatibly.  Old DLLs do not
// export this entry point at all, so Java can turn a raw UnsatisfiedLinkError
// into an actionable "install the matching dx11_mc.dll" error.
JNIEXPORT jint JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeAbiVersion(JNIEnv*, jclass) {
    return 11;
}

// The ABI number alone cannot catch a rebuild that keeps the JNI surface
// unchanged.  The build id is compiled into both sides and compared by
// verifyAbi(), so an old DLL packaged against a newer jar fails at device
// creation with a direct message instead of running stale upload code.
JNIEXPORT jstring JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeBuildId(JNIEnv* env, jclass) {
    return env->NewStringUTF(DX11_NATIVE_BUILD_ID);
}

// ---------------------------------------------------------------------------
// SPIR-V optimizer
// ---------------------------------------------------------------------------
JNIEXPORT jbyteArray JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeOptimizeSpirvCompact(
    JNIEnv* env, jclass, jobject spirvBuffer) {
    if (!spirvBuffer) {
        throwIllegalState(env, "nativeOptimizeSpirvCompact: null buffer");
        return nullptr;
    }
    const jlong length = env->GetDirectBufferCapacity(spirvBuffer);
    void* address = env->GetDirectBufferAddress(spirvBuffer);
    if (!address || length <= 0) {
        throwIllegalState(
            env, "nativeOptimizeSpirvCompact: requires a non-empty direct buffer");
        return nullptr;
    }
    if (length % 4 != 0) {
        throwIllegalState(
            env, "nativeOptimizeSpirvCompact: SPIR-V size is not a multiple of 4 bytes");
        return nullptr;
    }
    const size_t wordCount = static_cast<size_t>(length / 4);
    std::vector<uint32_t> input(wordCount);
    std::memcpy(input.data(), address, static_cast<size_t>(length));
    std::vector<uint32_t> output;
    std::string error;
    if (!optimizeSpirvCompact(input.data(), input.size(), output, error)) {
        throwIllegalState(env, error);
        return nullptr;
    }
    const size_t byteCount = output.size() * sizeof(uint32_t);
    if (byteCount > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        throwIllegalState(env, "nativeOptimizeSpirvCompact: module too large for JNI");
        return nullptr;
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(byteCount));
    if (!result) {
        return nullptr;
    }
    env->SetByteArrayRegion(
        result, 0, static_cast<jsize>(byteCount),
        reinterpret_cast<const jbyte*>(output.data()));
    return result;
}

// ---------------------------------------------------------------------------
// Device / swapchain
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateDevice(
    JNIEnv* env, jclass, jlong hwndValue) {
    HWND hwnd = reinterpret_cast<HWND>(static_cast<intptr_t>(hwndValue));
    std::string error;
    Device* device = createDevice(hwnd, error);
    if (!device) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(device);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeSetMaxFeatureLevel(
    JNIEnv* env, jclass, jint major, jint minor) {
    D3D_FEATURE_LEVEL level = static_cast<D3D_FEATURE_LEVEL>(0);
    if (major == 9 && minor == 1) {
        level = D3D_FEATURE_LEVEL_9_1;
    } else if (major == 9 && minor == 2) {
        level = D3D_FEATURE_LEVEL_9_2;
    } else if (major == 9 && minor == 3) {
        level = D3D_FEATURE_LEVEL_9_3;
    } else if (major == 10 && minor == 0) {
        level = D3D_FEATURE_LEVEL_10_0;
    } else if (major == 10 && minor == 1) {
        level = D3D_FEATURE_LEVEL_10_1;
    } else if (major == 11 && minor == 0) {
        level = D3D_FEATURE_LEVEL_11_0;
    } else if (major == 11 && minor == 1) {
        level = D3D_FEATURE_LEVEL_11_1;
    }
#ifdef D3D_FEATURE_LEVEL_12_0
    else if (major == 12 && minor == 0) {
        level = D3D_FEATURE_LEVEL_12_0;
    }
#endif
#ifdef D3D_FEATURE_LEVEL_12_1
    else if (major == 12 && minor == 1) {
        level = D3D_FEATURE_LEVEL_12_1;
    }
#endif
#ifdef D3D_FEATURE_LEVEL_12_2
    else if (major == 12 && minor == 2) {
        level = D3D_FEATURE_LEVEL_12_2;
    }
#endif

    if (level == 0) {
        throwIllegalState(
            env,
            "nativeSetMaxFeatureLevel: unsupported level " +
                std::to_string(major) + "_" + std::to_string(minor));
        return;
    }
    setFeatureLevelCap(level);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyDevice(
    JNIEnv*, jclass, jlong handle) {
    destroyDevice(fromHandle<Device>(handle));
}

JNIEXPORT jobjectArray JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeGetDeviceInfo(
    JNIEnv* env, jclass, jlong handle) {
    Device* device = fromHandle<Device>(handle);
    if (!device) {
        throwIllegalState(env, "nativeGetDeviceInfo: invalid device");
        return nullptr;
    }

    const std::string values[] = {
        device->adapterName,
        device->vendorName,
        device->versionText,
        std::to_string(static_cast<int>(device->featureLevel)),
        std::to_string(device->vendorId),
        std::to_string(device->deviceId),
        std::to_string(device->maxTextureSize),
        presentInfo(device),
    };
    constexpr jsize count = static_cast<jsize>(sizeof(values) / sizeof(values[0]));

    jclass stringClass = env->FindClass("java/lang/String");
    if (!stringClass) {
        return nullptr;
    }
    jobjectArray result = env->NewObjectArray(count, stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (!result) {
        return nullptr;
    }
    for (jsize i = 0; i < count; ++i) {
        jstring value = env->NewStringUTF(values[i].c_str());
        if (!value) {
            return nullptr;
        }
        env->SetObjectArrayElement(result, i, value);
        env->DeleteLocalRef(value);
    }
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePresent(
    JNIEnv* env, jclass, jlong handle, jint width, jint height) {
    Device* device = fromHandle<Device>(handle);
    if (!device) {
        throwIllegalState(env, "nativePresent: invalid device");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, present(device, static_cast<UINT>(width),
                              static_cast<UINT>(height), error),
                 error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeBlitToBackBuffer(
    JNIEnv* env, jclass, jlong deviceHandle, jlong textureHandle) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!device || !texture) {
        throwIllegalState(env, "nativeBlitToBackBuffer: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, blitToBackBuffer(device, texture, error), error);
}

JNIEXPORT jstring JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeGetPresentInfo(
    JNIEnv* env, jclass, jlong handle) {
    Device* device = fromHandle<Device>(handle);
    const std::string info = presentInfo(device);
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDumpTexture(
    JNIEnv* env, jclass, jlong deviceHandle, jlong textureHandle, jstring path) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!device || !texture) {
        throwIllegalState(env, "nativeDumpTexture: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    const bool ok = dumpTexture(device, texture, toString(env, path), error);
    if (!ok) {
        throwIllegalState(env, error);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDumpBackBuffer(
    JNIEnv* env, jclass, jlong deviceHandle, jstring path) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeDumpBackBuffer: invalid device");
        return JNI_FALSE;
    }
    std::string error;
    const bool ok = dumpBackBuffer(device, toString(env, path), error);
    if (!ok) {
        throwIllegalState(env, error);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeSetVsync(
    JNIEnv*, jclass, jlong handle, jboolean vsync) {
    setVsync(fromHandle<Device>(handle), vsync == JNI_TRUE);
}

// ---------------------------------------------------------------------------
// Textures
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateTexture(
    JNIEnv* env, jclass, jlong deviceHandle, jint usage, jint format,
    jint width, jint height, jint depthOrLayers, jint mipLevels) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateTexture: invalid device");
        return 0;
    }
    std::string error;
    Texture* texture = createTexture(
        device, usage, format, static_cast<UINT>(width),
        static_cast<UINT>(height), static_cast<UINT>(depthOrLayers),
        static_cast<UINT>(mipLevels), error);
    if (!texture) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(texture);
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateTexture3D(
    JNIEnv* env, jclass, jlong deviceHandle, jint usage, jint format,
    jint width, jint height, jint depth, jint mipLevels) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateTexture3D: invalid device");
        return 0;
    }
    std::string error;
    Texture* texture = createTexture3D(
        device, usage, format, static_cast<UINT>(width),
        static_cast<UINT>(height), static_cast<UINT>(depth),
        static_cast<UINT>(mipLevels), error);
    if (!texture) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(texture);
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateTextureView(
    JNIEnv* env, jclass, jlong deviceHandle, jlong textureHandle,
    jint baseMip, jint mipLevels) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!device || !texture) {
        throwIllegalState(env, "nativeCreateTextureView: invalid handle");
        return 0;
    }
    std::string error;
    TextureView* view = createTextureView(
        device, texture, static_cast<UINT>(baseMip),
        static_cast<UINT>(mipLevels), error);
    if (!view) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(view);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeRedefineTexture(
    JNIEnv* env, jclass, jlong textureHandle, jint format,
    jint width, jint height, jint mipLevels) {
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!texture) {
        throwIllegalState(env, "nativeRedefineTexture: invalid handle");
        return;
    }
    std::string error;
    if (!redefineTexture(
            texture, static_cast<int>(format),
            static_cast<UINT>(width), static_cast<UINT>(height),
            static_cast<UINT>(mipLevels), error)) {
        throwIllegalState(env, error);
    }
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyTexture(
    JNIEnv*, jclass, jlong handle) {
    destroyTexture(fromHandle<Texture>(handle));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyTextureView(
    JNIEnv*, jclass, jlong handle) {
    destroyTextureView(fromHandle<TextureView>(handle));
}

JNIEXPORT jstring JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDescribeTextureView(
    JNIEnv* env, jclass, jlong handle) {
    return env->NewStringUTF(describeTextureView(fromHandle<TextureView>(handle)).c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeWriteToTexture(
    JNIEnv* env, jclass, jlong textureHandle, jint mip, jint layer,
    jint x, jint y, jint width, jint height, jlong address, jint rowStride) {
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!texture) {
        throwIllegalState(env, "nativeWriteToTexture: invalid texture");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, writeToTexture(
                     texture, static_cast<UINT>(mip), static_cast<UINT>(layer),
                     static_cast<UINT>(x), static_cast<UINT>(y),
                     static_cast<UINT>(width), static_cast<UINT>(height),
                     reinterpret_cast<const void*>(static_cast<intptr_t>(address)),
                     static_cast<UINT>(rowStride), error),
                 error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeWriteToTexture3D(
    JNIEnv* env, jclass, jlong textureHandle, jint mip, jint x, jint y, jint z,
    jint width, jint height, jint depth, jlong address, jint rowStride,
    jint depthPitch) {
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!texture) {
        throwIllegalState(env, "nativeWriteToTexture3D: invalid texture");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, writeToTexture3D(
                     texture, static_cast<UINT>(mip), static_cast<UINT>(x),
                     static_cast<UINT>(y), static_cast<UINT>(z),
                     static_cast<UINT>(width), static_cast<UINT>(height),
                     static_cast<UINT>(depth),
                     reinterpret_cast<const void*>(static_cast<intptr_t>(address)),
                     static_cast<UINT>(rowStride),
                     static_cast<UINT>(depthPitch), error),
                 error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeGenerateMips(
    JNIEnv* env, jclass, jlong textureHandle) {
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!texture) {
        throwIllegalState(env, "nativeGenerateMips: invalid texture");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, generateMips(texture, error), error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCopyTextureToBuffer(
    JNIEnv* env, jclass, jlong textureHandle, jlong bufferHandle,
    jlong bufferOffset, jint mip, jint layer, jint x, jint y, jint width, jint height) {
    Texture* texture = fromHandle<Texture>(textureHandle);
    Buffer* buffer = fromHandle<Buffer>(bufferHandle);
    if (!texture || !buffer) {
        throwIllegalState(env, "nativeCopyTextureToBuffer: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, copyTextureToBuffer(
                     texture, buffer, static_cast<UINT>(bufferOffset),
                     static_cast<UINT>(mip), static_cast<UINT>(layer),
                     static_cast<UINT>(x), static_cast<UINT>(y),
                     static_cast<UINT>(width), static_cast<UINT>(height), error),
                 error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCopyTextureToTexture(
    JNIEnv* env, jclass, jlong sourceHandle, jlong destinationHandle,
    jint mip, jint srcX, jint srcY, jint dstX, jint dstY, jint width, jint height) {
    Texture* source = fromHandle<Texture>(sourceHandle);
    Texture* destination = fromHandle<Texture>(destinationHandle);
    if (!source || !destination) {
        throwIllegalState(env, "nativeCopyTextureToTexture: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, copyTextureToTexture(
                     source, destination, static_cast<UINT>(mip),
                     static_cast<UINT>(srcX), static_cast<UINT>(srcY),
                     static_cast<UINT>(dstX), static_cast<UINT>(dstY),
                     static_cast<UINT>(width), static_cast<UINT>(height), error),
                 error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearColorTexture(
    JNIEnv* env, jclass, jlong deviceHandle, jlong textureHandle, jint argb) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!device || !texture) {
        throwIllegalState(env, "nativeClearColorTexture: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, clearColorTexture(
                     device, texture, static_cast<UINT32>(argb), error),
                 error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearDepthTexture(
    JNIEnv* env, jclass, jlong deviceHandle, jlong textureHandle, jdouble depth) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!device || !texture) {
        throwIllegalState(env, "nativeClearDepthTexture: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, clearDepthTexture(device, texture, depth, error), error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearDepthStencilTexture(
    JNIEnv* env, jclass, jlong deviceHandle, jlong textureHandle,
    jboolean clearDepth, jdouble depth, jboolean clearStencil, jint stencil) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* texture = fromHandle<Texture>(textureHandle);
    if (!device || !texture) {
        throwIllegalState(env, "nativeClearDepthStencilTexture: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    return check(env,
                 clearDepthStencilTexture(
                     device, texture, clearDepth == JNI_TRUE, depth,
                     clearStencil == JNI_TRUE, static_cast<int>(stencil), error),
                 error);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeSetStencilState(
    JNIEnv*, jclass, jlong deviceHandle, jboolean enabled, jint func,
    jint ref, jint readMask, jint writeMask, jint fail, jint zfail,
    jint pass) {
    setStencilState(
        fromHandle<Device>(deviceHandle), enabled == JNI_TRUE,
        static_cast<int>(func), static_cast<int>(ref),
        static_cast<int>(readMask), static_cast<int>(writeMask),
        static_cast<int>(fail), static_cast<int>(zfail),
        static_cast<int>(pass));
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearRenderPassViews(
    JNIEnv* env, jclass, jlong deviceHandle, jlong colorViewHandle,
    jboolean clearColor, jint clearColorValue, jlong depthViewHandle,
    jboolean clearDepth, jdouble clearDepthValue) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeClearRenderPassViews: invalid device");
        return JNI_FALSE;
    }
    std::string error;
    return check(
        env,
        clearRenderPassViews(
            device,
            fromHandle<TextureView>(colorViewHandle),
            clearColor == JNI_TRUE,
            static_cast<UINT32>(clearColorValue),
            fromHandle<TextureView>(depthViewHandle),
            clearDepth == JNI_TRUE,
            clearDepthValue,
            error),
        error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearColorViewEx(
    JNIEnv* env, jclass, jlong deviceHandle, jlong viewHandle, jfloat r,
    jfloat g, jfloat b, jfloat a, jboolean hasRect, jint x, jint y,
    jint width, jint height, jint mask, jboolean srgb) {
    Device* device = fromHandle<Device>(deviceHandle);
    TextureView* view = fromHandle<TextureView>(viewHandle);
    if (!device || !view) {
        throwIllegalState(env, "nativeClearColorViewEx: invalid handle");
        return JNI_FALSE;
    }
    const float color[4] = {
        static_cast<float>(r), static_cast<float>(g),
        static_cast<float>(b), static_cast<float>(a)};
    const int rect[4] = {x, y, width, height};
    std::string error;
    return check(
        env,
        clearColorViewEx(
            device, view, color, hasRect == JNI_TRUE ? rect : nullptr,
            static_cast<UINT>(mask), srgb == JNI_TRUE, error),
        error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearDepthStencilViewEx(
    JNIEnv* env, jclass, jlong deviceHandle, jlong viewHandle,
    jboolean clearDepth, jfloat depth, jboolean depthMask,
    jboolean clearStencil, jint stencil, jint stencilWriteMask,
    jboolean hasRect, jint x, jint y, jint width, jint height) {
    Device* device = fromHandle<Device>(deviceHandle);
    TextureView* view = fromHandle<TextureView>(viewHandle);
    if (!device || !view) {
        throwIllegalState(env, "nativeClearDepthStencilViewEx: invalid handle");
        return JNI_FALSE;
    }
    const int rect[4] = {x, y, width, height};
    std::string error;
    return check(
        env,
        clearDepthStencilViewEx(
            device, view, clearDepth == JNI_TRUE, static_cast<float>(depth),
            depthMask == JNI_TRUE, clearStencil == JNI_TRUE,
            static_cast<int>(stencil), static_cast<int>(stencilWriteMask),
            hasRect == JNI_TRUE ? rect : nullptr, error),
        error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearColorAndDepthTexture(
    JNIEnv* env, jclass, jlong deviceHandle, jlong colorHandle, jint argb,
    jlong depthHandle, jdouble depthValue) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* color = fromHandle<Texture>(colorHandle);
    Texture* depth = fromHandle<Texture>(depthHandle);
    if (!device || !color || !depth) {
        throwIllegalState(env, "nativeClearColorAndDepthTexture: invalid handle");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, clearColorAndDepthTexture(
                     device, color, static_cast<UINT32>(argb), depth, depthValue,
                     nullptr, error),
                 error);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeClearColorAndDepthTextureRegion(
    JNIEnv* env, jclass, jlong deviceHandle, jlong colorHandle, jint argb,
    jlong depthHandle, jdouble depthValue, jint x, jint y, jint width, jint height) {
    Device* device = fromHandle<Device>(deviceHandle);
    Texture* color = fromHandle<Texture>(colorHandle);
    Texture* depth = fromHandle<Texture>(depthHandle);
    if (!device || !color || !depth) {
        throwIllegalState(env, "nativeClearColorAndDepthTextureRegion: invalid handle");
        return JNI_FALSE;
    }
    const int rect[4] = {
        static_cast<int>(x), static_cast<int>(y),
        static_cast<int>(width), static_cast<int>(height)};
    std::string error;
    return check(env, clearColorAndDepthTexture(
                     device, color, static_cast<UINT32>(argb), depth, depthValue,
                     rect, error),
                 error);
}

// ---------------------------------------------------------------------------
// Buffers
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateBuffer(
    JNIEnv* env, jclass, jlong deviceHandle, jint usage, jint size,
    jlong initialAddress, jint initialSize) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateBuffer: invalid device");
        return 0;
    }
    std::string error;
    Buffer* buffer = createBuffer(
        device, usage, static_cast<UINT>(size),
        reinterpret_cast<const void*>(static_cast<intptr_t>(initialAddress)),
        static_cast<UINT>(initialSize), error);
    if (!buffer) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(buffer);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyBuffer(
    JNIEnv*, jclass, jlong handle) {
    destroyBuffer(fromHandle<Buffer>(handle));
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeWriteToBuffer(
    JNIEnv* env, jclass, jlong bufferHandle, jlong offset, jlong address,
    jlong size) {
    Buffer* buffer = fromHandle<Buffer>(bufferHandle);
    if (!buffer) {
        throwIllegalState(env, "nativeWriteToBuffer: invalid buffer");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, writeToBuffer(
                     buffer, static_cast<UINT>(offset),
                     reinterpret_cast<const void*>(static_cast<intptr_t>(address)),
                     static_cast<UINT>(size), error),
                 error);
}

JNIEXPORT jobject JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeMapBuffer(
    JNIEnv* env, jclass, jlong bufferHandle, jlong offset, jlong size,
    jboolean read, jboolean write, jboolean autoFlush) {
    Buffer* buffer = fromHandle<Buffer>(bufferHandle);
    if (!buffer) {
        throwIllegalState(env, "nativeMapBuffer: invalid buffer");
        return nullptr;
    }
    if (size <= 0 || size > 0x7FFFFFFF) {
        throwIllegalState(env, "nativeMapBuffer: invalid size");
        return nullptr;
    }
    std::string error;
    void* pointer = mapBuffer(
        buffer, static_cast<UINT>(offset), static_cast<UINT>(size),
        read == JNI_TRUE, write == JNI_TRUE, autoFlush == JNI_TRUE, error);
    if (!pointer) {
        if (!error.empty()) {
            throwIllegalState(env, error);
        }
        return nullptr;
    }
    return env->NewDirectByteBuffer(pointer, static_cast<jlong>(size));
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeUnmapBuffer(
    JNIEnv*, jclass, jlong handle) {
    return unmapBuffer(fromHandle<Buffer>(handle)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDiscardMappedBuffer(
    JNIEnv*, jclass, jlong handle) {
    discardMappedBuffer(fromHandle<Buffer>(handle));
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeFlushMappedBuffer(
    JNIEnv* env, jclass, jlong bufferHandle, jlong offset, jlong size) {
    Buffer* buffer = fromHandle<Buffer>(bufferHandle);
    if (!buffer) {
        throwIllegalState(env, "nativeFlushMappedBuffer: invalid buffer");
        return JNI_FALSE;
    }
    if (offset < 0 || size <= 0 || offset > 0xFFFFFFFFLL || size > 0xFFFFFFFFLL) {
        return JNI_FALSE;
    }
    bool changed = false;
    std::string error;
    if (!flushMappedBuffer(
            buffer, static_cast<UINT>(offset), static_cast<UINT>(size),
            &changed, error)) {
        throwIllegalState(env, error);
        return JNI_FALSE;
    }
    return changed ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCopyBufferToBuffer(
    JNIEnv* env, jclass, jlong sourceHandle, jlong sourceOffset,
    jlong destinationHandle, jlong destinationOffset, jlong size) {
    Buffer* source = fromHandle<Buffer>(sourceHandle);
    Buffer* destination = fromHandle<Buffer>(destinationHandle);
    if (!source || !destination) {
        throwIllegalState(env, "nativeCopyBufferToBuffer: invalid buffer");
        return JNI_FALSE;
    }
    std::string error;
    return check(env, copyBufferToBuffer(
                     source, static_cast<UINT>(sourceOffset), destination,
                     static_cast<UINT>(destinationOffset),
                     static_cast<UINT>(size), error),
                 error);
}

// ---------------------------------------------------------------------------
// Samplers
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateSampler(
    JNIEnv* env, jclass, jlong deviceHandle, jint addressU, jint addressV,
    jint addressW, jint filter, jint maxAnisotropy, jfloat mipLodBias,
    jfloat minLod, jfloat maxLod, jint comparisonFunc, jfloat borderR,
    jfloat borderG, jfloat borderB, jfloat borderA) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateSampler: invalid device");
        return 0;
    }
    std::string error;
    Sampler* sampler = createSampler(
        device, addressU, addressV, addressW, filter, maxAnisotropy,
        mipLodBias, minLod, maxLod, comparisonFunc,
        borderR, borderG, borderB, borderA, error);
    if (!sampler) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(sampler);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroySampler(
    JNIEnv*, jclass, jlong handle) {
    destroySampler(fromHandle<Sampler>(handle));
}

JNIEXPORT jstring JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDescribeSampler(
    JNIEnv* env, jclass, jlong handle) {
    return env->NewStringUTF(describeSampler(fromHandle<Sampler>(handle)).c_str());
}

// ---------------------------------------------------------------------------
// Pipelines
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreatePipeline(
    JNIEnv* env, jclass, jlong deviceHandle, jstring nameValue,
    jstring vertexValue, jstring fragmentValue, jint stride, jint topology,
    jobjectArray inputSemantics, jintArray inputSemanticIndices,
    jintArray inputFormats, jintArray inputOffsets,
    jintArray inputSlots, jintArray inputSlotClasses,
    jintArray inputStepRates, jintArray slotStrides, jintArray uniformSizes,
    jboolean usesVertexId, jboolean blend, jint srcColor, jint dstColor,
    jint srcAlpha, jint dstAlpha,
    jintArray blendTargets,
    jboolean depthTest, jboolean depthWrite, jint depthFunc, jboolean cull,
    jint fillMode, jint depthBias, jfloat slopeScaledDepthBias,
    jint colorWriteMask, jint vertexOptimization, jint fragmentOptimization) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreatePipeline: invalid device");
        return 0;
    }

    PipelineDesc desc;
    desc.name = toString(env, nameValue);
    desc.vertexHlsl = toString(env, vertexValue);
    desc.fragmentHlsl = toString(env, fragmentValue);
    desc.stride = static_cast<UINT>(stride);
    desc.topology = static_cast<D3D11_PRIMITIVE_TOPOLOGY>(topology);
    desc.usesVertexId = usesVertexId == JNI_TRUE;
    desc.blend = blend == JNI_TRUE;
    desc.srcColor = static_cast<D3D11_BLEND>(srcColor);
    desc.dstColor = static_cast<D3D11_BLEND>(dstColor);
    desc.srcAlpha = static_cast<D3D11_BLEND>(srcAlpha);
    desc.dstAlpha = static_cast<D3D11_BLEND>(dstAlpha);
    desc.depthTest = depthTest == JNI_TRUE;
    desc.depthWrite = depthWrite == JNI_TRUE;
    desc.depthFunc = static_cast<D3D11_COMPARISON_FUNC>(depthFunc);
    desc.cull = cull == JNI_TRUE;
    desc.fillMode = static_cast<D3D11_FILL_MODE>(fillMode);
    desc.depthBias = depthBias;
    desc.slopeScaledDepthBias = slopeScaledDepthBias;
    desc.colorWriteMask = static_cast<UINT>(colorWriteMask);

    const std::vector<std::string> semantics = readStringArray(env, inputSemantics);
    const std::vector<jint> semanticIndices = readIntArray(env, inputSemanticIndices);
    const std::vector<jint> formats = readIntArray(env, inputFormats);
    const std::vector<jint> offsets = readIntArray(env, inputOffsets);
    const std::vector<jint> slots = readIntArray(env, inputSlots);
    const std::vector<jint> slotClasses = readIntArray(env, inputSlotClasses);
    const std::vector<jint> stepRates = readIntArray(env, inputStepRates);
    const size_t inputCount = std::min(
        std::min(semantics.size(), semanticIndices.size()),
        std::min(formats.size(), offsets.size()));
    desc.inputs.reserve(inputCount);
    for (size_t i = 0; i < inputCount; ++i) {
        InputElement input;
        input.semantic = semantics[i];
        input.semanticIndex = static_cast<UINT>(semanticIndices[i]);
        input.format = static_cast<DXGI_FORMAT>(formats[i]);
        input.offset = static_cast<UINT>(offsets[i]);
        if (i < slots.size()) {
            const jint slot = slots[i];
            input.inputSlot = slot > 0 ? static_cast<UINT>(std::min<jint>(slot, 15)) : 0u;
        }
        if (i < slotClasses.size()) {
            input.slotClass = slotClasses[i] == 1
                ? D3D11_INPUT_PER_INSTANCE_DATA
                : D3D11_INPUT_PER_VERTEX_DATA;
        }
        if (i < stepRates.size()) {
            input.stepRate = stepRates[i] > 0 ? static_cast<UINT>(stepRates[i]) : 0u;
        }
        desc.inputs.push_back(std::move(input));
    }

    const std::vector<jint> strideValues = readIntArray(env, slotStrides);
    desc.slotStrides.reserve(strideValues.size());
    for (jint value : strideValues) {
        desc.slotStrides.push_back(value > 0 ? static_cast<UINT>(value) : 0u);
    }

    const std::vector<jint> uniformBufferSizes = readIntArray(env, uniformSizes);
    desc.uniformBufferSizes.reserve(uniformBufferSizes.size());
    for (jint value : uniformBufferSizes) {
        desc.uniformBufferSizes.push_back(static_cast<UINT>(value > 0 ? value : 0));
    }

    const std::vector<jint> targets = readIntArray(env, blendTargets);
    const size_t targetCount = targets.size() / 8;
    desc.blendTargets.reserve(std::min<size_t>(targetCount, D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT));
    for (size_t i = 0; i < targetCount && i < D3D11_SIMULTANEOUS_RENDER_TARGET_COUNT; ++i) {
        const jint* values = targets.data() + i * 8;
        PipelineDesc::BlendTargetDesc target;
        target.blend = values[0] != 0;
        target.srcColor = static_cast<D3D11_BLEND>(values[1]);
        target.dstColor = static_cast<D3D11_BLEND>(values[2]);
        target.srcAlpha = static_cast<D3D11_BLEND>(values[3]);
        target.dstAlpha = static_cast<D3D11_BLEND>(values[4]);
        target.opColor = static_cast<D3D11_BLEND_OP>(values[5]);
        target.opAlpha = static_cast<D3D11_BLEND_OP>(values[6]);
        target.writeMask = static_cast<UINT>(values[7]) & D3D11_COLOR_WRITE_ENABLE_ALL;
        desc.blendTargets.push_back(target);
    }

    std::string error;
    Pipeline* pipeline = createPipeline(
        device, desc, vertexOptimization, fragmentOptimization, error);
    if (!pipeline) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(pipeline);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyPipeline(
    JNIEnv*, jclass, jlong handle) {
    destroyPipeline(fromHandle<Pipeline>(handle));
}

// ---------------------------------------------------------------------------
// Compute (feature level 11.0+)
// ---------------------------------------------------------------------------
JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeSupportsCompute(
    JNIEnv*, jclass, jlong deviceHandle) {
    Device* device = fromHandle<Device>(deviceHandle);
    return device && device->featureLevel >= D3D_FEATURE_LEVEL_11_0
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeSupportsUavFormat(
    JNIEnv*, jclass, jlong deviceHandle, jint format) {
    return supportsUavFormat(fromHandle<Device>(deviceHandle), format)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateComputePipeline(
    JNIEnv* env, jclass, jlong deviceHandle, jstring nameValue,
    jstring hlslValue, jintArray uniformSizes) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateComputePipeline: invalid device");
        return 0;
    }
    const std::vector<jint> sizes = readIntArray(env, uniformSizes);
    std::vector<UINT> uniformBufferSizes;
    uniformBufferSizes.reserve(sizes.size());
    for (jint value : sizes) {
        uniformBufferSizes.push_back(static_cast<UINT>(value > 0 ? value : 0));
    }
    std::string error;
    ComputePipeline* pipeline = createComputePipeline(
        device, toString(env, nameValue), toString(env, hlslValue),
        uniformBufferSizes, error);
    if (!pipeline) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(pipeline);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyComputePipeline(
    JNIEnv*, jclass, jlong handle) {
    destroyComputePipeline(fromHandle<ComputePipeline>(handle));
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDispatchCompute(
    JNIEnv* env, jclass, jlong deviceHandle, jlong pipelineHandle,
    jbyteArray uniformData, jint uniformLength,
    jlongArray srvViewHandles, jintArray srvSlotValues,
    jlongArray samplerHandles, jintArray samplerSlotValues,
    jlongArray uavTextureHandles, jintArray uavSlotValues,
    jintArray uavMipValues, jintArray uavLayerValues,
    jint groupsX, jint groupsY, jint groupsZ) {
    Device* device = fromHandle<Device>(deviceHandle);
    ComputePipeline* pipeline = fromHandle<ComputePipeline>(pipelineHandle);
    if (!device || !pipeline) {
        throwIllegalState(env, "nativeDispatchCompute: invalid handle");
        return JNI_FALSE;
    }

    std::vector<jbyte> uniformBytes;
    const jsize arrayLength = uniformData ? env->GetArrayLength(uniformData) : 0;
    const jsize readable = std::min<jsize>(
        arrayLength, std::max<jint>(uniformLength, 0));
    if (readable > 0) {
        uniformBytes.resize(static_cast<size_t>(readable));
        env->GetByteArrayRegion(uniformData, 0, readable, uniformBytes.data());
    }

    const std::vector<jlong> viewHandles = readLongArray(env, srvViewHandles);
    const std::vector<jint> viewSlots = readIntArray(env, srvSlotValues);
    const std::vector<jlong> samplerHandlesRead = readLongArray(env, samplerHandles);
    const std::vector<jint> samplerSlots = readIntArray(env, samplerSlotValues);
    const std::vector<jlong> uavHandles = readLongArray(env, uavTextureHandles);
    const std::vector<jint> uavSlots = readIntArray(env, uavSlotValues);
    const std::vector<jint> uavMips = readIntArray(env, uavMipValues);
    const std::vector<jint> uavLayers = readIntArray(env, uavLayerValues);

    std::vector<TextureView*> views;
    views.reserve(viewHandles.size());
    for (jlong handle : viewHandles) {
        views.push_back(fromHandle<TextureView>(handle));
    }
    std::vector<Sampler*> samplers;
    samplers.reserve(samplerHandlesRead.size());
    for (jlong handle : samplerHandlesRead) {
        samplers.push_back(fromHandle<Sampler>(handle));
    }
    std::vector<Texture*> uavTextures;
    uavTextures.reserve(uavHandles.size());
    for (jlong handle : uavHandles) {
        uavTextures.push_back(fromHandle<Texture>(handle));
    }
    std::vector<UINT> srvSlots;
    srvSlots.reserve(viewSlots.size());
    for (jint slot : viewSlots) {
        srvSlots.push_back(static_cast<UINT>(slot));
    }
    std::vector<UINT> samplerSlotVector;
    samplerSlotVector.reserve(samplerSlots.size());
    for (jint slot : samplerSlots) {
        samplerSlotVector.push_back(static_cast<UINT>(slot));
    }
    std::vector<UINT> uavSlotVector;
    uavSlotVector.reserve(uavSlots.size());
    for (jint slot : uavSlots) {
        uavSlotVector.push_back(static_cast<UINT>(slot));
    }
    std::vector<UINT> uavMipVector;
    uavMipVector.reserve(uavMips.size());
    for (jint mip : uavMips) {
        uavMipVector.push_back(static_cast<UINT>(std::max<jint>(mip, 0)));
    }
    std::vector<int> uavLayerVector(uavLayers.begin(), uavLayers.end());

    std::string error;
    const bool ok = dispatchCompute(
        device, pipeline,
        uniformBytes.empty() ? nullptr : uniformBytes.data(),
        static_cast<UINT>(std::min<jsize>(readable, uniformLength)),
        views, srvSlots,
        samplers, samplerSlotVector,
        uavTextures, uavSlotVector, uavMipVector, uavLayerVector,
        static_cast<UINT>(groupsX),
        static_cast<UINT>(groupsY),
        static_cast<UINT>(groupsZ),
        error);
    return check(env, ok, error);
}

// ---------------------------------------------------------------------------
// Render passes
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateRenderPass(
    JNIEnv* env, jclass, jlong deviceHandle, jlong colorViewHandle,
    jlong depthViewHandle, jboolean clearColor, jint clearColorValue,
    jboolean clearDepth, jdouble clearDepthValue, jstring labelValue) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateRenderPass: invalid device");
        return 0;
    }
    std::string error;
    RenderPass* pass = createRenderPass(
        device, fromHandle<TextureView>(colorViewHandle),
        fromHandle<TextureView>(depthViewHandle), clearColor == JNI_TRUE,
        static_cast<UINT32>(clearColorValue), clearDepth == JNI_TRUE,
        clearDepthValue, toString(env, labelValue), error);
    if (!pass) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(pass);
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateRenderPassMulti(
    JNIEnv* env, jclass, jlong deviceHandle, jlongArray colorViewHandles,
    jlong depthViewHandle, jstring labelValue) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateRenderPassMulti: invalid device");
        return 0;
    }
    const jsize length = colorViewHandles ? env->GetArrayLength(colorViewHandles) : 0;
    std::vector<jlong> handles(static_cast<size_t>(length));
    if (length > 0) {
        env->GetLongArrayRegion(colorViewHandles, 0, length, handles.data());
    }
    std::vector<TextureView*> views;
    views.reserve(handles.size());
    for (jlong handle : handles) {
        views.push_back(fromHandle<TextureView>(handle));
    }
    std::string error;
    RenderPass* pass = createRenderPassMulti(
        device, views, fromHandle<TextureView>(depthViewHandle),
        toString(env, labelValue), error);
    if (!pass) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(pass);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyRenderPass(
    JNIEnv*, jclass, jlong handle) {
    destroyRenderPass(fromHandle<RenderPass>(handle));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetPipeline(
    JNIEnv*, jclass, jlong passHandle, jlong pipelineHandle) {
    passSetPipeline(fromHandle<RenderPass>(passHandle),
                    fromHandle<Pipeline>(pipelineHandle));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetUniform(
    JNIEnv*, jclass, jlong passHandle, jint slot, jlong bufferHandle,
    jlong offset, jlong size) {
    passSetUniform(fromHandle<RenderPass>(passHandle), static_cast<UINT>(slot),
                   fromHandle<Buffer>(bufferHandle), static_cast<UINT>(offset),
                   static_cast<UINT>(size));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetTexelBuffer(
    JNIEnv*, jclass, jlong passHandle, jint slot, jlong bufferHandle,
    jlong offset, jlong length, jint format) {
    passSetTexelBuffer(fromHandle<RenderPass>(passHandle), static_cast<UINT>(slot),
                       fromHandle<Buffer>(bufferHandle),
                       static_cast<uint64_t>(offset),
                       static_cast<uint64_t>(length), format);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassUnbindSrv(
    JNIEnv*, jclass, jlong passHandle, jint srvSlot) {
    passUnbindSrv(fromHandle<RenderPass>(passHandle),
                  static_cast<UINT>(srvSlot));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassBindTexture(
    JNIEnv*, jclass, jlong passHandle, jint srvSlot, jint samplerSlot,
    jlong viewHandle, jlong samplerHandle) {
    passBindTexture(fromHandle<RenderPass>(passHandle),
                    static_cast<UINT>(srvSlot), static_cast<UINT>(samplerSlot),
                    fromHandle<TextureView>(viewHandle),
                    fromHandle<Sampler>(samplerHandle));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetVertexBuffer(
    JNIEnv*, jclass, jlong passHandle, jint slot, jlong bufferHandle) {
    passSetVertexBuffer(fromHandle<RenderPass>(passHandle),
                        slot > 0 ? static_cast<UINT>(slot) : 0u,
                        fromHandle<Buffer>(bufferHandle));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetIndexBuffer(
    JNIEnv*, jclass, jlong passHandle, jlong bufferHandle, jboolean index32) {
    passSetIndexBuffer(fromHandle<RenderPass>(passHandle),
                       fromHandle<Buffer>(bufferHandle), index32 == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetBlendFactor(
    JNIEnv*, jclass, jlong passHandle, jfloat r, jfloat g, jfloat b, jfloat a) {
    passSetBlendFactor(fromHandle<RenderPass>(passHandle),
                       static_cast<float>(r), static_cast<float>(g),
                       static_cast<float>(b), static_cast<float>(a));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetSrgbWrite(
    JNIEnv*, jclass, jlong passHandle, jboolean srgb) {
    passSetSrgbWrite(
        fromHandle<RenderPass>(passHandle), srgb == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetScissor(
    JNIEnv*, jclass, jlong passHandle, jboolean enabled, jint x, jint y,
    jint width, jint height) {
    passSetScissor(fromHandle<RenderPass>(passHandle), enabled == JNI_TRUE, x, y,
                   width, height);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassSetViewport(
    JNIEnv*, jclass, jlong passHandle, jint x, jint y, jint width, jint height) {
    passSetViewport(fromHandle<RenderPass>(passHandle), x, y, width, height);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassDrawIndexed(
    JNIEnv*, jclass, jlong passHandle, jint firstIndex, jint indexCount,
    jint baseVertex, jint instanceCount) {
    passDrawIndexed(fromHandle<RenderPass>(passHandle),
                    static_cast<UINT>(firstIndex), static_cast<UINT>(indexCount),
                    baseVertex, static_cast<UINT>(instanceCount));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassDraw(
    JNIEnv*, jclass, jlong passHandle, jint firstVertex, jint vertexCount,
    jint instanceCount) {
    passDraw(fromHandle<RenderPass>(passHandle),
             static_cast<UINT>(firstVertex), static_cast<UINT>(vertexCount),
             static_cast<UINT>(instanceCount));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassDrawIndexedBatch(
    JNIEnv* env, jclass, jlong passHandle, jintArray commands, jint commandCount) {
    if (commandCount <= 0) {
        return;
    }
    std::vector<jint> args = readIntArray(env, commands);
    const size_t needed = static_cast<size_t>(commandCount) * 4;
    if (args.size() < needed) {
        return;
    }
    passDrawIndexedBatch(
        fromHandle<RenderPass>(passHandle), args.data(),
        static_cast<UINT>(commandCount));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativePassDrawBatch(
    JNIEnv* env, jclass, jlong passHandle, jintArray commands, jint commandCount) {
    if (commandCount <= 0) {
        return;
    }
    std::vector<jint> args = readIntArray(env, commands);
    const size_t needed = static_cast<size_t>(commandCount) * 3;
    if (args.size() < needed) {
        return;
    }
    passDrawBatch(
        fromHandle<RenderPass>(passHandle), args.data(),
        static_cast<UINT>(commandCount));
}

// ---------------------------------------------------------------------------
// Fences / queries
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateFence(
    JNIEnv* env, jclass, jlong deviceHandle) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateFence: invalid device");
        return 0;
    }
    std::string error;
    Fence* fence = createFence(device, error);
    if (!fence) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(fence);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeFenceCompleted(
    JNIEnv*, jclass, jlong handle) {
    return fenceCompleted(fromHandle<Fence>(handle)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeFenceAwait(
    JNIEnv*, jclass, jlong handle, jlong timeoutNanos) {
    return fenceAwait(fromHandle<Fence>(handle),
                      static_cast<int64_t>(timeoutNanos))
               ? JNI_TRUE
               : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyFence(
    JNIEnv*, jclass, jlong handle) {
    destroyFence(fromHandle<Fence>(handle));
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateTimerQuery(
    JNIEnv* env, jclass, jlong deviceHandle) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateTimerQuery: invalid device");
        return 0;
    }
    std::string error;
    Query* query = createTimerQuery(device, error);
    if (!query) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(query);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeTimerQueryEnd(
    JNIEnv*, jclass, jlong handle) {
    timerQueryEnd(fromHandle<Query>(handle));
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeQueryGetValue(
    JNIEnv*, jclass, jlong handle) {
    Query* query = fromHandle<Query>(handle);
    int64_t nanos = 0;
    bool ready = false;
    queryGetValue(query, nanos, ready);
    if (!ready) {
        return static_cast<jlong>(INT64_MIN);
    }
    return static_cast<jlong>(nanos);
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeQueryGetValueAsync(
    JNIEnv*, jclass, jlong handle) {
    Query* query = fromHandle<Query>(handle);
    int64_t nanos = 0;
    bool ready = false;
    queryGetValue(query, nanos, ready, false);
    if (!ready) {
        return static_cast<jlong>(INT64_MIN);
    }
    return static_cast<jlong>(nanos);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeDestroyQuery(
    JNIEnv*, jclass, jlong handle) {
    destroyQuery(fromHandle<Query>(handle));
}

// ---------------------------------------------------------------------------
// GL occlusion queries
// ---------------------------------------------------------------------------
JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeCreateOcclusionQuery(
    JNIEnv* env, jclass, jlong deviceHandle, jboolean predicate) {
    Device* device = fromHandle<Device>(deviceHandle);
    if (!device) {
        throwIllegalState(env, "nativeCreateOcclusionQuery: invalid device");
        return 0;
    }
    std::string error;
    Query* query = createOcclusionQuery(device, predicate == JNI_TRUE, error);
    if (!query) {
        throwIllegalState(env, error);
        return 0;
    }
    return toHandle(query);
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeOcclusionQueryBegin(
    JNIEnv*, jclass, jlong handle) {
    occlusionQueryBegin(fromHandle<Query>(handle));
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeOcclusionQueryEnd(
    JNIEnv*, jclass, jlong handle) {
    occlusionQueryEnd(fromHandle<Query>(handle));
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx11_dx11_Dx11Native_nativeOcclusionQueryResult(
    JNIEnv*, jclass, jlong handle, jboolean wait) {
    Query* query = fromHandle<Query>(handle);
    uint64_t value = 0;
    if (!occlusionQueryResult(query, value, wait == JNI_TRUE)) {
        return static_cast<jlong>(-1);
    }
    return static_cast<jlong>(value);
}

}  // extern "C"
