LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE    := zjs
LOCAL_SRC_FILES := zjs_jni.c jbig.c jbig_ar.c
LOCAL_CFLAGS    := -O2 -Wall -Wno-unused-parameter
LOCAL_LDLIBS    := -llog
include $(BUILD_SHARED_LIBRARY)
