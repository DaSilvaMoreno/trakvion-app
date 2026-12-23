# Leitura da voz guia (trakvion_guide): biblioteca separada da trakvion, carregada só quando a leitura é usada.
#  - PC: só os cabeçalhos do whisper.cpp (WHISPER_DIR, a versão fixada em desktop/guide/LEIA-ME.md); a biblioteca
#    dele é carregada na hora (desktop/guide/build-guide.ps1 compila as duas).
#  - Android: o whisper.cpp vem compilado e ligado aqui dentro (o Android não extrai as .so do APK para uma pasta, e
#    o carregamento de módulos por pasta do ggml não funcionaria).
cmake_minimum_required(VERSION 3.18)
project(trakvion_guide C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT WHISPER_DIR)
    message(FATAL_ERROR "WHISPER_DIR: pasta do código do whisper.cpp (desktop/guide/fetch-whisper.ps1)")
endif()

add_library(trakvion_guide SHARED
        GuideAudio.cpp
        GuideReader.cpp
        guide_jni.cpp)

target_include_directories(trakvion_guide PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/..
        ${WHISPER_DIR}/include
        ${WHISPER_DIR}/ggml/include)

if(ANDROID)
    # Sempre otimizado, também na versão de depuração do app (sem otimização o reconhecimento fica muitas vezes
    # mais lento). Só nesta pasta: o resto do app não muda.
    set(CMAKE_C_FLAGS_DEBUG "-O3 -DNDEBUG")
    set(CMAKE_CXX_FLAGS_DEBUG "-O3 -DNDEBUG")
    # CMP0077 nova: o option(BUILD_SHARED_LIBS) do whisper.cpp respeita o OFF daqui (com a antiga, saíam libwhisper.so,
    # libggml*.so e libparakeet.so separadas no APK).
    set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
    set(BUILD_SHARED_LIBS OFF)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
    set(GGML_CCACHE OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(WHISPER_SDL2 OFF CACHE BOOL "" FORCE)
    set(WHISPER_CURL OFF CACHE BOOL "" FORCE)
    add_subdirectory(${WHISPER_DIR} whisper EXCLUDE_FROM_ALL)
    target_compile_options(trakvion_guide PRIVATE -O2)
    target_compile_definitions(trakvion_guide PRIVATE TRAKVION_GUIDE_STATIC)
    target_link_libraries(trakvion_guide PRIVATE whisper dl)
elseif(APPLE)
    # Mac: como no Android, o whisper.cpp ligado aqui dentro (uma .dylib só, sem módulos do ggml por pasta).
    # Processador com o Accelerate da Apple; sem Metal (não validado; a leitura é curta pelo processador).
    set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
    set(BUILD_SHARED_LIBS OFF)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    set(GGML_METAL OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
    set(GGML_CCACHE OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(WHISPER_SDL2 OFF CACHE BOOL "" FORCE)
    set(WHISPER_CURL OFF CACHE BOOL "" FORCE)
    add_subdirectory(${WHISPER_DIR} whisper EXCLUDE_FROM_ALL)
    target_compile_definitions(trakvion_guide PRIVATE TRAKVION_GUIDE_STATIC)
    target_include_directories(trakvion_guide PRIVATE ${JDK_HOME}/include ${JDK_HOME}/include/darwin)
    target_link_libraries(trakvion_guide PRIVATE whisper)
elseif(WIN32)
    target_include_directories(trakvion_guide PRIVATE ${JDK_HOME}/include ${JDK_HOME}/include/win32)
    # Sem dependências além do Windows (libc++ embutido), e nomes JNI sem decoração.
    target_link_options(trakvion_guide PRIVATE -static -Wl,--kill-at)
else()
    target_include_directories(trakvion_guide PRIVATE ${JDK_HOME}/include ${JDK_HOME}/include/darwin ${JDK_HOME}/include/linux)
endif()
