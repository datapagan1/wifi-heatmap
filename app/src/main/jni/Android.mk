LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := walls
LOCAL_SRC_FILES := walls.cpp
LOCAL_CPPFLAGS := -std=c++17 -Wall -Wextra
include $(BUILD_SHARED_LIBRARY)
