/*
 * Copyright (c) 2026 bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
 
#define _POSIX_C_SOURCE 200809L
#include <jni.h>
#include <quiche.h>
#ifndef _WIN32
#include <arpa/inet.h>
#endif
#include <limits.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define JN(name) Java_io_bosonnetwork_quiche_Native_##name
#define PTR(type, handle) ((type *) (uintptr_t) (handle))
#define PACKAGE "io/bosonnetwork/quiche/"

_Static_assert(sizeof(jlong) == 8, "JNI long must be 64 bits");
_Static_assert(sizeof(uintptr_t) == sizeof(void *), "Native handle width mismatch");
#ifdef _WIN32
_Static_assert(sizeof(long) == 4, "Windows requires the LLP64 ABI");
_Static_assert(sizeof(time_t) == 8, "Windows time_t must be 64 bits");
#endif

typedef struct {
    jweak cls;
    jmethodID init;
} cached_ctor;

typedef struct {
    bool initialized;
    /* Bootstrap JDK classes (strong global refs; never pin app class loaders). */
    jclass cls_string;
    jmethodID mid_string_bytes_charset;
    jstring utf8_encoding;
    jclass cls_inet_socket_address;
    jclass cls_byte_array;
    jclass cls_iae;
    jclass cls_oom;
    jclass cls_ise;

    /* Defining-loader classes (weak global refs so isolated class loaders can unload). */
    jweak cls_native;
    jmethodID mid_socket_address;
    cached_ctor quiche_exception;
    cached_ctor h3_exception;
    cached_ctor packet_header;
    cached_ctor timespec;
    cached_ctor send_info;
    cached_ctor stream_result;
    cached_ctor connection_error;
    cached_ctor path_event;
    cached_ctor stats;
    cached_ctor transport_params;
    cached_ctor path_stats;
    cached_ctor h3_stats;
    cached_ctor h3_header;
    cached_ctor h3_event;
    cached_ctor h3_priority;
} jni_cache;

static jni_cache jni;

