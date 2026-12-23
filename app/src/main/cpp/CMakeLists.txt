cmake_minimum_required(VERSION 3.22.1)
project(trakvion LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

# Núcleo sem dependência de Android/Oboe: também compilado pelos testes em native-tests/.
add_library(trakvion_engine_core STATIC
        engine/Metronome.cpp
        engine/Transposer.cpp
        engine/MixerCore.cpp
        engine/PcmConvert.cpp
        engine/PeakExtractor.cpp
        engine/PresentationClock.cpp
        engine/Resampler.cpp
        engine/FdSource.cpp
        engine/Mp3Stream.cpp
        engine/StreamingSession.cpp
        engine/TrackStreamReader.cpp
        engine/TrackLoader.cpp)
target_include_directories(trakvion_engine_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(trakvion_engine_core PRIVATE -Wall -Wextra)
# O núcleo roda na thread de áudio: sempre otimizado, também no app de depuração (sem otimização,
# o transpose da Etapa 4.14 não termina a tempo e o som falha). -O2 vem por último e vale.
target_compile_options(trakvion_engine_core PRIVATE -O2)
# minimp3 (third_party, sem alterações) dentro de Mp3Stream.cpp: os avisos são do código de terceiros.
set_source_files_properties(engine/Mp3Stream.cpp PROPERTIES COMPILE_OPTIONS "-w")

add_library(trakvion SHARED
        AudioEngine.cpp
        jni_bridge.cpp
        # Separação por IA (HT-Demucs): o ONNX Runtime do AAR é aberto com dlopen na hora do uso.
        separator/StemSeparator.cpp
        separator/OrtBackend.cpp
        separator/separator_jni.cpp
        # Análise de estrutura: compila em todas as plataformas, mas no Android ainda não é oferecida (sem validar).
        analyzer/StructureFeatures.cpp
        analyzer/OnnxModel.cpp
        analyzer/analyzer_jni.cpp)
target_compile_options(trakvion PRIVATE -Wall -Wextra)
target_link_libraries(trakvion trakvion_engine_core oboe::oboe android log dl)

# Leitura da voz guia (biblioteca própria, trakvion_guide, com o whisper.cpp dentro): só se o código do whisper.cpp
# foi baixado (desktop/guide/fetch-whisper.ps1); sem ele o app sai igual, sem "Ler voz guia".
set(WHISPER_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/whisper.cpp)
if(EXISTS ${WHISPER_DIR}/include/whisper.h)
    add_subdirectory(guide)
endif()
