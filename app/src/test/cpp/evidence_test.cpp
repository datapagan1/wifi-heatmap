// Simulated camera walks through random furnished homes. Not a model of any particular phone.
#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <map>
#include <random>
#include <string>
#include <utility>
#include <vector>
std::vector<float> extractEvidence(const std::vector<float>& cells, const std::vector<float>& path);

namespace {
constexpr float kPi = 3.14159265f;
struct P {
    float x, y;
};
struct Seg {
    P a, b;
    float h = 2.4f;
};
struct Setup {
    int furniture;
    float noise, dropout, drift;
    const char* name;
    float smooth = 0;       // error of a second, blurred image
    bool sideways = false;  // depth only from sideways movement
};

float len(P a, P b) { return std::hypot(b.x - a.x, b.y - a.y); }
float away(P q, const Seg& s) {
    const float dx = s.b.x - s.a.x, dy = s.b.y - s.a.y;
    const float t =
        std::clamp(((q.x - s.a.x) * dx + (q.y - s.a.y) * dy) / (dx * dx + dy * dy), 0.f, 1.f);
    return std::hypot(q.x - s.a.x - t * dx, q.y - s.a.y - t * dy);
}
float side(P a, P b, P p) { return (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x); }
bool cuts(const Seg& s, const Seg& t) {
    return side(s.a, s.b, t.a) * side(s.a, s.b, t.b) < 0 &&
           side(t.a, t.b, s.a) * side(t.a, t.b, s.b) < 0;
}

struct Step {
    P at;
    float yaw, heading;
    int stretch;
};
struct Route {
    std::vector<Step> steps;
    size_t planned = 0;  // steps, including those that furniture blocks
};
// Count the route indices actually fed to scan(), not the full planned route. A repeated index
// is not a new location; an interrupted stretch or a new pass has no measured connecting distance.
struct SampledRoute {
    size_t unique = 0, repeated = 0, stretches = 0;
    double withinStretchMetres = 0;
};
SampledRoute sampledRoute(const Route& route, size_t images) {
    SampledRoute out;
    if (images == 0) return out;
    assert(!route.steps.empty());
    out.unique = std::min(images, route.steps.size());
    out.repeated = images - out.unique;
    for (size_t k = 0; k < images; ++k) {
        const size_t i = k % route.steps.size();
        if (i == 0 || route.steps[i - 1].stretch != route.steps[i].stretch)
            ++out.stretches;
        else
            out.withinStretchMetres += len(route.steps[i - 1].at, route.steps[i].at);
    }
    return out;
}
enum class Walk : std::uint8_t { kMiddle, kCorners, kAround };

struct Home {
    std::mt19937 rng;
    std::vector<std::array<P, 2>> floors;  // of each room, in walking order
    std::vector<Seg> walls, all;
    std::vector<P> way, doors;
    std::map<std::pair<int, int>, std::array<float, 9>> grid[2];  // raw and smoothed depth
    std::vector<float> path;
    explicit Home(unsigned seed) : rng(seed) {}
    float uniform(float a, float b) { return std::uniform_real_distribution<float>(a, b)(rng); }
    float normal(float s) { return s > 0 ? std::normal_distribution<float>(0, s)(rng) : 0; }