static bool cache_global_class(JNIEnv *env, const char *name, jclass *out) {
    jclass local = (*env)->FindClass(env, name);
    if (!local) return false;
    *out = (jclass) (*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    return *out != NULL;
}

static bool cache_weak_ctor(JNIEnv *env, const char *name, const char *signature, cached_ctor *out) {
    jclass local = (*env)->FindClass(env, name);
    if (!local) return false;
    jmethodID init = (*env)->GetMethodID(env, local, "<init>", signature);
    jweak weak = init ? (*env)->NewWeakGlobalRef(env, local) : NULL;
    (*env)->DeleteLocalRef(env, local);
    if (!weak) return false;
    out->cls = weak;
    out->init = init;
    return true;
}

static void free_global_ref(JNIEnv *env, jobject *ref) {
    if (*ref) { (*env)->DeleteGlobalRef(env, *ref); *ref = NULL; }
}

static void free_weak_ref(JNIEnv *env, jweak *ref) {
    if (*ref) { (*env)->DeleteWeakGlobalRef(env, *ref); *ref = NULL; }
}

static void jni_cache_free(JNIEnv *env) {
    free_global_ref(env, (jobject *) &jni.cls_string);
    free_global_ref(env, (jobject *) &jni.utf8_encoding);
    free_global_ref(env, (jobject *) &jni.cls_inet_socket_address);
    free_global_ref(env, (jobject *) &jni.cls_byte_array);
    free_global_ref(env, (jobject *) &jni.cls_iae);
    free_global_ref(env, (jobject *) &jni.cls_oom);
    free_global_ref(env, (jobject *) &jni.cls_ise);

    free_weak_ref(env, &jni.cls_native);
    free_weak_ref(env, &jni.quiche_exception.cls);
    free_weak_ref(env, &jni.h3_exception.cls);
    free_weak_ref(env, &jni.packet_header.cls);
    free_weak_ref(env, &jni.timespec.cls);
    free_weak_ref(env, &jni.send_info.cls);
    free_weak_ref(env, &jni.stream_result.cls);
    free_weak_ref(env, &jni.connection_error.cls);
    free_weak_ref(env, &jni.path_event.cls);
    free_weak_ref(env, &jni.stats.cls);
    free_weak_ref(env, &jni.transport_params.cls);
    free_weak_ref(env, &jni.path_stats.cls);
    free_weak_ref(env, &jni.h3_stats.cls);
    free_weak_ref(env, &jni.h3_header.cls);
    free_weak_ref(env, &jni.h3_event.cls);
    free_weak_ref(env, &jni.h3_priority.cls);
    memset(&jni, 0, sizeof(jni));
}

static bool jni_cache_init(JNIEnv *env) {
    memset(&jni, 0, sizeof(jni));
    if (!cache_global_class(env, "java/lang/String", &jni.cls_string)) return false;
    jni.mid_string_bytes_charset = (*env)->GetMethodID(env, jni.cls_string, "<init>", "([BLjava/lang/String;)V");
    if (!jni.mid_string_bytes_charset) return false;
    jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (!utf8) return false;
    jni.utf8_encoding = (jstring) (*env)->NewGlobalRef(env, utf8);
    (*env)->DeleteLocalRef(env, utf8);
    if (!jni.utf8_encoding) return false;

    if (!cache_global_class(env, "java/net/InetSocketAddress", &jni.cls_inet_socket_address)) return false;
    if (!cache_global_class(env, "[B", &jni.cls_byte_array)) return false;
    if (!cache_global_class(env, "java/lang/IllegalArgumentException", &jni.cls_iae)) return false;
    if (!cache_global_class(env, "java/lang/OutOfMemoryError", &jni.cls_oom)) return false;
    if (!cache_global_class(env, "java/lang/IllegalStateException", &jni.cls_ise)) return false;

    jclass native_cls = (*env)->FindClass(env, PACKAGE "Native");
    if (!native_cls) return false;
    jni.mid_socket_address = (*env)->GetStaticMethodID(env, native_cls, "socketAddress", "([BII)Ljava/net/InetSocketAddress;");
    jni.cls_native = jni.mid_socket_address ? (*env)->NewWeakGlobalRef(env, native_cls) : NULL;
    (*env)->DeleteLocalRef(env, native_cls);
    if (!jni.cls_native) return false;

    bool ok = cache_weak_ctor(env, PACKAGE "QuicheException", "(IJ)V", &jni.quiche_exception)
        && cache_weak_ctor(env, PACKAGE "H3Exception", "(I)V", &jni.h3_exception)
        && cache_weak_ctor(env, PACKAGE "PacketHeader", "(JI[B[B[B)V", &jni.packet_header)
        && cache_weak_ctor(env, PACKAGE "Timespec", "(JJ)V", &jni.timespec)
        && cache_weak_ctor(env, PACKAGE "SendInfo",
                           "(ILjava/net/InetSocketAddress;Ljava/net/InetSocketAddress;L" PACKAGE "Timespec;J)V",
                           &jni.send_info)
        && cache_weak_ctor(env, PACKAGE "StreamResult", "(IZ)V", &jni.stream_result)
        && cache_weak_ctor(env, PACKAGE "ConnectionError", "(ZJ[B)V", &jni.connection_error)
        && cache_weak_ctor(env, PACKAGE "PathEvent",
                           "(ILjava/net/InetSocketAddress;Ljava/net/InetSocketAddress;Ljava/net/InetSocketAddress;Ljava/net/InetSocketAddress;JJ)V",
                           &jni.path_event)
        && cache_weak_ctor(env, PACKAGE "Stats", "([J)V", &jni.stats)
        && cache_weak_ctor(env, PACKAGE "TransportParams", "([J)V", &jni.transport_params)
        && cache_weak_ctor(env, PACKAGE "PathStats",
                           "([JLjava/net/InetSocketAddress;Ljava/net/InetSocketAddress;)V",
                           &jni.path_stats)
        && cache_weak_ctor(env, PACKAGE "H3Stats", "([J)V", &jni.h3_stats)
        && cache_weak_ctor(env, PACKAGE "H3Header", "([B[BZ)V", &jni.h3_header)
        && cache_weak_ctor(env, PACKAGE "H3Event", "(JI[L" PACKAGE "H3Header;Z)V", &jni.h3_event)
        && cache_weak_ctor(env, PACKAGE "H3Priority", "(IZ)V", &jni.h3_priority);
    if (ok) jni.initialized = true;
    return ok;
}

static void fail_class(JNIEnv *env, jclass cls, const char *message) {
    if ((*env)->ExceptionCheck(env)) return;
    if (cls) (*env)->ThrowNew(env, cls, message);
}

static void invalid(JNIEnv *env, const char *message) { fail_class(env, jni.cls_iae, message); }
static void oom(JNIEnv *env) { fail_class(env, jni.cls_oom, "Native allocation failed"); }
static void illegal_state(JNIEnv *env, const char *message) { fail_class(env, jni.cls_ise, message); }

static jobject new_obj(JNIEnv *env, const cached_ctor *ctor, ...) {
    if ((*env)->ExceptionCheck(env)) return NULL;
    jclass cls = (jclass) (*env)->NewLocalRef(env, ctor->cls);
    if (!cls) return NULL;
    va_list args;
    va_start(args, ctor);
    jobject object = (*env)->NewObjectV(env, cls, ctor->init, args);
    va_end(args);
    (*env)->DeleteLocalRef(env, cls);
    return object;
}

static void quic_error(JNIEnv *env, int result, uint64_t stream_error) {
    if ((*env)->ExceptionCheck(env)) return;
    jobject error = new_obj(env, &jni.quiche_exception, (jint) result, (jlong) stream_error);
    if (error) { (*env)->Throw(env, error); (*env)->DeleteLocalRef(env, error); }
}

static int64_t check(JNIEnv *env, int64_t result) {
    if (result < 0) quic_error(env, (int) result, 0);
    return result;
}

static int64_t io_result(JNIEnv *env, int64_t result) {
    if (result < 0 && result != QUICHE_ERR_DONE) quic_error(env, (int) result, 0);
    return result;
}

static void h3_error(JNIEnv *env, int64_t result) {
    if (result >= 0 || (*env)->ExceptionCheck(env)) return;
    jobject error = new_obj(env, &jni.h3_exception, (jint) result);
    if (error) { (*env)->Throw(env, error); (*env)->DeleteLocalRef(env, error); }
}

static jbyteArray bytes(JNIEnv *env, const uint8_t *data, size_t length) {
    if ((*env)->ExceptionCheck(env)) return NULL;
    if (length > INT_MAX) { oom(env); return NULL; }
    jbyteArray result = (*env)->NewByteArray(env, (jsize) length);
    if (result && length) (*env)->SetByteArrayRegion(env, result, 0, (jsize) length, (const jbyte *) data);
    return result;
}

static jlongArray longs(JNIEnv *env, const jlong *data, size_t length) {
    if ((*env)->ExceptionCheck(env)) return NULL;
    if (length > INT_MAX) { oom(env); return NULL; }
    jlongArray result = (*env)->NewLongArray(env, (jsize) length);
    if (result && length) (*env)->SetLongArrayRegion(env, result, 0, (jsize) length, data);
    return result;
}

typedef struct { uint8_t *data; size_t length; } byte_slice;

static byte_slice copy_bytes(JNIEnv *env, jbyteArray input) {
    byte_slice result = { NULL, 0 };
    if ((*env)->ExceptionCheck(env)) return result;
    if (!input) { invalid(env, "Null native byte array"); return result; }
    result.length = (size_t) (*env)->GetArrayLength(env, input);
    result.data = calloc(result.length + 1, 1);
    if (!result.data) { oom(env); return result; }
    if (result.length) (*env)->GetByteArrayRegion(env, input, 0, (jsize) result.length, (jbyte *) result.data);
    if ((*env)->ExceptionCheck(env)) { free(result.data); result.data = NULL; }
    return result;
}

static uint8_t empty_direct_buffer[1];

static uint8_t *buffer(JNIEnv *env, jobject input, jint offset, jint length) {
    if (!input) { invalid(env, "Null direct buffer"); return NULL; }
    jlong capacity = (*env)->GetDirectBufferCapacity(env, input);
    void *address = (*env)->GetDirectBufferAddress(env, input);
    if (capacity < 0 || offset < 0 || length < 0 || offset > capacity || length > capacity - offset) {
        invalid(env, "Invalid direct buffer range"); return NULL;
    }
    if (!address) {
        if (capacity == 0 && offset == 0 && length == 0) return empty_direct_buffer;
        invalid(env, "Invalid direct buffer range"); return NULL;
    }
    return ((uint8_t *) address) + offset;
}

static bool address(JNIEnv *env, jbyteArray input, struct sockaddr_storage *out, socklen_t *length) {
    if (!input) { invalid(env, "Missing socket address"); return false; }
    jsize count = (*env)->GetArrayLength(env, input);
    if (count != 11 && count != 23) { invalid(env, "Invalid socket address"); return false; }
    uint8_t data[23];
    (*env)->GetByteArrayRegion(env, input, 0, count, (jbyte *) data);
    if ((*env)->ExceptionCheck(env)) return false;
    int ip_length = data[0];
    if ((ip_length != 4 && ip_length != 16) || count != ip_length + 7) { invalid(env, "Invalid IP length"); return false; }
    uint16_t port = ((uint16_t) data[ip_length + 1] << 8) | data[ip_length + 2];
    memset(out, 0, sizeof(*out));
    if (ip_length == 4) {
        struct sockaddr_in *v4 = (struct sockaddr_in *) out;
        v4->sin_family = AF_INET; v4->sin_port = htons(port);
        memcpy(&v4->sin_addr, data + 1, 4); *length = sizeof(*v4);
#ifdef __APPLE__
        v4->sin_len = sizeof(*v4);
#endif
    } else {
        struct sockaddr_in6 *v6 = (struct sockaddr_in6 *) out;
        v6->sin6_family = AF_INET6; v6->sin6_port = htons(port);
        memcpy(&v6->sin6_addr, data + 1, 16);
        size_t i = (size_t) ip_length + 3;
        v6->sin6_scope_id = ((uint32_t) data[i] << 24) | ((uint32_t) data[i+1] << 16) | ((uint32_t) data[i+2] << 8) | data[i+3];
        *length = sizeof(*v6);
#ifdef __APPLE__
        v6->sin6_len = sizeof(*v6);
#endif
    }
    return true;
}

static jobject java_address(JNIEnv *env, const struct sockaddr *input) {
    if ((*env)->ExceptionCheck(env)) return NULL;
    const uint8_t *ip; int length, port, scope = 0;
    if (input->sa_family == AF_INET) {
        const struct sockaddr_in *v4 = (const struct sockaddr_in *) input;
        ip = (const uint8_t *) &v4->sin_addr; length = 4; port = ntohs(v4->sin_port);
    } else if (input->sa_family == AF_INET6) {
        const struct sockaddr_in6 *v6 = (const struct sockaddr_in6 *) input;
        ip = (const uint8_t *) &v6->sin6_addr; length = 16; port = ntohs(v6->sin6_port); scope = (int) v6->sin6_scope_id;
    } else { invalid(env, "Unknown native address family"); return NULL; }
    jbyteArray data = bytes(env, ip, (size_t) length);
    if (!data) return NULL;
    jclass cls = (jclass) (*env)->NewLocalRef(env, jni.cls_native);
    if (!cls) { (*env)->DeleteLocalRef(env, data); return NULL; }
    jobject result = (*env)->CallStaticObjectMethod(env, cls, jni.mid_socket_address, data, (jint) port, (jint) scope);
    if ((*env)->ExceptionCheck(env)) result = NULL;
    (*env)->DeleteLocalRef(env, cls); (*env)->DeleteLocalRef(env, data);
    return result;
}

JNIEXPORT jstring JNICALL JN(version)(JNIEnv *env, jclass cls) {
    return (*env)->NewStringUTF(env, quiche_version());
}

JNIEXPORT jint JNICALL JN(bindingAbi)(JNIEnv *env, jclass cls) {
    return BOSON_BINDING_ABI;
}

JNIEXPORT jstring JNICALL JN(bindingVersion)(JNIEnv *env, jclass cls) {
    return (*env)->NewStringUTF(env, BOSON_BINDING_VERSION);
}

JNIEXPORT jboolean JNICALL JN(init)(JNIEnv *env, jclass cls) {
    if (jni.initialized) return JNI_TRUE;
    if (jni_cache_init(env)) return JNI_TRUE;
    jni_cache_free(env);
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL JN(versionIsSupported)(JNIEnv *env, jclass cls, jint version) {
    return quiche_version_is_supported((uint32_t) version); 
}

typedef struct {
    struct sockaddr_storage from;
    socklen_t from_len;
    struct sockaddr_storage to;
    socklen_t to_len;
} boson_recv_path;

JNIEXPORT void JNICALL JN(free)(JNIEnv *env, jclass cls, jlong handle, jint type) {
    switch (type) {
        case 0: quiche_config_free(PTR(quiche_config, handle)); break;
        case 1: quiche_conn_free(PTR(quiche_conn, handle)); break;
        case 2: quiche_h3_config_free(PTR(quiche_h3_config, handle)); break;
        case 3: quiche_h3_conn_free(PTR(quiche_h3_conn, handle)); break;
        case 4: free(PTR(boson_recv_path, handle)); break;
        default: invalid(env, "Unknown native owner type");
    }
}

extern quiche_config *boson_quiche_config_new_tls(
    uint32_t version,
    const uint8_t *cert_pem, size_t cert_pem_len,
    const uint8_t *key_pem, size_t key_pem_len,
    const uint8_t *verify_pem, size_t verify_pem_len,
    bool use_system_verify_paths,
    int32_t verify_mode,
    bool require_peer_cert,
    const uint8_t *expected_fingerprint, size_t expected_fingerprint_len,
    int *out_error);

static void secure_zero(void *ptr, size_t len) {
    if (!ptr || len == 0) return;
    volatile uint8_t *p = (volatile uint8_t *) ptr;
    while (len--) *p++ = 0;
}

JNIEXPORT jlong JNICALL JN(configNew)(JNIEnv *env, jclass cls, jint version) {
    quiche_config *config = quiche_config_new((uint32_t) version);
    if (!config) quic_error(env, QUICHE_ERR_UNKNOWN_VERSION, 0);
    return (jlong) (uintptr_t) config;
}

JNIEXPORT jlong JNICALL JN(configNewTls)(JNIEnv *env, jclass cls, jint version, jbyteArray cert_pem,
        jbyteArray key_pem, jbyteArray verify_pem, jboolean use_system_verify_paths, jint verify_mode,
        jboolean require_peer_cert, jbyteArray expected_fingerprint) {
    byte_slice cert = { NULL, 0 }, key = { NULL, 0 }, verify = { NULL, 0 }, fp = { NULL, 0 };
    if (cert_pem) cert = copy_bytes(env, cert_pem);
    if (key_pem) key = copy_bytes(env, key_pem);
    if (verify_pem) verify = copy_bytes(env, verify_pem);
    if (expected_fingerprint) fp = copy_bytes(env, expected_fingerprint);

    quiche_config *config = NULL;
    int err = 0;
    if (!(*env)->ExceptionCheck(env)) {
        config = boson_quiche_config_new_tls(
            (uint32_t) version,
            cert.data, cert.length,
            key.data, key.length,
            verify.data, verify.length,
            use_system_verify_paths != JNI_FALSE,
            (int32_t) verify_mode,
            require_peer_cert != JNI_FALSE,
            fp.data, fp.length,
            &err);
    }

    secure_zero(key.data, key.length);
    free(cert.data);
    free(key.data);
    free(verify.data);
    free(fp.data);

    if (!config && !(*env)->ExceptionCheck(env)) {
        quic_error(env, err < 0 ? err : QUICHE_ERR_TLS_FAIL, 0);
    }
    return (jlong) (uintptr_t) config;
}

JNIEXPORT void JNICALL JN(configText)(JNIEnv *env, jclass cls, jlong handle, jint option, jbyteArray text) {
    byte_slice value = copy_bytes(env, text); if (!value.data) return;
    quiche_config *config = PTR(quiche_config, handle); int result = 0;
    switch (option) {
        case 0: result = quiche_config_load_cert_chain_from_pem_file(config, (char *) value.data); break;
        case 1: result = quiche_config_load_priv_key_from_pem_file(config, (char *) value.data); break;
        case 2: result = quiche_config_load_verify_locations_from_file(config, (char *) value.data); break;
        case 3: result = quiche_config_load_verify_locations_from_directory(config, (char *) value.data); break;
        case 4: result = quiche_config_set_curves_list(config, (char *) value.data); break;
        case 5: result = quiche_config_set_cc_algorithm_name(config, (char *) value.data); break;
        default: invalid(env, "Unknown config text option");
    }
    free(value.data); check(env, result);
}

JNIEXPORT void JNICALL JN(configBytes)(JNIEnv *env, jclass cls, jlong handle, jint option, jbyteArray data) {
    byte_slice value = copy_bytes(env, data); if (!value.data) return;
    quiche_config *config = PTR(quiche_config, handle); int result = 0;
    switch (option) {
        case 0: result = quiche_config_set_application_protos(config, value.data, value.length); break;
        case 1:
            if (value.length != 16) invalid(env, "Reset token must contain 16 bytes");
            else quiche_config_set_stateless_reset_token(config, value.data);
            break;
        case 2: result = quiche_config_set_ticket_key(config, value.data, value.length); break;
        default: invalid(env, "Unknown config bytes option");
    }
    free(value.data); check(env, result);
}

JNIEXPORT void JNICALL JN(configFlag)(JNIEnv *env, jclass cls, jlong handle, jint option) {
    if (option == 0) quiche_config_log_keys(PTR(quiche_config, handle));
    else if (option == 1) quiche_config_enable_early_data(PTR(quiche_config, handle));
    else invalid(env, "Unknown config flag");
}

JNIEXPORT void JNICALL JN(configDgram)(JNIEnv *env, jclass cls, jlong handle, jboolean enabled, jint receive, jint send) {
    if (receive < 0 || send < 0) { invalid(env, "Negative queue size"); return; }
    quiche_config_enable_dgram(PTR(quiche_config, handle), enabled, (size_t) receive, (size_t) send);
}

JNIEXPORT jobject JNICALL JN(headerInfo)(JNIEnv *env, jclass cls, jobject data, jint offset, jint length, jint dcid_length) {
    uint8_t *input = buffer(env, data, offset, length); if (!input) return NULL;
    if (dcid_length < 0 || dcid_length > QUICHE_MAX_CONN_ID_LEN) { invalid(env, "Invalid DCID length"); return NULL; }
    uint8_t scid[QUICHE_MAX_CONN_ID_LEN], dcid[QUICHE_MAX_CONN_ID_LEN], type; uint32_t version;
    size_t scid_length = QUICHE_MAX_CONN_ID_LEN, dcid_len = QUICHE_MAX_CONN_ID_LEN, token_length = (size_t) length;
    uint8_t *token = malloc(token_length ? token_length : 1); if (!token) { oom(env); return NULL; }
    int result = quiche_header_info(input, (size_t) length, (size_t) dcid_length, &version, &type,
                                   scid, &scid_length, dcid, &dcid_len, token, &token_length);
    if (check(env, result) < 0) { free(token); return NULL; }
    jbyteArray source = bytes(env, scid, scid_length), destination = bytes(env, dcid, dcid_len), tok = bytes(env, token, token_length);
    free(token);
    jobject out = new_obj(env, &jni.packet_header, (jlong) version, (jint) type, source, destination, tok);
    (*env)->DeleteLocalRef(env, source); (*env)->DeleteLocalRef(env, destination); (*env)->DeleteLocalRef(env, tok);
    return out;
}

JNIEXPORT jint JNICALL JN(negotiateVersion)(JNIEnv *env, jclass cls, jbyteArray source, jbyteArray destination, jobject out, jint offset, jint length) {
    uint8_t *output = buffer(env, out, offset, length); if (!output) return -1;
    byte_slice scid = copy_bytes(env, source), dcid = copy_bytes(env, destination);
    ssize_t result = -1;
    if (scid.data && dcid.data) result = quiche_negotiate_version(scid.data, scid.length, dcid.data, dcid.length, output, (size_t) length);
    free(scid.data); free(dcid.data); return (jint) check(env, result);
}

JNIEXPORT jint JNICALL JN(retry)(JNIEnv *env, jclass cls, jbyteArray source, jbyteArray destination, jbyteArray new_source, jbyteArray tok, jint version, jobject out, jint offset, jint length) {
    uint8_t *output = buffer(env, out, offset, length); if (!output) return -1;
    byte_slice scid = copy_bytes(env, source), dcid = copy_bytes(env, destination), new_scid = copy_bytes(env, new_source), token = copy_bytes(env, tok);
    ssize_t result = -1;
    if (scid.data && dcid.data && new_scid.data && token.data)
        result = quiche_retry(scid.data, scid.length, dcid.data, dcid.length, new_scid.data, new_scid.length, token.data, token.length, (uint32_t) version, output, (size_t) length);
    free(scid.data); free(dcid.data); free(new_scid.data); free(token.data); return (jint) check(env, result);
}

JNIEXPORT jlong JNICALL JN(connect)(JNIEnv *env, jclass cls, jlong config, jbyteArray name, jbyteArray source, jbyteArray original, jbyteArray local, jbyteArray peer, jboolean server) {
    struct sockaddr_storage from, to; socklen_t from_len, to_len;
    if (!address(env, local, &from, &from_len) || !address(env, peer, &to, &to_len)) return 0;
    byte_slice scid = copy_bytes(env, source), odcid = { NULL, 0 }, hostname = { NULL, 0 };
    if (original) odcid = copy_bytes(env, original);
    if (name) hostname = copy_bytes(env, name);
    quiche_conn *conn = NULL;
    if (!(*env)->ExceptionCheck(env) && scid.data) {
        if (server) conn = quiche_accept(scid.data, scid.length, odcid.data, odcid.length,
                (struct sockaddr *) &from, from_len, (struct sockaddr *) &to, to_len, PTR(quiche_config, config));
        else conn = quiche_connect((char *) hostname.data, scid.data, scid.length,
                (struct sockaddr *) &from, from_len, (struct sockaddr *) &to, to_len, PTR(quiche_config, config));
    }
    free(scid.data); free(odcid.data); free(hostname.data);
    if (!conn && !(*env)->ExceptionCheck(env)) quic_error(env, QUICHE_ERR_TLS_FAIL, 0);
    return (jlong) (uintptr_t) conn;
}

static jlong compute_send_delay(const struct timespec *at) {
    jlong delay = 0;
#if !defined(_WIN32) && !defined(__APPLE__)
    /* quiche exposes CLOCK_MONOTONIC timestamps on Linux/Android. Its macOS
     * and Windows FFI returns zero; do not substitute another clock epoch. */
    if (at->tv_sec != 0 || at->tv_nsec != 0) {
        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now) == 0) {
            int64_t sec = (int64_t) at->tv_sec - (int64_t) now.tv_sec;
            int64_t nsec = (int64_t) at->tv_nsec - (int64_t) now.tv_nsec;
            if (sec > (INT64_MAX - 1000000000LL) / 1000000000LL) {
                delay = INT64_MAX;
            } else if (sec < 0 || (sec == 0 && nsec <= 0)) {
                delay = 0;
            } else {
                delay = (jlong) (sec * 1000000000LL + nsec);
                if (delay < 0) delay = 0;
            }
        }
    }
#else
    (void) at;
#endif
    return delay;
}

