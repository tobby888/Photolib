# V165 uses only Rust's standard library and the two pinned tile decoders.
if(WIN32)
    set(triple x86_64-pc-windows-gnu)
elseif(APPLE)
    set(triple aarch64-apple-darwin)
else()
    set(triple x86_64-unknown-linux-gnu)
endif()
find_program(RUSTUP rustup HINTS "$ENV{HOME}/.cargo/bin" REQUIRED)
set(sensor "${CMAKE_CURRENT_BINARY_DIR}/librawlab_sensor.a")
file(GLOB rust_sources CONFIGURE_DEPENDS src/*.rs src/*.tsv)
add_custom_command(OUTPUT "${sensor}"
    COMMAND "${RUSTUP}" run stable rustc --edition=2021 --crate-name photolib_raw
        --crate-type staticlib --target "${triple}" -C opt-level=3 -C codegen-units=1
        -C relocation-model=pic "${CMAKE_CURRENT_SOURCE_DIR}/src/lib.rs" -o "${sensor}"
    DEPENDS ${rust_sources}
    COMMENT "Compiling RawLab V165 for ${triple}" VERBATIM)
add_custom_target(rawlab_sensor DEPENDS "${sensor}")
set(PL_SENSOR "${sensor}" PARENT_SCOPE)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
foreach(option TOOLS JPEGLI BENCHMARK EXAMPLES JNI DOXYGEN MANPAGES OPENEXR SJPEG TRANSCODE_JPEG TCMALLOC)
    set(JPEGXL_ENABLE_${option} OFF CACHE BOOL "" FORCE)
endforeach()
set(JPEGXL_ENABLE_SKCMS ON CACHE BOOL "" FORCE)
# The bundled decoder never runs configure probes on the cross target.
add_subdirectory("${PL_JXL_SOURCE}" jxl EXCLUDE_FROM_ALL)

add_library(rawlab OBJECT src/tiles.c src/jpeg.c src/still.c src/entropy.c)
target_compile_definitions(rawlab PRIVATE PL_UNIFIED JXL_STATIC_DEFINE)
target_include_directories(rawlab PRIVATE src "${PL_LIBJPEG_SOURCE}/src" "${PL_LIBJPEG_BUILD}"
    "${PL_STB_SOURCE}" "${PL_JXL_SOURCE}/lib/include" "${CMAKE_CURRENT_BINARY_DIR}/jxl/lib/include")
if(APPLE)
    set(upstream "${PL_LIBJPEG_SOURCE}/src/jdphuff.c")
    file(SHA256 "${upstream}" sha)
    if(NOT sha STREQUAL "fdaf536fed994d433b08a2f0bc39b85bc100d81f465e1164c78caabcfface7d3")
        message(FATAL_ERROR "Unexpected libjpeg-turbo source for RawLab progressive decoder")
    endif()
    add_custom_command(OUTPUT phuff.c
        COMMAND patch -s -f -o phuff.c "${upstream}" "${CMAKE_CURRENT_SOURCE_DIR}/src/phuff.patch"
        DEPENDS "${upstream}" src/phuff.patch VERBATIM)
    target_sources(rawlab PRIVATE src/fdct.c src/emit.c "${CMAKE_CURRENT_BINARY_DIR}/phuff.c")
endif()
