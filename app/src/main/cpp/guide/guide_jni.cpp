// Ponte JNI da leitura da voz guia (com.matheus.trakvion.guide.NativeGuideBridge). Biblioteca própria
// (trakvion_guide), separada da trakvion: o whisper.cpp é carregado por ela na hora do uso.
#include <jni.h>

#include <chrono>
#include <cstdio>
#include <string>
#include <vector>

#include "guide/GuideAudio.h"
#include "guide/GuideReader.h"

using namespace trakvion::guide;

namespace {

std::string str(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

void setInfo(JNIEnv* env, jobjectArray info, const std::string& text) {
    jstring s = env->NewStringUTF(text.c_str());
    env->SetObjectArrayElement(info, 0, s);
    env->DeleteLocalRef(s);
}

}  // namespace

// Devolve [n, início, fim, probabilidade, ... (n vezes), duração em ms] e as palavras em texts[0]; nulo com o motivo
// em info[0] (senão "idioma | abrir s | reconhecer s | ler áudio s").
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_matheus_trakvion_guide_NativeGuideBridge_read(
        JNIEnv* env, jclass, jstring libraryDir, jstring modelPath, jint modelFd, jlong modelOffset, jlong modelLength,
        jstring vadPath, jint vadFd, jlong vadOffset, jlong vadLength, jstring audioPath, jint audioFd,
        jlong audioOffset, jlong audioLength, jstring language, jstring prompt, jint threads, jobjectArray texts,
        jobjectArray info) {
    const auto start = std::chrono::steady_clock::now();
    std::string error;
    std::vector<uint8_t> bytes;
    std::vector<float> audio;
    ReadResult result;
    if (!readFileBytes(str(env, audioPath), audioFd, audioOffset, audioLength, bytes, error) ||
        !decodeToMono16k(bytes, audio, result.durationMs, error)) {
        setInfo(env, info, error);
        return nullptr;
    }
    bytes.clear();
    bytes.shrink_to_fit();
    const double audioSeconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
    ReadOptions options;
    options.libraryDir = str(env, libraryDir);
    options.model = {str(env, modelPath), modelFd, modelOffset, modelLength};
    options.vad = {str(env, vadPath), vadFd, vadOffset, vadLength};
    options.language = str(env, language);
    options.prompt = str(env, prompt);
    options.threads = threads;
    if (!readGuide(options, audio, result, error)) {
        setInfo(env, info, error);
        return nullptr;
    }
    const jsize n = static_cast<jsize>(result.words.size());
    std::vector<float> packed;
    packed.reserve(static_cast<size_t>(2 + 3 * n));
    packed.push_back(static_cast<float>(n));
    for (const Word& w : result.words) {
        packed.push_back(static_cast<float>(w.startMs));
        packed.push_back(static_cast<float>(w.endMs));
        packed.push_back(w.probability);
    }
    packed.push_back(static_cast<float>(result.durationMs));
    jobjectArray words = env->NewObjectArray(n, env->FindClass("java/lang/String"), nullptr);
    for (jsize i = 0; i < n; ++i) {
        jstring s = env->NewStringUTF(result.words[static_cast<size_t>(i)].text.c_str());
        env->SetObjectArrayElement(words, i, s);
        env->DeleteLocalRef(s);
    }
    env->SetObjectArrayElement(texts, 0, words);
    char summary[160];
    std::snprintf(summary, sizeof(summary), "%s | %d trechos de fala | abrir %.1f s | reconhecer %.1f s | ler áudio %.1f s",
                  result.language.c_str(), result.spans, result.openSeconds, result.recognizeSeconds, audioSeconds);
    setInfo(env, info, summary);
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(packed.size()));
    env->SetFloatArrayRegion(out, 0, static_cast<jsize>(packed.size()), packed.data());
    return out;
}