JNIEXPORT jlong JNICALL JN(recvPathNew)(JNIEnv *env, jclass cls, jbyteArray from, jbyteArray to) {
    boson_recv_path *path = calloc(1, sizeof(*path));
    if (!path) { oom(env); return 0; }
    if (!address(env, from, &path->from, &path->from_len)
            || !address(env, to, &path->to, &path->to_len)) {
        free(path);
        return 0;
    }
    return (jlong) (uintptr_t) path;
}

JNIEXPORT jint JNICALL JN(recv)(JNIEnv *env, jclass cls, jlong handle, jobject input, jint offset, jint length, jbyteArray from, jbyteArray to) {
    uint8_t *data = buffer(env, input, offset, length); if (!data) return -1;
    struct sockaddr_storage source, destination; socklen_t source_len, destination_len;
    if (!address(env, from, &source, &source_len) || !address(env, to, &destination, &destination_len)) return -1;
    quiche_recv_info info = { (struct sockaddr *) &source, source_len, (struct sockaddr *) &destination, destination_len };
    return (jint) io_result(env, quiche_conn_recv(PTR(quiche_conn, handle), data, (size_t) length, &info));
}

JNIEXPORT jint JNICALL JN(recvDefault)(JNIEnv *env, jclass cls, jlong handle, jlong path_handle, jobject input, jint offset, jint length) {
    uint8_t *data = buffer(env, input, offset, length); if (!data) return -1;
    boson_recv_path *path = PTR(boson_recv_path, path_handle);
    if (!path) { invalid(env, "Missing native receive path"); return -1; }
    quiche_recv_info info = {
        (struct sockaddr *) &path->from, path->from_len,
        (struct sockaddr *) &path->to, path->to_len
    };
    return (jint) io_result(env, quiche_conn_recv(PTR(quiche_conn, handle), data, (size_t) length, &info));
}

