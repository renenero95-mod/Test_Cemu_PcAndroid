// JNI glue for dev.console2android.app.NativeBridge. Compiled only with -Pc2a.native=true (see app/build.gradle.kts). NOT verified on Android hardware.
#include <jni.h>

#include <vector>

#include "c2a_runtime.h"

using namespace c2a;

extern "C" {

JNIEXPORT jlong JNICALL Java_dev_console2android_app_NativeBridge_nativeLoad(JNIEnv* env, jclass, jbyteArray code, jobjectArray error) {
    const jsize n = env->GetArrayLength(code);
    std::vector<uint8_t> copy(static_cast<size_t>(n));
    env->GetByteArrayRegion(code, 0, n, reinterpret_cast<jbyte*>(copy.data()));
    auto* buf = new CodeBuffer();
    if (const char* err = buf->load(copy.data(), copy.size())) {
        if (error && env->GetArrayLength(error) > 0) env->SetObjectArrayElement(error, 0, env->NewStringUTF(err));
        delete buf;
        return 0;
    }
    return reinterpret_cast<jlong>(buf);
}

JNIEXPORT void JNICALL Java_dev_console2android_app_NativeBridge_nativeFree(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<CodeBuffer*>(handle);
}

// state: long[kStateSize/8] in/out. regions[i]: byte[] with guest base bases[i]; writable[i]. Returns the segment status (0 normal, 1 fault) or -1 when the call could not be made.
JNIEXPORT jint JNICALL Java_dev_console2android_app_NativeBridge_nativeRun(JNIEnv* env, jclass, jlong handle, jint offset, jlongArray state, jobjectArray regionData,
                                                                          jlongArray bases, jbooleanArray writable, jboolean addr32) {
    auto* buf = reinterpret_cast<CodeBuffer*>(handle);
    SegmentFn fn = buf ? buf->entry(static_cast<size_t>(offset)) : nullptr;
    if (!fn || env->GetArrayLength(state) * 8 != kStateSize) return -1;
    const jsize count = env->GetArrayLength(regionData);

    alignas(16) uint8_t st[kStateSize];
    env->GetLongArrayRegion(state, 0, kStateSize / 8, reinterpret_cast<jlong*>(st));
    std::vector<jlong> b(static_cast<size_t>(count));
    std::vector<jboolean> w(static_cast<size_t>(count));
    env->GetLongArrayRegion(bases, 0, count, b.data());
    env->GetBooleanArrayRegion(writable, 0, count, w.data());

    std::vector<jbyteArray> arrays(static_cast<size_t>(count));
    std::vector<Region> regions(static_cast<size_t>(count));
    for (jsize i = 0; i < count; i++) arrays[i] = static_cast<jbyteArray>(env->GetObjectArrayElement(regionData, i));
    // From here to the matching release no other JNI call is allowed (critical section).
    for (jsize i = 0; i < count; i++) {
        jbyte* p = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(arrays[i], nullptr));
        regions[i] = Region{b[i], static_cast<int64_t>(env->GetArrayLength(arrays[i])), reinterpret_cast<uint8_t*>(p), w[i] != JNI_FALSE};
    }
    Context ctx{regions.data(), regions.size(), addr32 != JNI_FALSE, st};
    const uint64_t status = run_segment(fn, ctx);
    for (jsize i = count - 1; i >= 0; i--) env->ReleasePrimitiveArrayCritical(arrays[i], regions[i].data, regions[i].writable ? 0 : JNI_ABORT);

    env->SetLongArrayRegion(state, 0, kStateSize / 8, reinterpret_cast<jlong*>(st));
    return static_cast<jint>(status);
}

}  // extern "C"
