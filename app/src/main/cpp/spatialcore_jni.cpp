// JNI bridge for the Route A kernel: page segmentation and single-balloon cleaning.
// No C++ exception may cross into the JVM; every failure becomes a status the caller falls back from.
#include <jni.h>

#include <cstdint>
#include <cstdlib>
#include <vector>

#include "omniink_core.h"

namespace {

// The kernel stores run coordinates in int16_t, so neither side may exceed this.
constexpr jint kMaxSide = 32767;
constexpr jint kMinSide = 8;
// Backstop only. The Kotlin caller applies lower limits.
constexpr int64_t kMaxPixels = 16 * 1000 * 1000;

bool accepts(JNIEnv* env, jintArray pixels, jint width, jint height) {
    if (!pixels || width < kMinSide || height < kMinSide || width > kMaxSide || height > kMaxSide) return false;
    const int64_t count = static_cast<int64_t>(width) * height;
    return count <= kMaxPixels && env->GetArrayLength(pixels) >= count;
}

std::vector<uint8_t> rgba(JNIEnv* env, jintArray pixels, size_t count) {
    std::vector<jint> argb(count);
    env->GetIntArrayRegion(pixels, 0, static_cast<jsize>(count), argb.data());
    std::vector<uint8_t> out(count * 4);
    for (size_t i = 0; i < count; ++i) {
        const uint32_t c = static_cast<uint32_t>(argb[i]);
        out[i * 4] = static_cast<uint8_t>(c >> 16);
        out[i * 4 + 1] = static_cast<uint8_t>(c >> 8);
        out[i * 4 + 2] = static_cast<uint8_t>(c);
        out[i * 4 + 3] = static_cast<uint8_t>(c >> 24);
    }
    return out;
}

struct Segments {
    OmniSegmentResult value{};
    ~Segments() {
        std::free(value.bubbles);
        std::free(value.bubble_mask);
        std::free(value.label_map);
        std::free(value.text_mask);
    }
};

}  // namespace

extern "C" JNIEXPORT jfloatArray JNICALL
Java_dev_lethewind_omniread_comic_SpatialCore_nativeDetect(
    JNIEnv* env, jobject, jintArray pixels, jint width, jint height) {
    try {
        if (!accepts(env, pixels, width, height)) return nullptr;
        const size_t count = static_cast<size_t>(width) * height;
        const std::vector<uint8_t> page = rgba(env, pixels, count);
        const OmniImageView view{page.data(), width, height, 4};
        Segments segments;
        if (omniink_route_a_process_page(&view, 0, &segments.value, nullptr) != OMNI_STATUS_OK) return nullptr;
        std::vector<jfloat> boxes;
        for (int32_t i = 0; segments.value.bubbles && i < segments.value.num_bubbles; ++i) {
            const OmniBubbleBox& box = segments.value.bubbles[i];
            boxes.push_back(static_cast<jfloat>(box.x0) / width);
            boxes.push_back(static_cast<jfloat>(box.y0) / height);
            boxes.push_back(static_cast<jfloat>(box.x1) / width);
            boxes.push_back(static_cast<jfloat>(box.y1) / height);
        }
        jfloatArray result = env->NewFloatArray(static_cast<jsize>(boxes.size()));
        if (result && !boxes.empty()) {
            env->SetFloatArrayRegion(result, 0, static_cast<jsize>(boxes.size()), boxes.data());
        }
        return result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_lethewind_omniread_comic_SpatialCore_nativeClean(
    JNIEnv* env, jobject, jintArray pixels, jint width, jint height,
    jintArray outPixels, jbyteArray outMask) {
    try {
        if (!accepts(env, pixels, width, height) || !outPixels || !outMask) return OMNI_STATUS_ERROR;
        const size_t count = static_cast<size_t>(width) * height;
        if (static_cast<size_t>(env->GetArrayLength(outPixels)) < count ||
            static_cast<size_t>(env->GetArrayLength(outMask)) < count) {
            return OMNI_STATUS_ERROR;
        }
        const std::vector<uint8_t> source = rgba(env, pixels, count);
        std::vector<uint8_t> mask(count, 0);
        std::vector<uint8_t> cleaned(count * 4, 0);
        const OmniImageView view{source.data(), width, height, 4};
        double elapsed = 0;
        const int32_t status =
            omniink_route_a_clean_crop(&view, -1, mask.data(), cleaned.data(), &elapsed);
        if (status != OMNI_STATUS_OK) return status;
        std::vector<jint> argb(count, 0);
        for (size_t i = 0; i < count; ++i) {
            if (!mask[i]) continue;  // Transparent outside the balloon, keeping outline and artwork.
            argb[i] = static_cast<jint>(0xff000000u | (static_cast<uint32_t>(cleaned[i * 4]) << 16) |
                                        (static_cast<uint32_t>(cleaned[i * 4 + 1]) << 8) | cleaned[i * 4 + 2]);
        }
        env->SetIntArrayRegion(outPixels, 0, static_cast<jsize>(count), argb.data());
        env->SetByteArrayRegion(outMask, 0, static_cast<jsize>(count), reinterpret_cast<const jbyte*>(mask.data()));
        return OMNI_STATUS_OK;
    } catch (...) {
        return OMNI_STATUS_ERROR;
    }
}
