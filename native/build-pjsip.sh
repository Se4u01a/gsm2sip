#!/usr/bin/env bash
# Reproducible PJSIP 2.18 build script for gsm2sip.
#
# Targets:
#   --target=linux-test : builds PJSIP 2.18 for host Linux + runs C++ unit & PJSIP integration tests
#   --target=android    : cross-compiles PJSIP 2.18 + SWIG + gsm2sip JNI into a single libpjsua2.so
#                         for arm64-v8a (android-26) and deploys into app/src/pjsip/{java,jniLibs}
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

PJSIP_REPO="${PJSIP_REPO:-https://github.com/pjsip/pjproject.git}"
PJSIP_TAG="2.18"
PJSIP_COMMIT="bd4a7189d83d94237b6f42f3b8274664dbe6ff94"

ANDROID_NDK_VERSION="26.3.11579264"
TARGET_ABI="arm64-v8a"
APP_PLATFORM="android-26"

TARGET=""
JOBS="${PJSIP_JOBS:-${JOBS:-$(nproc 2>/dev/null || echo 4)}}"

usage() {
    cat <<EOF
Usage: $0 --target=<linux-test|android> [--jobs=N]

Pinned versions:
  PJPROJECT : tag ${PJSIP_TAG} (commit ${PJSIP_COMMIT})
  NDK       : ${ANDROID_NDK_VERSION}
  ABI       : ${TARGET_ABI}
  PLATFORM  : ${APP_PLATFORM}
EOF
}

for arg in "$@"; do
    case "${arg}" in
        --target=*)
            TARGET="${arg#*=}"
            ;;
        --jobs=*)
            JOBS="${arg#*=}"
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: ${arg}" >&2
            usage >&2
            exit 2
            ;;
    esac
done

if [[ -z "${TARGET}" ]]; then
    echo "ERROR: Missing --target=<linux-test|android>" >&2
    usage >&2
    exit 2
fi

ensure_pjsip_source() {
    local dest_dir="$1"
    local cache_dir="${PJPROJECT_DIR:-${SCRIPT_DIR}/.deps/pjproject}"

    if [[ ! -d "${cache_dir}/.git" ]]; then
        if [[ -n "${PJPROJECT_DIR:-}" ]]; then
            echo "ERROR: PJPROJECT_DIR must point to a local PJPROJECT clone" >&2
            exit 1
        fi
        echo "=== Cloning PJPROJECT ${PJSIP_TAG} into ${cache_dir} ==="
        mkdir -p "${SCRIPT_DIR}/.deps"
        git clone --branch "${PJSIP_TAG}" --depth 1 "${PJSIP_REPO}" "${cache_dir}"
    fi

    local cache_head
    cache_head="$(git -C "${cache_dir}" rev-parse HEAD)"
    if [[ "${cache_head}" != "${PJSIP_COMMIT}" ]]; then
        echo "ERROR: PJPROJECT cache HEAD (${cache_head}) != pinned commit (${PJSIP_COMMIT})" >&2
        exit 1
    fi

    if [[ ! -d "${dest_dir}/.git" ]]; then
        echo "=== Preparing clean PJPROJECT workspace at ${dest_dir} ==="
        mkdir -p "$(dirname "${dest_dir}")"
        git clone --no-hardlinks "${cache_dir}" "${dest_dir}"
    fi

    git -C "${dest_dir}" checkout --force "${PJSIP_COMMIT}"
    local actual_head
    actual_head="$(git -C "${dest_dir}" rev-parse HEAD)"
    if [[ "${actual_head}" != "${PJSIP_COMMIT}" ]]; then
        echo "ERROR: Workspace HEAD (${actual_head}) != pinned commit (${PJSIP_COMMIT})" >&2
        exit 1
    fi

    cp -f "${SCRIPT_DIR}/config_site.h" "${dest_dir}/pjlib/include/pj/config_site.h"
    echo "Verified PJPROJECT ${PJSIP_TAG} (${actual_head}) and installed config_site.h"
}

CONFIGURE_COMMON_FLAGS=(
    --disable-video
    --disable-ssl
    --disable-libsrtp
    --disable-android-mediacodec
    --disable-libwebrtc
    --disable-opencore-amr
    --disable-silk
    --disable-opus
    --disable-speex-codec
    --disable-ilbc-codec
    --disable-gsm-codec
    --disable-l16-codec
    --disable-g7221-codec
    --disable-bcg729
)