JNIEXPORT jobject JNICALL JN(send)(JNIEnv *env, jclass cls, jlong handle, jobject output, jint offset, jint length, jbyteArray from, jbyteArray to) {
    uint8_t *data = buffer(env, output, offset, length); if (!data) return NULL;
    quiche_send_info info; ssize_t result;
    if (from || to) {
        struct sockaddr_storage source, destination; socklen_t source_len = 0, destination_len = 0;
        if (from && !address(env, from, &source, &source_len)) return NULL;
        if (to && !address(env, to, &destination, &destination_len)) return NULL;
        result = quiche_conn_send_on_path(PTR(quiche_conn, handle), data, (size_t) length,
            from ? (struct sockaddr *) &source : NULL, source_len,
            to ? (struct sockaddr *) &destination : NULL, destination_len, &info);
    } else result = quiche_conn_send(PTR(quiche_conn, handle), data, (size_t) length, &info);
    if (io_result(env, result) < 0) return NULL;
    jobject source = java_address(env, (struct sockaddr *) &info.from);
    if ((*env)->ExceptionCheck(env)) return NULL;
    jobject destination = java_address(env, (struct sockaddr *) &info.to);
    jobject time = new_obj(env, &jni.timespec, (jlong) info.at.tv_sec, (jlong) info.at.tv_nsec);
    jlong delay = compute_send_delay(&info.at);
    jobject out = new_obj(env, &jni.send_info, (jint) result, source, destination, time, delay);
    (*env)->DeleteLocalRef(env, source); (*env)->DeleteLocalRef(env, destination); (*env)->DeleteLocalRef(env, time);
    return out;
}

