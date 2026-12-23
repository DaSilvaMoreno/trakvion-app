# Executável de testes do núcleo do motor (sem Oboe), compilado com o NDK.
# Uso: native-tests/run-device-tests.sh
cmake_minimum_required(VERSION 3.22.1)
project(trakvion_native_tests LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../app/src/main/cpp)

add_executable(trakvion_native_tests
        engine_tests.cpp
        ${CORE_DIR}/engine/Metronome.cpp
        ${CORE_DIR}/engine/Transposer.cpp
        ${CORE_DIR}/engine/MixerCore.cpp
        ${CORE_DIR}/engine/PcmConvert.cpp
        ${CORE_DIR}/engine/PeakExtractor.cpp
        ${CORE_DIR}/engine/PresentationClock.cpp
        ${CORE_DIR}/engine/Resampler.cpp
        ${CORE_DIR}/engine/FdSource.cpp
        ${CORE_DIR}/engine/StreamingSession.cpp
        ${CORE_DIR}/engine/TrackStreamReader.cpp
        ${CORE_DIR}/engine/TrackLoader.cpp)

target_include_directories(trakvion_native_tests PRIVATE ${CORE_DIR})
target_compile_options(trakvion_native_tests PRIVATE -Wall -Wextra)