    P wallWithDoor(P a, P b) {
        const float n = len(a, b), t = uniform(.35f, n - 1.25f);
        auto at = [&](float d) { return P{a.x + (b.x - a.x) * d / n, a.y + (b.y - a.y) * d / n}; };
        walls.push_back({a, at(t)});
        walls.push_back({at(t + .9f), b});
        doors.push_back(at(t + .45f));
        return doors.back();
    }
    // Two rows of two or three rooms, with a loop through all of them.
    void rooms() {
        const int n = uniform(0, 1) < .5f ? 2 : 3;
        std::vector<float> x{0};
        for (int i = 0; i < n; ++i) x.push_back(x.back() + uniform(2.4f, 4));
        const float m = uniform(2.4f, 3.8f), top = m + uniform(2.4f, 3.8f), w = x.back();
        walls = {{{0, 0}, {w, 0}}, {{w, 0}, {w, top}}, {{w, top}, {0, top}}, {{0, top}, {0, 0}}};
        std::vector<P> low, high, across;
        for (int i = 1; i < n; ++i) {
            low.push_back(wallWithDoor({x[size_t(i)], 0}, {x[size_t(i)], m}));
            high.push_back(wallWithDoor({x[size_t(i)], m}, {x[size_t(i)], top}));
        }
        for (int i = 0; i < n; ++i)
            across.push_back(wallWithDoor({x[size_t(i)], m}, {x[size_t(i) + 1], m}));
        auto mid = [&](int i, bool up) {
            return P{(x[size_t(i)] + x[size_t(i) + 1]) / 2, up ? (m + top) / 2 : m / 2};
        };
        for (int i = 0; i < n; ++i) floors.push_back({{{x[size_t(i)], 0}, {x[size_t(i) + 1], m}}});
        for (int i = n - 1; i >= 0; --i)
            floors.push_back({{{x[size_t(i)], m}, {x[size_t(i) + 1], top}}});
        way = {mid(0, false)};
        for (int i = 1; i < n; ++i) {
            way.push_back(low[size_t(i) - 1]);
            way.push_back(mid(i, false));
        }
        way.push_back(across.back());
        way.push_back(mid(n - 1, true));
        for (int i = n - 1; i > 0; --i) {
            way.push_back(high[size_t(i) - 1]);
            way.push_back(mid(i - 1, true));
        }
        way.push_back(across.front());
        way.push_back(way.front());
    }
    std::vector<P> steps() const {
        std::vector<P> out;
        for (size_t i = 1; i < way.size(); ++i) {
            const int n = std::max(2, int(len(way[i - 1], way[i]) / .08f));
            for (int k = 0; k < n; ++k)
                out.push_back({way[i - 1].x + (way[i].x - way[i - 1].x) * float(k) / float(n),
                               way[i - 1].y + (way[i].y - way[i - 1].y) * float(k) / float(n)});
        }
        return out;
    }
    void furnish(int count) {
        all = walls;
        const auto route = steps();
        for (int k = 0, tries = 0; k < count && tries < 500; ++tries) {
            const P c{uniform(.4f, walls[0].b.x - .4f), uniform(.4f, walls[1].b.y - .4f)};
            const float w = uniform(.3f, 1.6f), d = uniform(.15f, .7f), h = uniform(.5f, 1.95f);
            // Most furniture is square to the walls.
            const float t =
                uniform(0, 1) < .7f ? (uniform(0, 1) < .5f ? 0 : kPi / 2) : uniform(0, kPi);
            if (std::any_of(route.begin(), route.end(),
                            [&](P p) { return len(p, c) < .35f + std::max(w, d) / 2; }))
                continue;
            ++k;
            std::array<P, 4> box{
                {{-w / 2, -d / 2}, {w / 2, -d / 2}, {w / 2, d / 2}, {-w / 2, d / 2}}};
            for (auto& p : box)
                p = {c.x + p.x * std::cos(t) - p.y * std::sin(t),
                     c.y + p.x * std::sin(t) + p.y * std::cos(t)};
            for (size_t i = 0; i < 4; ++i) all.push_back({box[i], box[(i + 1) % 4], h});
        }
    }
    bool blocked(P p) const {
        for (size_t i = walls.size(); i + 4 <= all.size(); i += 4) {
            bool in = true;
            for (size_t j = i; j < i + 4; ++j) {
                if (away(p, all[j]) < .25f) return true;
                in = in && side(all[j].a, all[j].b, p) * side(all[i].a, all[i].b, p) > 0;
            }
            if (in) return true;
        }
        return false;
    }
    // Through the middle of every room, from corner to corner, or around it 1 m from the walls. The
    // camera faces the nearest wall, or looks ahead and sweeps to both sides. For turn(t) homes.
    Route route(Walk walk, bool face, float t) const {
        std::vector<P> line;
        for (size_t k = 0; k < floors.size(); ++k) {
            const auto [lo, hi] = floors[k];
            const float in = std::min({1.f, (hi.x - lo.x) / 2 - .2f, (hi.y - lo.y) / 2 - .2f});
            const std::array<P, 4> c{{{lo.x + in, lo.y + in},
                                      {hi.x - in, lo.y + in},
                                      {hi.x - in, hi.y - in},
                                      {lo.x + in, hi.y - in}}};
            const P middle = way[2 * k];
            line.push_back(middle);
            if (walk == Walk::kAround)
                line.insert(line.end(), {c[0], c[1], c[2], c[3], c[0], middle});
            if (walk == Walk::kCorners) line.insert(line.end(), {c[0], c[2], c[1], c[3], middle});
            line.push_back(way[2 * k + 1]);
        }
        line.push_back(way.back());
        Route out;
        int stretch = 0;
        bool gap = false;
        for (size_t i = 1; i < line.size(); ++i) {
            const P a = line[i - 1], go{line[i].x - a.x, line[i].y - a.y};
            const int n = std::max(1, int(len(a, line[i]) / .08f));
            for (int k = 0; k < n; ++k) {
                const float part = float(k) / float(n), heading = std::atan2(go.y, go.x);
                const P at{a.x + go.x * part, a.y + go.y * part};
                float yaw = heading + 1.3f * std::sin(float(out.planned) * .12f);
                ++out.planned;
                // Nobody walks through furniture. The way around it is left out.
                if (blocked(at)) {
                    gap = true;
                    continue;
                }
                if (face) {
                    const auto near = *std::min_element(
                        walls.begin(), walls.end(),
                        [&](const Seg& v, const Seg& w) { return away(at, v) < away(at, w); });
                    const P d{near.b.x - near.a.x, near.b.y - near.a.y};
                    const float s = side(near.a, near.b, at) > 0 ? 1 : -1;
                    yaw = std::atan2(-d.x * s, d.y * s);
                }
                stretch += gap;
                gap = false;
                out.steps.push_back({{at.x * std::cos(t) - at.y * std::sin(t),
                                      at.x * std::sin(t) + at.y * std::cos(t)},
                                     yaw + t,
                                     heading + t,
                                     stretch});
            }
        }
        return out;
    }
    void turn(float t) {
        auto f = [&](P p) {
            return P{p.x * std::cos(t) - p.y * std::sin(t), p.x * std::sin(t) + p.y * std::cos(t)};
        };
        for (auto* list : {&walls, &all})
            for (auto& s : *list) {
                s.a = f(s.a);
                s.b = f(s.b);
            }
        for (auto* list : {&way, &doors})
            for (auto& p : *list) p = f(p);
    }
    // The camera looks ahead and sweeps to both sides. Each image counts once per cell, see #198.
    void scan(const Setup& o) {
        const auto way = steps();
        std::vector<Step> route;
        for (size_t k = 0; k < way.size(); ++k) {
            const P eye = way[k], next = way[(k + 3) % way.size()];
            const float heading = std::atan2(next.y - eye.y, next.x - eye.x);
            route.push_back({eye, heading + 1.3f * std::sin(float(k) * .12f), heading,
                             k > way.size() / 2 ? 1 : 0});
        }
        scan(o, route, route.size());
    }
    // Takes [images], walking the route again if it is shorter.
    void scan(const Setup& o, const std::vector<Step>& route, size_t images) {
        P slip{0, 0};
        float twist = 0;
        constexpr int across = 32, down = 18;
        for (size_t k = 0; k < images; ++k) {
            const auto [eye, yaw, heading, stretch] = route[k % route.size()];
            slip.x += normal(o.drift * .004f);
            slip.y += normal(o.drift * .004f);
            twist += normal(o.drift * .0015f);
            const P seen{eye.x + slip.x, eye.y + slip.y};
            path.insert(path.end(),
                        {float(stretch + 1000 * int(k / route.size())), seen.x, seen.y});
            std::vector<float> exact(size_t(across) * size_t(down));
            for (const bool smooth : {false, true}) {
                if (smooth && o.smooth <= 0) continue;
                std::map<std::pair<int, int>, std::array<float, 9>> image;
                const float bias = normal((smooth ? o.smooth : o.noise) * .5f),
                            trust = smooth ? .5f : 1;
                std::array<std::array<float, 3>, 5>
                    waves{};  // smoothed depth is wrong over whole areas, not per pixel
                if (smooth)
                    for (auto& w : waves)
                        w = {uniform(-.35f, .35f), uniform(-.35f, .35f), uniform(0, 2 * kPi)};
                for (int i = 0; i < across; ++i) {
                    const float turn = (float(i) / (across - 1) - .5f) * 1.1f, t = yaw + turn;
                    const float drop = o.sideways
                                           ? 1 - (1 - o.dropout) * std::abs(std::sin(t - heading))
                                           : o.dropout;
                    const P d{std::cos(t), std::sin(t)},
                        e{std::cos(t + twist), std::sin(t + twist)};
                    std::vector<std::pair<float, float>> ahead;  // range, height
                    for (const auto& s : all) {
                        const P w{s.b.x - s.a.x, s.b.y - s.a.y}, q{s.a.x - eye.x, s.a.y - eye.y};
                        const float den = d.x * w.y - d.y * w.x;
                        if (std::abs(den) < 1e-6f) continue;
                        const float r = (q.x * w.y - q.y * w.x) / den,
                                    at = (q.x * d.y - q.y * d.x) / den;
                        if (r > .05f && at >= 0 && at <= 1) ahead.push_back({r, s.h});
                    }
                    std::sort(ahead.begin(), ahead.end());
                    for (int j = 0; j < down; ++j) {
                        const float slope = std::tan(-.65f + 1.1f * float(j) / (down - 1));
                        float r = slope < 0 ? 1.5f / -slope
                                            : .9f / std::max(slope, 1e-3f);  // floor or ceiling
                        for (const auto& [range, top] : ahead)
                            if (range < r && 1.5f + range * slope <= top) {
                                r = range;
                                break;
                            }
                        if (smooth) {
                            float sum = 0, error = 0;
                            int n = 0;
                            for (int x = std::max(0, i - 2); x <= std::min(across - 1, i + 2); ++x)
                                for (int y = std::max(0, j - 2); y <= std::min(down - 1, j + 2);
                                     ++y, ++n)
                                    sum += exact[size_t(x) * size_t(down) + size_t(y)];
                            for (const auto& w : waves)
                                error += std::sin(w[0] * float(i) + w[1] * float(j) + w[2]);
                            r = sum / float(n) * (1 + bias + o.smooth * error / 1.6f);
                        } else {
                            exact[size_t(i) * size_t(down) + size_t(j)] = std::min(r, 8.f);
                            r *= 1 + bias;
                            r += normal(o.noise * r * r / 3);
                        }
                        if (r < .25f || r > 3 || (!smooth && uniform(0, 1) < drop)) continue;
                        auto cell = [&](float n) {
                            return std::pair{int(std::floor((seen.x + e.x * n) / .05f)),
                                             int(std::floor((seen.y + e.y * n) / .05f))};
                        };
                        for (float n = .2f; n < r - .15f - .05f * r; n += .04f) {
                            const float h = 1.5f + n * slope;
                            if (h < .3f || h > 2.35f) continue;
                            auto& w = image[cell(n)][8];
                            w = std::max(w, trust / (1 + n * n / 4));
                        }
                        const float h = 1.5f + r * slope;
                        if (h < 0 || h >= 2) continue;
                        auto& w = image[cell(r)][size_t(h / .25f)];
                        w = std::max(w, trust / (1 + r * r / 4));
                    }
                }
                for (const auto& [at, w] : image)
                    for (size_t i = 0; i < 9; ++i) grid[smooth][at][i] += w[i];
            }
        }
    }
    // As in the app: the cells of both sources after each other.
    std::vector<float> cells(int sources = 2) const {
        std::vector<float> out;
        for (int k = 0; k < sources; ++k)
            for (const auto& [at, w] : grid[k]) {
                out.push_back(float(at.first));
                out.push_back(float(at.second));
                out.insert(out.end(), w.begin(), w.end());
            }
        return out;
    }
};

struct Score {
    float found, wrong, seen;
    int crossed, shut;
};  // shares of the true wall length
Score score(const Home& home, float near) {
    std::vector<Seg> got;
    const auto w = extractEvidence(home.cells(), home.path);
    for (size_t i = 0; i + 4 <= w.size(); i += 4)
        got.push_back({{w[i], w[i + 1]}, {w[i + 2], w[i + 3]}});
    auto covered = [&](const std::vector<Seg>& list, const std::vector<Seg>& by) {
        float yes = 0, total = 0;
        for (const auto& s : list) {
            const int n = std::max(2, int(len(s.a, s.b) / .05f));
            for (int i = 0; i < n; ++i) {
                const float t = (float(i) + .5f) / float(n), d = len(s.a, s.b) / float(n);
                const P p{s.a.x + (s.b.x - s.a.x) * t, s.a.y + (s.b.y - s.a.y) * t};
                total += d;
                if (std::any_of(by.begin(), by.end(),
                                [&](const Seg& o) { return away(p, o) < near; }))
                    yes += d;
            }
        }
        return std::pair{yes, total};
    };
    const auto [found, truth] = covered(home.walls, got);
    const auto [right, drawn] = covered(got, home.walls);
    // What the camera saw of each wall at 1.25 m or higher, the most any extractor could find.
    float seen = 0;
    for (const auto& s : home.walls) {
        const int n = std::max(2, int(len(s.a, s.b) / .05f));
        for (int i = 0; i < n; ++i) {
            const float t = (float(i) + .5f) / float(n);
            const int x = int(std::floor((s.a.x + (s.b.x - s.a.x) * t) / .05f)),
                      y = int(std::floor((s.a.y + (s.b.y - s.a.y) * t) / .05f));
            bool hit = false;
            for (int dx = -2; dx <= 2; ++dx)
                for (int dy = -2; dy <= 2; ++dy) {
                    for (const auto& grid : home.grid) {
                        const auto c = grid.find({x + dx, y + dy});
                        hit = hit ||
                              (c != grid.end() && c->second[5] + c->second[6] + c->second[7] > 0);
                    }
                }
            seen += hit ? len(s.a, s.b) / float(n) : 0;
        }
    }
    int crossed = 0;
    for (const auto& s : got) {
        bool hit = false;
        for (size_t i = 3; i < home.path.size(); i += 3)
            hit = hit || (home.path[i] == home.path[i - 3] &&
                          cuts(s, {{home.path[i - 2], home.path[i - 1]},
                                   {home.path[i + 1], home.path[i + 2]}}));
        crossed += hit;
    }
    const auto shut = std::count_if(home.doors.begin(), home.doors.end(), [&](P d) {
        return std::any_of(got.begin(), got.end(), [&](const Seg& o) { return away(d, o) < .2f; });
    });
    return {found / truth, (drawn - right) / truth, seen / truth, crossed, int(shut)};
}
}  // namespace

