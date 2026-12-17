#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <pthread.h>
#include <gst/gst.h>
#include <gst/video/videooverlay.h>
#ifndef GST_PLAYER_ONLY
#include <gst/rtsp-server/rtsp-server.h>
#include <gst/app/gstappsrc.h>
#endif

#define TAG "GStreamerTutorial"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define MAX_PLAYER_SLOTS 2

typedef struct {
    pthread_mutex_t pipeline_mutex;
    pthread_mutex_t window_mutex;
    ANativeWindow *current_native_window;
    GstElement *current_pipeline;
    GstBus *current_bus;
    GSource *current_bus_source;
    uint32_t latest_pipeline_gen;
    volatile uint32_t active_pipeline_gen;
    gboolean active_start_in_progress;
    volatile gint first_frame_sent;
#ifdef GST_PLAYER_ONLY
    uint32_t last_latency_log_gen;
    gboolean last_latency_log_live;
    guint64 last_latency_log_min_ms;
    guint64 last_latency_log_max_ms;
    gboolean last_latency_log_has_max;
#endif
} PlayerSlot;

/* Dedicated per-slot mutexes & pipeline/window state to prevent lock recursion and allow 2 concurrent slots */
static PlayerSlot player_slots[MAX_PLAYER_SLOTS] = {
    {
        .pipeline_mutex = PTHREAD_MUTEX_INITIALIZER,
        .window_mutex = PTHREAD_MUTEX_INITIALIZER,
        .current_native_window = NULL,
        .current_pipeline = NULL,
        .current_bus = NULL,
        .current_bus_source = NULL,
        .latest_pipeline_gen = 0,
        .active_pipeline_gen = 0,
        .active_start_in_progress = FALSE,
        .first_frame_sent = 0
#ifdef GST_PLAYER_ONLY
        , .last_latency_log_gen = 0
        , .last_latency_log_live = FALSE
        , .last_latency_log_min_ms = 0
        , .last_latency_log_max_ms = G_MAXUINT64
        , .last_latency_log_has_max = FALSE
#endif
    },
    {
        .pipeline_mutex = PTHREAD_MUTEX_INITIALIZER,
        .window_mutex = PTHREAD_MUTEX_INITIALIZER,
        .current_native_window = NULL,
        .current_pipeline = NULL,
        .current_bus = NULL,
        .current_bus_source = NULL,
        .latest_pipeline_gen = 0,
        .active_pipeline_gen = 0,
        .active_start_in_progress = FALSE,
        .first_frame_sent = 0
#ifdef GST_PLAYER_ONLY
        , .last_latency_log_gen = 0
        , .last_latency_log_live = FALSE
        , .last_latency_log_min_ms = 0
        , .last_latency_log_max_ms = G_MAXUINT64
        , .last_latency_log_has_max = FALSE
#endif
    }
};

static inline int sanitize_slot(jint slot) {
    return (slot >= 0 && slot < MAX_PLAYER_SLOTS) ? (int)slot : 0;
}

static inline uint32_t sanitize_gen(uint32_t gen) {
    return gen & 0x7FFFFFFFu;
}

static inline gpointer pack_slot_gen(int slot, uint32_t gen) {
    uint32_t packed = (((uint32_t)(slot & 1)) << 31) | (gen & 0x7FFFFFFFu);
    return (gpointer)(uintptr_t)packed;
}

static inline int unpack_slot(gpointer user_data) {
    uint32_t packed = (uint32_t)(uintptr_t)user_data;
    return (int)((packed >> 31) & 1u);
}

static inline uint32_t unpack_gen(gpointer user_data) {
    uint32_t packed = (uint32_t)(uintptr_t)user_data;
    return packed & 0x7FFFFFFFu;
}

#ifndef GST_PLAYER_ONLY
static pthread_mutex_t rtsp_mutex = PTHREAD_MUTEX_INITIALIZER;

/* Native RTSP Server instance & state */
static GstRTSPServer *rtsp_server = NULL;
static guint rtsp_server_source_id = 0;
static gboolean rtsp_server_running = FALSE;
#endif

#ifdef GST_PLAYER_ONLY
/* Zero-overhead player mode: disable verbose GStreamer debug logging on hot streaming threads */
static GstDebugLevel current_debug_level = GST_LEVEL_NONE;
#else
/* Debug level state (default: GST_LEVEL_DEBUG = 5 for verbose logging) */
static GstDebugLevel current_debug_level = GST_LEVEL_DEBUG;
#endif

/* Dedicated GLib worker thread & event loop */
static pthread_t gst_worker_thread;
static GMainLoop *gst_main_loop = NULL;
static GMainContext *gst_main_context = NULL;
static gboolean worker_thread_running = FALSE;

/* JNI callback caching */
static JavaVM *java_vm = NULL;
static jclass gstreamer_bridge_class = NULL;
static jmethodID on_native_message_mid = NULL;
static jmethodID on_native_state_changed_mid = NULL;
#ifdef GST_PLAYER_ONLY
static jmethodID on_native_first_frame_mid = NULL;
static jmethodID on_native_slot_message_mid = NULL;
static jmethodID on_native_slot_state_changed_mid = NULL;
static jmethodID on_native_slot_first_frame_mid = NULL;
#endif

/*
 * Helper to obtain JNIEnv on any thread
 */
static JNIEnv *get_jni_env(void) {
    if (java_vm == NULL) return NULL;
    JNIEnv *env = NULL;
    jint ret = (*java_vm)->GetEnv(java_vm, (void **)&env, JNI_VERSION_1_6);
    if (ret == JNI_EDETACHED) {
        JavaVMAttachArgs args;
        args.version = JNI_VERSION_1_6;
        args.name = "GstWorkerBusThread";
        args.group = NULL;
        if ((*java_vm)->AttachCurrentThread(java_vm, &env, &args) < 0) {
            LOGE("Failed to attach current thread to Java VM");
            return NULL;
        }
    }
    return env;
}

static void notify_java_message(const char *message, gboolean is_error) {
    if (gstreamer_bridge_class == NULL || on_native_message_mid == NULL) return;
    JNIEnv *env = get_jni_env();
    if (env == NULL) return;
    jstring jmsg = (*env)->NewStringUTF(env, message ? message : "");
    (*env)->CallStaticVoidMethod(env, gstreamer_bridge_class, on_native_message_mid, jmsg, (jboolean)is_error);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, jmsg);
}

static void notify_java_state(const char *state_name) {
    if (gstreamer_bridge_class == NULL || on_native_state_changed_mid == NULL) return;
    JNIEnv *env = get_jni_env();
    if (env == NULL) return;
    jstring jstate = (*env)->NewStringUTF(env, state_name ? state_name : "UNKNOWN");
    (*env)->CallStaticVoidMethod(env, gstreamer_bridge_class, on_native_state_changed_mid, jstate);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, jstate);
}

static void notify_java_slot_message(int slot, uint32_t gen, const char *message, gboolean is_error) {
#ifdef GST_PLAYER_ONLY
    if (gstreamer_bridge_class != NULL && on_native_slot_message_mid != NULL) {
        JNIEnv *env = get_jni_env();
        if (env == NULL) return;
        jstring jmsg = (*env)->NewStringUTF(env, message ? message : "");
        (*env)->CallStaticVoidMethod(env, gstreamer_bridge_class, on_native_slot_message_mid,
            (jint)slot, (jlong)gen, jmsg, (jboolean)is_error);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, jmsg);
        return;
    }
#else
    (void)slot;
    (void)gen;
#endif
    notify_java_message(message, is_error);
}

static void notify_java_slot_state(int slot, uint32_t gen, const char *state_name) {
#ifdef GST_PLAYER_ONLY
    if (gstreamer_bridge_class != NULL && on_native_slot_state_changed_mid != NULL) {
        JNIEnv *env = get_jni_env();
        if (env == NULL) return;
        jstring jstate = (*env)->NewStringUTF(env, state_name ? state_name : "UNKNOWN");
        (*env)->CallStaticVoidMethod(env, gstreamer_bridge_class, on_native_slot_state_changed_mid,
            (jint)slot, (jlong)gen, jstate);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, jstate);
        return;
    }
#else
    (void)slot;
    (void)gen;
#endif
    notify_java_state(state_name);
}

#ifdef GST_PLAYER_ONLY
static void notify_java_slot_first_frame(int slot, uint32_t gen) {
    if (gstreamer_bridge_class == NULL) return;
    JNIEnv *env = get_jni_env();
    if (env == NULL) return;
    if (on_native_slot_first_frame_mid != NULL) {
        (*env)->CallStaticVoidMethod(env, gstreamer_bridge_class, on_native_slot_first_frame_mid,
            (jint)slot, (jlong)gen);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        return;
    }
    if (on_native_first_frame_mid != NULL) {
        (*env)->CallStaticVoidMethod(env, gstreamer_bridge_class, on_native_first_frame_mid);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
    }
}

static GstElement *find_sink_with_stats_in_bin(GstBin *bin, gboolean video_only) {
    if (bin == NULL) return NULL;
    GstElement *found = NULL;
    GstIterator *it = gst_bin_iterate_recurse(bin);
    GValue item = G_VALUE_INIT;
    int resyncs = 0;
    while (found == NULL) {
        GstIteratorResult res = gst_iterator_next(it, &item);
        if (res == GST_ITERATOR_OK) {
            GstElement *elem = GST_ELEMENT(g_value_get_object(&item));
            if (elem != NULL &&
                g_object_class_find_property(G_OBJECT_GET_CLASS(elem), "stats") != NULL) {
                gboolean match = TRUE;
                if (video_only) {
                    GstElementFactory *factory = gst_element_get_factory(elem);
                    const gchar *klass = factory ? gst_element_factory_get_klass(factory) : NULL;
                    match = (klass != NULL && strstr(klass, "Sink") != NULL && strstr(klass, "Video") != NULL);
                }
                if (match) {
                    found = GST_ELEMENT(gst_object_ref(elem));
                }
            }
            g_value_unset(&item);
        } else if (res == GST_ITERATOR_RESYNC && resyncs++ < 5) {
            gst_iterator_resync(it);
        } else {
            break;
        }
    }
    gst_iterator_free(it);
    return found;
}

