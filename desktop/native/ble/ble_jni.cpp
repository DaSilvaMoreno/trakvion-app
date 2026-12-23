// Ponte JNI do Bluetooth MIDI (ble_midi.h) para com.matheus.blemidi.NativeBle, a mesma classe nos dois
// apps. Os avisos chegam em threads do sistema: cada uma se liga à JVM (como daemon) na primeira vez.

#include <jni.h>

#include <vector>

#include "ble_midi.h"

namespace {

JavaVM* g_vm = nullptr;
jclass g_class = nullptr;
jmethodID g_onDevice = nullptr;
jmethodID g_onState = nullptr;
jmethodID g_onPacket = nullptr;

JNIEnv* attachedEnv() {
    if (!g_vm) return nullptr;
    JNIEnv* env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    if (g_vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&env), nullptr) != JNI_OK) return nullptr;
    return env;
}

// UTF-8 para jstring pelo UTF-16 (o NewStringUTF espera o UTF-8 modificado da JVM).
jstring javaString(JNIEnv* env, const char* text) {
    std::vector<jchar> out;
    const unsigned char* p = reinterpret_cast<const unsigned char*>(text ? text : "");
    while (*p) {
        unsigned code;
        int extra;
        if (*p < 0x80) { code = *p; extra = 0; }
        else if ((*p & 0xE0) == 0xC0) { code = *p & 0x1F; extra = 1; }
        else if ((*p & 0xF0) == 0xE0) { code = *p & 0x0F; extra = 2; }
        else if ((*p & 0xF8) == 0xF0) { code = *p & 0x07; extra = 3; }
        else { ++p; out.push_back(0xFFFD); continue; }
        ++p;
        bool valid = true;
        for (int i = 0; i < extra; ++i) {
            if ((*p & 0xC0) != 0x80) { valid = false; break; }
            code = (code << 6) | (*p++ & 0x3F);
        }
        if (!valid) { out.push_back(0xFFFD); continue; }
        if (code >= 0x10000) {
            code -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (code >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (code & 0x3FF)));
        } else {
            out.push_back(static_cast<jchar>(code));
        }
    }
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

void finish(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

void onDevice(const char* id, const char* name, int flags, int rssi) {
    JNIEnv* env = attachedEnv();
    if (!env) return;
    jstring jid = javaString(env, id);
    jstring jname = javaString(env, name);
    env->CallStaticVoidMethod(g_class, g_onDevice, jid, jname, static_cast<jint>(flags), static_cast<jint>(rssi));
    finish(env);
    env->DeleteLocalRef(jid);
    env->DeleteLocalRef(jname);
}

void onState(int state, const char* detail) {
    JNIEnv* env = attachedEnv();
    if (!env) return;
    jstring jdetail = javaString(env, detail);
    env->CallStaticVoidMethod(g_class, g_onState, static_cast<jint>(state), jdetail);
    finish(env);
    env->DeleteLocalRef(jdetail);
}

void onPacket(const uint8_t* data, int length) {
    JNIEnv* env = attachedEnv();
    if (!env) return;
    jbyteArray array = env->NewByteArray(length);
    if (!array) return finish(env);
    env->SetByteArrayRegion(array, 0, length, reinterpret_cast<const jbyte*>(data));
    env->CallStaticVoidMethod(g_class, g_onPacket, array);
    finish(env);
    env->DeleteLocalRef(array);
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_matheus_blemidi_NativeBle_nativeInit(JNIEnv* env, jclass cls) {
    if (!g_class) {
        env->GetJavaVM(&g_vm);
        g_class = static_cast<jclass>(env->NewGlobalRef(cls));
        g_onDevice = env->GetStaticMethodID(cls, "onNativeDevice", "(Ljava/lang/String;Ljava/lang/String;II)V");
        g_onState = env->GetStaticMethodID(cls, "onNativeState", "(ILjava/lang/String;)V");
        g_onPacket = env->GetStaticMethodID(cls, "onNativePacket", "([B)V");
        if (!g_onDevice || !g_onState || !g_onPacket) {
            finish(env);
            return JNI_FALSE;
        }
    }
    return blemidi::init({onDevice, onState, onPacket}) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_matheus_blemidi_NativeBle_nativeStartScan(JNIEnv*, jclass) {
    blemidi::startScan();
}

JNIEXPORT void JNICALL Java_com_matheus_blemidi_NativeBle_nativeStopScan(JNIEnv*, jclass) {
    blemidi::stopScan();
}

JNIEXPORT void JNICALL Java_com_matheus_blemidi_NativeBle_nativeConnect(JNIEnv* env, jclass, jstring id) {
    const char* text = env->GetStringUTFChars(id, nullptr);
    blemidi::connect(text);
    env->ReleaseStringUTFChars(id, text);
}

JNIEXPORT void JNICALL Java_com_matheus_blemidi_NativeBle_nativeDisconnect(JNIEnv*, jclass) {
    blemidi::disconnect();
}

} // extern "C"
