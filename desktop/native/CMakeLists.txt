# Motor de áudio do Trakvion para Windows (trakvion.dll, LLVM-MinGW) e macOS (libtrakvion.dylib, Xcode).
# O núcleo (engine/) e a ponte JNI são os mesmos arquivos do app Android; só a saída de áudio
# (AudioEngine, miniaudio no lugar do Oboe) e, no Windows, a leitura de arquivo (FdSourceWin) são daqui.
# Uso: desktop/build-native.ps1 (Windows) ou desktop/build-mac.sh (Mac)
cmake_minimum_required(VERSION 3.22.1)
project(trakvion_desktop LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp)
if(NOT DEFINED JDK_HOME)
    message(FATAL_ERROR "Informe -DJDK_HOME=<pasta do JDK> (precisa de include/jni.h)")
endif()

# O jni_bridge.cpp inclui "AudioEngine.h" entre aspas, que acharia o do Android (mesma pasta).
# Uma cópia feita na compilação passa a achar primeiro o AudioEngine.h desta pasta.
configure_file(${CORE_DIR}/jni_bridge.cpp ${CMAKE_CURRENT_BINARY_DIR}/jni_bridge.cpp COPYONLY)

# Leitura posicional dos arquivos: no Mac é a mesma do Android (pread); no Windows, ReadFile.
if(APPLE)
    set(FD_SOURCE ${CORE_DIR}/engine/FdSource.cpp)
else()
    set(FD_SOURCE FdSourceWin.cpp)
endif()

# Bluetooth MIDI do pedal (ble/, igual no SF2 Studio): WinRT no Windows, CoreBluetooth no Mac.
if(APPLE)
    enable_language(OBJCXX)
    set(BLE_SOURCE ble/ble_midi_mac.mm)
    set_source_files_properties(ble/ble_midi_mac.mm PROPERTIES COMPILE_OPTIONS "-fobjc-arc")
else()
    set(BLE_SOURCE ble/ble_midi_win.cpp)
endif()

add_library(trakvion SHARED
        AudioEngine.cpp
        ${FD_SOURCE}
        desktop_jni.cpp
        asio/asio_host.cpp
        ble/ble_jni.cpp
        ${BLE_SOURCE}
        ${CMAKE_CURRENT_BINARY_DIR}/jni_bridge.cpp
        ${CORE_DIR}/engine/Metronome.cpp
        ${CORE_DIR}/engine/Transposer.cpp
        ${CORE_DIR}/engine/MixerCore.cpp
        ${CORE_DIR}/engine/PcmConvert.cpp
        ${CORE_DIR}/engine/PeakExtractor.cpp
        ${CORE_DIR}/engine/PresentationClock.cpp
        ${CORE_DIR}/engine/Resampler.cpp
        ${CORE_DIR}/engine/Mp3Stream.cpp
        ${CORE_DIR}/engine/StreamingSession.cpp
        ${CORE_DIR}/engine/TrackStreamReader.cpp
        ${CORE_DIR}/engine/TrackLoader.cpp)

target_include_directories(trakvion PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CORE_DIR}
        ${JDK_HOME}/include)
target_compile_options(trakvion PRIVATE -O2)
set_source_files_properties(${CORE_DIR}/engine/Mp3Stream.cpp AudioEngine.cpp PROPERTIES COMPILE_OPTIONS "-w")

# Separação de faixas por IA: a receita do HT-Demucs em C++ e a rede no ONNX Runtime (Windows: DirectML/CPU;
# Mac: processador), carregado na hora do uso. Mesmo código do Android (app/src/main/cpp/separator).
target_sources(trakvion PRIVATE
        ${CORE_DIR}/separator/StemSeparator.cpp
        ${CORE_DIR}/separator/OrtBackend.cpp
        ${CORE_DIR}/separator/separator_jni.cpp
        # Análise de estrutura (All-In-One): espectrograma + modelo ONNX, mesmo ONNX Runtime da separação.
        ${CORE_DIR}/analyzer/StructureFeatures.cpp
        ${CORE_DIR}/analyzer/OnnxModel.cpp
        ${CORE_DIR}/analyzer/analyzer_jni.cpp)
set_source_files_properties(${CORE_DIR}/separator/OrtBackend.cpp ${CORE_DIR}/analyzer/OnnxModel.cpp
        PROPERTIES COMPILE_OPTIONS "-Wno-macro-redefined")

if(APPLE)
    target_include_directories(trakvion PRIVATE ${JDK_HOME}/include/darwin)
    # pread64 é do Linux; no Mac o pread já usa deslocamento de 64 bits.
    target_compile_definitions(trakvion PRIVATE pread64=pread)
    # ONNX Runtime no Mac: a 1.23.2 é a última publicada para Intel (NuGet Microsoft.ML.OnnxRuntime, osx-x64),
    # com a API 23; os cabeçalhos são da 1.24 (API 24).
    target_compile_definitions(trakvion PRIVATE TRAKVION_ORT_API_VERSION=23)
    target_link_libraries(trakvion PRIVATE "-framework CoreFoundation" "-framework CoreAudio" "-framework AudioToolbox"
            "-framework Foundation" "-framework CoreBluetooth")
else()
    target_include_directories(trakvion PRIVATE ${JDK_HOME}/include/win32)
    # ole32: drivers ASIO (asio/, igual no SF2 Studio) são objetos COM.
    target_link_libraries(trakvion PRIVATE runtimeobject ole32)
    # Sem dependência das DLLs do MinGW: o .exe final leva só a trakvion.dll.
    target_link_options(trakvion PRIVATE -static -Wl,--kill-at)
    set_target_properties(trakvion PROPERTIES PREFIX "")
endif()