static GstElement *find_video_sink_element(GstElement *pipe) {
    if (pipe == NULL || !GST_IS_BIN(pipe)) return NULL;

    GstElement *overlay = gst_bin_get_by_interface(GST_BIN(pipe), GST_TYPE_VIDEO_OVERLAY);
    if (overlay != NULL) {
        if (g_object_class_find_property(G_OBJECT_GET_CLASS(overlay), "stats") != NULL) {
            return overlay;
        }
        if (GST_IS_BIN(overlay)) {
            GstElement *inner = find_sink_with_stats_in_bin(GST_BIN(overlay), FALSE);
            if (inner != NULL) {
                gst_object_unref(overlay);
                return inner;
            }
        }
    }

    GstElement *video_sink = find_sink_with_stats_in_bin(GST_BIN(pipe), TRUE);
    if (video_sink != NULL) {
        if (overlay != NULL) gst_object_unref(overlay);
        return video_sink;
    }

    if (overlay != NULL) {
        return overlay;
    }

    return find_sink_with_stats_in_bin(GST_BIN(pipe), FALSE);
}

static void log_pipeline_latency(int slot, GstElement *pipe, uint32_t gen) {
    if (pipe == NULL) return;
    PlayerSlot *s = &player_slots[slot];
    GstQuery *q = gst_query_new_latency();
    if (gst_element_query(pipe, q)) {
        gboolean live = FALSE;
        GstClockTime min_lat = 0;
        GstClockTime max_lat = GST_CLOCK_TIME_NONE;
        gst_query_parse_latency(q, &live, &min_lat, &max_lat);

        guint64 min_ms = GST_CLOCK_TIME_IS_VALID(min_lat) ? GST_TIME_AS_MSECONDS(min_lat) : 0;
        gboolean has_max = GST_CLOCK_TIME_IS_VALID(max_lat);
        guint64 max_ms = has_max ? GST_TIME_AS_MSECONDS(max_lat) : 0;

        gboolean duplicate = (gen == s->last_latency_log_gen &&
            live == s->last_latency_log_live &&
            min_ms == s->last_latency_log_min_ms &&
            has_max == s->last_latency_log_has_max &&
            (!has_max || max_ms == s->last_latency_log_max_ms));

        if (!duplicate) {
            s->last_latency_log_gen = gen;
            s->last_latency_log_live = live;
            s->last_latency_log_min_ms = min_ms;
            s->last_latency_log_has_max = has_max;
            s->last_latency_log_max_ms = max_ms;

            gchar *msg = has_max
                ? g_strdup_printf("[LATENCY] live=%s | min=%" G_GUINT64_FORMAT "ms | max=%" G_GUINT64_FORMAT "ms",
                    live ? "yes" : "no", min_ms, max_ms)
                : g_strdup_printf("[LATENCY] live=%s | min=%" G_GUINT64_FORMAT "ms | max=unlimited",
                    live ? "yes" : "no", min_ms);
            LOGI("%s", msg);
            notify_java_slot_message(slot, gen, msg, FALSE);
            g_free(msg);
        }
    }
    gst_query_unref(q);
}

static void log_negotiated_video_and_decoders(int slot, GstElement *pipe, uint32_t gen) {
    if (pipe == NULL || !GST_IS_BIN(pipe)) return;

    /* 1. Negotiated video caps & concrete sink */
    GstElement *sink = find_video_sink_element(pipe);
    if (sink != NULL) {
        GstElementFactory *sink_factory = gst_element_get_factory(sink);
        const gchar *sink_name = sink_factory
            ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(sink_factory))
            : GST_OBJECT_NAME(sink);

        GstPad *sink_pad = gst_element_get_static_pad(sink, "sink");
        GstCaps *caps = sink_pad ? gst_pad_get_current_caps(sink_pad) : NULL;
        if (caps != NULL && gst_caps_get_size(caps) > 0) {
            const GstStructure *s = gst_caps_get_structure(caps, 0);
            gint width = 0, height = 0;
            gint fps_n = 0, fps_d = 1;
            gst_structure_get_int(s, "width", &width);
            gst_structure_get_int(s, "height", &height);
            gboolean has_fps = gst_structure_get_fraction(s, "framerate", &fps_n, &fps_d);
            const gchar *fmt = gst_structure_get_string(s, "format");

            gchar fps_buf[32];
            if (has_fps && fps_d > 0 && fps_n > 0) {
                if ((fps_n % fps_d) == 0) {
                    g_snprintf(fps_buf, sizeof(fps_buf), "%dfps", fps_n / fps_d);
                } else {
                    g_snprintf(fps_buf, sizeof(fps_buf), "%.2ffps", (double)fps_n / (double)fps_d);
                }
            } else {
                g_snprintf(fps_buf, sizeof(fps_buf), "VFR");
            }

            const GstCapsFeatures *features = gst_caps_get_features(caps, 0);
            gchar *feat_str = NULL;
            if (features != NULL &&
                !gst_caps_features_is_equal(features, GST_CAPS_FEATURES_MEMORY_SYSTEM_MEMORY)) {
                feat_str = gst_caps_features_to_string(features);
            }

            gchar *video_msg = NULL;
            if (feat_str != NULL && strlen(feat_str) > 0) {
                video_msg = g_strdup_printf("[VIDEO] %dx%d @ %s | format=%s (%s) | sink=%s",
                    width, height, fps_buf, fmt ? fmt : "unknown", feat_str,
                    sink_name ? sink_name : "unknown");
            } else {
                video_msg = g_strdup_printf("[VIDEO] %dx%d @ %s | format=%s | sink=%s",
                    width, height, fps_buf, fmt ? fmt : "unknown",
                    sink_name ? sink_name : "unknown");
            }
            LOGI("%s", video_msg);
            notify_java_slot_message(slot, gen, video_msg, FALSE);
            g_free(video_msg);
            if (feat_str != NULL) g_free(feat_str);
        } else {
            gchar *video_msg = g_strdup_printf("[VIDEO] sink=%s", sink_name ? sink_name : "unknown");
            LOGI("%s", video_msg);
            notify_java_slot_message(slot, gen, video_msg, FALSE);
            g_free(video_msg);
        }
        if (caps != NULL) gst_caps_unref(caps);
        if (sink_pad != NULL) gst_object_unref(sink_pad);
        gst_object_unref(sink);
    }

    /* 2. Active decoder(s) chosen by decodebin / pipeline */
    GString *dec_list = g_string_new("");
    GstIterator *it = gst_bin_iterate_recurse(GST_BIN(pipe));
    GValue item = G_VALUE_INIT;
    int resyncs = 0;
    while (TRUE) {
        GstIteratorResult res = gst_iterator_next(it, &item);
        if (res == GST_ITERATOR_OK) {
            GstElement *elem = GST_ELEMENT(g_value_get_object(&item));
            GstElementFactory *factory = elem ? gst_element_get_factory(elem) : NULL;
            const gchar *klass = factory ? gst_element_factory_get_klass(factory) : NULL;
            const gchar *fname = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : NULL;
            if (klass != NULL && fname != NULL &&
                strstr(klass, "Decoder") != NULL &&
                strstr(klass, "Bin") == NULL) {
                gboolean is_hw = g_str_has_prefix(fname, "amcviddec") ||
                    g_str_has_prefix(fname, "amcvideo") ||
                    g_str_has_prefix(fname, "amcauddec") ||
                    (strstr(klass, "Hardware") != NULL);
                if (dec_list->len > 0) {
                    g_string_append(dec_list, ", ");
                }
                g_string_append_printf(dec_list, "%s (%s)", fname, is_hw ? "HW" : "SW");
            }
            g_value_unset(&item);
        } else if (res == GST_ITERATOR_RESYNC && resyncs++ < 5) {
            g_string_truncate(dec_list, 0);
            gst_iterator_resync(it);
        } else {
            break;
        }
    }
    gst_iterator_free(it);

    gchar *dec_msg = (dec_list->len > 0)
        ? g_strdup_printf("[DECODER] %s", dec_list->str)
        : g_strdup("[DECODER] none (raw/uncompressed source)");
    LOGI("%s", dec_msg);
    notify_java_slot_message(slot, gen, dec_msg, FALSE);
    g_free(dec_msg);
    g_string_free(dec_list, TRUE);

    /* 3. Reported live pipeline latency */
    log_pipeline_latency(slot, pipe, gen);
}

static gboolean notify_first_frame_idle_cb(gpointer user_data) {
    int slot = unpack_slot(user_data);
    uint32_t gen = unpack_gen(user_data);
    PlayerSlot *s = &player_slots[slot];
    if (gen == __atomic_load_n(&s->active_pipeline_gen, __ATOMIC_ACQUIRE)) {
        LOGI("First video frame reached sink (slot=%d, gen=%u)", slot, gen);
        notify_java_slot_first_frame(slot, gen);

        pthread_mutex_lock(&s->pipeline_mutex);
        GstElement *pipe = (s->current_pipeline != NULL && s->active_pipeline_gen == gen)
            ? GST_ELEMENT(gst_object_ref(s->current_pipeline))
            : NULL;
        pthread_mutex_unlock(&s->pipeline_mutex);

        if (pipe != NULL) {
            log_negotiated_video_and_decoders(slot, pipe, gen);
            gst_object_unref(pipe);
        }
    }
    return G_SOURCE_REMOVE;
}

static GstPadProbeReturn first_frame_probe_cb(GstPad *pad, GstPadProbeInfo *info, gpointer user_data) {
    int slot = unpack_slot(user_data);
    uint32_t probe_gen = unpack_gen(user_data);
    PlayerSlot *s = &player_slots[slot];
    if (probe_gen == __atomic_load_n(&s->active_pipeline_gen, __ATOMIC_ACQUIRE)) {
        if (__atomic_exchange_n(&s->first_frame_sent, 1, __ATOMIC_ACQ_REL) == 0) {
            if (gst_main_context != NULL) {
                g_main_context_invoke(gst_main_context, notify_first_frame_idle_cb, user_data);
            }
        }
    }
    /* One-shot probe: immediately remove after first frame for zero ongoing latency overhead */
    return GST_PAD_PROBE_REMOVE;
}

static void attach_first_frame_probe_to_element(GstElement *elem, int slot, uint32_t gen) {
    if (elem == NULL) return;
    GstPad *sink_pad = gst_element_get_static_pad(elem, "sink");
    if (sink_pad != NULL) {
        gst_pad_add_probe(sink_pad, GST_PAD_PROBE_TYPE_BUFFER,
            first_frame_probe_cb, pack_slot_gen(slot, gen), NULL);
        gst_object_unref(sink_pad);
    }
}