JNIEXPORT jint JNICALL JN(sendPacket)(JNIEnv *env, jclass cls, jlong handle, jobject output, jint offset, jint length, jlongArray delay_out) {
    uint8_t *data = buffer(env, output, offset, length); if (!data) return -1;
    if (delay_out && (*env)->GetArrayLength(env, delay_out) < 1) {
        invalid(env, "delayNanosOut must have length >= 1");
        return -1;
    }
    quiche_send_info info;
    ssize_t result = quiche_conn_send(PTR(quiche_conn, handle), data, (size_t) length, &info);
    if (io_result(env, result) < 0) return -1;
    if (delay_out) {
        jlong delay = compute_send_delay(&info.at);
        (*env)->SetLongArrayRegion(env, delay_out, 0, 1, &delay);
        if ((*env)->ExceptionCheck(env)) return -1;
    }
    return (jint) result;
}

JNIEXPORT jobject JNICALL JN(streamRecv)(JNIEnv *env, jclass cls, jlong handle, jlong stream, jobject output, jint offset, jint length) {
    uint8_t *data = buffer(env, output, offset, length); if (!data) return NULL;
    bool fin = false; uint64_t code = 0;
    ssize_t result = quiche_conn_stream_recv(PTR(quiche_conn, handle), (uint64_t) stream, data, (size_t) length, &fin, &code);
    if (result == QUICHE_ERR_DONE) return NULL;
    if (result < 0) { quic_error(env, (int) result, code); return NULL; }
    return new_obj(env, &jni.stream_result, (jint) result, (jboolean) fin);
}

