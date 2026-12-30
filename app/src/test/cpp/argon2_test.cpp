// Host check of the key derivation, linked with --wrap for malloc.
#undef NDEBUG
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

// NOLINTNEXTLINE(bugprone-suspicious-include): reaches the unexported function.
#include "../../main/jni/argon2key.cpp"

static bool failMalloc = false;

// NOLINTBEGIN(bugprone-reserved-identifier): names fixed by the linker option --wrap.
extern "C" {
void* __real_malloc(size_t);
void* __wrap_malloc(size_t n) { return failMalloc && n > (1 << 20) ? nullptr : __real_malloc(n); }
}
// NOLINTEND(bugprone-reserved-identifier)

static std::string hex(const uint8_t* bytes) {
    char out[65];
    for (size_t i = 0; i < 32; ++i) std::snprintf(out + 2 * i, 3, "%02x", bytes[i]);
    return out;
}

int main() {
    // kats/argon2id of the reference code, tag 20190702.
    uint8_t password[32], salt[16], secret[8], data[12], tag[32];
    std::memset(password, 1, sizeof password);
    std::memset(salt, 2, sizeof salt);
    std::memset(secret, 3, sizeof secret);
    std::memset(data, 4, sizeof data);
    argon2_context kat{};
    kat.out = tag, kat.outlen = sizeof tag;
    kat.pwd = password, kat.pwdlen = sizeof password;
    kat.salt = salt, kat.saltlen = sizeof salt;
    kat.secret = secret, kat.secretlen = sizeof secret;
    kat.ad = data, kat.adlen = sizeof data;
    kat.t_cost = 3, kat.m_cost = 32, kat.lanes = 4, kat.threads = 1;
    kat.version = ARGON2_VERSION_13;
    assert(argon2id_ctx(&kat) == ARGON2_OK);
    assert(hex(tag) == "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659");

    // The app's parameters. Expected value from golang.org/x/crypto/argon2 0.62.0 and from
    // OpenSSL 4.0.2 (Python cryptography): argon2.IDKey(phrase, salt, 3, 262144, 4, 32).
    const std::string phrase = "K\u00e4ytt\u00e4j\u00e4n \u00e5ngstr\u00f6m \U0001F511";
    const auto* bytes = reinterpret_cast<const uint8_t*>(phrase.data());
    for (int i = 0; i < 16; ++i) salt[i] = i;
    uint8_t key[32];
    assert(deriveKey(bytes, phrase.size(), salt, key) == ARGON2_OK);
    assert(hex(key) == "96cf31eb5b7e3314f9738150d712c34b73a470285af2ada4dfb99bee01737598");

    // An empty passphrase is an ordinary wrong one.
    assert(deriveKey(bytes, 0, salt, key) == ARGON2_OK);

    // A failure writes no key.
    failMalloc = true;
    std::memset(key, 0, sizeof key);
    assert(deriveKey(bytes, phrase.size(), salt, key) == ARGON2_MEMORY_ALLOCATION_ERROR);
    assert(hex(key) == std::string(64, '0'));
    std::puts("argon2 checks passed");
}