static void attach_first_frame_probes_to_sinks(GstElement *pipeline, int slot, uint32_t gen) {
    if (pipeline == NULL || !GST_IS_BIN(pipeline)) return;
    GstIterator *it = gst_bin_iterate_sinks(GST_BIN(pipeline));
    GValue item = G_VALUE_INIT;
    while (gst_iterator_next(it, &item) == GST_ITERATOR_OK) {
        GstElement *sink = GST_ELEMENT(g_value_get_object(&item));
        GstElementFactory *factory = sink ? gst_element_get_factory(sink) : NULL;
        const gchar *klass = factory ? gst_element_factory_get_klass(factory) : NULL;
        if (klass == NULL || strstr(klass, "Audio") == NULL) {
            attach_first_frame_probe_to_element(sink, slot, gen);
        }
        g_value_unset(&item);
    }
    gst_iterator_free(it);
}
#endif

#ifndef GST_PLAYER_ONLY
/*
 * GStreamer native debug log function -> routes GStreamer internal diagnostics directly to UI terminal
 */
static void gst_native_log_handler(GstDebugCategory *category, GstDebugLevel level,
    const gchar *file, const gchar *function, gint line,
    GObject *object, GstDebugMessage *message, gpointer user_data) {
    if (level <= current_debug_level) {
        const gchar *cat_name = category ? gst_debug_category_get_name(category) : "gst";
        const gchar *msg_text = message ? gst_debug_message_get(message) : NULL;
        if (msg_text != NULL && strlen(msg_text) > 0) {
            /* Filter out noisy GLib context spam unless TRACE level */
            if (current_debug_level < GST_LEVEL_LOG) {
                if (strstr(msg_text, "g_main_context") != NULL || strstr(msg_text, "g_source") != NULL) {
                    return;
                }
            }
            gchar *full_msg = g_strdup_printf("[%s] %s", cat_name ? cat_name : "gst", msg_text);
            LOGI("[GST-LOG] %s", full_msg);
            notify_java_message(full_msg, (level <= GST_LEVEL_WARNING));
            g_free(full_msg);
        }
    }
}
#endif

/*
 * Prevent tcpclientsrc from hanging indefinitely (~127s OS SYN timeout) when user omitted timeout=
 */
static void configure_default_network_timeouts(int slot, uint32_t gen, GstElement *pipeline) {
    if (pipeline == NULL || !GST_IS_BIN(pipeline)) return;
    GstIterator *it = gst_bin_iterate_recurse(GST_BIN(pipeline));
    GValue item = G_VALUE_INIT;
    while (gst_iterator_next(it, &item) == GST_ITERATOR_OK) {
        GstElement *elem = GST_ELEMENT(g_value_get_object(&item));
        GstElementFactory *factory = elem ? gst_element_get_factory(elem) : NULL;
        const gchar *fname = factory ? gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory)) : NULL;
        if (fname != NULL && strcmp(fname, "tcpclientsrc") == 0) {
            guint timeout_sec = 0;
            g_object_get(G_OBJECT(elem), "timeout", &timeout_sec, NULL);
            if (timeout_sec == 0) {
                g_object_set(G_OBJECT(elem), "timeout", (guint)5, NULL);
                LOGI("Applied default 5s connect timeout to tcpclientsrc");
#ifdef GST_PLAYER_ONLY
                notify_java_slot_message(slot, gen, "[NET] tcpclientsrc timeout not set -> applied default 5s", FALSE);
#else
                (void)slot;
                (void)gen;
#endif
            }
        }
        g_value_unset(&item);
    }
    gst_iterator_free(it);
}

/*
 * Detached async teardown for pipelines that were still blocked in set_state(PLAYING)
 */
typedef struct {
    GstElement *pipeline;
    GstBus *bus;
} AsyncTeardownArgs;

static void *async_teardown_entry(void *arg) {
    AsyncTeardownArgs *td = (AsyncTeardownArgs *)arg;
    if (td != NULL) {
        if (td->pipeline != NULL) {
            gst_element_set_state(td->pipeline, GST_STATE_NULL);
            gst_object_unref(td->pipeline);
        }
        if (td->bus != NULL) {
            gst_object_unref(td->bus);
        }
        g_free(td);
    }
    return NULL;
}

static void teardown_pipeline_async(GstElement *pipe, GstBus *bus) {
    if (pipe == NULL && bus == NULL) return;
    AsyncTeardownArgs *td = g_new0(AsyncTeardownArgs, 1);
    td->pipeline = pipe;
    td->bus = bus;
    pthread_t th;
    if (pthread_create(&th, NULL, async_teardown_entry, td) == 0) {
        pthread_detach(th);
    } else {
        async_teardown_entry(td);
    }
}

/*
 * Bus sync handler to capture 'prepare-window-handle' messages
 * and automatically bind the ANativeWindow to the video sink.
 * CRITICAL: MUST ONLY lock window_mutex (NEVER pipeline_mutex) to avoid self-deadlock.
 */
static GstBusSyncReply bus_sync_handler(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (gst_is_video_overlay_prepare_window_handle_message(msg)) {
        int slot = unpack_slot(user_data);
        uint32_t msg_gen = unpack_gen(user_data);
        PlayerSlot *s = &player_slots[slot];
        if (msg_gen != 0 && msg_gen != __atomic_load_n(&s->active_pipeline_gen, __ATOMIC_ACQUIRE)) {
            gst_message_unref(msg);
            return GST_BUS_DROP;
        }
        GstVideoOverlay *overlay = GST_VIDEO_OVERLAY(GST_MESSAGE_SRC(msg));
        pthread_mutex_lock(&s->window_mutex);
        if (s->current_native_window != NULL) {
            LOGI("bus_sync_handler[slot=%d]: binding ANativeWindow %p to overlay sink", slot, s->current_native_window);
            gst_video_overlay_set_window_handle(overlay, (guintptr)s->current_native_window);
        } else {
            LOGW("bus_sync_handler[slot=%d]: prepare-window-handle received but native_window is NULL", slot);
        }
        pthread_mutex_unlock(&s->window_mutex);
#ifdef GST_PLAYER_ONLY
        attach_first_frame_probe_to_element(GST_ELEMENT(GST_MESSAGE_SRC(msg)), slot, msg_gen);
#endif
        gst_message_unref(msg);
        return GST_BUS_DROP;
    }
    return GST_BUS_PASS;
}

/*
 * Asynchronous bus message callbacks
 */
static gboolean is_stale_callback(gpointer user_data) {
    int slot = unpack_slot(user_data);
    uint32_t cb_gen = unpack_gen(user_data);
    if (cb_gen == 0) return FALSE;
    return cb_gen != __atomic_load_n(&player_slots[slot].active_pipeline_gen, __ATOMIC_ACQUIRE);
}

static void error_cb(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (is_stale_callback(user_data)) return;
    int slot = unpack_slot(user_data);
    uint32_t gen = unpack_gen(user_data);
    GError *err = NULL;
    gchar *debug_info = NULL;
    gst_message_parse_error(msg, &err, &debug_info);
    gchar *msg_str = g_strdup_printf("ERROR [%s]: %s (%s)",
        GST_OBJECT_NAME(msg->src), err ? err->message : "unknown", debug_info ? debug_info : "no debug");
    LOGE("%s", msg_str);
    notify_java_slot_message(slot, gen, msg_str, TRUE);
    g_free(msg_str);
    if (err) g_error_free(err);
    if (debug_info) g_free(debug_info);
}

static void warning_cb(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (is_stale_callback(user_data)) return;
    int slot = unpack_slot(user_data);
    uint32_t gen = unpack_gen(user_data);
    GError *err = NULL;
    gchar *debug_info = NULL;
    gst_message_parse_warning(msg, &err, &debug_info);
    gchar *msg_str = g_strdup_printf("WARNING [%s]: %s (%s)",
        GST_OBJECT_NAME(msg->src), err ? err->message : "unknown", debug_info ? debug_info : "no debug");
    LOGW("%s", msg_str);
    notify_java_slot_message(slot, gen, msg_str, FALSE);
    g_free(msg_str);
    if (err) g_error_free(err);
    if (debug_info) g_free(debug_info);
}

#ifndef GST_PLAYER_ONLY
static void info_cb(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (is_stale_callback(user_data)) return;
    GError *err = NULL;
    gchar *debug_info = NULL;
    gst_message_parse_info(msg, &err, &debug_info);
    gchar *msg_str = g_strdup_printf("INFO [%s]: %s (%s)",
        GST_OBJECT_NAME(msg->src), err ? err->message : "unknown", debug_info ? debug_info : "no debug");
    LOGI("%s", msg_str);
    notify_java_message(msg_str, FALSE);
    g_free(msg_str);
    if (err) g_error_free(err);
    if (debug_info) g_free(debug_info);
}
#endif

static void buffering_cb(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (is_stale_callback(user_data)) return;
    int slot = unpack_slot(user_data);
    uint32_t gen = unpack_gen(user_data);
    gint percent = 0;
    gst_message_parse_buffering(msg, &percent);
    gchar *msg_str = g_strdup_printf("Buffering: %d%%", percent);
    LOGI("%s", msg_str);
    notify_java_slot_message(slot, gen, msg_str, FALSE);
    g_free(msg_str);
}

static void state_changed_cb(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (is_stale_callback(user_data)) return;
    int slot = unpack_slot(user_data);
    uint32_t gen = unpack_gen(user_data);
    PlayerSlot *s = &player_slots[slot];
    pthread_mutex_lock(&s->pipeline_mutex);
    gboolean is_current = (s->current_pipeline != NULL && GST_MESSAGE_SRC(msg) == GST_OBJECT(s->current_pipeline));
    pthread_mutex_unlock(&s->pipeline_mutex);

    if (is_current) {
        GstState old_s, new_s, pend_s;
        gst_message_parse_state_changed(msg, &old_s, &new_s, &pend_s);
        const gchar *old_name = gst_element_state_get_name(old_s);
        const gchar *new_name = gst_element_state_get_name(new_s);
        const gchar *pend_name = gst_element_state_get_name(pend_s);
        LOGI("Pipeline[slot=%d] state changed from %s to %s (pending: %s)", slot, old_name, new_name, pend_name);
#ifdef GST_PLAYER_ONLY
        gchar *state_log = (pend_s != GST_STATE_VOID_PENDING)
            ? g_strdup_printf("STATE: %s -> %s (pending: %s)", old_name, new_name, pend_name)
            : g_strdup_printf("STATE: %s -> %s", old_name, new_name);
        notify_java_slot_message(slot, gen, state_log, FALSE);
        g_free(state_log);
#endif
        notify_java_slot_state(slot, gen, new_name);
    }
}