JNIEXPORT jint JNICALL JN(streamSend)(JNIEnv *env, jclass cls, jlong handle, jlong stream, jobject input, jint offset, jint length, jboolean fin) {
    uint8_t *data = buffer(env, input, offset, length); if (!data) return -1;
    uint64_t code = 0;
    ssize_t result = quiche_conn_stream_send(PTR(quiche_conn, handle), (uint64_t) stream, data, (size_t) length, fin, &code);
    if (result < 0 && result != QUICHE_ERR_DONE) quic_error(env, (int) result, code);
    return (jint) result;
}

JNIEXPORT jlong JNICALL JN(connGet)(JNIEnv *env, jclass cls, jlong handle, jint option, jlong argument) {
    quiche_conn *conn = PTR(quiche_conn, handle);
    switch (option) {
        case 0: return quiche_conn_is_established(conn);
        case 1: return quiche_conn_is_resumed(conn);
        case 2: return quiche_conn_is_in_early_data(conn);
        case 3: return quiche_conn_is_readable(conn);
        case 4: return quiche_conn_is_draining(conn);
        case 5: return quiche_conn_is_closed(conn);
        case 6: return quiche_conn_is_timed_out(conn);
        case 7: return quiche_conn_is_server(conn);
        case 8: return (jlong) quiche_conn_peer_streams_left_bidi(conn);
        case 9: return (jlong) quiche_conn_peer_streams_left_uni(conn);
        case 10: return (jlong) quiche_conn_timeout_as_nanos(conn);
        case 11: return (jlong) quiche_conn_timeout_as_millis(conn);
        case 12: return (jlong) quiche_conn_max_send_udp_payload_size(conn);
        case 13: return (jlong) quiche_conn_send_quantum(conn);
        case 14: return io_result(env, quiche_conn_dgram_max_writable_len(conn));
        case 15: return io_result(env, quiche_conn_dgram_recv_front_len(conn));
        case 16: return quiche_conn_dgram_recv_queue_len(conn);
        case 17: return quiche_conn_dgram_recv_queue_byte_size(conn);
        case 18: return quiche_conn_dgram_send_queue_len(conn);
        case 19: return quiche_conn_dgram_send_queue_byte_size(conn);
        case 20: return quiche_conn_is_dgram_send_queue_full(conn);
        case 21: return quiche_conn_is_dgram_recv_queue_full(conn);
        case 22: return (jlong) quiche_conn_retired_scids(conn);
        case 23: return (jlong) quiche_conn_available_dcids(conn);
        case 24: return (jlong) quiche_conn_scids_left(conn);
        case 25: return (jlong) quiche_conn_active_scids(conn);
        case 26: return io_result(env, quiche_conn_stream_capacity(conn, (uint64_t) argument));
        case 27: return quiche_conn_stream_readable(conn, (uint64_t) argument);
        case 28: return quiche_conn_stream_finished(conn, (uint64_t) argument);
        case 29: return quiche_conn_stream_readable_next(conn);
        case 30: return quiche_conn_stream_writable_next(conn);
        default: invalid(env, "Unknown connection query"); return -1;
    }
}

JNIEXPORT void JNICALL JN(connAction)(JNIEnv *env, jclass cls, jlong handle, jint option, jlong argument) {
    quiche_conn *conn = PTR(quiche_conn, handle);
    switch (option) {
        case 0: quiche_conn_on_timeout(conn); break;
        case 1: io_result(env, quiche_conn_send_ack_eliciting(conn)); break;
        case 2: check(env, quiche_conn_retire_dcid(conn, (uint64_t) argument)); break;
        case 3: check(env, quiche_conn_set_max_idle_timeout(conn, (uint64_t) argument)); break;
        default: invalid(env, "Unknown connection action");
    }
}

JNIEXPORT jint JNICALL JN(streamWritable)(JNIEnv *env, jclass cls, jlong handle, jlong stream, jlong length) {
    return (jint) check(env, quiche_conn_stream_writable(PTR(quiche_conn, handle), (uint64_t) stream, (size_t) length));
}

JNIEXPORT void JNICALL JN(streamPriority)(JNIEnv *env, jclass cls, jlong handle, jlong stream, jint urgency, jboolean incremental) {
    check(env, quiche_conn_stream_priority(PTR(quiche_conn, handle), (uint64_t) stream, (uint8_t) urgency, incremental));
}

JNIEXPORT void JNICALL JN(streamShutdown)(JNIEnv *env, jclass cls, jlong handle, jlong stream, jint direction, jlong error) {
    check(env, quiche_conn_stream_shutdown(PTR(quiche_conn, handle), (uint64_t) stream, (enum quiche_shutdown) direction, (uint64_t) error));
}

static bool reserve(JNIEnv *env, void **data, size_t *capacity, size_t count, size_t width) {
    if (count < *capacity) return true;
    size_t next = *capacity ? *capacity * 2 : 16;
    if (next <= count || next > (size_t) INT_MAX || next > SIZE_MAX / width) { oom(env); return false; }
    void *allocation = realloc(*data, next * width);
    if (!allocation) { oom(env); return false; }
    *data = allocation; *capacity = next; return true;

}
JNIEXPORT jlongArray JNICALL JN(streams)(JNIEnv *env, jclass cls, jlong handle, jboolean writable) {
    quiche_stream_iter *iter = writable ? quiche_conn_writable(PTR(quiche_conn, handle)) : quiche_conn_readable(PTR(quiche_conn, handle));
    if (!iter) { oom(env); return NULL; }
    jlong *data = NULL; size_t count = 0, capacity = 0; uint64_t stream;
    while (quiche_stream_iter_next(iter, &stream)) {
        if (!reserve(env, (void **) &data, &capacity, count, sizeof(*data))) break;
        data[count++] = (jlong) stream;
    }
    quiche_stream_iter_free(iter);
    jlongArray result = (*env)->ExceptionCheck(env) ? NULL : longs(env, data, count);
    free(data); return result;
}

JNIEXPORT jbyteArray JNICALL JN(connBytes)(JNIEnv *env, jclass cls, jlong handle, jint option) {
    const uint8_t *data = NULL; size_t length = 0; quiche_conn *conn = PTR(quiche_conn, handle);
    switch (option) {
        case 0: quiche_conn_trace_id(conn, &data, &length); break;
        case 1: quiche_conn_source_id(conn, &data, &length); break;
        case 2: quiche_conn_destination_id(conn, &data, &length); break;
        case 3: quiche_conn_application_proto(conn, &data, &length); break;
        case 4: quiche_conn_peer_cert(conn, &data, &length); break;
        case 5: quiche_conn_session(conn, &data, &length); break;
        case 6: quiche_conn_server_name(conn, &data, &length); break;
        default: invalid(env, "Unknown bytes query"); return NULL;
    }
    return bytes(env, data, length);
}