// One walk past shapes that a clean-up step could wrongly remove or fill.
void shapes() {
    Home home(7);
    home.walls = {
        {{0, 0}, {7, 0}},          {{7, 0}, {7, 4}},
        {{7, 4}, {0, 4}},          {{0, 4}, {0, 0}},           // the outside
        {{0, 1.1f}, {2.6f, 1.1f}}, {{3.5f, 1.1f}, {5, 1.1f}},  // a narrow corridor with a doorway
        {{5, 1.1f}, {5, 2}},                                   // a short partition
        {{5.2f, 4}, {7, 2.4f}}};                               // an angled wall
    home.way = {{.4f, .55f},  {3.05f, .55f}, {3.05f, 1.9f}, {1, 2.4f},    {3, 3},
                {4.3f, 2.4f}, {5.6f, 2.6f},  {6.2f, 1.5f},  {5.8f, .55f}, {3, .55f}};
    home.furnish(0);
    home.turn(.4f);
    home.scan({0, .03f, .3f, 0, ""});
    const auto w = extractEvidence(home.cells(), home.path);
    const P door{3.05f * std::cos(.4f) - 1.1f * std::sin(.4f),
                 3.05f * std::sin(.4f) + 1.1f * std::cos(.4f)};
    for (size_t k = 0; k < home.walls.size(); ++k) {
        const auto& s = home.walls[k];
        int on = 0;
        for (int i = 0; i < 100; ++i) {
            const float t = (float(i) + .5f) / 100;
            bool hit = false;
            const P p{s.a.x + (s.b.x - s.a.x) * t, s.a.y + (s.b.y - s.a.y) * t};
            for (size_t j = 0; j + 4 <= w.size(); j += 4)
                hit = hit || away(p, {{w[j], w[j + 1]}, {w[j + 2], w[j + 3]}}) < .15f;
            on += hit;
        }
        std::printf("shape %zu found %d%%\n", k, on);
        if (k >= 4) assert(on >= 60);
    }
    for (size_t j = 0; j + 4 <= w.size(); j += 4)
        assert(away(door, {{w[j], w[j + 1]}, {w[j + 2], w[j + 3]}}) > .3f);
}

