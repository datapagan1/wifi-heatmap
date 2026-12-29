#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>
#include <set>
#include <tuple>
#include <vector>
std::vector<float> extractWalls(const std::vector<float>& xyz);

void straightWallWithDoorway() {
    std::vector<float> flat, vertical;
    for (int i=0; i<50; ++i) {
        if (i>19 && i<30) continue; // one meter doorway
        const float x = i*.1f+.04f;
        flat.insert(flat.end(),{x,.05f,1.f});
        for (int h=1; h<12; ++h)
            vertical.insert(vertical.end(),{x,.05f,h*.2f});
    }
    assert(extractWalls(flat).empty());
    // Broken depth points are ignored.
    for (float bad : {NAN, INFINITY, 1e30f})
        for (int i = 0; i < 3; ++i)
            for (int k = 0; k < 3; ++k) vertical.push_back(k == i ? bad : 1.f);
    const auto walls = extractWalls(vertical);
    assert(walls.size()==8);
    for (int i : {0,4}) assert(std::abs(std::abs(walls[i]-walls[i+2])-1.9f)<.01f);
}

// Simulated scans. These are not a model of any particular phone.
struct P { float x, y; };
struct Seg { P a, b; };

struct Scan {
    std::mt19937 rng;
    std::vector<float> xyz;
    std::set<std::tuple<int, int, int>> voxels;
    float angle = 20 * 3.14159265f / 180;
    float density = 350; // samples per square metre of wall
    explicit Scan(unsigned seed) : rng(seed) {}
    float uniform(float lo, float hi) { return std::uniform_real_distribution<float>(lo, hi)(rng); }
    float noise() { return std::normal_distribution<float>(0, .025f)(rng); }
    P turn(P p) const {
        return {p.x * std::cos(angle) - p.y * std::sin(angle),
                p.x * std::sin(angle) + p.y * std::cos(angle)};
    }
    // Keeps the first point of each 1/16 m voxel, as Voxels does.
    void add(P p, float h) {
        const P q = turn(p);
        if (voxels.insert({int(std::floor(q.x * 16)), int(std::floor(q.y * 16)),
                           int(std::floor(h * 16))}).second)
            xyz.insert(xyz.end(), {q.x, q.y, h});
    }
    // A vertical surface with noise and a few unscanned patches.
    void face(P a, P b, float low = 0, float high = 2.4f) {
        const float dx = b.x - a.x, dy = b.y - a.y, len = std::hypot(dx, dy);
        struct Hole { float t, h; };
        std::vector<Hole> holes;
        for (int i = 0; i < int(len); ++i) holes.push_back({uniform(0, len), uniform(low, high)});
        for (int i = 0, n = int(len * (high - low) * density); i < n; ++i) {
            const float t = uniform(0, len), h = uniform(low, high), e = noise();
            if (std::any_of(holes.begin(), holes.end(), [&](Hole o) {
                    return std::abs(t - o.t) < .2f && std::abs(h - o.h) < .35f;
                }))
                continue;
            add({a.x + (t * dx - e * dy) / len, a.y + (t * dy + e * dx) / len}, h);
        }
    }
    void top(P lo, P hi, float h) {
        for (int i = 0, n = int((hi.x - lo.x) * (hi.y - lo.y) * 300); i < n; ++i)
            add({uniform(lo.x, hi.x), uniform(lo.y, hi.y)}, h + noise());
    }
    void box(P lo, P hi, float low, float high) {
        face(lo, {hi.x, lo.y}, low, high);
        face({hi.x, lo.y}, hi, low, high);
        face(hi, {lo.x, hi.y}, low, high);
        face({lo.x, hi.y}, lo, low, high);
        top(lo, hi, high);
    }
    void outliers(P lo, P hi) {
        for (int i = 0, n = int(xyz.size() / 3 / 50); i < n; ++i)
            add({uniform(lo.x, hi.x), uniform(lo.y, hi.y)}, uniform(0, 2.4f));
    }
};

