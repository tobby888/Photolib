# libjxl 0.11.2 and its pinned submodules. Populate once for all Zig targets.
cmake_minimum_required(VERSION 3.24)
if(NOT IS_ABSOLUTE "${CACHE_DIR}" OR NOT IS_ABSOLUTE "${SOURCE_DIR}")
    message(FATAL_ERROR "Provide absolute CACHE_DIR and SOURCE_DIR paths")
endif()

find_program(RUSTUP rustup HINTS "$ENV{HOME}/.cargo/bin" REQUIRED)
set(targets x86_64-unknown-linux-gnu x86_64-pc-windows-gnu)
if(CMAKE_HOST_SYSTEM_NAME STREQUAL "Darwin")
    list(APPEND targets aarch64-apple-darwin)
endif()
execute_process(COMMAND "${RUSTUP}" target list --toolchain stable --installed
    OUTPUT_VARIABLE installed RESULT_VARIABLE status)
if(NOT status EQUAL 0)
    execute_process(COMMAND "${RUSTUP}" toolchain install stable --profile minimal
        COMMAND_ERROR_IS_FATAL ANY)
endif()
foreach(target IN LISTS targets)
    if(NOT installed MATCHES "${target}")
        execute_process(COMMAND "${RUSTUP}" target add --toolchain stable "${target}"
            COMMAND_ERROR_IS_FATAL ANY)
    endif()
endforeach()

function(fetch name version archive_root digest destination)
    set(archive "${CACHE_DIR}/${name}-${version}.tar.gz")
    set(url "https://codeload.github.com/${name}/tar.gz/${version}")
    if(DEFINED ENV{PHOTOLIB_GITHUB_MIRROR} AND NOT "$ENV{PHOTOLIB_GITHUB_MIRROR}" STREQUAL "")
        string(REGEX REPLACE "/$" "" mirror "$ENV{PHOTOLIB_GITHUB_MIRROR}")
        set(url "${mirror}/${url}")
    endif()
    if(EXISTS "${archive}")
        file(SHA256 "${archive}" actual)
    endif()
    if(NOT "${actual}" STREQUAL "${digest}")
        get_filename_component(parent "${archive}" DIRECTORY)
        file(MAKE_DIRECTORY "${parent}")
        execute_process(COMMAND curl -fsSL --connect-timeout 30 --retry 5 --retry-all-errors
            -o "${archive}.part" "${url}" COMMAND_ERROR_IS_FATAL ANY)
        file(SHA256 "${archive}.part" actual)
        if(NOT actual STREQUAL digest)
            message(FATAL_ERROR "Invalid SHA256 for ${name} ${version}")
        endif()
        file(RENAME "${archive}.part" "${archive}")
    endif()
    if(NOT EXISTS "${destination}/.${digest}")
        file(ARCHIVE_EXTRACT INPUT "${archive}" DESTINATION "${SOURCE_DIR}/unpack")
        file(REMOVE_RECURSE "${destination}")
        file(RENAME "${SOURCE_DIR}/unpack/${archive_root}" "${destination}")
        file(TOUCH "${destination}/.${digest}")
    endif()
endfunction()

set(jxl "${SOURCE_DIR}/libjxl-0.11.2")
fetch(libjxl/libjxl v0.11.2 libjxl-0.11.2
    ab38928f7f6248e2a98cc184956021acb927b16a0dee71b4d260dc040a4320ea "${jxl}")
fetch(google/highway 1.3.0 highway-1.3.0
    07b3c1ba2c1096878a85a31a5b9b3757427af963b1141ca904db2f9f4afe0bc2 "${jxl}/third_party/highway")
fetch(google/brotli v1.2.0 brotli-1.2.0
    816c96e8e8f193b40151dad7e8ff37b1221d019dbcb9c35cd3fadbfe6477dfec "${jxl}/third_party/brotli")
set(skcms b2e692629c1fb19342517d7fb61f1cf83d075492)
fetch(google/skcms ${skcms} skcms-${skcms}
    96e274f403135c19ad4e7f9272f03a64c0aa5615591b087457e7fd0a5f14af23 "${jxl}/third_party/skcms")
