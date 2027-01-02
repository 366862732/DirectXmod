// JNI bridge: Iris/DX12 backend extensions (extended descriptors, dynamic samplers,
// generic compute pipelines, viewport and mipmap generation).

#include <jni.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <string.h>
#include <vector>

#include "dx12_device.h"

using namespace dx12mc;

namespace {

CommandContext* toCtx(jlong handle) {
    return reinterpret_cast<CommandContext*>(static_cast<uintptr_t>(handle));
}

Dx12Object* toObject(jlong handle) {
    return reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(handle));
}

Dx12ComputePipelineEx* toComputeEx(jlong handle) {
    return reinterpret_cast<Dx12ComputePipelineEx*>(static_cast<uintptr_t>(handle));
}

void throwJava(JNIEnv* env, const std::string& msg) {
    std::fprintf(stderr, "[dx12] %s\n", msg.c_str());
    if (!env) return;
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) {
        env->ThrowNew(cls, msg.c_str());
        env->DeleteLocalRef(cls);
    }
}

void logFail(const char* what, const std::string& err) {
    std::fprintf(stderr, "[dx12] %s: %s\n", what, err.c_str());
}

thread_local std::string gLastComputePipelineError;

const uint8_t* readBuffer(JNIEnv* env, jobject buf, jsize& outLen) {
    if (!buf) return nullptr;
    jlong cap = env->GetDirectBufferCapacity(buf);
    if (cap < 0 || cap > INT32_MAX) return nullptr;
    outLen = (jsize)cap;
    return static_cast<const uint8_t*>(env->GetDirectBufferAddress(buf));
}

int readI32(const uint8_t*& p) {
    int v;
    std::memcpy(&v, p, sizeof(v));
    p += sizeof(v);
    return v;
}

uint8_t readU8(const uint8_t*& p) { return *p++; }

float readF32(const uint8_t*& p) {
    float v;
    std::memcpy(&v, p, sizeof(v));
    p += sizeof(v);
    return v;
}

bool readBytes(const uint8_t*& p, jsize remaining, int len, std::vector<uint8_t>& out) {
    if (len < 0 || len > remaining) return false;
    out.assign(p, p + len);
    p += len;
    return true;
}

