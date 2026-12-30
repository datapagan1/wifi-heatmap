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

// Returns an Argon2 error code. Unless it is ARGON2_OK, [key] is not written.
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
    context.lanes = kLanes;
    // The lanes are filled one after another. The key and the cost to an attacker stay the same,
    // and the reference code's thread failure paths, which are not memory safe, are not built.
    context.threads = 1;
    context.version = ARGON2_VERSION_13;
    context.flags = ARGON2_DEFAULT_FLAGS;
    return argon2id_ctx(&context);
}

#ifdef __ANDROID__
#include <jni.h>
extern "C" JNIEXPORT jint JNICALL Java_dev_datapagan_heatmap_Argon2_derive(JNIEnv* env, jobject,
                                                                           jbyteArray passphrase,
                                                                           jbyteArray salt,
                                                                           jbyteArray out) {
    // On the stack, so that there is no allocation to fail. The limit is MAX_PHRASE_BYTES.
    uint8_t phrase[1024], seed[kSaltBytes], key[kKeyBytes];
    const jsize length = env->GetArrayLength(passphrase);
    // With the lengths checked, the region calls below cannot throw.
    if (length > jsize(sizeof phrase) || env->GetArrayLength(salt) != kSaltBytes ||
        env->GetArrayLength(out) != kKeyBytes) {
        return ARGON2_INCORRECT_PARAMETER;
    }
    env->GetByteArrayRegion(passphrase, 0, length, reinterpret_cast<jbyte*>(phrase));
    env->GetByteArrayRegion(salt, 0, kSaltBytes, reinterpret_cast<jbyte*>(seed));
    const int result = deriveKey(phrase, length, seed, key);
    clear_internal_memory(phrase, sizeof phrase);
    if (result == ARGON2_OK) {
        env->SetByteArrayRegion(out, 0, kKeyBytes, reinterpret_cast<jbyte*>(key));
    }
    clear_internal_memory(key, sizeof key);
    return result;
}
#endif