static void eos_cb(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (is_stale_callback(user_data)) return;
    int slot = unpack_slot(user_data);
    uint32_t gen = unpack_gen(user_data);
    LOGI("Pipeline[slot=%d] reached end-of-stream (EOS)", slot);
    notify_java_slot_message(slot, gen, "End of stream reached (EOS)", FALSE);
    notify_java_slot_state(slot, gen, "NULL");
}

#ifdef GST_PLAYER_ONLY
static void latency_cb(GstBus *bus, GstMessage *msg, gpointer user_data) {
    if (is_stale_callback(user_data)) return;
    int slot = unpack_slot(user_data);
    uint32_t gen = unpack_gen(user_data);
    PlayerSlot *s = &player_slots[slot];

    pthread_mutex_lock(&s->pipeline_mutex);
    GstElement *pipe = (s->current_pipeline != NULL && s->active_pipeline_gen == gen)
        ? GST_ELEMENT(gst_object_ref(s->current_pipeline))
        : NULL;
    pthread_mutex_unlock(&s->pipeline_mutex);

    if (pipe != NULL) {
        gst_bin_recalculate_latency(GST_BIN(pipe));
        log_pipeline_latency(slot, pipe, gen);
        gst_object_unref(pipe);
    }
}
#endif

/*
 * Worker thread routine running GLib GMainLoop
 */
static void *gst_worker_entry(void *arg) {
    gst_main_context = g_main_context_new();
    g_main_context_push_thread_default(gst_main_context);
    gst_main_loop = g_main_loop_new(gst_main_context, FALSE);
    worker_thread_running = TRUE;
    LOGI("GStreamer GLib main loop worker thread running");

    g_main_loop_run(gst_main_loop);

    LOGI("GStreamer GLib main loop worker thread exiting");
    g_main_loop_unref(gst_main_loop);
    gst_main_loop = NULL;
    g_main_context_pop_thread_default(gst_main_context);
    g_main_context_unref(gst_main_context);
    gst_main_context = NULL;
    worker_thread_running = FALSE;
    return NULL;
}

static void ensure_worker_thread(void) {
    if (!worker_thread_running) {
        pthread_create(&gst_worker_thread, NULL, gst_worker_entry, NULL);
        int attempts = 0;
        while (!worker_thread_running && attempts++ < 50) {
            usleep(10000); /* wait up to 500ms */
        }
    }
}

/*
 * Set dynamic GStreamer debug log level (2=WARN, 3=INFO, 4=INFO_VERBOSE, 5=DEBUG, 6=LOG)
 */
JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeSetDebugLevel(JNIEnv *env, jobject thiz, jint level) {
    current_debug_level = (GstDebugLevel)level;
    gst_debug_set_default_threshold((GstDebugLevel)level);
    LOGI("Native GStreamer log threshold updated to level %d", level);
    gchar *msg = g_strdup_printf("GStreamer native debug verbosity set to level %d", level);
    notify_java_message(msg, FALSE);
    g_free(msg);
}

/*
 * Tutorial 1: Version query
 */
JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeGetGStreamerInfo(JNIEnv *env, jobject thiz) {
    char *version_utf8 = gst_version_string();
    if (version_utf8 == NULL) {
        return (*env)->NewStringUTF(env, "GStreamer (unknown version)");
    }
    jstring result = (*env)->NewStringUTF(env, version_utf8);
    g_free(version_utf8);
    return result;
}

/*
 * Tutorial 1: Initialization check
 */
JNIEXPORT jboolean JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeCheckGStreamerInit(JNIEnv *env, jobject thiz) {
    GError *error = NULL;
    gboolean is_initialized = gst_init_check(NULL, NULL, &error);
    if (error != NULL) {
        LOGE("GStreamer init error: %s", error->message);
        g_error_free(error);
        return JNI_FALSE;
    }
    
#ifndef GST_PLAYER_ONLY
    /* Enable GStreamer native debug log routing to UI terminal */
    gst_debug_remove_log_function(NULL);
    gst_debug_add_log_function((GstLogFunction)gst_native_log_handler, NULL, NULL);
    gst_debug_set_default_threshold(current_debug_level);
#else
    gst_debug_set_default_threshold(GST_LEVEL_NONE);
#endif

    ensure_worker_thread();
    return is_initialized ? JNI_TRUE : JNI_FALSE;
}

/*
 * Tutorial 3: Attach Android Surface to GStreamer slot
 */
static void set_surface_for_slot_internal(JNIEnv *env, int slot, jobject surface) {
    PlayerSlot *s = &player_slots[slot];
    ANativeWindow *new_win = NULL;
    if (surface != NULL) {
        new_win = ANativeWindow_fromSurface(env, surface);
        LOGI("ANativeWindow_fromSurface[slot=%d] returned: %p", slot, new_win);
    }

    pthread_mutex_lock(&s->window_mutex);
    if (s->current_native_window != NULL) {
        ANativeWindow_release(s->current_native_window);
    }
    s->current_native_window = new_win;
    ANativeWindow *active_win = s->current_native_window;
    if (active_win != NULL) {
        ANativeWindow_acquire(active_win);
    }
    pthread_mutex_unlock(&s->window_mutex);

    pthread_mutex_lock(&s->pipeline_mutex);
    GstElement *pipe = NULL;
    if (s->current_pipeline != NULL && !s->active_start_in_progress && active_win != NULL) {
        pipe = GST_ELEMENT(gst_object_ref(s->current_pipeline));
    }
    pthread_mutex_unlock(&s->pipeline_mutex);

    if (pipe != NULL) {
        GstElement *overlay = gst_bin_get_by_interface(GST_BIN(pipe), GST_TYPE_VIDEO_OVERLAY);
        if (overlay != NULL) {
            LOGI("Binding active window %p to overlay[slot=%d]", active_win, slot);
            gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(overlay), (guintptr)active_win);
            gst_video_overlay_expose(GST_VIDEO_OVERLAY(overlay));
            gst_object_unref(overlay);
        }
        gst_object_unref(pipe);
    }

    if (active_win != NULL) {
        ANativeWindow_release(active_win);
    }
}

JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeSetSurface(JNIEnv *env, jobject thiz, jobject surface) {
    set_surface_for_slot_internal(env, 0, surface);
}

#ifdef GST_PLAYER_ONLY
JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeSetSurfaceForSlot(JNIEnv *env, jobject thiz, jint slot, jobject surface) {
    set_surface_for_slot_internal(env, sanitize_slot(slot), surface);
}
#endif

/*
 * Tutorial 3: Detach Android Surface from GStreamer slot
 */
static void clear_surface_for_slot_internal(int slot) {
    PlayerSlot *s = &player_slots[slot];
    pthread_mutex_lock(&s->pipeline_mutex);
    GstElement *pipe = NULL;
    if (s->current_pipeline != NULL && !s->active_start_in_progress) {
        pipe = GST_ELEMENT(gst_object_ref(s->current_pipeline));
    }
    pthread_mutex_unlock(&s->pipeline_mutex);

    if (pipe != NULL) {
        GstElement *overlay = gst_bin_get_by_interface(GST_BIN(pipe), GST_TYPE_VIDEO_OVERLAY);
        if (overlay != NULL) {
            gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(overlay), (guintptr)NULL);
            gst_object_unref(overlay);
        }
        gst_object_unref(pipe);
    }

    pthread_mutex_lock(&s->window_mutex);
    if (s->current_native_window != NULL) {
        ANativeWindow_release(s->current_native_window);
        s->current_native_window = NULL;
        LOGI("Native window[slot=%d] cleared and released", slot);
    }
    pthread_mutex_unlock(&s->window_mutex);
}

JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeClearSurface(JNIEnv *env, jobject thiz) {
    clear_surface_for_slot_internal(0);
}

#ifdef GST_PLAYER_ONLY
JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeClearSurfaceForSlot(JNIEnv *env, jobject thiz, jint slot) {
    clear_surface_for_slot_internal(sanitize_slot(slot));
}
#endif

#ifndef GST_PLAYER_ONLY
static GstElement *active_app_src = NULL;
#endif

static void stop_pipeline_internal(int slot, uint32_t request_gen, gboolean use_explicit_gen) {
    PlayerSlot *s = &player_slots[slot];
    GstElement *old_pipe = NULL;
    GstBus *old_bus = NULL;
    GSource *old_source = NULL;
    gboolean was_starting = FALSE;
    gboolean accepted = FALSE;

    request_gen = sanitize_gen(request_gen);

    pthread_mutex_lock(&s->pipeline_mutex);
    if (!use_explicit_gen) {
        s->latest_pipeline_gen = sanitize_gen(s->latest_pipeline_gen + 1);
        if (s->latest_pipeline_gen == 0) s->latest_pipeline_gen = 1;
        request_gen = s->latest_pipeline_gen;
        accepted = TRUE;
    } else if (request_gen >= s->latest_pipeline_gen) {
        s->latest_pipeline_gen = request_gen;
        accepted = TRUE;
    }

    if (accepted) {
        __atomic_store_n(&s->active_pipeline_gen, request_gen, __ATOMIC_RELEASE);
        __atomic_store_n(&s->first_frame_sent, 0, __ATOMIC_RELEASE);
#ifndef GST_PLAYER_ONLY
        if (slot == 0) {
            active_app_src = NULL;
        }
#endif
        old_pipe = s->current_pipeline;
        old_bus = s->current_bus;
        old_source = s->current_bus_source;
        was_starting = s->active_start_in_progress;

        s->current_pipeline = NULL;
        s->current_bus = NULL;
        s->current_bus_source = NULL;
        s->active_start_in_progress = FALSE;
    }
    pthread_mutex_unlock(&s->pipeline_mutex);

    if (!accepted) {
        return;
    }

    if (old_source != NULL) {
        g_source_destroy(old_source);
        g_source_unref(old_source);
    }
    if (old_bus != NULL) {
        gst_bus_set_sync_handler(old_bus, NULL, NULL, NULL);
    }

    if (old_pipe != NULL) {
        if (was_starting) {
            LOGI("Detaching blocked starting pipeline[slot=%d] asynchronously...", slot);
            teardown_pipeline_async(old_pipe, old_bus);
        } else {
            LOGI("Stopping pipeline[slot=%d] to GST_STATE_NULL...", slot);
            gst_element_set_state(old_pipe, GST_STATE_NULL);
            if (old_bus != NULL) {
                gst_object_unref(old_bus);
            }
            gst_object_unref(old_pipe);
            LOGI("Pipeline[slot=%d] stopped successfully", slot);
        }
    } else if (old_bus != NULL) {
        gst_object_unref(old_bus);
    }

    if (request_gen == __atomic_load_n(&s->active_pipeline_gen, __ATOMIC_ACQUIRE)) {
        notify_java_slot_state(slot, request_gen, "NULL");
    }
}

