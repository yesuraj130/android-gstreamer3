LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := tutorial-1
LOCAL_SRC_FILES := tutorial-1.c
ifeq ($(APP_MODE),player)
    LOCAL_CFLAGS += -DGST_PLAYER_ONLY
endif
LOCAL_SHARED_LIBRARIES := gstreamer_android
LOCAL_LDLIBS := -llog -landroid -lGLESv2 -lEGL
include $(BUILD_SHARED_LIBRARY)

# Retrieve GSTREAMER_ROOT_ANDROID from arguments, environment, or fallback
ifeq ($(strip $(GSTREAMER_ROOT_ANDROID)),)
    GSTREAMER_ROOT_ANDROID := $(GST_DEBUG_ROOT_ANDROID)
endif

ifeq ($(strip $(GSTREAMER_ROOT_ANDROID)),)
    $(error GSTREAMER_ROOT_ANDROID is not defined!)
endif

# Map TARGET_ARCH_ABI to the respective ABI folder in the universal SDK
ifeq ($(TARGET_ARCH_ABI),armeabi-v7a)
    GSTREAMER_ROOT := $(wildcard $(GSTREAMER_ROOT_ANDROID)/armv7)
    ifeq ($(strip $(GSTREAMER_ROOT)),)
        GSTREAMER_ROOT := $(GSTREAMER_ROOT_ANDROID)/arm
    endif
else ifeq ($(TARGET_ARCH_ABI),arm64-v8a)
    GSTREAMER_ROOT := $(GSTREAMER_ROOT_ANDROID)/arm64
else
    GSTREAMER_ROOT := $(GSTREAMER_ROOT_ANDROID)
endif

# Fallback to root directory if share/gst-android exists directly in root
ifeq ($(wildcard $(GSTREAMER_ROOT)/share/gst-android/ndk-build),)
    GSTREAMER_ROOT := $(GSTREAMER_ROOT_ANDROID)
endif

GSTREAMER_NDK_BUILD_PATH := $(GSTREAMER_ROOT)/share/gst-android/ndk-build
include $(GSTREAMER_NDK_BUILD_PATH)/plugins.mk

# Proven working base + explicit safe codecs, libav, effects, visualizations, and gdp
ifeq ($(APP_MODE),player)
GSTREAMER_PLUGINS := $(filter-out app camerabin, \
    $(GSTREAMER_PLUGINS_CORE) \
    $(GSTREAMER_PLUGINS_PLAYBACK) \
    $(GSTREAMER_PLUGINS_SYS) \
    $(GSTREAMER_PLUGINS_NET) \
    $(GSTREAMER_PLUGINS_NET_RESTRICTED) \
    typefindfunctions \
    videoparsersbad \
    audioparsers \
    isomp4 \
    matroska \
    mpegtsdemux \
    mpegtsmux \
    avi \
    flv \
    ogg \
    wavparse \
    opus \
    vorbis \
    vpx \
    jpeg \
    png \
    flac \
    subparse \
    rtsp \
    rtp \
    rtpmanager \
    udp \
    tcp \
    gdp \
    soup \
    androidmedia \
    videofilter \
    videocrop \
    videobox \
    deinterlace \
    alpha \
    equalizer \
    audiofx \
    coloreffects \
    effectv \
    goom \
    goom2k1 \
    audiovisualizers \
    x264 \
    openh264 \
    libav)

ifeq ($(TARGET_API),23)
GSTREAMER_PLUGINS := $(filter-out vulkan aaudio, $(GSTREAMER_PLUGINS))
endif

GSTREAMER_EXTRA_DEPS := gstreamer-video-1.0
else
GSTREAMER_PLUGINS := $(filter-out camerabin, \
    $(GSTREAMER_PLUGINS_CORE) \
    $(GSTREAMER_PLUGINS_PLAYBACK) \
    $(GSTREAMER_PLUGINS_SYS) \
    $(GSTREAMER_PLUGINS_NET) \
    $(GSTREAMER_PLUGINS_NET_RESTRICTED) \
    typefindfunctions \
    videoparsersbad \
    audioparsers \
    isomp4 \
    matroska \
    mpegtsdemux \
    mpegtsmux \
    avi \
    flv \
    ogg \
    wavparse \
    opus \
    vorbis \
    vpx \
    jpeg \
    png \
    flac \
    subparse \
    rtsp \
    rtp \
    rtpmanager \
    udp \
    tcp \
    gdp \
    soup \
    androidmedia \
    videofilter \
    videocrop \
    videobox \
    deinterlace \
    alpha \
    equalizer \
    audiofx \
    coloreffects \
    effectv \
    goom \
    goom2k1 \
    audiovisualizers \
    x264 \
    openh264 \
    libav \
    app)

GSTREAMER_EXTRA_DEPS := gstreamer-video-1.0 gstreamer-rtsp-server-1.0 gstreamer-app-1.0
endif
GSTREAMER_COPY_CACERTIFICATES := no
GSTREAMER_COPY_FONTS := no

# GStreamer makefile MUST be included at the end of Android.mk
include $(GSTREAMER_NDK_BUILD_PATH)/gstreamer-1.0.mk