JNIEXPORT jboolean JNICALL JN(connText)(JNIEnv *env, jclass cls, jlong handle, jint option, jbyteArray text, jbyteArray extra, jbyteArray extra2) {
    byte_slice value = copy_bytes(env, text), title = { NULL, 0 }, description = { NULL, 0 };
    if (extra) title = copy_bytes(env, extra);
    if (extra2) description = copy_bytes(env, extra2);
    bool result = false;
    if (!(*env)->ExceptionCheck(env)) {
        if (option == 0) result = quiche_conn_set_keylog_path(PTR(quiche_conn, handle), (char *) value.data);
        else if (option == 1) result = quiche_conn_set_qlog_path(PTR(quiche_conn, handle), (char *) value.data, (char *) title.data, (char *) description.data);
        else invalid(env, "Unknown connection text option");
    }
    free(value.data); free(title.data); free(description.data); return result;
}

JNIEXPORT void JNICALL JN(setSession)(JNIEnv *env, jclass cls, jlong handle, jbyteArray input) {
    byte_slice data = copy_bytes(env, input); if (!data.data) return;
    int result = quiche_conn_set_session(PTR(quiche_conn, handle), data.data, data.length);
    free(data.data); check(env, result);
}

JNIEXPORT void JNICALL JN(closeConnection)(JNIEnv *env, jclass cls, jlong handle, jboolean application, jlong error, jbyteArray input) {
    byte_slice data = copy_bytes(env, input); if (!data.data) return;
    int result = quiche_conn_close(PTR(quiche_conn, handle), application, (uint64_t) error, data.data, data.length);
    free(data.data); io_result(env, result);
}

JNIEXPORT jobject JNICALL JN(connectionError)(JNIEnv *env, jclass cls, jlong handle, jboolean peer) {
    bool application; uint64_t code; const uint8_t *reason; size_t length;
    bool has_error = peer ? quiche_conn_peer_error(PTR(quiche_conn, handle), &application, &code, &reason, &length)
        : quiche_conn_local_error(PTR(quiche_conn, handle), &application, &code, &reason, &length);
    if (!has_error) return NULL;
    jbyteArray copied = bytes(env, reason, length);
    jobject result = new_obj(env, &jni.connection_error, (jboolean) application, (jlong) code, copied);
    (*env)->DeleteLocalRef(env, copied); return result;
}

JNIEXPORT jint JNICALL JN(datagram)(JNIEnv *env, jclass cls, jlong handle, jboolean send, jobject input, jint offset, jint length) {
    uint8_t *data = buffer(env, input, offset, length); if (!data) return -1;
    return (jint) io_result(env, send ? quiche_conn_dgram_send(PTR(quiche_conn, handle), data, (size_t) length)
                                     : quiche_conn_dgram_recv(PTR(quiche_conn, handle), data, (size_t) length));
}

typedef struct { JNIEnv *env; jobject predicate; jmethodID method; } purge_context;
static _Thread_local purge_context *current_purge;

static bool purge_callback(uint8_t *data, size_t length) {
    purge_context *context = current_purge; JNIEnv *env = context->env;
    if ((*env)->ExceptionCheck(env)) return false;
    jbyteArray copy = bytes(env, data, length); if (!copy) return false;
    jboolean result = (*env)->CallBooleanMethod(env, context->predicate, context->method, copy);
    bool failed = (*env)->ExceptionCheck(env);
    (*env)->DeleteLocalRef(env, copy); return !failed && result;
}

JNIEXPORT void JNICALL JN(purgeDatagrams)(JNIEnv *env, jclass cls, jlong handle, jobject predicate) {
    jclass type = (*env)->GetObjectClass(env, predicate);
    if (!type) return;
    jmethodID method = (*env)->GetMethodID(env, type, "test", "(Ljava/lang/Object;)Z");
    (*env)->DeleteLocalRef(env, type); if (!method) return;
    purge_context context = { env, predicate, method }, *previous = current_purge;
    current_purge = &context;
    quiche_conn_dgram_purge_outgoing(PTR(quiche_conn, handle), purge_callback);
    current_purge = previous;
}

typedef struct { uint8_t id[QUICHE_MAX_CONN_ID_LEN]; size_t length; } copied_cid;

JNIEXPORT jobjectArray JNICALL JN(connectionIds)(JNIEnv *env, jclass cls, jlong handle, jboolean retired) {
    quiche_connection_id_iter *iter = retired ? quiche_conn_retired_scid_iter(PTR(quiche_conn, handle)) : quiche_conn_source_ids(PTR(quiche_conn, handle));
    if (!iter) { oom(env); return NULL; }
    copied_cid *data = NULL; size_t count = 0, capacity = 0; const uint8_t *id; size_t length;
    while (quiche_connection_id_iter_next(iter, &id, &length)) {
        if (length > QUICHE_MAX_CONN_ID_LEN) { invalid(env, "Invalid native connection ID"); break; }
        if (!reserve(env, (void **) &data, &capacity, count, sizeof(*data))) break;
        memcpy(data[count].id, id, length); data[count++].length = length;
    }
    quiche_connection_id_iter_free(iter);
    if ((*env)->ExceptionCheck(env)) { free(data); return NULL; }
    jobjectArray result = (*env)->NewObjectArray(env, (jsize) count, jni.cls_byte_array, NULL);
    for (size_t i = 0; result && i < count; i++) {
        jbyteArray value = bytes(env, data[i].id, data[i].length); if (!value) break;
        (*env)->SetObjectArrayElement(env, result, (jsize) i, value); (*env)->DeleteLocalRef(env, value);
        if ((*env)->ExceptionCheck(env)) break;
    }
    free(data); return result;
}

JNIEXPORT jlong JNICALL JN(newScid)(JNIEnv *env, jclass cls, jlong handle, jbyteArray input, jbyteArray reset_token, jboolean retire) {
    byte_slice id = copy_bytes(env, input), token = copy_bytes(env, reset_token); uint64_t sequence = 0;
    int result = -1;
    if (id.data && token.data) {
        if (token.length != 16 || id.length > QUICHE_MAX_CONN_ID_LEN) invalid(env, "Invalid CID or reset token length");
        else result = quiche_conn_new_scid(PTR(quiche_conn, handle), id.data, id.length, token.data, retire, &sequence);
    }
    free(id.data); free(token.data); check(env, result); return (jlong) sequence;
}