/*
 * Tutorial 2 & 3: Stop active pipeline
 */
JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStopPipeline(JNIEnv *env, jobject thiz) {
    stop_pipeline_internal(0, 0, FALSE);
}

#ifdef GST_PLAYER_ONLY
JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStopPipelineWithGen(JNIEnv *env, jobject thiz, jlong gen) {
    stop_pipeline_internal(0, (uint32_t)gen, TRUE);
}

JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStopPipelineForSlot(JNIEnv *env, jobject thiz, jint slot, jlong gen) {
    stop_pipeline_internal(sanitize_slot(slot), (uint32_t)gen, TRUE);
}
#endif

static jstring start_pipeline_internal(JNIEnv *env, int slot, jstring pipeline_desc, uint32_t request_gen, gboolean use_explicit_gen) {
    const char *desc = (*env)->GetStringUTFChars(env, pipeline_desc, NULL);
    if (desc == NULL || strlen(desc) == 0) {
        if (desc != NULL) (*env)->ReleaseStringUTFChars(env, pipeline_desc, desc);
        return (*env)->NewStringUTF(env, "Pipeline description cannot be empty");
    }
    gchar *desc_copy = g_strdup(desc);
    (*env)->ReleaseStringUTFChars(env, pipeline_desc, desc);

    ensure_worker_thread();

    PlayerSlot *s = &player_slots[slot];
    GstElement *old_pipe = NULL;
    GstBus *old_bus = NULL;
    GSource *old_source = NULL;
    gboolean old_was_starting = FALSE;
    uint32_t gen = 0;

    request_gen = sanitize_gen(request_gen);

    pthread_mutex_lock(&s->pipeline_mutex);
    if (!use_explicit_gen) {
        s->latest_pipeline_gen = sanitize_gen(s->latest_pipeline_gen + 1);
        if (s->latest_pipeline_gen == 0) s->latest_pipeline_gen = 1;
        gen = s->latest_pipeline_gen;
    } else if (request_gen < s->latest_pipeline_gen) {
        pthread_mutex_unlock(&s->pipeline_mutex);
        g_free(desc_copy);
        return NULL; /* Superseded before start */
    } else {
        s->latest_pipeline_gen = request_gen;
        gen = request_gen;
    }

    __atomic_store_n(&s->active_pipeline_gen, gen, __ATOMIC_RELEASE);
    __atomic_store_n(&s->first_frame_sent, 0, __ATOMIC_RELEASE);
#ifndef GST_PLAYER_ONLY
    if (slot == 0) {
        active_app_src = NULL;
    }
#endif
    old_pipe = s->current_pipeline;
    old_bus = s->current_bus;
    old_source = s->current_bus_source;
    old_was_starting = s->active_start_in_progress;

    s->current_pipeline = NULL;
    s->current_bus = NULL;
    s->current_bus_source = NULL;
    s->active_start_in_progress = FALSE;
    pthread_mutex_unlock(&s->pipeline_mutex);

    /* Clean up previous pipeline outside pipeline_mutex */
    if (old_source != NULL) {
        g_source_destroy(old_source);
        g_source_unref(old_source);
    }
    if (old_bus != NULL) {
        gst_bus_set_sync_handler(old_bus, NULL, NULL, NULL);
    }
    if (old_pipe != NULL) {
        if (old_was_starting) {
            LOGI("Detaching previous blocked pipeline[slot=%d] asynchronously...", slot);
            teardown_pipeline_async(old_pipe, old_bus);
        } else {
            LOGI("Cleaning up previous pipeline[slot=%d]...", slot);
            gst_element_set_state(old_pipe, GST_STATE_NULL);
            if (old_bus != NULL) {
                gst_object_unref(old_bus);
            }
            gst_object_unref(old_pipe);
        }
    } else if (old_bus != NULL) {
        gst_object_unref(old_bus);
    }

    LOGI("Parsing pipeline[slot=%d] (gen=%u): %s", slot, gen, desc_copy);
    GError *error = NULL;
    GstElement *new_pipe = gst_parse_launch(desc_copy, &error);
    g_free(desc_copy);

    if (error != NULL) {
        LOGE("gst_parse_launch[slot=%d] error: %s", slot, error->message);
        jstring err_str = (gen == __atomic_load_n(&s->active_pipeline_gen, __ATOMIC_ACQUIRE))
            ? (*env)->NewStringUTF(env, error->message)
            : NULL;
        g_error_free(error);
        if (new_pipe != NULL) {
            gst_object_unref(new_pipe);
        }
        return err_str;
    }

    configure_default_network_timeouts(slot, gen, new_pipe);

    GstBus *new_bus = gst_pipeline_get_bus(GST_PIPELINE(new_pipe));
    GSource *new_source = NULL;
    gpointer cb_tag = pack_slot_gen(slot, gen);

    pthread_mutex_lock(&s->pipeline_mutex);
    if (gen != s->latest_pipeline_gen) {
        pthread_mutex_unlock(&s->pipeline_mutex);
        if (new_bus != NULL) gst_object_unref(new_bus);
        gst_object_unref(new_pipe);
        return NULL; /* Superseded while parsing */
    }

    if (new_bus != NULL) {
        gst_bus_set_sync_handler(new_bus, (GstBusSyncHandler)bus_sync_handler, cb_tag, NULL);

        if (gst_main_context != NULL) {
            new_source = gst_bus_create_watch(new_bus);
            g_source_set_callback(new_source, (GSourceFunc)gst_bus_async_signal_func, NULL, NULL);
            g_source_attach(new_source, gst_main_context);

            g_signal_connect(G_OBJECT(new_bus), "message::error", (GCallback)error_cb, cb_tag);
            g_signal_connect(G_OBJECT(new_bus), "message::warning", (GCallback)warning_cb, cb_tag);
#ifndef GST_PLAYER_ONLY
            g_signal_connect(G_OBJECT(new_bus), "message::info", (GCallback)info_cb, cb_tag);
#endif
            g_signal_connect(G_OBJECT(new_bus), "message::buffering", (GCallback)buffering_cb, cb_tag);
            g_signal_connect(G_OBJECT(new_bus), "message::state-changed", (GCallback)state_changed_cb, cb_tag);
            g_signal_connect(G_OBJECT(new_bus), "message::eos", (GCallback)eos_cb, cb_tag);
#ifdef GST_PLAYER_ONLY
            g_signal_connect(G_OBJECT(new_bus), "message::latency", (GCallback)latency_cb, cb_tag);
#endif
        }
    }

#ifdef GST_PLAYER_ONLY
    attach_first_frame_probes_to_sinks(new_pipe, slot, gen);
#else
    if (slot == 0) {
        /* Check if pipeline contains an appsrc named 'mysource' */
        GstElement *found_src = gst_bin_get_by_name(GST_BIN(new_pipe), "mysource");
        if (found_src != NULL) {
            active_app_src = found_src;
            LOGI("Found appsrc element named 'mysource'");
        } else {
            active_app_src = NULL;
        }
    }
#endif

    s->current_pipeline = new_pipe;
    s->current_bus = new_bus;
    s->current_bus_source = new_source;
    s->active_start_in_progress = TRUE;

    /* Keep local ref while calling gst_element_set_state outside pipeline_mutex */
    gst_object_ref(new_pipe);
    pthread_mutex_unlock(&s->pipeline_mutex);

    /* Set pipeline directly to PLAYING state (outside pipeline_mutex so stop/switch never blocks) */
    GstStateChangeReturn play_ret = gst_element_set_state(new_pipe, GST_STATE_PLAYING);
    LOGI("gst_element_set_state PLAYING (slot=%d, gen=%u) returned: %d", slot, gen, play_ret);

    pthread_mutex_lock(&s->pipeline_mutex);
    if (s->current_pipeline != new_pipe || s->active_pipeline_gen != gen) {
        /* Superseded by stop or newer pipeline while set_state was in progress */
        pthread_mutex_unlock(&s->pipeline_mutex);
        gst_element_set_state(new_pipe, GST_STATE_NULL);
        gst_object_unref(new_pipe);
        return NULL;
    }

    s->active_start_in_progress = FALSE;

    if (play_ret == GST_STATE_CHANGE_FAILURE) {
        LOGE("Failed to transition pipeline[slot=%d] to PLAYING state (gen=%u)", slot, gen);
#ifndef GST_PLAYER_ONLY
        if (slot == 0) {
            active_app_src = NULL;
        }
#endif
        GstBus *fail_bus = s->current_bus;
        GSource *fail_source = s->current_bus_source;
        s->current_pipeline = NULL;
        s->current_bus = NULL;
        s->current_bus_source = NULL;
        pthread_mutex_unlock(&s->pipeline_mutex);

        gchar *detailed_err = NULL;
        if (fail_source != NULL) {
            g_source_destroy(fail_source);
            g_source_unref(fail_source);
        }
        if (fail_bus != NULL) {
            gst_bus_set_sync_handler(fail_bus, NULL, NULL, NULL);
            GstMessage *err_msg = gst_bus_pop_filtered(fail_bus, GST_MESSAGE_ERROR);
            if (err_msg != NULL) {
                GError *gerr = NULL;
                gchar *dbg = NULL;
                gst_message_parse_error(err_msg, &gerr, &dbg);
                detailed_err = g_strdup_printf("ERROR [%s]: %s (%s)",
                    GST_OBJECT_NAME(err_msg->src),
                    gerr ? gerr->message : "unknown",
                    dbg ? dbg : "no debug");
                if (gerr) g_error_free(gerr);
                if (dbg) g_free(dbg);
                gst_message_unref(err_msg);
            }
            gst_object_unref(fail_bus);
        }

        gst_element_set_state(new_pipe, GST_STATE_NULL);
        /* Drop both current_pipeline ref and our local ref */
        gst_object_unref(new_pipe);
        gst_object_unref(new_pipe);

        jstring result = (*env)->NewStringUTF(env,
            detailed_err ? detailed_err : "Failed to transition pipeline to PLAYING state (GST_STATE_CHANGE_FAILURE)");
        if (detailed_err) g_free(detailed_err);
        return result;
    }

    pthread_mutex_unlock(&s->pipeline_mutex);
    /* Drop local ref; current_pipeline retains ownership */
    gst_object_unref(new_pipe);
    return NULL; /* Success */
}