// Two rooms, 4x3 and 3x3, with a 10 cm shared wall centred on x=4.
Scan rooms(unsigned seed, bool door, bool furniture, float degrees = 20, float density = 350) {
    Scan s(seed);
    s.density = density;
    s.angle = degrees * 3.14159265f / 180;
    s.face({0, 0}, {3.95f, 0});
    s.face({4.05f, 0}, {7, 0});
    s.face({7, 0}, {7, 3});
    s.face({7, 3}, {4.05f, 3});
    s.face({3.95f, 3}, {0, 3});
    s.face({0, 3}, {0, 0});
    for (float x : {3.95f, 4.05f}) {
        if (door) {
            s.face({x, 0}, {x, 1});
            s.face({x, 1.9f}, {x, 3});
            s.face({x, 1}, {x, 1.9f}, 2.0f, 2.4f); // lintel
        } else {
            s.face({x, 0}, {x, 3});
        }
    }
    if (furniture) {
        s.top({.8f, 1}, {2, 1.8f}, .75f); // table
        for (float x : {.85f, 1.95f})
            for (float y : {1.05f, 1.75f}) s.face({x, y}, {x + .05f, y}, 0, .75f);
        s.box({.3f, 2.05f}, {2.3f, 2.95f}, 0, .8f); // sofa
        s.box({5, .05f}, {6.2f, .65f}, 0, 1.9f);    // wardrobe
    }
    s.outliers({0, 0}, {7, 3});
    return s;
}

Scan corridor(unsigned seed, float degrees = 20) {
    Scan s(seed);
    s.angle = degrees * 3.14159265f / 180;
    s.face({0, 0}, {4, 0});
    s.face({0, 1}, {4, 1});
    s.outliers({0, 0}, {4, 1});
    return s;
}

struct Result {
    int found = 0, missed = 0, extra = 0;
    float end = 0, offset = 0, degrees = 0, corner = 0;
    float doorAt = -1, doorWidth = -1;
    P stray{}; // middle of an extra segment
};

// Compares in the unrotated house frame.
Result measure(const Scan& s, const std::vector<Seg>& truth) {
    const auto raw = extractWalls(s.xyz);
    std::vector<Seg> found;
    auto back = [&](float x, float y) {
        return P{x * std::cos(s.angle) + y * std::sin(s.angle),
                 -x * std::sin(s.angle) + y * std::cos(s.angle)};
    };
    for (size_t i = 0; i < raw.size(); i += 4)
        found.push_back({back(raw[i], raw[i + 1]), back(raw[i + 2], raw[i + 3])});
    Result r;
    r.found = found.size();
    std::vector<bool> used(found.size());
    std::vector<Seg> matched(truth.size());
    std::vector<bool> has(truth.size());
    for (size_t i = 0; i < truth.size(); ++i) {
        const Seg t = truth[i];
        const float len = std::hypot(t.b.x - t.a.x, t.b.y - t.a.y);
        const P u{(t.b.x - t.a.x) / len, (t.b.y - t.a.y) / len};
        auto along = [&](P p) { return (p.x - t.a.x) * u.x + (p.y - t.a.y) * u.y; };
        auto across = [&](P p) { return std::abs((p.x - t.a.x) * u.y - (p.y - t.a.y) * u.x); };
        float best = 0;
        size_t pick = 0;
        for (size_t j = 0; j < found.size(); ++j) {
            const Seg f = found[j];
            const float overlap = std::min(len, std::max(along(f.a), along(f.b))) -
                                  std::max(0.f, std::min(along(f.a), along(f.b)));
            if (!used[j] && across(f.a) < .25f && across(f.b) < .25f && overlap > best) {
                best = overlap;
                pick = j;
            }
        }
        if (best < len / 2) { ++r.missed; continue; }
        used[pick] = has[i] = true;
        Seg f = found[pick];
        if (along(f.a) > along(f.b)) std::swap(f.a, f.b);
        matched[i] = f;
        r.end = std::max({r.end, std::hypot(f.a.x - t.a.x, f.a.y - t.a.y),
                          std::hypot(f.b.x - t.b.x, f.b.y - t.b.y)});
        r.offset = std::max({r.offset, across(f.a), across(f.b)});
        r.degrees = std::max(r.degrees, std::atan2(std::abs(across(f.b) - across(f.a)),
                                                   along(f.b) - along(f.a)) * 57.2958f);
    }
    r.extra = std::count(used.begin(), used.end(), false);
    for (size_t j = 0; j < found.size(); ++j)
        if (!used[j])
            r.stray = {(found[j].a.x + found[j].b.x) / 2, (found[j].a.y + found[j].b.y) / 2};
    // Corner gap: how far apart the two walls' nearest ends are at each true corner.
    for (size_t i = 0; i < truth.size(); ++i)
        for (size_t j = i + 1; j < truth.size(); ++j)
            for (P c : {truth[i].a, truth[i].b})
                for (P d : {truth[j].a, truth[j].b}) {
                    if (std::hypot(c.x - d.x, c.y - d.y) > .06f || !has[i] || !has[j]) continue;
                    float gap = 1e9f;
                    for (P e : {matched[i].a, matched[i].b})
                        for (P f : {matched[j].a, matched[j].b})
                            gap = std::min(gap, std::hypot(e.x - f.x, e.y - f.y));
                    r.corner = std::max(r.corner, gap);
                }
    // Doorway: the widest uncovered stretch of the shared wall.
    std::vector<std::pair<float, float>> spans;
    for (Seg f : found)
        if (std::abs(f.a.x - 4) < .25f && std::abs(f.b.x - 4) < .25f)
            spans.push_back(std::minmax(f.a.y, f.b.y));
    std::sort(spans.begin(), spans.end());
    float reach = spans.empty() ? 0 : spans[0].second;
    for (auto [lo, hi] : spans) {
        if (lo - reach > .3f && lo - reach > r.doorWidth) {
            r.doorWidth = lo - reach;
            r.doorAt = (lo + reach) / 2;
        }
        reach = std::max(reach, hi);
    }
    return r;
}