// A straight wall 4 m long at x = -1 m. Every second cell is only passed through if [holes].
std::vector<float> wall(bool holes) {
    std::vector<float> out;
    for (int z = 0; z < 80; ++z) {
        const bool open = holes && z % 2;
        out.insert(out.end(), {-20, float(z)});
        out.insert(out.end(), 8, open ? 0.f : 1.f);
        out.push_back(open ? 20.f : 0.f);
    }
    return out;
}
bool crossed(const std::vector<float>& route) {
    const auto w = extractEvidence(wall(false), route);
    assert(!w.empty());  // only the part that was walked through goes
    for (size_t j = 0; j + 4 <= w.size(); j += 4)
        for (size_t i = 3; i + 3 <= route.size(); i += 3)
            if (cuts({{w[j], w[j + 1]}, {w[j + 2], w[j + 3]}},
                     {{route[i - 2], route[i - 1]}, {route[i + 1], route[i + 2]}}))
                return true;
    return false;
}
void walkedPath() {
    assert(extractEvidence(wall(false), {}).size() == 4);
    assert(!crossed({0, 1, 1, 0, -2, 1}));
    assert(
        !crossed({0, -.8f, .4f, 0, -3.8f, 3.5f}));  // at a slant, far from the middle of the step
    assert(crossed({0, 1, 1, 1, -2, 1}));           // nothing is known about a tracking gap
    const auto along = extractEvidence(wall(false), {0, -.975f, 1, 0, -.975f, 3});
    for (size_t j = 0; j + 4 <= along.size(); j += 4)
        assert(std::max(along[j + 1], along[j + 3]) < 1 ||
               std::min(along[j + 1], along[j + 3]) > 3);
    const auto stood = extractEvidence(wall(false), {0, -.975f, 2});  // one position
    for (size_t j = 0; j + 4 <= stood.size(); j += 4)
        assert(std::max(stood[j + 1], stood[j + 3]) < 2 ||
               std::min(stood[j + 1], stood[j + 3]) > 2);
}

