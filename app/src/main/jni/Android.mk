LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := walls
ARGON2 := argon2/src
LOCAL_SRC_FILES := walls.cpp argon2key.cpp $(ARGON2)/argon2.c $(ARGON2)/core.c $(ARGON2)/ref.c \
    $(ARGON2)/encoding.c $(ARGON2)/thread.c $(ARGON2)/blake2/blake2b.c
LOCAL_C_INCLUDES := $(LOCAL_PATH)/argon2/include
# Debug builds use -O0, at which the key derivation takes far too long.
LOCAL_CFLAGS := -O3
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra
include $(BUILD_SHARED_LIBRARY)
