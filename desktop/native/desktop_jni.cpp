// Funções JNI só das versões de PC, Windows e Mac (com.matheus.trakvion.desktop.DesktopNative).

#include <jni.h>

#include <fcntl.h>
#ifdef _WIN32
#include <io.h>
#else
#include <unistd.h>
#endif

#include <string>

#include "AudioEngine.h"
#include "asio/asio_host.h"

namespace {

jobjectArray toJavaStrings(JNIEnv* env, const std::vector<std::string>& names) {
    jobjectArray array = env->NewObjectArray(static_cast<jsize>(names.size()), env->FindClass("java/lang/String"), nullptr);
    if (array == nullptr) return nullptr;
    for (size_t i = 0; i < names.size(); ++i) {
        jstring name = env->NewStringUTF(names[i].c_str());
        env->SetObjectArrayElement(array, static_cast<jsize>(i), name);
        env->DeleteLocalRef(name);
    }
    return array;
}

#ifdef _WIN32
int openReadOnly(JNIEnv* env, jstring path) {
    const jchar* chars = env->GetStringChars(path, nullptr);
    if (chars == nullptr) return -1;
    std::wstring wide(reinterpret_cast<const wchar_t*>(chars), static_cast<size_t>(env->GetStringLength(path)));
    env->ReleaseStringChars(path, chars);
    return _wopen(wide.c_str(), _O_RDONLY | _O_BINARY);
}
#else
// Caminho em UTF-8 de verdade (o GetStringUTFChars do Java muda emojis e outros caracteres fora do básico).
int openReadOnly(JNIEnv* env, jstring path) {
    const jchar* chars = env->GetStringChars(path, nullptr);
    if (chars == nullptr) return -1;
    const jsize length = env->GetStringLength(path);
    std::string utf8;
    for (jsize i = 0; i < length; ++i) {
        uint32_t c = chars[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < length && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
            c = 0x10000 + ((c - 0xD800) << 10) + (chars[++i] - 0xDC00);
        }
        if (c < 0x80) {
            utf8 += static_cast<char>(c);
        } else if (c < 0x800) {
            utf8 += static_cast<char>(0xC0 | (c >> 6));
            utf8 += static_cast<char>(0x80 | (c & 0x3F));
        } else if (c < 0x10000) {
            utf8 += static_cast<char>(0xE0 | (c >> 12));
            utf8 += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            utf8 += static_cast<char>(0x80 | (c & 0x3F));
        } else {
            utf8 += static_cast<char>(0xF0 | (c >> 18));
            utf8 += static_cast<char>(0x80 | ((c >> 12) & 0x3F));
            utf8 += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            utf8 += static_cast<char>(0x80 | (c & 0x3F));
        }
    }
    env->ReleaseStringChars(path, chars);
    return open(utf8.c_str(), O_RDONLY);
}
#endif

}  // namespace

extern "C" {

// Abre o arquivo para o motor (só leitura). Descritor ou -1.
JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_desktop_DesktopNative_nativeOpenFile(JNIEnv* env, jclass, jstring path) {
    return openReadOnly(env, path);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_desktop_DesktopNative_nativeCloseFile(JNIEnv*, jclass, jint fd) {
#ifdef _WIN32
    if (fd >= 0) _close(fd);
#else
    if (fd >= 0) close(fd);
#endif
}

// Nomes das saídas de áudio do sistema (id da saída = 1 + índice).
JNIEXPORT jobjectArray JNICALL
Java_com_matheus_trakvion_desktop_DesktopNative_nativeOutputNames(JNIEnv* env, jclass) {
    return toJavaStrings(env, trakvion::desktopOutputNames());
}

// Drivers ASIO instalados (id da saída = asiohost::kFirstId + índice). Vazio no Mac.
JNIEXPORT jobjectArray JNICALL
Java_com_matheus_trakvion_desktop_DesktopNative_nativeAsioDriverNames(JNIEnv* env, jclass) {
    return toJavaStrings(env, asiohost::driverNames());
}

// Abre o painel do driver ASIO (no ASIO4ALL: placa usada e tamanho do buffer).
JNIEXPORT void JNICALL
Java_com_matheus_trakvion_desktop_DesktopNative_nativeAsioControlPanel(JNIEnv*, jclass, jint driverIndex) {
    asiohost::showControlPanel(driverIndex);
}

// App fechando: para e solta o driver ASIO antes de o processo acabar (driver que morre tocando
// pode travar o processo dentro do Windows e segurar a placa).
JNIEXPORT void JNICALL
Java_com_matheus_trakvion_desktop_DesktopNative_nativeAsioShutdown(JNIEnv*, jclass) {
    asiohost::stop();
    asiohost::close();
}

}  // extern "C"