// How much wall do other routes and viewing directions find? One line for each home, then the
// means. Every route gets as many images as one round along the walls, see #407.
void routes(unsigned from, unsigned count) {
    const Setup setups[] = {
        {15, .03f, .3f, 0, "30%-missing"},       {15, .03f, .3f, 0, "sideways", 0, true},
        {15, .03f, .7f, 0, "70%-missing"},       {15, .06f, .97f, 0, "97%-missing", .05f},
        {15, .06f, 1, 0, "smoothed-only", .05f}, {15, .03f, .3f, 1, "drift"}};
    const char* names[] = {"middle", "corners", "around"};
    std::puts(
        "seed,depth,route,view,images,route_steps,blocked_steps,stretches,cells,seen,found,false,"
        "crossing,doors_shut,doors,unique_steps_sampled,repeated_samples,sampled_stretches,"
        "within_stretch_metres,all_admitted_steps_sampled,all_planned_steps_sampled");
    for (const auto& o : setups)
        for (const auto walk : {Walk::kMiddle, Walk::kCorners, Walk::kAround})
            for (const bool face : {false, true}) {
                Score sum{};
                float admitted = 0, planned = 0;
                size_t doors = 0;
                for (unsigned seed = from; seed < from + count; ++seed) {
                    Home home(seed);
                    home.rooms();
                    home.furnish(o.furniture);
                    const float t = home.uniform(0, kPi / 2);
                    const size_t images = home.route(Walk::kAround, true, t).steps.size();
                    const auto route = home.route(walk, face, t);
                    home.turn(t);
                    home.scan(o, route.steps, images);
                    const auto s = score(home, o.drift > 0 ? .3f : .2f);
                    const auto sampled = sampledRoute(route, images);
                    const bool allAdmitted = sampled.unique == route.steps.size(),
                               allPlanned = allAdmitted && route.steps.size() == route.planned;
                    std::printf(
                        "%u,%s,%s,%s,%zu,%zu,%zu,%d,%zu,%.4f,%.4f,%.4f,%d,%d,%zu,"
                        "%zu,%zu,%zu,%.3f,%d,%d\n",
                        seed, o.name, names[int(walk)], face ? "wall" : "sweep", images,
                        route.steps.size(), route.planned - route.steps.size(),
                        route.steps.back().stretch + 1, home.cells().size() / 11, s.seen, s.found,
                        s.wrong, s.crossed, s.shut, home.doors.size(), sampled.unique,
                        sampled.repeated, sampled.stretches, sampled.withinStretchMetres,
                        int(allAdmitted), int(allPlanned));
                    sum.seen += s.seen;
                    sum.found += s.found;
                    sum.wrong += s.wrong;
                    sum.crossed += s.crossed;
                    sum.shut += s.shut;
                    doors += home.doors.size();
                    admitted += allAdmitted ? 1 : 0;
                    planned += allPlanned ? 1 : 0;
                }
                const float n = float(count) / 100;
                std::printf(
                    "# %-13s %-7s %-5s seen %.1f%% found %.1f%% false %.1f%% crossing %d "
                    "doors shut %d of %zu all admitted steps sampled in %.0f%%, all planned in "
                    "%.0f%%\n",
                    o.name, names[int(walk)], face ? "wall" : "sweep", sum.seen / n, sum.found / n,
                    sum.wrong / n, sum.crossed, sum.shut, doors, admitted / n, planned / n);
            }
}