std::vector<DrawBinding> readBindings(JNIEnv* env, jintArray types, jlongArray buffers,
    jlongArray offsets, jlongArray lengths, jintArray texelFormats, jlongArray views,
    jlongArray samplers) {
    jsize count = types ? env->GetArrayLength(types) : 0;
    std::vector<DrawBinding> bindings((size_t)count);
    if (count <= 0) return bindings;
    std::vector<jint> typesArr((size_t)count);
    std::vector<jlong> bufferArr((size_t)count, 0);
    std::vector<jlong> offsetArr((size_t)count, 0);
    std::vector<jlong> lengthArr((size_t)count, 0);
    std::vector<jint> texelArr((size_t)count, 0);
    std::vector<jlong> viewArr((size_t)count, 0);
    std::vector<jlong> samplerArr((size_t)count, 0);
    env->GetIntArrayRegion(types, 0, count, typesArr.data());
    if (buffers) env->GetLongArrayRegion(buffers, 0, count, bufferArr.data());
    if (offsets) env->GetLongArrayRegion(offsets, 0, count, offsetArr.data());
    if (lengths) env->GetLongArrayRegion(lengths, 0, count, lengthArr.data());
    if (texelFormats) env->GetIntArrayRegion(texelFormats, 0, count, texelArr.data());
    if (views) env->GetLongArrayRegion(views, 0, count, viewArr.data());
    if (samplers) env->GetLongArrayRegion(samplers, 0, count, samplerArr.data());
    for (jsize i = 0; i < count; ++i) {
        bindings[i].type = (uint8_t)typesArr[i];
        bindings[i].buffer = toObject(bufferArr[i]);
        bindings[i].offset = offsetArr[i];
        bindings[i].length = lengthArr[i];
        bindings[i].texelFormat = texelArr[i];
        bindings[i].view = toObject(viewArr[i]);
        bindings[i].sampler = toObject(samplerArr[i]);
    }
    return bindings;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12CreateSamplerEx(
    JNIEnv* env, jclass, jint addressMode, jint minLinear, jint magLinear,
    jint mipLinear, jint mipmapped, jint comparison, jfloat maxLod) {
    std::string err;
    Dx12Object* obj = createSamplerEx((int)addressMode, (int)minLinear, (int)magLinear,
        (int)mipLinear, (int)mipmapped, (int)comparison, (float)maxLod, err);
    if (!obj) {
        throwJava(env, "dx12CreateSamplerEx: " + err);
        return 0;
    }
    return reinterpret_cast<jlong>(obj);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12PushDescriptorsEx(
    JNIEnv* env, jclass, jlong ctx, jintArray types, jlongArray buffers,
    jlongArray offsets, jlongArray lengths, jintArray texelFormats, jlongArray views,
    jlongArray samplers) {
    std::vector<DrawBinding> bindings = readBindings(env, types, buffers, offsets,
        lengths, texelFormats, views, samplers);
    std::string err;
    if (!pushDescriptorsEx(toCtx(ctx), bindings, err)) {
        throwJava(env, "dx12PushDescriptorsEx: " + err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetViewport(
    JNIEnv* env, jclass, jlong ctx, jint x, jint y, jint w, jint h) {
    std::string err;
    if (!setViewport(toCtx(ctx), (int)x, (int)y, (int)w, (int)h, err)) {
        throwJava(env, "dx12SetViewport: " + err);
    }
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GenerateMipmaps(
    JNIEnv* env, jclass, jlong ctx, jlong texture, jboolean linear) {
    std::string err;
    if (!generateMipmaps(toCtx(ctx), toObject(texture), linear == JNI_TRUE, err)) {
        throwJava(env, "dx12GenerateMipmaps: " + err);
    }
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12CreateComputePipelineEx(
    JNIEnv* env, jclass, jobject desc) {
    gLastComputePipelineError.clear();
    jsize total = 0;
    const uint8_t* p = readBuffer(env, desc, total);
    if (!p) {
        throwJava(env, "dx12CreateComputePipelineEx: buffer is not direct");
        return 0;
    }
    dx12mc::PipelineDesc d;
    jsize remaining = total;
    int csLen = readI32(p); remaining -= 4;
    if (!readBytes(p, remaining, csLen, d.vsBytes)) {
        throwJava(env, "dx12CreateComputePipelineEx: bad cs length");
        return 0;
    }
    remaining -= csLen;
    int entryCount = readI32(p); remaining -= 4;
    if (entryCount < 0 || entryCount > 128) {
        throwJava(env, "dx12CreateComputePipelineEx: bad entry count");
        return 0;
    }
    d.bindings.resize((size_t)entryCount);
    for (int i = 0; i < entryCount; ++i) {
        d.bindings[i].type = readU8(p);
        d.bindings[i].reg = readU8(p);
    }
    remaining -= (jsize)entryCount * 2;
    (void)remaining;
    std::string err;
    Dx12ComputePipelineEx* pipeline = createIrisComputePipeline(d, err);
    if (!pipeline) {
        gLastComputePipelineError = err;
        throwJava(env, "dx12CreateComputePipelineEx: " + err);
        return 0;
    }
    return reinterpret_cast<jlong>(pipeline);
}

JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GetLastComputePipelineError(
    JNIEnv* env, jclass) {
    return env->NewStringUTF(gLastComputePipelineError.c_str());
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DestroyComputePipelineEx(
    JNIEnv*, jclass, jlong pipeline) {
    destroyIrisComputePipeline(toComputeEx(pipeline));
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12IrisComputeDispatch(
    JNIEnv* env, jclass, jlong ctx, jlong pipeline, jintArray types,
    jlongArray buffers, jlongArray offsets, jlongArray lengths,
    jintArray texelFormats, jlongArray views, jlongArray samplers,
    jboolean indirect, jlong indirectBuffer, jlong indirectOffset,
    jint groupX, jint groupY, jint groupZ) {
    std::vector<DrawBinding> bindings = readBindings(env, types, buffers, offsets,
        lengths, texelFormats, views, samplers);
    std::string err;
    if (!irisComputeDispatch(toCtx(ctx), toComputeEx(pipeline), bindings,
            indirect == JNI_TRUE, toObject(indirectBuffer), (long long)indirectOffset,
            (int)groupX, (int)groupY, (int)groupZ, err)) {
        throwJava(env, "dx12IrisComputeDispatch: " + err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

}  // extern "C"
