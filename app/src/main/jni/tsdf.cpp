#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <memory>
#include <new>
#include <stdexcept>
#include <utility>
#include <vector>

// Fuses depth pictures into one surface. The same as tools/reconstruction/tsdf.py, which
// tools/reconstruction/test_native_tsdf.py checks, except that a picture only reaches `reach`
// metres around its camera. See issue #410.
std::vector<float> extractEvidence(const std::vector<float>&, const std::vector<float>&);

namespace {
struct Free {
    void operator()(float* p) const { std::free(p); }
};
using Cells = std::unique_ptr<float[], Free>;
constexpr float kCell = .05f, kBand = .25f;  // what extractEvidence expects
constexpr size_t kBands = 8;
constexpr float kFarthest = 1100;  // metres; the app stops at 999 m, and every index stays an int
constexpr float kLeast = .7f, kBin = .1f;
constexpr size_t kBins = 10000;                     // heavier points all count as the last one
constexpr float kPassLow = .3f, kPassHigh = 2.35f;  // above a doorstep, below the ceiling

struct Tsdf {
    std::array<float, 3> lo;
    std::array<int, 3> n;
    float voxel, truncation;
    Cells sums, weights;

    float at(size_t axis, int i) const { return lo[axis] + (float(i) + .5f) * voxel; }
    size_t index(int x, int y, int z) const {
        return (size_t(x) * size_t(n[1]) + size_t(y)) * size_t(n[2]) + size_t(z);
    }

    void integrate(const uint16_t* mm, const uint8_t* confidence, int width, int height,
                   const float* k, const float* m, float reach) {
        std::array<int, 3> from, to;
        for (size_t i = 0; i < 3; ++i) {
            const float camera = -(m[i] * m[3] + m[4 + i] * m[7] + m[8 + i] * m[11]);
            from[i] = int(std::clamp((camera - reach - lo[i]) / voxel, 0.f, float(n[i])));
            to[i] = int(std::clamp((camera + reach - lo[i]) / voxel + 1, 0.f, float(n[i])));
        }
        for (int ix = from[0]; ix < to[0]; ++ix)
            for (int iy = from[1]; iy < to[1]; ++iy) {
                const float x = at(0, ix), y = at(1, iy);
                const float cx = m[0] * x + m[1] * y + m[3], cy = m[4] * x + m[5] * y + m[7],
                            cz = m[8] * x + m[9] * y + m[11];
                for (int iz = from[2]; iz < to[2]; ++iz) {
                    const float z = at(2, iz), ahead = cz + m[10] * z;
                    if (ahead <= 0) continue;
                    const float u = std::floor(k[0] * (cx + m[2] * z) / ahead + k[2] + .5f),
                                v = std::floor(k[1] * (cy + m[6] * z) / ahead + k[3] + .5f);
                    if (!(u >= 0 && v >= 0 && u < float(width) && v < float(height))) continue;
                    const size_t pixel = size_t(v) * size_t(width) + size_t(u);
                    const float weight = confidence ? float(confidence[pixel]) / 255 : 1;
                    if (mm[pixel] == 0 || weight <= 0) continue;
                    const float distance = float(mm[pixel]) / 1000 - ahead;
                    if (distance < -truncation) continue;  // behind a surface is unknown
                    const size_t i = index(ix, iy, iz);
                    sums[i] += std::min(1.f, distance / truncation) * weight;
                    weights[i] += weight;
                }
            }
    }

    // Where the sign changes between two supported neighbours; never across an unknown one.
    template <class Emit>
    void surface(float least, Emit emit) const {
        const std::array<size_t, 3> step{size_t(n[1]) * size_t(n[2]), size_t(n[2]), 1};
        for (int ix = 0; ix < n[0]; ++ix)
            for (int iy = 0; iy < n[1]; ++iy)
                for (int iz = 0; iz < n[2]; ++iz) {
                    const size_t i = index(ix, iy, iz);
                    if (weights[i] < least) continue;
                    const float value = sums[i] / weights[i];
                    std::array<float, 3> p{at(0, ix), at(1, iy), at(2, iz)};
                    if (value == 0) {
                        emit(p, weights[i]);
                        continue;
                    }
                    const std::array<int, 3> cell{ix, iy, iz};
                    for (size_t axis = 0; axis < 3; ++axis) {
                        if (cell[axis] + 1 == n[axis]) continue;
                        const size_t j = i + step[axis];
                        if (weights[j] < least) continue;
                        const float other = sums[j] / weights[j];
                        if (value * other >= 0) continue;
                        auto q = p;
                        q[axis] += value / (value - other) * voxel;
                        emit(q, std::min(weights[i], weights[j]));
                    }
                }
    }