void sampledRouteCounts() {
    Route route{{{{0, 0}, 0, 0, 0}, {{1, 0}, 0, 0, 0}, {{10, 0}, 0, 0, 1}, {{10, 2}, 0, 0, 1}}, 5};
    const auto empty = sampledRoute(route, 0);
    assert(empty.unique == 0 && empty.repeated == 0 && empty.stretches == 0);
    const auto truncated = sampledRoute(route, 2);
    assert(truncated.unique == 2 && truncated.repeated == 0 && truncated.stretches == 1 &&
           truncated.withinStretchMetres == 1);
    const auto full = sampledRoute(route, 4);
    assert(full.unique == 4 && full.repeated == 0 && full.stretches == 2 &&
           full.withinStretchMetres == 3);
    const auto repeated = sampledRoute(route, 6);
    assert(repeated.unique == 4 && repeated.repeated == 2 && repeated.stretches == 3 &&
           repeated.withinStretchMetres == 4);
}

// Steps are only missing where furniture is, and a new stretch starts there.
void routeStretches() {
    Home home(1001);
    home.rooms();
    home.furnish(15);
    for (const auto walk : {Walk::kMiddle, Walk::kCorners, Walk::kAround}) {
        const auto route = home.route(walk, false, 0);
        assert(walk == Walk::kMiddle ? route.steps.size() == route.planned
                                     : route.steps.back().stretch > 0);
        for (size_t i = 1; i < route.steps.size(); ++i) {
            const auto &a = route.steps[i - 1], &b = route.steps[i];
            assert(!home.blocked(b.at) && (a.stretch != b.stretch || len(a.at, b.at) < .2f));
        }
    }
}