/*
 * Tutorial 2 & 3: Launch custom pipeline from user text
 * Returns NULL on success, or an error description string on failure.
 */
JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStartPipeline(JNIEnv *env, jobject thiz, jstring pipeline_desc) {
    return start_pipeline_internal(env, 0, pipeline_desc, 0, FALSE);
}

#ifdef GST_PLAYER_ONLY
JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStartPipelineWithGen(JNIEnv *env, jobject thiz, jstring pipeline_desc, jlong gen) {
    return start_pipeline_internal(env, 0, pipeline_desc, (uint32_t)gen, TRUE);
}

JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStartPipelineForSlot(JNIEnv *env, jobject thiz, jint slot, jstring pipeline_desc, jlong gen) {
    return start_pipeline_internal(env, sanitize_slot(slot), pipeline_desc, (uint32_t)gen, TRUE);
}

/*
 * Atomic single-SurfaceView handoff:
 * 1. Verify pre-rolled new_slot is still active at new_expected_gen.
 * 2. Synchronously detach & stop old_slot (disconnects its EGL producer from the real SurfaceView).
 * 3. Immediately swap new_slot's GstVideoOverlay from its dummy pre-roll Surface onto real_surface.
 */
JNIEXPORT jboolean JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeCompleteHandoff(
    JNIEnv *env, jobject thiz,
    jint old_slot_j, jlong old_stop_gen_j,
    jint new_slot_j, jlong new_expected_gen_j,
    jobject real_surface) {

    int old_slot = sanitize_slot(old_slot_j);
    int new_slot = sanitize_slot(new_slot_j);
    uint32_t old_stop_gen = sanitize_gen((uint32_t)old_stop_gen_j);
    uint32_t new_expected_gen = sanitize_gen((uint32_t)new_expected_gen_j);

    if (old_slot == new_slot || real_surface == NULL) {
        return JNI_FALSE;
    }

    PlayerSlot *ns = &player_slots[new_slot];
    pthread_mutex_lock(&ns->pipeline_mutex);
    gboolean new_valid = (ns->current_pipeline != NULL && ns->active_pipeline_gen == new_expected_gen);
    pthread_mutex_unlock(&ns->pipeline_mutex);
    if (!new_valid) {
        return JNI_FALSE;
    }

    /* Synchronously release real_surface from old_slot before connecting new_slot */
    clear_surface_for_slot_internal(old_slot);
    stop_pipeline_internal(old_slot, old_stop_gen, TRUE);

    pthread_mutex_lock(&ns->pipeline_mutex);
    GstElement *new_pipe = (ns->current_pipeline != NULL && ns->active_pipeline_gen == new_expected_gen)
        ? GST_ELEMENT(gst_object_ref(ns->current_pipeline))
        : NULL;
    pthread_mutex_unlock(&ns->pipeline_mutex);
    if (new_pipe == NULL) {
        return JNI_FALSE;
    }

    ANativeWindow *new_win = ANativeWindow_fromSurface(env, real_surface);
    if (new_win == NULL) {
        gst_object_unref(new_pipe);
        return JNI_FALSE;
    }

    pthread_mutex_lock(&ns->window_mutex);
    if (ns->current_native_window != NULL) {
        ANativeWindow_release(ns->current_native_window);
    }
    ns->current_native_window = new_win;
    ANativeWindow_acquire(new_win);
    pthread_mutex_unlock(&ns->window_mutex);

    GstElement *overlay = gst_bin_get_by_interface(GST_BIN(new_pipe), GST_TYPE_VIDEO_OVERLAY);
    gboolean rebound = FALSE;
    if (overlay != NULL) {
        LOGI("Handoff: binding real ANativeWindow %p to overlay[slot=%d]", new_win, new_slot);
        gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(overlay), (guintptr)new_win);
        gst_video_overlay_expose(GST_VIDEO_OVERLAY(overlay));
        gst_object_unref(overlay);
        rebound = TRUE;
    } else {
        LOGW("Handoff: no GstVideoOverlay found in pipeline[slot=%d]", new_slot);
    }

    ANativeWindow_release(new_win);
    gst_object_unref(new_pipe);
    return rebound ? JNI_TRUE : JNI_FALSE;
}

/*
 * Always-live dual-slot surface swap:
 * 1. Validate new_slot is active at new_expected_gen and obtain ANativeWindow for real_surface.
 * 2. Rebind old_slot's GstVideoOverlay off real_surface onto old_dummy_surface (releasing BufferQueue producer without stopping old_slot).
 * 3. Rebind new_slot's GstVideoOverlay onto real_surface and trigger expose.
 */
JNIEXPORT jboolean JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeSwapLiveSurfaces(
    JNIEnv *env, jobject thiz,
    jint old_slot_j, jlong old_expected_gen_j, jobject old_dummy_surface,
    jint new_slot_j, jlong new_expected_gen_j, jobject real_surface) {

    int old_slot = sanitize_slot(old_slot_j);
    int new_slot = sanitize_slot(new_slot_j);
    uint32_t old_expected_gen = sanitize_gen((uint32_t)old_expected_gen_j);
    uint32_t new_expected_gen = sanitize_gen((uint32_t)new_expected_gen_j);

    if (old_slot == new_slot || real_surface == NULL) {
        return JNI_FALSE;
    }

    PlayerSlot *ns = &player_slots[new_slot];
    pthread_mutex_lock(&ns->pipeline_mutex);
    GstElement *new_pipe = (ns->current_pipeline != NULL && ns->active_pipeline_gen == new_expected_gen)
        ? GST_ELEMENT(gst_object_ref(ns->current_pipeline))
        : NULL;
    pthread_mutex_unlock(&ns->pipeline_mutex);
    if (new_pipe == NULL) {
        return JNI_FALSE;
    }

    ANativeWindow *new_win = ANativeWindow_fromSurface(env, real_surface);
    if (new_win == NULL) {
        gst_object_unref(new_pipe);
        return JNI_FALSE;
    }

    PlayerSlot *os = &player_slots[old_slot];
    pthread_mutex_lock(&os->pipeline_mutex);
    GstElement *old_pipe = (os->current_pipeline != NULL &&
        (old_expected_gen == 0 || os->active_pipeline_gen == old_expected_gen))
        ? GST_ELEMENT(gst_object_ref(os->current_pipeline))
        : NULL;
    pthread_mutex_unlock(&os->pipeline_mutex);

    ANativeWindow *old_dummy_win = (old_pipe != NULL && old_dummy_surface != NULL)
        ? ANativeWindow_fromSurface(env, old_dummy_surface)
        : NULL;

    if (old_pipe != NULL && old_dummy_win != NULL) {
        pthread_mutex_lock(&os->window_mutex);
        if (os->current_native_window != NULL) {
            ANativeWindow_release(os->current_native_window);
        }
        os->current_native_window = old_dummy_win;
        ANativeWindow_acquire(old_dummy_win);
        pthread_mutex_unlock(&os->window_mutex);

        GstElement *old_overlay = gst_bin_get_by_interface(GST_BIN(old_pipe), GST_TYPE_VIDEO_OVERLAY);
        if (old_overlay != NULL) {
            LOGI("LiveSwap: parking slot %d onto dummy ANativeWindow %p", old_slot, old_dummy_win);
            gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(old_overlay), (guintptr)old_dummy_win);
            gst_object_unref(old_overlay);
        }
        ANativeWindow_release(old_dummy_win);
    } else {
        if (old_dummy_win != NULL) {
            ANativeWindow_release(old_dummy_win);
        }
        clear_surface_for_slot_internal(old_slot);
    }
    if (old_pipe != NULL) {
        gst_object_unref(old_pipe);
    }

    pthread_mutex_lock(&ns->window_mutex);
    if (ns->current_native_window != NULL) {
        ANativeWindow_release(ns->current_native_window);
    }
    ns->current_native_window = new_win;
    ANativeWindow_acquire(new_win);
    pthread_mutex_unlock(&ns->window_mutex);

    GstElement *new_overlay = gst_bin_get_by_interface(GST_BIN(new_pipe), GST_TYPE_VIDEO_OVERLAY);
    gboolean rebound = FALSE;
    if (new_overlay != NULL) {
        LOGI("LiveSwap: binding real ANativeWindow %p to overlay[slot=%d]", new_win, new_slot);
        gst_video_overlay_set_window_handle(GST_VIDEO_OVERLAY(new_overlay), (guintptr)new_win);
        gst_video_overlay_expose(GST_VIDEO_OVERLAY(new_overlay));
        gst_object_unref(new_overlay);
        rebound = TRUE;
    } else {
        LOGW("LiveSwap: no GstVideoOverlay found in pipeline[slot=%d]", new_slot);
    }

    ANativeWindow_release(new_win);
    gst_object_unref(new_pipe);
    return rebound ? JNI_TRUE : JNI_FALSE;
}

/*
 * On-demand 1Hz live stats query (called ONLY while log tray is open -> zero overhead when closed).
 * Returns "hasStats|rendered|dropped|posMs|width|height" or NULL if pipeline is inactive.
 */