JNIEXPORT jlong JNICALL JN(pathAction)(JNIEnv *env, jclass cls, jlong handle, jint option, jbyteArray local, jbyteArray peer) {
    struct sockaddr_storage source, destination; socklen_t source_len, destination_len = 0;
    if (option != 1 && !peer) { invalid(env, "Missing peer socket address"); return -1; }
    if (!address(env, local, &source, &source_len) || (peer && !address(env, peer, &destination, &destination_len))) return -1;
    quiche_conn *conn = PTR(quiche_conn, handle); uint64_t sequence = 0; int result = 0;
    switch (option) {
        case 0: result = quiche_conn_probe_path(conn, (struct sockaddr *) &source, source_len, (struct sockaddr *) &destination, destination_len, &sequence); break;
        case 1: result = quiche_conn_migrate_source(conn, (struct sockaddr *) &source, source_len, &sequence); break;
        case 2: result = quiche_conn_migrate(conn, (struct sockaddr *) &source, source_len, (struct sockaddr *) &destination, destination_len, &sequence); break;
        case 3: return check(env, quiche_conn_is_path_validated(conn, (struct sockaddr *) &source, source_len, (struct sockaddr *) &destination, destination_len));
        case 4: return io_result(env, quiche_conn_send_ack_eliciting_on_path(conn, (struct sockaddr *) &source, source_len, (struct sockaddr *) &destination, destination_len));
        case 5: return (jlong) quiche_conn_send_quantum_on_path(conn, (struct sockaddr *) &source, source_len, (struct sockaddr *) &destination, destination_len);
        default: invalid(env, "Unknown path action"); return -1;
    }
    check(env, result); return (jlong) sequence;
}

JNIEXPORT jobject JNICALL JN(pathEvent)(JNIEnv *env, jclass cls, jlong handle) {
    quiche_path_event *event = quiche_conn_path_event_next(PTR(quiche_conn, handle)); if (!event) return NULL;
    enum quiche_path_event_type type = quiche_path_event_type(event);
    struct sockaddr_storage local, peer, old_local, old_peer;
    socklen_t local_len = sizeof(local), peer_len = sizeof(peer), old_local_len = sizeof(old_local), old_peer_len = sizeof(old_peer);
    uint64_t id = 0; size_t pmtu = 0;
    switch (type) {
        case QUICHE_PATH_EVENT_NEW: quiche_path_event_new(event, &local, &local_len, &peer, &peer_len); break;
        case QUICHE_PATH_EVENT_VALIDATED: quiche_path_event_validated(event, &local, &local_len, &peer, &peer_len); break;
        case QUICHE_PATH_EVENT_FAILED_VALIDATION: quiche_path_event_failed_validation(event, &local, &local_len, &peer, &peer_len); break;
        case QUICHE_PATH_EVENT_CLOSED: quiche_path_event_closed(event, &local, &local_len, &peer, &peer_len); break;
        case QUICHE_PATH_EVENT_PEER_MIGRATED: quiche_path_event_peer_migrated(event, &local, &local_len, &peer, &peer_len); break;
        case QUICHE_PATH_EVENT_PMTU_UPDATED: quiche_path_event_pmtu_updated(event, &local, &local_len, &peer, &peer_len, &pmtu); break;
        case QUICHE_PATH_EVENT_REUSED_SOURCE_CONNECTION_ID:
            quiche_path_event_reused_source_connection_id(event, &id, &old_local, &old_local_len, &old_peer, &old_peer_len, &local, &local_len, &peer, &peer_len); break;
        default: quiche_path_event_free(event); invalid(env, "Unknown native path event"); return NULL;
    }
    jobject from = java_address(env, (struct sockaddr *) &local);
    jobject to = (*env)->ExceptionCheck(env) ? NULL : java_address(env, (struct sockaddr *) &peer);
    jobject old_from = NULL, old_to = NULL;
    if (type == QUICHE_PATH_EVENT_REUSED_SOURCE_CONNECTION_ID && !(*env)->ExceptionCheck(env)) {
        old_from = java_address(env, (struct sockaddr *) &old_local);
        if (!(*env)->ExceptionCheck(env)) old_to = java_address(env, (struct sockaddr *) &old_peer);
    }
    quiche_path_event_free(event);
    jobject result = new_obj(env, &jni.path_event, (jint) type, from, to, old_from, old_to, (jlong) id, (jlong) pmtu);
    (*env)->DeleteLocalRef(env, from); (*env)->DeleteLocalRef(env, to); (*env)->DeleteLocalRef(env, old_from); (*env)->DeleteLocalRef(env, old_to);
    return result;
}

JNIEXPORT jobjectArray JNICALL JN(paths)(JNIEnv *env, jclass cls, jlong handle, jbyteArray local) {
    struct sockaddr_storage source; socklen_t source_len;
    if (!address(env, local, &source, &source_len)) return NULL;
    quiche_socket_addr_iter *iter = quiche_conn_paths_iter(PTR(quiche_conn, handle), (struct sockaddr *) &source, source_len);
    if (!iter) { oom(env); return NULL; }
    struct sockaddr_storage *data = NULL, peer; size_t count = 0, capacity = 0, length = sizeof(peer);
    while (quiche_socket_addr_iter_next(iter, &peer, &length)) {
        if (!reserve(env, (void **) &data, &capacity, count, sizeof(*data))) break;
        data[count++] = peer; length = sizeof(peer);
    }
    quiche_socket_addr_iter_free(iter);
    if ((*env)->ExceptionCheck(env)) { free(data); return NULL; }
    jobjectArray result = (*env)->NewObjectArray(env, (jsize) count, jni.cls_inet_socket_address, NULL);
    for (size_t i = 0; result && i < count; i++) {
        jobject value = java_address(env, (struct sockaddr *) &data[i]); if (!value) break;
        (*env)->SetObjectArrayElement(env, result, (jsize) i, value); (*env)->DeleteLocalRef(env, value);
        if ((*env)->ExceptionCheck(env)) break;
    }
    free(data); return result;
}

JNIEXPORT jint JNICALL JN(putVarint)(JNIEnv *env, jclass cls, jobject output, jint offset, jint length, jlong value) {
    uint8_t *data = buffer(env, output, offset, length); if (!data) return -1;
    uint64_t encoded = (uint64_t) value;
    int result = quiche_put_varint(data, (size_t) length, encoded);
    if (check(env, result) < 0) return -1;
    return encoded < 64ULL ? 1 : encoded < 16384ULL ? 2 : encoded < 1073741824ULL ? 4 : 8;
}

JNIEXPORT jlongArray JNICALL JN(getVarint)(JNIEnv *env, jclass cls, jobject input, jint offset, jint length) {
    uint8_t *data = buffer(env, input, offset, length); if (!data) return NULL;
    uint64_t value = 0; ssize_t result = quiche_get_varint(data, (size_t) length, &value);
    if (check(env, result) < 0) return NULL;
    jlong values[] = { (jlong) value, (jlong) result }; return longs(env, values, 2);
}

#include "h3.inc"
#include "logging.inc"
#include "generated.inc"
