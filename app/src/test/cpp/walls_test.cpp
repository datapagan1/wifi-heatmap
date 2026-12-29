#include <cassert>
#include <vector>
#include <cmath>
std::vector<float> extractWalls(const std::vector<float>& xyz);

int main() {
    std::vector<float> flat, vertical;
    for (int i=0; i<50; ++i) {
        if (i>19 && i<30) continue; // one meter doorway
        const float x = i*.1f+.04f;
        flat.insert(flat.end(),{x,.05f,1.f});
        for (int h=1; h<12; ++h)
            vertical.insert(vertical.end(),{x,.05f,h*.2f});
    }
    assert(extractWalls(flat).empty());
    const auto walls = extractWalls(vertical);
    assert(walls.size()==8);
    for (int i : {0,4}) assert(std::abs(std::abs(walls[i]-walls[i+2])-1.9f)<.01f);
}
