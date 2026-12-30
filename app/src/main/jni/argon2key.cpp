#include <cstdlib>
#include <vector>

#include "argon2/include/argon2.h"

// The reference code's wipe; core.h declares it without C linkage.
extern "C" void clear_internal_memory(void* memory, size_t size);

// The fixed cost of version 1 of the encrypted backup format: Argon2id 0x13, 256 MiB, 3 passes,
// 4 lanes. Never read from the file, and never lowered for a small phone (#150).
constexpr uint32_t kMemoryKiB = 262144;
constexpr uint32_t kPasses = 3;
constexpr uint32_t kLanes = 4;
constexpr uint32_t kKeyBytes = 32;
constexpr uint32_t kSaltBytes = 16;

namespace {
// The reference code does not free its memory when a thread cannot be started, so it is tracked.
thread_local uint8_t* blocks = nullptr;
thread_local size_t blocksSize = 0;

int allocate(uint8_t** memory, size_t size) {
    *memory = blocks = static_cast<uint8_t*>(std::malloc(size));
    blocksSize = size;
    return blocks ? ARGON2_OK : ARGON2_MEMORY_ALLOCATION_ERROR;
}

void release(uint8_t* memory, size_t) {
    std::free(memory);
    blocks = nullptr;
}
}  // namespace

// Returns an Argon2 error code. Unless it is ARGON2_OK, [key] holds no key material.
int deriveKey(const uint8_t* passphrase, uint32_t length, const uint8_t* salt, uint8_t* key) {
    argon2_context context{};
    context.out = key;
    context.outlen = kKeyBytes;
    context.pwd = const_cast<uint8_t*>(passphrase);
    context.pwdlen = length;
    context.salt = const_cast<uint8_t*>(salt);
    context.saltlen = kSaltBytes;
    context.t_cost = kPasses;
    context.m_cost = kMemoryKiB;
    context.lanes = context.threads = kLanes;
    context.version = ARGON2_VERSION_13;
    context.allocate_cbk = allocate;
    context.free_cbk = release;
    context.flags = ARGON2_DEFAULT_FLAGS;
    const int result = argon2id_ctx(&context);
    if (blocks) {
        clear_internal_memory(blocks, blocksSize);
        release(blocks, blocksSize);
    }
    if (result != ARGON2_OK) clear_internal_memory(key, kKeyBytes);
    return result;
}

#ifdef __ANDROID__
#include <jni.h>
extern "C" JNIEXPORT jint JNICALL Java_dev_datapagan_heatmap_Argon2_derive(
    JNIEnv* env, jobject, jbyteArray passphrase, jbyteArray salt, jbyteArray out) {
    const jsize length = env->GetArrayLength(passphrase);
    if (length > (1 << 20) || env->GetArrayLength(salt) != kSaltBytes ||
        env->GetArrayLength(out) != kKeyBytes) {
        return ARGON2_INCORRECT_PARAMETER;
    }
    std::vector<uint8_t> phrase(length);
    env->GetByteArrayRegion(passphrase, 0, length, reinterpret_cast<jbyte*>(phrase.data()));
    uint8_t seed[kSaltBytes];
    env->GetByteArrayRegion(salt, 0, kSaltBytes, reinterpret_cast<jbyte*>(seed));
    uint8_t key[kKeyBytes];
    const int result = deriveKey(phrase.data(), length, seed, key);
    clear_internal_memory(phrase.data(), phrase.size());
    if (result == ARGON2_OK) {
        env->SetByteArrayRegion(out, 0, kKeyBytes, reinterpret_cast<jbyte*>(key));
    }
    clear_internal_memory(key, kKeyBytes);
    return result;
}
#endif