    // The median weight of the surface. With a fixed limit, a few wrong pictures draw walls once
    // there are many pictures. The price: up to half of a surface is left out, even a correct one.
    // See issue #410.
    float enough() const {
        std::vector<size_t> bins(kBins, 0);
        size_t count = 0;
        surface(.3f, [&](const std::array<float, 3>&, float weight) {
            ++bins[size_t(std::min(weight / kBin, float(kBins - 1)))];
            ++count;
        });
        size_t bin = 0;
        for (size_t below = 0; bin < kBins && below + bins[bin] <= count / 2; ++bin)
            below += bins[bin];
        return count == 0 ? kLeast : std::max(kLeast, float(bin) * kBin);
    }

    // The surface seen from above, and the columns that depth looked through.
    std::vector<float> evidence(float least, float floor) const {
        constexpr size_t kValues = kBands + 1;
        auto cell = [](float v) { return int(std::floor(v / kCell)); };
        // One more on each side, for rounding.
        const int x0 = cell(lo[0]) - 1, z0 = cell(lo[2]) - 1;
        const int columns = cell(at(0, n[0])) + 2 - x0, rows = cell(at(2, n[2])) + 2 - z0;
        std::vector<float> seen(size_t(columns) * size_t(rows) * kValues, 0);
        auto values = [&](float x, float z) {
            return &seen[(size_t(cell(x) - x0) * size_t(rows) + size_t(cell(z) - z0)) * kValues];
        };
        surface(least, [&](const std::array<float, 3>& p, float weight) {
            const float band = std::floor((p[1] - floor) / kBand);
            if (band < 0 || band >= float(kBands)) return;
            float& hit = values(p[0], p[2])[size_t(band)];
            hit = std::max(hit, weight);
        });
        for (int ix = 0; ix < n[0]; ++ix)
            for (int iz = 0; iz < n[2]; ++iz) {
                float& pass = values(at(0, ix), at(2, iz))[kBands];
                for (int iy = 0; iy < n[1]; ++iy) {
                    const float above = at(1, iy) - floor;
                    const size_t i = index(ix, iy, iz);
                    if (above > kPassLow && above < kPassHigh && weights[i] >= least &&
                        sums[i] >= .999f * weights[i])
                        pass = std::max(pass, weights[i]);
                }
            }
        std::vector<float> out;
        for (size_t i = 0; i < seen.size(); i += kValues) {
            const float* v = &seen[i];
            if (std::all_of(v, v + kValues, [](float w) { return w == 0; })) continue;
            const int column = int(i / kValues), x = x0 + column / rows, z = z0 + column % rows;
            out.insert(out.end(), {float(x), float(z)});
            out.insert(out.end(), v, v + kValues);
        }
        return out;
    }
};
}  // namespace

// Null if the cells are more than `budget`, too far away, or there is no memory for them.
Tsdf* tsdfCreate(const float* lo, const float* hi, float voxel, float truncation, double budget) {
    std::array<int, 3> n;
    double cells = 1;
    for (size_t i = 0; i < 3; ++i) {
        const double size = std::ceil(double(hi[i] - lo[i]) / double(voxel) - 1e-4);
        if (!(std::abs(lo[i]) <= kFarthest && std::abs(hi[i]) <= kFarthest)) return nullptr;
        if (!(size >= 1 && size <= budget)) return nullptr;
        n[i] = int(size);
        cells *= size;
    }
    if (cells > budget) return nullptr;
    Cells sums(static_cast<float*>(std::calloc(size_t(cells), sizeof(float)))),
        weights(static_cast<float*>(std::calloc(size_t(cells), sizeof(float))));
    if (!sums || !weights) return nullptr;
    return new Tsdf{{lo[0], lo[1], lo[2]}, n, voxel, truncation, std::move(sums),
                    std::move(weights)};
}

// Throws length_error for more than `most` points: part of a surface would look complete.
std::vector<float> tsdfSurface(const Tsdf& grid, float least, size_t most) {
    std::vector<float> points;
    grid.surface(least, [&](const std::array<float, 3>& p, float) {
        if (points.size() == 3 * most) throw std::length_error("The surface has too many points");
        points.insert(points.end(), p.begin(), p.end());
    });
    return points;
}

#ifdef __ANDROID__
#include <jni.h>
namespace {
// JNI has no pointers, so Kotlin holds the address as a number.
// NOLINTNEXTLINE(performance-no-int-to-ptr)
Tsdf& grid(jlong handle) { return *reinterpret_cast<Tsdf*>(handle); }
jfloatArray floats(JNIEnv* env, const std::vector<float>& values) {
    jfloatArray result = env->NewFloatArray(jsize(values.size()));
    if (result) env->SetFloatArrayRegion(result, 0, jsize(values.size()), values.data());
    return result;
}
// A C++ exception that reached Java would end the app.
template <class Work>
auto guarded(JNIEnv* env, Work work) -> decltype(work()) {
    try {
        return work();
    } catch (const std::bad_alloc&) {
        env->ThrowNew(env->FindClass("java/lang/OutOfMemoryError"), "Not enough memory");
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
    }
    return decltype(work())();
}
}  // namespace