static jstring get_live_stats_for_slot_internal(JNIEnv *env, int slot) {
    PlayerSlot *s = &player_slots[slot];
    pthread_mutex_lock(&s->pipeline_mutex);
    GstElement *pipe = (s->current_pipeline != NULL && !s->active_start_in_progress)
        ? GST_ELEMENT(gst_object_ref(s->current_pipeline))
        : NULL;
    pthread_mutex_unlock(&s->pipeline_mutex);

    if (pipe == NULL) {
        return NULL;
    }

    gint64 pos_ns = -1;
    gint64 pos_ms = -1;
    if (gst_element_query_position(pipe, GST_FORMAT_TIME, &pos_ns) && pos_ns >= 0) {
        pos_ms = GST_TIME_AS_MSECONDS(pos_ns);
    }

    gboolean has_stats = FALSE;
    guint64 rendered = 0;
    guint64 dropped = 0;
    gint width = 0;
    gint height = 0;

    GstElement *sink = find_video_sink_element(pipe);
    if (sink != NULL) {
        if (g_object_class_find_property(G_OBJECT_GET_CLASS(sink), "stats") != NULL) {
            GstStructure *stats = NULL;
            g_object_get(G_OBJECT(sink), "stats", &stats, NULL);
            if (stats != NULL) {
                has_stats = gst_structure_get_uint64(stats, "rendered", &rendered);
                gst_structure_get_uint64(stats, "dropped", &dropped);
                gst_structure_free(stats);
            }
        }

        GstPad *sink_pad = gst_element_get_static_pad(sink, "sink");
        if (sink_pad != NULL) {
            GstCaps *caps = gst_pad_get_current_caps(sink_pad);
            if (caps != NULL && gst_caps_get_size(caps) > 0) {
                const GstStructure *st = gst_caps_get_structure(caps, 0);
                gst_structure_get_int(st, "width", &width);
                gst_structure_get_int(st, "height", &height);
            }
            if (caps != NULL) gst_caps_unref(caps);
            gst_object_unref(sink_pad);
        }
        gst_object_unref(sink);
    }

    gst_object_unref(pipe);

    gchar buf[128];
    g_snprintf(buf, sizeof(buf), "%d|%" G_GUINT64_FORMAT "|%" G_GUINT64_FORMAT "|%" G_GINT64_FORMAT "|%d|%d",
        has_stats ? 1 : 0, rendered, dropped, pos_ms, width, height);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeGetLiveStats(JNIEnv *env, jobject thiz) {
    return get_live_stats_for_slot_internal(env, 0);
}

JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeGetLiveStatsForSlot(JNIEnv *env, jobject thiz, jint slot) {
    return get_live_stats_for_slot_internal(env, sanitize_slot(slot));
}
#endif

#ifndef GST_PLAYER_ONLY
JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativePushAppSrcBuffer(JNIEnv *env, jobject thiz, jbyteArray jdata) {
    if (active_app_src == NULL) return;
    jsize size = (*env)->GetArrayLength(env, jdata);
    jbyte *data = (*env)->GetByteArrayElements(env, jdata, NULL);
    if (data == NULL) return;

    GstBuffer *buffer = gst_buffer_new_allocate(NULL, size, NULL);
    gst_buffer_fill(buffer, 0, data, size);

    GstFlowReturn ret = gst_app_src_push_buffer(GST_APP_SRC(active_app_src), buffer);
    if (ret != GST_FLOW_OK) {
        // push failed or flushing
    }

    (*env)->ReleaseByteArrayElements(env, jdata, data, JNI_ABORT);
}
#endif

/*
 * Returns active pipeline state: 0=NULL, 1=READY, 2=PAUSED, 3=PLAYING
 */
JNIEXPORT jint JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeGetPipelineState(JNIEnv *env, jobject thiz) {
    PlayerSlot *s = &player_slots[0];
    pthread_mutex_lock(&s->pipeline_mutex);
    if (s->current_pipeline == NULL) {
        pthread_mutex_unlock(&s->pipeline_mutex);
        return 0;
    }
    GstState current = GST_STATE_NULL;
    GstState pending = GST_STATE_NULL;
    gst_element_get_state(s->current_pipeline, &current, &pending, 0);
    pthread_mutex_unlock(&s->pipeline_mutex);

    switch (current) {
        case GST_STATE_READY: return 1;
        case GST_STATE_PAUSED: return 2;
        case GST_STATE_PLAYING: return 3;
        default: return 0;
    }
}

#ifndef GST_PLAYER_ONLY
static char current_active_encoder_name[128] = "Auto";

static char *get_h264_encoder_pipeline_fragment(const char *pref, char **out_name, gboolean *out_is_hw) {
    gboolean prefer_sw = (pref != NULL && strcmp(pref, "software") == 0);
    gboolean prefer_hw = (pref != NULL && strcmp(pref, "hardware") == 0);

    char *hw_encoder = NULL;

    if (!prefer_sw) {
        GList *list = gst_element_factory_list_get_elements(
            GST_ELEMENT_FACTORY_TYPE_ENCODER | GST_ELEMENT_FACTORY_TYPE_MEDIA_VIDEO,
            GST_RANK_MARGINAL);
        GstCaps *h264_caps = gst_caps_from_string("video/x-h264");

        for (GList *l = list; l != NULL; l = l->next) {
            GstElementFactory *factory = GST_ELEMENT_FACTORY(l->data);
            const gchar *name = gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory));
            if (h264_caps != NULL && gst_element_factory_can_src_any_caps(factory, h264_caps)) {
                if (g_str_has_prefix(name, "amcvidenc") || g_str_has_prefix(name, "amcvideoenc")) {
                    if (hw_encoder == NULL) {
                        hw_encoder = g_strdup(name);
                    }
                }
            }
        }
        if (h264_caps) gst_caps_unref(h264_caps);
        gst_plugin_feature_list_free(list);
    }

    if (hw_encoder != NULL) {
        LOGI("Selected Hardware MediaCodec H264 Encoder: %s", hw_encoder);
        if (out_name) *out_name = g_strdup(hw_encoder);
        if (out_is_hw) *out_is_hw = TRUE;
        /* Hardware low-latency encoder pipeline fragment */
        char *fragment = g_strdup_printf("videoconvert ! video/x-raw,format=NV12 ! %s i-frame-interval=1 bitrate=2500000", hw_encoder);
        g_free(hw_encoder);
        return fragment;
    }

    if (prefer_hw) {
        LOGW("Hardware encoder requested but not found in GStreamer registry, falling back to x264enc");
    }

    /* Fall back to software x264enc (ultrafast, zerolatency, intra-refresh) */
    if (gst_element_factory_find("x264enc") != NULL) {
        LOGI("Selected Software x264enc (ultrafast zerolatency intra-refresh)");
        if (out_name) *out_name = g_strdup("x264enc");
        if (out_is_hw) *out_is_hw = FALSE;
        return g_strdup("videoconvert ! video/x-raw,format=I420 ! x264enc tune=zerolatency speed-preset=ultrafast bitrate=2048 key-int-max=15 bframes=0 rc-lookahead=0 sliced-threads=true");
    }

    /* Fall back to openh264enc */
    if (gst_element_factory_find("openh264enc") != NULL) {
        LOGI("Selected openh264enc");
        if (out_name) *out_name = g_strdup("openh264enc");
        if (out_is_hw) *out_is_hw = FALSE;
        return g_strdup("videoconvert ! openh264enc");
    }

    if (out_name) *out_name = g_strdup("x264enc");
    if (out_is_hw) *out_is_hw = FALSE;
    return g_strdup("videoconvert ! x264enc tune=zerolatency speed-preset=ultrafast bitrate=2048 key-int-max=15");
}

static void media_configure_cb(GstRTSPMediaFactory *factory, GstRTSPMedia *media, gpointer user_data) {
    LOGI("RTSP MediaFactory media-configure: attaching RTSP worker thread to JavaVM...");
    get_jni_env();

    GstElement *pipeline = gst_rtsp_media_get_element(media);
    if (pipeline != NULL) {
        GstBus *bus = gst_pipeline_get_bus(GST_PIPELINE(pipeline));
        if (bus != NULL) {
            gst_bus_add_signal_watch(bus);
            g_signal_connect(G_OBJECT(bus), "message::error", (GCallback)error_cb, NULL);
            g_signal_connect(G_OBJECT(bus), "message::warning", (GCallback)warning_cb, NULL);
            g_signal_connect(G_OBJECT(bus), "message::info", (GCallback)info_cb, NULL);
            gst_object_unref(bus);
        }
        gst_object_unref(pipeline);
    }
}

/*
 * Query available H.264 video encoders
 */
JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeGetAvailableH264Encoders(JNIEnv *env, jobject thiz) {
    GList *list = gst_element_factory_list_get_elements(
        GST_ELEMENT_FACTORY_TYPE_ENCODER | GST_ELEMENT_FACTORY_TYPE_MEDIA_VIDEO,
        GST_RANK_MARGINAL);
    GstCaps *h264_caps = gst_caps_from_string("video/x-h264");
    GString *str = g_string_new("");

    for (GList *l = list; l != NULL; l = l->next) {
        GstElementFactory *factory = GST_ELEMENT_FACTORY(l->data);
        const gchar *name = gst_plugin_feature_get_name(GST_PLUGIN_FEATURE(factory));
        if (h264_caps != NULL && gst_element_factory_can_src_any_caps(factory, h264_caps)) {
            if (str->len > 0) g_string_append(str, ", ");
            g_string_append(str, name);
        }
    }
    if (h264_caps) gst_caps_unref(h264_caps);
    gst_plugin_feature_list_free(list);

    jstring res = (*env)->NewStringUTF(env, str->str);
    g_string_free(str, TRUE);
    return res;
}

/*
 * Native RTSP Server implementation with latency, resolution, and encoder controls
 */
