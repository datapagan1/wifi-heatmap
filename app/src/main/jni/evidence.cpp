#include <algorithm>
#include <cmath>
#include <map>
#include <new>
#include <utility>
#include <vector>

// Walls from depth evidence seen from above. The input contract is in issue #198.
// A missing wall is better than a false one: walls need dense, tall support that rays do not pass.
namespace {
constexpr float kCell = .05f, kBin = .1f, kPi = 3.14159265f;
constexpr int kStride = 11, kBands = 8;
constexpr float kPassWeight =
    3;  // tuned on simulated homes 1-6; raise it if furniture becomes walls
constexpr float kAcross = .075f;  // half the thickness of a wall's support
constexpr float kLong = 1.4f;     // a shorter piece must meet a longer wall

struct Vec {
    float x, z;
};
struct Cell {
    float x, z, hit, pass;
    unsigned bands;
};
struct Piece {
    Vec a, b;
    float score;
};

Vec operator-(Vec a, Vec b) { return {a.x - b.x, a.z - b.z}; }
float dot(Vec a, Vec b) { return a.x * b.x + a.z * b.z; }
float cross(Vec a, Vec b) { return a.x * b.z - a.z * b.x; }
float length(Vec a) { return std::hypot(a.x, a.z); }
float length(const Piece& p) { return length(p.b - p.a); }
Vec unit(const Piece& p) {
    const float n = length(p);
    return {(p.b.x - p.a.x) / n, (p.b.z - p.a.z) / n};
}

float distance(Vec q, const Piece& p) {
    const Vec d = p.b - p.a;
    const float t = std::clamp(dot(q - p.a, d) / dot(d, d), 0.f, 1.f);
    return length(Vec{q.x - p.a.x - t * d.x, q.z - p.a.z - t * d.z});
}

float solid(float hit, float pass) { return hit > 0 ? hit / (hit + kPassWeight * pass) : 0; }

using Path = std::vector<std::pair<Vec, Vec>>;

// Dense runs along one direction, for lines 2.5 cm apart.
void runs(const std::vector<Cell>& cells, const Path& path, float angle, float dense,
          float shortest, std::vector<Piece>& out) {
    const Vec u{std::cos(angle), std::sin(angle)}, v{-u.z, u.x};
    struct Item {
        float v, u;
        const Cell* cell;
    };
    std::vector<Item> items;
    items.reserve(cells.size());
    for (const auto& c : cells) items.push_back({dot({c.x, c.z}, v), dot({c.x, c.z}, u), &c});
    std::sort(items.begin(), items.end(), [](const Item& a, const Item& b) { return a.v < b.v; });
    if (items.empty()) return;
    struct Bin {
        float hit = 0, pass = 0;
        unsigned bands = 0;
    };
    size_t first = 0, last = 0;
    for (float off = items.front().v; off <= items.back().v; off += kCell / 2) {
        while (first < items.size() && items[first].v < off - kAcross) ++first;
        while (last < items.size() && items[last].v < off + kAcross) ++last;
        if (last < first + 6) continue;
        float lo = items[first].u, hi = lo;
        for (size_t i = first; i < last; ++i) {
            lo = std::min(lo, items[i].u);
            hi = std::max(hi, items[i].u);
        }
        std::vector<Bin> bins(size_t((hi - lo) / kBin) + 1);
        for (size_t i = first; i < last; ++i) {
            auto& bin = bins[size_t((items[i].u - lo) / kBin)];
            bin.hit += items[i].cell->hit;
            bin.pass += items[i].cell->pass;
            bin.bands |= items[i].cell->bands;
        }
        std::vector<char> full(bins.size());
        for (size_t i = 0; i < bins.size(); ++i)
            full[i] = __builtin_popcount(bins[i].bands) >= 3 && (bins[i].bands >> 5) &&
                      solid(bins[i].hit, bins[i].pass) > .45f;
        // Nobody walks through a wall. The part of each step inside the wall's support, plus two
        // bins on both sides, is more than a run may bridge, so no wall can cross the path.
        for (const auto& [p, q] : path) {
            const float s = dot(p, v) - off, d = dot(q, v) - off - s;
            float from = 0, to = 1;
            if (std::abs(d) > 1e-6f) {
                const float a = (-kAcross - s) / d, b = (kAcross - s) / d;
                from = std::max(from, std::min(a, b));
                to = std::min(to, std::max(a, b));
            } else if (std::abs(s) > kAcross)
                continue;
            if (from > to) continue;
            const float g = dot(p, u) - lo, e = dot(q - p, u);
            const int i = int(std::floor((g + from * e) / kBin)),
                      j = int(std::floor((g + to * e) / kBin));
            for (int k = std::max(0, std::min(i, j) - 2);
                 k <= std::max(i, j) + 2 && size_t(k) < full.size(); ++k)
                full[size_t(k)] = 0;
        }
        for (size_t i = 0; i < full.size(); ++i) {
            if (!full[i]) continue;
            size_t end = i, count = 0;
            float score = 0;
            for (size_t j = i; j < full.size() && j - end <= 3; ++j)
                if (full[j]) {
                    end = j;
                    ++count;
                    score += std::min(bins[j].hit, 4.f) * solid(bins[j].hit, bins[j].pass);
                }
            const float n = float(end - i + 1) * kBin, s = lo + float(i) * kBin;
            if (n >= shortest && float(count) >= dense * float(end - i + 1))
                out.push_back({{u.x * s + v.x * off, u.z * s + v.z * off},
                               {u.x * (s + n) + v.x * off, u.z * (s + n) + v.z * off},
                               score});
            i = end;
        }
    }
}
}  // namespace

