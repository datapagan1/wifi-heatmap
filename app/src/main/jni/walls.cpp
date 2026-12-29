#include <algorithm>
#include <cmath>
#include <map>
#include <random>
#include <utility>
#include <vector>

// Points are x,y,height in meters, relative to the detected floor.
// A shelf or tabletop by itself should not look like a vertical wall.
struct Column {
    float low = 10, high = 0;
    int count = 0;
};
struct Point { float x,y; };

std::vector<float> extractWalls(const std::vector<float>& xyz) {
    constexpr float cell = 0.10f;
    std::map<std::pair<int,int>, Column> bins;
    for (size_t i = 0; i + 2 < xyz.size(); i += 3) {
        const float h = xyz[i+2];
        if (h < 0.15f || h > 2.45f) continue;
        auto& bin = bins[{int(std::floor(xyz[i]/cell)), int(std::floor(xyz[i+1]/cell))}];
        bin.low = std::min(h,bin.low);
        bin.high = std::max(h,bin.high);
        ++bin.count;
    }
    std::vector<Point> points;
    for (const auto& [key,bin] : bins) {
        if (bin.count >= 4 && bin.high-bin.low > 1.15f)
            points.push_back({(key.first+.5f)*cell,(key.second+.5f)*cell});
    }

    // RANSAC on projected vertical columns. Limit iterations for noisy scenes.
    std::mt19937 rng(37);
    std::vector<float> result;
    for (int line = 0; line < 48 && points.size() >= 9; ++line) {
        Point anchor{}, axis{};
        int best = 0;
        for (int trial = 0; trial < 160; ++trial) {
            const auto a = points[rng()%points.size()], b = points[rng()%points.size()];
            const float dx = b.x-a.x, dy = b.y-a.y, len = std::hypot(dx,dy);
            if (len < .65f) continue;
            const Point u{dx/len,dy/len};
            int votes = 0;
            for (const auto p : points)
                votes += std::abs((p.x-a.x)*u.y-(p.y-a.y)*u.x) < .09f;
            if (votes > best) { best = votes; anchor = a; axis = u; }
        }
        if (best < 9) break;
        std::vector<float> offsets;
        points.erase(std::remove_if(points.begin(),points.end(),[&](Point p) {
            const float dx = p.x-anchor.x, dy = p.y-anchor.y;
            if (std::abs(dx*axis.y-dy*axis.x) >= .09f) return false;
            offsets.push_back(dx*axis.x+dy*axis.y);
            return true;
        }),points.end());
        std::sort(offsets.begin(),offsets.end());
        size_t start = 0;
        for (size_t i = 1; i <= offsets.size(); ++i) {
            if (i < offsets.size() && offsets[i]-offsets[i-1] < .45f) continue;
            if (i-start >= 7 && offsets[i-1]-offsets[start] > .7f) {
                for (float t : {offsets[start],offsets[i-1]}) {
                    result.push_back(anchor.x+t*axis.x);
                    result.push_back(anchor.y+t*axis.y);
                }
            }
            start = i;
        }
    }
    return result;
}

#ifdef __ANDROID__
#include <jni.h>
extern "C" JNIEXPORT jfloatArray JNICALL
Java_dev_datapagan_heatmap_DepthWalls_fit(JNIEnv* env, jobject, jfloatArray data) {
    std::vector<float> xyz(env->GetArrayLength(data));
    env->GetFloatArrayRegion(data,0,xyz.size(),xyz.data());
    const auto walls = extractWalls(xyz);
    auto result = env->NewFloatArray(walls.size());
    if (result && !walls.empty()) env->SetFloatArrayRegion(result,0,walls.size(),walls.data());
    return result;
}
#endif