int main(int argc, char** argv) {
    if (argc == 4 && std::string(argv[1]) == "routes") {
        routes(unsigned(std::atoi(argv[2])), unsigned(std::atoi(argv[3])));
        return 0;
    }
    const unsigned from = argc > 1 ? unsigned(std::atoi(argv[1])) : 500,
                   count = argc > 2 ? unsigned(std::atoi(argv[2])) : 4;
    shapes();
    walkedPath();
    sampledRouteCounts();
    routeStretches();
    assert(extractEvidence(wall(true), {}).empty());
    assert(extractEvidence({}, {}).empty() &&
           extractEvidence({NAN, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1}, {0, 0, 0}).empty());
    const Setup setups[] = {{0, .03f, .3f, 0, "empty"},
                            {15, .03f, .3f, 0, "furnished"},
                            {15, .06f, .3f, 0, "noisy"},
                            {15, .03f, .7f, 0, "sparse"},
                            {15, .03f, .3f, 1, "drift"}};
    for (const auto& o : setups) {
        float found = 0, wrong = 0, seen = 0, least = 1, most = 0;
        int crossed = 0;
        for (unsigned seed = from; seed < from + count; ++seed) {
            Home home(seed);
            home.rooms();
            home.furnish(o.furniture);
            home.turn(home.uniform(0, kPi / 2));
            home.scan(o);
            const auto s = score(home, o.drift > 0 ? .3f : .2f);
            found += s.found;
            wrong += s.wrong;
            seen += s.seen;
            crossed += s.crossed;
            // Homes from 500 on were not used for tuning.
            assert(s.wrong < .05f && s.crossed == 0 && s.found > s.seen * .7f);
            least = std::min(least, s.found);
            most = std::max(most, s.wrong);
        }
        std::printf(
            "%-9s seen %3.0f%%  found %3.0f%% (worst %3.0f%%)  false %4.1f%% (worst %4.1f%%)  "
            "crossing %d\n",
            o.name, 100 * seen / float(count), 100 * found / float(count), 100 * least,
            100 * wrong / float(count), 100 * most, crossed);
    }
    // Raw depth is almost or fully empty, as on blank walls, and smoothed depth fills in. Single
    // homes can exceed the limits above (#198), so these are limits for all of them together.
    for (const Setup& o :
         {Setup{15, .06f, .97f, 0, "blank", .05f}, Setup{15, .06f, 1, 0, "no raw", .05f}}) {
        float found = 0, wrong = 0, least = 1, most = 0;
        int over = 0, shut = 0, doors = 0;
        for (unsigned seed = from; seed < from + 3 * count; ++seed) {
            Home home(seed);
            home.rooms();
            home.furnish(o.furniture);
            home.turn(home.uniform(0, kPi / 2));
            home.scan(o);
            const auto s = score(home, .2f);
            assert(s.crossed == 0 && s.wrong < .15f);
            found += s.found;
            wrong += s.wrong;
            over += s.wrong >= .05f;
            shut += s.shut;
            doors += int(home.doors.size());
            least = std::min(least, s.found);
            most = std::max(most, s.wrong);
        }
        const float n = 3 * float(count);
        std::printf(
            "%-9s found %3.0f%% (worst %3.0f%%)  false %4.1f%% (worst %4.1f%%, %d of %.0f homes "
            "over 5%%)  doors shut %d of %d\n",
            o.name, 100 * found / n, 100 * least, 100 * wrong / n, 100 * most, over, n, shut,
            doors);
        assert(found / n > .65f && wrong / n < .035f && shut * 50 <= doors);
    }
}