JNIEXPORT jstring JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStartRtspServer(JNIEnv *env, jobject thiz,
    jstring jport, jstring jpath, jint device_index, jstring jrotation,
    jstring jencoder_pref, jstring jresolution) {

    const char *port = (*env)->GetStringUTFChars(env, jport, NULL);
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    const char *rotation = (*env)->GetStringUTFChars(env, jrotation, NULL);
    const char *encoder_pref = jencoder_pref ? (*env)->GetStringUTFChars(env, jencoder_pref, NULL) : NULL;
    const char *resolution = jresolution ? (*env)->GetStringUTFChars(env, jresolution, NULL) : NULL;

    ensure_worker_thread();

    pthread_mutex_lock(&rtsp_mutex);

    /* Stop previous RTSP server instance if active */
    if (rtsp_server_running) {
        LOGI("Stopping existing RTSP server...");
        if (rtsp_server_source_id > 0) {
            g_source_remove(rtsp_server_source_id);
            rtsp_server_source_id = 0;
        }
        if (rtsp_server != NULL) {
            g_object_unref(rtsp_server);
            rtsp_server = NULL;
        }
        rtsp_server_running = FALSE;
    }

    char device_str[64] = "";
    if (device_index >= 0) {
        snprintf(device_str, sizeof(device_str), "device=%d", device_index);
    }

    char rotation_str[128] = "";
    if (rotation != NULL && strlen(rotation) > 0 && strcmp(rotation, "none") != 0) {
        snprintf(rotation_str, sizeof(rotation_str), "! videoflip method=%s ", rotation);
    }

    /* Resolution caps filter: enforce 4:3 full sensor dimensions (e.g. 1440x1080) to prevent square cropping */
    char res_caps[128] = "";
    int rw = 0, rh = 0;
    if (resolution != NULL && sscanf(resolution, "%dx%d", &rw, &rh) == 2 && rw > 0 && rh > 0) {
        snprintf(res_caps, sizeof(res_caps), "! video/x-raw,width=%d,height=%d,framerate=30/1 ", rw, rh);
    } else if (resolution != NULL) {
        if (strcmp(resolution, "full_sensor") == 0 || strcmp(resolution, "4:3") == 0 || strcmp(resolution, "native") == 0) {
            /* Full Sensor 4:3 native dimensions - 1440x1080 avoids square crop on all devices */
            snprintf(res_caps, sizeof(res_caps), "! video/x-raw,width=1440,height=1080,framerate=30/1 ");
        } else if (strcmp(resolution, "720p") == 0) {
            snprintf(res_caps, sizeof(res_caps), "! video/x-raw,width=1280,height=720,framerate=30/1 ");
        } else if (strcmp(resolution, "1080p") == 0) {
            snprintf(res_caps, sizeof(res_caps), "! video/x-raw,width=1920,height=1080,framerate=30/1 ");
        } else if (strcmp(resolution, "480p") == 0) {
            snprintf(res_caps, sizeof(res_caps), "! video/x-raw,width=854,height=480,framerate=30/1 ");
        }
    } else {
        /* Default: Full 4:3 Sensor 1440x1080 (no crop) */
        snprintf(res_caps, sizeof(res_caps), "! video/x-raw,width=1440,height=1080,framerate=30/1 ");
    }

    char *chosen_name = NULL;
    gboolean is_hw = FALSE;
    char *enc_fragment = get_h264_encoder_pipeline_fragment(encoder_pref, &chosen_name, &is_hw);

    if (chosen_name != NULL) {
        snprintf(current_active_encoder_name, sizeof(current_active_encoder_name), "%s (%s)",
            chosen_name, is_hw ? "Hardware MediaCodec" : "Software x264");
    } else {
        snprintf(current_active_encoder_name, sizeof(current_active_encoder_name), "x264enc (Software)");
    }

    /* Build factory pipeline string with 0-latency leaky queue, MTU 1400, and full sensor caps:
     * ( ahcsrc device=0 ! <res_caps> ! queue max-size-buffers=1 max-size-time=0 max-size-bytes=0 leaky=downstream <rotation_str> ! <enc_fragment> ! h264parse ! rtph264pay name=pay0 pt=96 config-interval=1 mtu=1400 )
     */
    char launch_str[1024];
    snprintf(launch_str, sizeof(launch_str),
        "( ahcsrc %s %s! queue max-size-buffers=1 max-size-time=0 max-size-bytes=0 leaky=downstream %s! %s ! h264parse ! rtph264pay name=pay0 pt=96 config-interval=1 mtu=1400 )",
        device_str, res_caps, rotation_str,
        enc_fragment ? enc_fragment : "videoconvert ! x264enc tune=zerolatency speed-preset=ultrafast");

    if (enc_fragment) g_free(enc_fragment);

    LOGI("Creating GstRTSPServer on port %s, path %s, pipeline: %s", port ? port : "8554", path ? path : "/live", launch_str);

    rtsp_server = gst_rtsp_server_new();
    if (rtsp_server == NULL) {
        pthread_mutex_unlock(&rtsp_mutex);
        if (port) (*env)->ReleaseStringUTFChars(env, jport, port);
        if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
        if (rotation) (*env)->ReleaseStringUTFChars(env, jrotation, rotation);
        if (encoder_pref) (*env)->ReleaseStringUTFChars(env, jencoder_pref, encoder_pref);
        if (resolution) (*env)->ReleaseStringUTFChars(env, jresolution, resolution);
        if (chosen_name) g_free(chosen_name);
        return (*env)->NewStringUTF(env, "Failed to create GstRTSPServer instance");
    }

    /* Bind explicitly to IPv4 wildcard 0.0.0.0 */
    gst_rtsp_server_set_address(rtsp_server, "0.0.0.0");

    if (port != NULL && strlen(port) > 0) {
        gst_rtsp_server_set_service(rtsp_server, port);
    }

    GstRTSPMountPoints *mounts = gst_rtsp_server_get_mount_points(rtsp_server);
    GstRTSPMediaFactory *factory = gst_rtsp_media_factory_new();

    gst_rtsp_media_factory_set_launch(factory, launch_str);
    gst_rtsp_media_factory_set_shared(factory, TRUE);
    gst_rtsp_media_factory_set_protocols(factory, GST_RTSP_LOWER_TRANS_TCP | GST_RTSP_LOWER_TRANS_UDP);

    g_signal_connect(factory, "media-configure", G_CALLBACK(media_configure_cb), NULL);

    const char *mount_path = (path != NULL && strlen(path) > 0) ? path : "/live";
    gst_rtsp_mount_points_add_factory(mounts, mount_path, factory);
    g_object_unref(mounts);

    rtsp_server_source_id = gst_rtsp_server_attach(rtsp_server, gst_main_context);
    if (rtsp_server_source_id == 0) {
        LOGE("Failed to attach GstRTSPServer to port %s", port ? port : "8554");
        g_object_unref(rtsp_server);
        rtsp_server = NULL;
        rtsp_server_running = FALSE;
        pthread_mutex_unlock(&rtsp_mutex);

        if (port) (*env)->ReleaseStringUTFChars(env, jport, port);
        if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
        if (rotation) (*env)->ReleaseStringUTFChars(env, jrotation, rotation);
        if (encoder_pref) (*env)->ReleaseStringUTFChars(env, jencoder_pref, encoder_pref);
        if (resolution) (*env)->ReleaseStringUTFChars(env, jresolution, resolution);
        if (chosen_name) g_free(chosen_name);
        return (*env)->NewStringUTF(env, "Failed to attach GstRTSPServer to socket port");
    }

    rtsp_server_running = TRUE;
    pthread_mutex_unlock(&rtsp_mutex);

    LOGI("GstRTSPServer attached successfully on port %s mount %s, active encoder: %s",
        port ? port : "8554", mount_path, current_active_encoder_name);

    gchar *log_msg = g_strdup_printf("RTSP Server online on port %s%s | Encoder: %s | Res: %s",
        port ? port : "8554", mount_path, current_active_encoder_name, resolution ? resolution : "Native");
    notify_java_message(log_msg, FALSE);
    g_free(log_msg);

    if (port) (*env)->ReleaseStringUTFChars(env, jport, port);
    if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (rotation) (*env)->ReleaseStringUTFChars(env, jrotation, rotation);
    if (encoder_pref) (*env)->ReleaseStringUTFChars(env, jencoder_pref, encoder_pref);
    if (resolution) (*env)->ReleaseStringUTFChars(env, jresolution, resolution);
    if (chosen_name) g_free(chosen_name);

    return NULL; /* Success */
}

JNIEXPORT void JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeStopRtspServer(JNIEnv *env, jobject thiz) {
    pthread_mutex_lock(&rtsp_mutex);
    if (rtsp_server_running) {
        LOGI("Stopping GstRTSPServer...");
        if (rtsp_server_source_id > 0) {
            g_source_remove(rtsp_server_source_id);
            rtsp_server_source_id = 0;
        }
        if (rtsp_server != NULL) {
            g_object_unref(rtsp_server);
            rtsp_server = NULL;
        }
        rtsp_server_running = FALSE;
        LOGI("GstRTSPServer stopped");
        notify_java_message("RTSP Server stopped", FALSE);
    }
    pthread_mutex_unlock(&rtsp_mutex);
}

JNIEXPORT jboolean JNICALL
Java_com_example_gstreamer_GStreamerBridge_nativeIsRtspServerRunning(JNIEnv *env, jobject thiz) {
    pthread_mutex_lock(&rtsp_mutex);
    jboolean running = rtsp_server_running ? JNI_TRUE : JNI_FALSE;
    pthread_mutex_unlock(&rtsp_mutex);
    return running;
}
#endif



/*
 * JNI Lifecycle hooks
 */
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    java_vm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        LOGE("JNI_OnLoad: GetEnv failed");
        return JNI_ERR;
    }

    jclass local_class = (*env)->FindClass(env, "com/example/gstreamer/GStreamerBridge");
    if (local_class != NULL) {
        gstreamer_bridge_class = (jclass)(*env)->NewGlobalRef(env, local_class);
        on_native_message_mid = (*env)->GetStaticMethodID(env, gstreamer_bridge_class, "onNativeMessage", "(Ljava/lang/String;Z)V");
        on_native_state_changed_mid = (*env)->GetStaticMethodID(env, gstreamer_bridge_class, "onNativeStateChanged", "(Ljava/lang/String;)V");
#ifdef GST_PLAYER_ONLY
        on_native_first_frame_mid = (*env)->GetStaticMethodID(env, gstreamer_bridge_class, "onNativeFirstFrame", "()V");
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            on_native_first_frame_mid = NULL;
        }
        on_native_slot_message_mid = (*env)->GetStaticMethodID(env, gstreamer_bridge_class, "onNativeSlotMessage", "(IJLjava/lang/String;Z)V");
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            on_native_slot_message_mid = NULL;
        }
        on_native_slot_state_changed_mid = (*env)->GetStaticMethodID(env, gstreamer_bridge_class, "onNativeSlotStateChanged", "(IJLjava/lang/String;)V");
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            on_native_slot_state_changed_mid = NULL;
        }
        on_native_slot_first_frame_mid = (*env)->GetStaticMethodID(env, gstreamer_bridge_class, "onNativeSlotFirstFrame", "(IJ)V");
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            on_native_slot_first_frame_mid = NULL;
        }
#endif
        LOGI("JNI_OnLoad: Cached GStreamerBridge class & method IDs");
    } else {
        LOGW("JNI_OnLoad: Could not find com.example.gstreamer.GStreamerBridge");
    }

    return JNI_VERSION_1_6;
}

JNIEXPORT void JNI_OnUnload(JavaVM *vm, void *reserved) {
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK && gstreamer_bridge_class != NULL) {
        (*env)->DeleteGlobalRef(env, gstreamer_bridge_class);
        gstreamer_bridge_class = NULL;
    }
    if (worker_thread_running && gst_main_loop != NULL) {
        g_main_loop_quit(gst_main_loop);
        pthread_join(gst_worker_thread, NULL);
    }
}