extract_mak_var() {
    local pjsip_dir="$1"
    local var_name="$2"
    make -s -C "${pjsip_dir}" -f - print_var <<EOF
include build.mak
include build/common.mak
print_var:
	@printf '%s' "\$(${var_name})"
EOF
}

build_linux_test() {
    local pjsip_dir="${SCRIPT_DIR}/.deps/pjproject-linux"
    ensure_pjsip_source "${pjsip_dir}"

    echo "=== Configuring PJPROJECT ${PJSIP_TAG} for Linux host tests ==="
    (
        cd "${pjsip_dir}"
        CFLAGS="-O2 -fPIC" CXXFLAGS="-O2 -fPIC" \
            ./configure "${CONFIGURE_COMMON_FLAGS[@]}" --disable-sound
        make dep -j"${JOBS}"
        make lib -j"${JOBS}"
    )

    local build_dir="${SCRIPT_DIR}/build-linux"
    echo "=== Building & running gsm2sip C++ unit + PJSIP integration tests ==="
    cmake -S "${SCRIPT_DIR}" -B "${build_dir}" -G Ninja \
        -DCMAKE_BUILD_TYPE=Debug \
        -DCMAKE_EXPORT_COMPILE_COMMANDS=ON \
        -DGSM2SIP_PJSIP_DIR="${pjsip_dir}"
    cmake --build "${build_dir}" -j"${JOBS}"
    ctest --test-dir "${build_dir}" --output-on-failure
}