int main() {
    straightWallWithDoorway();
    const std::vector<Seg> outer{{{0, 0}, {7, 0}}, {{0, 3}, {7, 3}}, {{0, 0}, {0, 3}}, {{7, 0}, {7, 3}}};
    auto closed = outer, open = outer;
    closed.push_back({{4, 0}, {4, 3}});
    open.push_back({{4, 0}, {4, 1}});
    open.push_back({{4, 1.9f}, {4, 3}});
    const std::vector<Seg> hall{{{0, 0}, {4, 0}}, {{0, 1}, {4, 1}}};

    // Seeds 1-5 with the house turned 20 and 45 degrees. Bounds sit just above what is achieved.
    for (float degrees : {20.f, 45.f}) {
        for (unsigned seed : {1u, 2u, 3u, 4u, 5u}) {
            const Result all[] = {
                measure(rooms(seed, false, false, degrees), closed),
                measure(rooms(seed, true, false, degrees), open),
                measure(rooms(seed, false, true, degrees), closed),
                measure(corridor(seed, degrees), hall),
            };
            for (int k = 0; k < 4; ++k) {
                const Result r = all[k];
                // The one extra is the front of the 1.9 m wardrobe: to this data it is a wall.
                assert(r.missed == 0 && r.extra == (k == 2));
                assert(k != 2 || std::hypot(r.stray.x - 5.6f, r.stray.y - .65f) < .1f);
                assert(r.end < .09f && r.offset < .07f && r.degrees < 1.5f && r.corner < .07f);
                assert(k != 1 || (std::abs(r.doorAt - 1.45f) < .04f &&
                                  std::abs(r.doorWidth - .9f) < .06f));
            }
        }
    }

    // Sparse full-height scans. The first extractor (column span over 1.15 m) missed 14 of
    // these 200 walls; requiring five filled height bands missed 63.
    int missed = 0;
    for (unsigned seed = 1; seed <= 40; ++seed)
        missed += measure(rooms(seed, false, false, 20, 40), closed).missed;
    std::printf("sparse: missed %d of 200\n", missed);
    assert(missed <= 14);
}
