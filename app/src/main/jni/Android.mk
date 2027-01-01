LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := argon2
LOCAL_SRC_FILES := $(addprefix argon2/src/, argon2.c core.c ref.c encoding.c blake2/blake2b.c)
LOCAL_C_INCLUDES := $(LOCAL_PATH)/argon2/include
# Debug builds use -O0, at which the key derivation takes far too long.
LOCAL_CFLAGS := -O3 -DARGON2_NO_THREADS
include $(BUILD_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := walls
LOCAL_SRC_FILES := evidence.cpp tsdf.cpp argon2key.cpp
LOCAL_STATIC_LIBRARIES := argon2
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra
LOCAL_CPP_FEATURES := exceptions
include $(BUILD_SHARED_LIBRARY)