build_android() {
    if ! command -v swig >/dev/null 2>&1; then
        echo "ERROR: swig not found in PATH" >&2
        exit 1
    fi
    echo "Using SWIG: $(swig -version | grep -i 'SWIG Version' | head -n 1)"

    if [[ -z "${ANDROID_NDK_ROOT:-}" ]]; then
        if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
            export ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}"
        elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk/${ANDROID_NDK_VERSION}" ]]; then
            export ANDROID_NDK_ROOT="${ANDROID_SDK_ROOT}/ndk/${ANDROID_NDK_VERSION}"
        elif [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk/${ANDROID_NDK_VERSION}" ]]; then
            export ANDROID_NDK_ROOT="${ANDROID_HOME}/ndk/${ANDROID_NDK_VERSION}"
        else
            echo "ERROR: ANDROID_NDK_ROOT/ANDROID_NDK_HOME is not set and NDK ${ANDROID_NDK_VERSION} not found" >&2
            exit 1
        fi
    fi

    if [[ ! -f "${ANDROID_NDK_ROOT}/source.properties" ]]; then
        echo "ERROR: Invalid ANDROID_NDK_ROOT=${ANDROID_NDK_ROOT}" >&2
        exit 1
    fi
    echo "Using Android NDK: ${ANDROID_NDK_ROOT} ($(grep '^Pkg.Revision' "${ANDROID_NDK_ROOT}/source.properties"))"

    local pjsip_dir="${SCRIPT_DIR}/.deps/pjproject-android"
    ensure_pjsip_source "${pjsip_dir}"

    echo "=== Configuring PJPROJECT ${PJSIP_TAG} for Android (${TARGET_ABI}, ${APP_PLATFORM}) ==="
    (
        cd "${pjsip_dir}"
        export TARGET_ABI="${TARGET_ABI}"
        export APP_PLATFORM="${APP_PLATFORM}"
        export ANDROID_NDK_ROOT="${ANDROID_NDK_ROOT}"
        ./configure-android --use-ndk-cflags "${CONFIGURE_COMMON_FLAGS[@]}"
        make dep -j"${JOBS}"
        make lib -j"${JOBS}"
    )

    echo "=== Generating PJSUA2 SWIG Java bindings ==="
    local swig_java_dir="${pjsip_dir}/pjsip-apps/src/swig/java"
    (
        cd "${swig_java_dir}"
        make -j"${JOBS}"
    )

    echo "=== Compiling gsm2sip custom C++ & JNI layer and linking into libpjsua2.so ==="
    local pj_cxx pj_cxxflags pj_ldxxflags pj_ldxxlibs std_cpp_lib target_arch
    pj_cxx="$(extract_mak_var "${pjsip_dir}" "PJ_CXX")"
    pj_cxxflags="$(extract_mak_var "${pjsip_dir}" "PJ_CXXFLAGS")"
    pj_ldxxflags="$(extract_mak_var "${pjsip_dir}" "PJ_LDXXFLAGS")"
    pj_ldxxlibs="$(extract_mak_var "${pjsip_dir}" "PJ_LDXXLIBS")"
    std_cpp_lib="$(extract_mak_var "${pjsip_dir}" "STD_CPP_LIB")"
    target_arch="$(extract_mak_var "${pjsip_dir}" "TARGET_ARCH")"

    local obj_dir="${SCRIPT_DIR}/build-android/obj"
    mkdir -p "${obj_dir}"

    local gsm2sip_sources=(
        "${SCRIPT_DIR}/src/sip_filter.cpp"
        "${SCRIPT_DIR}/src/gsm_audio_port.cpp"
        "${SCRIPT_DIR}/src/gsm2sip_jni.cpp"
    )
    local gsm2sip_objs=()
    for src in "${gsm2sip_sources[@]}"; do
        local base
        base="$(basename "${src}" .cpp)"
        local obj="${obj_dir}/${base}.o"
        # shellcheck disable=SC2086
        ${pj_cxx} -std=c++17 -fPIC -D__ANDROID__ -O2 -Wall -Wextra -Werror \
            -I"${SCRIPT_DIR}/src" ${pj_cxxflags} \
            -c "${src}" -o "${obj}"
        gsm2sip_objs+=("${obj}")
    done

    local out_jni_dir="${REPO_ROOT}/app/src/pjsip/jniLibs/${TARGET_ABI}"
    local out_java_dir="${REPO_ROOT}/app/src/pjsip/java/org/pjsip/pjsua2"
    mkdir -p "${out_jni_dir}" "${out_java_dir}"

    local version_script="${pjsip_dir}/pjsip-apps/src/swig/pjsua2jni.map"
    local out_so="${out_jni_dir}/libpjsua2.so"

    # Link PJSUA2 SWIG wrapper + gsm2sip C++/JNI into ONE libpjsua2.so so there is
    # exactly one PJSIP global state and zero JNI_OnLoad duplication.
    # shellcheck disable=SC2086
    ${pj_cxx} -shared -o "${out_so}" \
        "${swig_java_dir}/output/pjsua2_wrap.o" \
        "${gsm2sip_objs[@]}" \
        ${pj_ldxxflags} ${pj_ldxxlibs} \
        -landroid \
        -Wl,-soname,libpjsua2.so \
        -Wl,--version-script="${version_script}"

    cp -f "${std_cpp_lib}" "${out_jni_dir}/libc++_shared.so"

    # Sync generated PJSUA2 Java bindings (leave org/pjsip/gsm2sip/Gsm2SipJni.kt untouched).
    rm -f "${out_java_dir}"/*.java
    cp -f "${swig_java_dir}/android/pjsua2/src/main/java/org/pjsip/pjsua2/"*.java "${out_java_dir}/"

    # Verify critical exported JNI symbols in libpjsua2.so
    local nm_tool=""
    if command -v llvm-nm >/dev/null 2>&1; then
        nm_tool="llvm-nm"
    elif command -v nm >/dev/null 2>&1; then
        nm_tool="nm"
    else
        nm_tool="$(find "${ANDROID_NDK_ROOT}/toolchains/llvm/prebuilt" -name llvm-nm -type f 2>/dev/null | head -n 1 || true)"
    fi

    if [[ -z "${nm_tool}" ]]; then
        echo "ERROR: nm is required to verify JNI exports" >&2
        exit 1
    fi
    local exports="${obj_dir}/jni-exports.txt"
    "${nm_tool}" -D --defined-only "${out_so}" > "${exports}"
    for symbol in JNI_OnLoad Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeSelfTest; do
        if ! grep -Eq "[[:space:]]${symbol}(@.*)?$" "${exports}"; then
            echo "ERROR: ${symbol} not exported in ${out_so}" >&2
            exit 1
        fi
    done

    echo "=== Android PJSIP 2.18 build complete (${target_arch}) ==="
    ls -lh "${out_so}" "${out_jni_dir}/libc++_shared.so"
}

case "${TARGET}" in
    linux-test)
        build_linux_test
        ;;
    android)
        build_android
        ;;
    *)
        echo "ERROR: Unsupported target '${TARGET}' (expected linux-test or android)" >&2
        exit 2
        ;;
esac
