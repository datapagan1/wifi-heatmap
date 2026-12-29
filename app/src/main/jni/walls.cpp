#include <algorithm>
#include <cmath>
#include <map>
#include <random>
#include <utility>
#include <vector>

// Points are x,y,height in meters, relative to the detected floor.
// A shelf or tabletop by itself should not look like a vertical wall.
struct Column {
    float x = 0, y = 0;
    int count = 0;
    unsigned bands = 0; // occupied 25 cm height bands
};
struct Point { float x,y; };

std::vector<float> extractWalls(const std::vector<float>& xyz) {
    constexpr float cell = 0.10f;
    std::map<std::pair<int,int>, Column> bins;
    for (size_t i = 0; i + 2 < xyz.size(); i += 3) {
        const float h = xyz[i+2];
        // Written so that broken values, such as NaN, are skipped too.
        if (!(h >= 0.15f && h <= 2.0f && std::abs(xyz[i]) < 1000 && std::abs(xyz[i+1]) < 1000)) continue;
        auto& bin = bins[{int(std::floor(xyz[i]/cell)), int(std::floor(xyz[i+1]/cell))}];
        bin.x += xyz[i];
        bin.y += xyz[i+1];
        ++bin.count;
        bin.bands |= 1u << int(h/.25f);
    }
    std::vector<Point> points;
    for (const auto& [_,bin] : bins) {
        // A wall fills at least 3 bands whose lowest and highest are 4 or more apart. Points above
        // 2 m are ignored above, so a lintel over an open doorway never counts.
        if (__builtin_popcount(bin.bands) >= 3 && (bin.bands & -bin.bands) * 16 <= bin.bands)
            points.push_back({bin.x/bin.count,bin.y/bin.count});
    }
    const auto all = points;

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
        auto across = [&](Point p) { return std::abs((p.x-anchor.x)*axis.y-(p.y-anchor.y)*axis.x); };
        // Least-squares refit: two random columns give only a rough axis. The second pass
        // centres a fit that started diagonally across the two faces of a thin wall.
        for (int pass = 0; pass < 2; ++pass) {
            float n = 0, x = 0, y = 0, xx = 0, xy = 0, yy = 0;
            for (const auto p : points) {
                if (across(p) >= .09f) continue;
                const float dx = p.x-anchor.x, dy = p.y-anchor.y;
                ++n; x += dx; y += dy; xx += dx*dx; xy += dx*dy; yy += dy*dy;
            }
            if (n < 2) break;
            const float angle = std::atan2(2*(xy-x*y/n),(xx-x*x/n)-(yy-y*y/n))/2;
            anchor = {anchor.x+x/n,anchor.y+y/n};
            axis = {std::cos(angle),std::sin(angle)};
        }
        // Ends come from all columns, so a wall still reaches a corner an earlier one took.
        // Each run also needs unclaimed columns, so a taken wall is not reported again.
        auto along = [&](Point p) { return (p.x-anchor.x)*axis.x+(p.y-anchor.y)*axis.y; };
        std::vector<float> offsets, fresh;
        for (const auto p : all)
            if (across(p) < .09f) offsets.push_back(along(p));
        for (const auto p : points)
            if (across(p) < .09f) fresh.push_back(along(p));
        // Removal is wider than the fit, to take the other face of a thin wall with it.
        points.erase(std::remove_if(points.begin(),points.end(),
            [&](Point p) { return across(p) < .14f; }),points.end());
        std::sort(offsets.begin(),offsets.end());
        size_t start = 0;
        for (size_t i = 1; i <= offsets.size(); ++i) {
            if (i < offsets.size() && offsets[i]-offsets[i-1] < .45f) continue;
            if (std::count_if(fresh.begin(),fresh.end(),[&](float t) {
                    return t >= offsets[start] && t <= offsets[i-1]; }) >= 6 && offsets[i-1]-offsets[start] > .7f) {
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