std::vector<float> extractEvidence(const std::vector<float>& data,
                                   const std::vector<float>& route) {
    std::vector<Cell> cells;
    std::map<std::pair<int, int>, float> passes;
    for (size_t i = 0; i + kStride <= data.size(); i += kStride) {
        Cell c{(data[i] + .5f) * kCell, (data[i + 1] + .5f) * kCell, 0, data[i + 10], 0};
        bool good = std::abs(c.x) < 1000 && std::abs(c.z) < 1000 && c.pass >= 0 && c.pass < 1e9f;
        for (int k = 0; k < kBands; ++k) {
            const float w = data[i + 2 + size_t(k)];
            good = good && w >= 0 && w < 1e9f;  // false for NaN too
            if (good && w > 0 && k > 0) {
                c.hit += w;
                c.bands |= 1u << k;
            }  // band 0 is mostly floor
        }
        if (!good) continue;
        passes[{int(data[i]), int(data[i + 1])}] += c.pass;  // a cell may come once per source
        cells.push_back(c);  // a cell that rays only passed through counts against a wall
    }
    Path path;
    for (size_t i = 0; i + 3 <= route.size(); i += 3) {
        const Vec q{route[i + 1], route[i + 2]};
        if (!(std::abs(q.x) < 1000 && std::abs(q.z) < 1000)) continue;
        const Vec p = i > 0 && route[i] == route[i - 3] ? Vec{route[i - 2], route[i - 1]} : q;
        path.push_back({length(q - p) < 5 ? p : q, q});
    }

    // The home's main direction, and the one square to it, gather hits into the fewest lines.
    float best = 0, main = 0;
    for (float angle = 0; angle < kPi / 2; angle += kPi / 360) {
        float score = 0;
        for (const Vec v :
             {Vec{-std::sin(angle), std::cos(angle)}, Vec{std::cos(angle), std::sin(angle)}}) {
            std::map<int, float> lines;
            for (const auto& c : cells)
                if (c.hit > 0)
                    lines[int(std::floor(dot({c.x, c.z}, v) / kCell))] +=
                        std::min(c.hit, 2.f) * solid(c.hit, c.pass);
            for (const auto& [_, w] : lines) score += w * w;
        }
        if (score > best) {
            best = score;
            main = angle;
        }
    }

    std::vector<Piece> found, kept;
    // Rays through the strip between two parallel pieces make them two walls, not one seen twice.
    auto open = [&](const Piece& s, const Piece& k, float off) {
        int through = 0, all = 0;
        for (float t = .1f; t < .95f; t += .1f, ++all) {
            const Vec p{s.a.x + (s.b.x - s.a.x) * t, s.a.z + (s.b.z - s.a.z) * t}, u = unit(k);
            const Vec w{-u.z * off / 2, u.x * off / 2};
            const auto at = passes.find(
                {int(std::floor((p.x + w.x) / kCell)), int(std::floor((p.z + w.z) / kCell))});
            through += at != passes.end() && at->second > 1;
        }
        return through * 2 > all;
    };
    auto keep = [&] {
        std::sort(found.begin(), found.end(),
                  [](const Piece& a, const Piece& b) { return a.score > b.score; });
        for (const auto& s : found) {
            const bool twice = std::any_of(kept.begin(), kept.end(), [&](const Piece& k) {
                const Vec u = unit(k), mid{(s.a.x + s.b.x) / 2, (s.a.z + s.b.z) / 2};
                if (std::abs(dot(u, unit(s))) < .95f) return false;
                const float off = cross(mid - k.a, u), p = dot(s.a - k.a, u), q = dot(s.b - k.a, u);
                const float shared =
                    std::min(std::max(p, q), length(k)) - std::max(std::min(p, q), 0.f);
                if (shared < .3f * length(s)) return false;
                return std::abs(off) < .25f || (std::abs(off) < .45f && !open(s, k, off));
            });
            if (!twice) kept.push_back(s);
        }
        // A short loose piece is more likely furniture, or a step along an angled wall.
        std::vector<Piece> held;
        for (const auto& s : kept)
            if (length(s) >= kLong || std::any_of(kept.begin(), kept.end(), [&](const Piece& k) {
                    return length(k) >= kLong && std::abs(dot(unit(k), unit(s))) < .3f &&
                           std::min(distance(s.a, k), distance(s.b, k)) < .25f;
                }))
                held.push_back(s);
        kept = held;
        found.clear();
    };
    for (int turn = -2; turn <= 2; ++turn)
        for (float square : {0.f, kPi / 2})
            runs(cells, path, main + square + float(turn) * kPi / 180, .6f, .6f, found);
    keep();
    // An angled wall needs stronger evidence, and only from what the straight walls leave over.
    std::vector<Cell> rest;
    for (const auto& c : cells)
        if (std::none_of(kept.begin(), kept.end(),
                         [&](const Piece& k) { return distance({c.x, c.z}, k) < .2f; }))
            rest.push_back(c);
    for (int degrees = 8; degrees < 172; degrees += 2)
        if (std::abs(degrees - 90) >= 8)
            runs(rest, path, main + float(degrees) * kPi / 180, .85f, 1.5f, found);
    keep();

    std::vector<float> result;
    for (const auto& s : kept) result.insert(result.end(), {s.a.x, s.a.z, s.b.x, s.b.z});
    return result;
}

#ifdef __ANDROID__
#include <jni.h>
extern "C" JNIEXPORT jfloatArray JNICALL Java_dev_datapagan_heatmap_DepthWalls_fitEvidence(
    JNIEnv* env, jobject, jfloatArray cells, jfloatArray path) {
    try {
        std::vector<float> data(size_t(env->GetArrayLength(cells))),
            route(size_t(env -> GetArrayLength(path)));
        env->GetFloatArrayRegion(cells, 0, jsize(data.size()), data.data());
        env->GetFloatArrayRegion(path, 0, jsize(route.size()), route.data());
        const auto walls = extractEvidence(data, route);
        jfloatArray result = env->NewFloatArray(jsize(walls.size()));
        if (result) env->SetFloatArrayRegion(result, 0, jsize(walls.size()), walls.data());
        return result;
    } catch (const std::bad_alloc&) {
        env->ThrowNew(env->FindClass("java/lang/OutOfMemoryError"), "Not enough memory");
        return nullptr;
    }
}
#endif