// Kotlin has checked every size and number. A wrong length would still end in a Java exception.
extern "C" {
JNIEXPORT jlong JNICALL Java_dev_datapagan_heatmap_reconstruction_Tsdf_create(
    JNIEnv* env, jobject, jfloatArray bounds, jfloat voxel, jfloat truncation, jint budget) {
    return guarded(env, [&]() -> jlong {
        std::array<float, 6> b;
        env->GetFloatArrayRegion(bounds, 0, 6, b.data());
        if (env->ExceptionCheck()) return 0;
        return reinterpret_cast<jlong>(
            tsdfCreate(b.data(), b.data() + 3, voxel, truncation, double(budget)));
    });
}

JNIEXPORT void JNICALL Java_dev_datapagan_heatmap_reconstruction_Tsdf_integrate(
    JNIEnv* env, jobject, jlong handle, jshortArray mm, jbyteArray confidence, jint width,
    jfloatArray intrinsics, jfloatArray pose, jfloat reach) {
    guarded(env, [&] {
        const jsize count = env->GetArrayLength(mm);
        std::vector<uint16_t> depth(size_t(count), 0);
        std::vector<uint8_t> sure(confidence ? size_t(count) : 0);
        std::array<float, 4> k;
        std::array<float, 12> m;
        env->GetShortArrayRegion(mm, 0, count, reinterpret_cast<jshort*>(depth.data()));
        if (confidence)
            env->GetByteArrayRegion(confidence, 0, count, reinterpret_cast<jbyte*>(sure.data()));
        if (env->ExceptionCheck()) return;
        env->GetFloatArrayRegion(intrinsics, 0, 4, k.data());
        if (env->ExceptionCheck()) return;
        env->GetFloatArrayRegion(pose, 0, 12, m.data());
        if (env->ExceptionCheck()) return;
        grid(handle).integrate(depth.data(), confidence ? sure.data() : nullptr, width,
                               count / width, k.data(), m.data(), reach);
    });
}

JNIEXPORT jfloat JNICALL Java_dev_datapagan_heatmap_reconstruction_Tsdf_enough(JNIEnv* env, jobject,
                                                                               jlong handle) {
    return guarded(env, [&] { return grid(handle).enough(); });
}

JNIEXPORT jfloatArray JNICALL Java_dev_datapagan_heatmap_reconstruction_Tsdf_surface(
    JNIEnv* env, jobject, jlong handle, jfloat least, jint most) {
    return guarded(env,
                   [&] { return floats(env, tsdfSurface(grid(handle), least, size_t(most))); });
}

JNIEXPORT jfloatArray JNICALL Java_dev_datapagan_heatmap_reconstruction_Tsdf_evidence(
    JNIEnv* env, jobject, jlong handle, jfloat least, jfloat floor) {
    return guarded(env, [&] { return floats(env, grid(handle).evidence(least, floor)); });
}

JNIEXPORT void JNICALL Java_dev_datapagan_heatmap_reconstruction_Tsdf_release(JNIEnv*, jobject,
                                                                              jlong handle) {
    delete &grid(handle);
}
}
#else
// For the host comparison with the Python reference.
extern "C" {
Tsdf* tsdf_create(const float* lo, const float* hi, float voxel, float truncation, double budget) {
    return tsdfCreate(lo, hi, voxel, truncation, budget);
}
void tsdf_integrate(Tsdf* grid, const uint16_t* mm, const uint8_t* confidence, int width,
                    int height, const float* k, const float* m, float reach) {
    grid->integrate(mm, confidence, width, height, k, m, reach);
}
float tsdf_enough(const Tsdf* grid) { return grid->enough(); }
// Returns how many numbers it wrote, or -1 if there is no room for all of them.
int tsdf_surface(const Tsdf* grid, float least, float* out, int room) {
    try {
        const auto points = tsdfSurface(*grid, least, size_t(room) / 3);
        std::copy(points.begin(), points.end(), out);
        return int(points.size());
    } catch (const std::length_error&) {
        return -1;
    }
}
// Returns how many numbers there are and writes at most `room` of them.
int tsdf_walls(const Tsdf* grid, float least, float floor, const float* route, int size, float* out,
               int room) {
    const auto walls =
        extractEvidence(grid->evidence(least, floor), std::vector<float>(route, route + size));
    std::copy_n(walls.begin(), std::min(size_t(room), walls.size()), out);
    return int(walls.size());
}
void tsdf_release(Tsdf* grid) { delete grid; }
}
#endif
