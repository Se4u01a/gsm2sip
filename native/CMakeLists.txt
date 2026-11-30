cmake_minimum_required(VERSION 3.20)
project(gsm2sip_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

find_package(Threads REQUIRED)
enable_testing()

set(GSM2SIP_STRICT_WARNINGS)
if(MSVC)
    list(APPEND GSM2SIP_STRICT_WARNINGS /W4 /WX)
else()
    list(APPEND GSM2SIP_STRICT_WARNINGS -Wall -Wextra -Werror -Wpedantic)
endif()

# ---------------------------------------------------------------------------
# Pure host-testable C++ components (zero pjlib/pjmedia dependencies)
# ---------------------------------------------------------------------------
add_library(gsm2sip_core INTERFACE)
target_include_directories(gsm2sip_core INTERFACE
    "${CMAKE_CURRENT_SOURCE_DIR}/src"
)

add_executable(test_frame_queue tests/test_frame_queue.cpp)
target_link_libraries(test_frame_queue PRIVATE gsm2sip_core Threads::Threads)
target_compile_options(test_frame_queue PRIVATE ${GSM2SIP_STRICT_WARNINGS})
add_test(NAME frame_queue COMMAND test_frame_queue)

add_executable(test_sip_filter_policy tests/test_sip_filter_policy.cpp)
target_link_libraries(test_sip_filter_policy PRIVATE gsm2sip_core Threads::Threads)
target_compile_options(test_sip_filter_policy PRIVATE ${GSM2SIP_STRICT_WARNINGS})
add_test(NAME sip_filter_policy COMMAND test_sip_filter_policy)

# ---------------------------------------------------------------------------
# Optional PJSIP 2.18 native layer & Linux integration test
# Enabled when -DGSM2SIP_PJSIP_DIR=/path/to/built/pjproject is passed.
# ---------------------------------------------------------------------------
set(GSM2SIP_PJSIP_DIR "" CACHE PATH "Path to a configured and built PJPROJECT 2.18 tree")

if(GSM2SIP_PJSIP_DIR)
    if(NOT EXISTS "${GSM2SIP_PJSIP_DIR}/build.mak")
        message(FATAL_ERROR "GSM2SIP_PJSIP_DIR=${GSM2SIP_PJSIP_DIR} does not contain build.mak")
    endif()

    function(gsm2sip_read_pj_var out_var var_name)
        set(_tmp_mk "${CMAKE_CURRENT_BINARY_DIR}/_read_${var_name}.mk")
        file(WRITE "${_tmp_mk}"
            "include build.mak\n"
            "include build/common.mak\n"
            "print_var:\n"
            "\t@printf '%s' \"$(${var_name})\"\n"
        )
        execute_process(
            COMMAND make -s -C "${GSM2SIP_PJSIP_DIR}" -f "${_tmp_mk}" print_var
            OUTPUT_VARIABLE _val
            RESULT_VARIABLE _rc
        )
        if(NOT _rc EQUAL 0)
            message(FATAL_ERROR "Failed to read ${var_name} from ${GSM2SIP_PJSIP_DIR}/build.mak")
        endif()
        separate_arguments(_list UNIX_COMMAND "${_val}")
        set(${out_var} "${_list}" PARENT_SCOPE)
    endfunction()

    gsm2sip_read_pj_var(PJ_CXXFLAGS_LIST PJ_CXXFLAGS)
    gsm2sip_read_pj_var(PJ_LDXXFLAGS_LIST PJ_LDXXFLAGS)
    gsm2sip_read_pj_var(PJ_LDXXLIBS_LIST PJ_LDXXLIBS)

    add_library(gsm2sip_pjsip_native STATIC
        src/sip_filter.cpp
        src/gsm_audio_port.cpp
    )
    target_link_libraries(gsm2sip_pjsip_native PUBLIC gsm2sip_core Threads::Threads)
    target_compile_options(gsm2sip_pjsip_native PRIVATE
        ${GSM2SIP_STRICT_WARNINGS}
        -Wno-pedantic
        ${PJ_CXXFLAGS_LIST}
    )

    add_executable(test_pjsip_integration tests/test_pjsip_integration.cpp)
    target_link_libraries(test_pjsip_integration PRIVATE
        gsm2sip_pjsip_native
        ${PJ_LDXXFLAGS_LIST}
        ${PJ_LDXXLIBS_LIST}
        Threads::Threads
    )
    target_compile_options(test_pjsip_integration PRIVATE
        ${GSM2SIP_STRICT_WARNINGS}
        -Wno-pedantic
        ${PJ_CXXFLAGS_LIST}
    )
    add_test(NAME pjsip_integration COMMAND test_pjsip_integration)
endif()
