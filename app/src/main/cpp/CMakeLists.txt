cmake_minimum_required(VERSION 3.22.1)

# =============================================================================
# LocalSkydive-S25Ultra — Thinking Brain v3 · Level 3 (5.1)
# Rootless ARM64 sandbox native layer (PRoot + talloc + libandroid-shmem + pocket_spawn)
# Pure CMake + NDK r27 + Ninja build (works natively on Windows & Linux, zero GNU make/waf).
# All ARM64 targets link with 16KB ELF page alignment for Android 16/17 (Galaxy S25 Ultra).
# =============================================================================

project(localskydive_sandbox C ASM)

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "LocalSkydive sandbox native layer supports only arm64-v8a")
endif()

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# MANDATORY 16KB ELF alignment gate (Android 16/17 NativeLibraryHelper.checkAlignment)
add_link_options(-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)

# 1) libpocketspawn.so — JNI fork/execve/setsid/pipe/pgid kill/waitpid
add_library(pocketspawn SHARED pocket_spawn.c)
target_compile_options(pocketspawn PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter -fstack-protector-strong -D_FORTIFY_SOURCE=2)
target_link_libraries(pocketspawn PRIVATE log)
set_target_properties(pocketspawn PROPERTIES
    OUTPUT_NAME "pocketspawn"
    PREFIX "lib"
    SUFFIX ".so")

set(TP_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party")
set(PROOT_ROOT "${TP_ROOT}/proot/src")
set(SHM_ROOT "${TP_ROOT}/libandroid-shmem")
set(TALLOC_ROOT "${TP_ROOT}/talloc")

if(EXISTS "${PROOT_ROOT}/cli/proot.c" AND EXISTS "${TALLOC_ROOT}/talloc.c" AND EXISTS "${SHM_ROOT}/shmem.c")
    # 2) talloc (LGPL-3.0) — statically linked into proot (avoids missing .so.2 SONAME on Android)
    add_library(talloc STATIC "${TALLOC_ROOT}/talloc.c")
    target_include_directories(talloc PUBLIC "${TALLOC_ROOT}")
    target_compile_definitions(talloc PRIVATE
        _GNU_SOURCE
        __STDC_WANT_LIB_EXT1__=1
        TALLOC_BUILD_VERSION_MAJOR=2
        TALLOC_BUILD_VERSION_MINOR=4
        TALLOC_BUILD_VERSION_RELEASE=3
    )
    target_compile_options(talloc PRIVATE -O2 -fPIC -w)

    # 3) libandroid-shmem.so (BSD-3-Clause) — Android SysV shared memory shim
    add_library(android-shmem SHARED "${SHM_ROOT}/shmem.c")
    target_include_directories(android-shmem PUBLIC "${SHM_ROOT}")
    target_compile_definitions(android-shmem PRIVATE _PATH_TMP="/data/data/com.localskydive.agent/cache/")
    target_compile_options(android-shmem PRIVATE -O2 -fPIC -w)
    target_link_libraries(android-shmem PRIVATE log android)
    set_target_properties(android-shmem PROPERTIES OUTPUT_NAME "android-shmem" PREFIX "lib" SUFFIX ".so")

    # 4) proot loader (freestanding ARM64 executable packaged as libproot_loader.so)
    add_executable(prootloader
        "${PROOT_ROOT}/loader/loader.c"
        "${PROOT_ROOT}/loader/assembly.S"
    )
    target_include_directories(prootloader PRIVATE "${PROOT_ROOT}")
    target_compile_options(prootloader PRIVATE -fPIC -ffreestanding)
    target_link_options(prootloader PRIVATE
        -static -nostdlib
        "-Wl,--build-id=none,--rosegment,-Ttext=0x2000000000,-z,noexecstack,-z,max-page-size=16384,-z,common-page-size=16384,-u,pokedata_workaround"
    )
    set_target_properties(prootloader PROPERTIES OUTPUT_NAME "prootloader-bin" SUFFIX "")

    add_custom_command(
        OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/loader-info.c"
        COMMAND "${CMAKE_COMMAND}"
            "-DREADELF=${CMAKE_READELF}"
            "-DLOADER=$<TARGET_FILE:prootloader>"
            "-DOUTPUT=${CMAKE_CURRENT_BINARY_DIR}/loader-info.c"
            -P "${CMAKE_CURRENT_SOURCE_DIR}/GenerateLoaderInfo.cmake"
        DEPENDS prootloader "${CMAKE_CURRENT_SOURCE_DIR}/GenerateLoaderInfo.cmake"
        VERBATIM
    )

    file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/build.h" [=[
#ifndef BUILD_H
#define BUILD_H
#define VERSION "5.1.107.91"
#define HAVE_PROCESS_VM 1
#define HAVE_SECCOMP_FILTER 1
#endif
]=])

    set(PROOT_SOURCES
        cli/cli.c cli/proot.c cli/note.c
        execve/enter.c execve/exit.c execve/shebang.c execve/elf.c
        execve/ldso.c execve/auxv.c execve/aoxp.c
        path/binding.c path/glue.c path/canon.c path/f2fs-bug.c
        path/path.c path/proc.c path/temp.c
        syscall/seccomp.c syscall/syscall.c syscall/chain.c syscall/enter.c
        syscall/exit.c syscall/early_exit.c syscall/sysnum.c syscall/socket.c syscall/heap.c
        syscall/rlimit.c syscall/pipe_shadow.c syscall/netlink_fds.c
        tracee/tracee.c tracee/mem.c tracee/reg.c tracee/event.c
        tracee/seccomp.c tracee/statx.c
        ptrace/ptrace.c ptrace/user.c ptrace/wait.c
        extension/extension.c extension/ashmem_memfd/ashmem_memfd.c
        extension/kompat/kompat.c
        extension/fake_id0/chown.c
        extension/fake_id0/getsockopt.c extension/fake_id0/sendmsg.c
        extension/fake_id0/socket.c extension/fake_id0/open.c
        extension/fake_id0/unlink.c extension/fake_id0/rename.c
        extension/fake_id0/chmod.c extension/fake_id0/utimensat.c
        extension/fake_id0/access.c extension/fake_id0/exec.c
        extension/fake_id0/link.c extension/fake_id0/symlink.c
        extension/fake_id0/mk.c extension/fake_id0/stat.c
        extension/fake_id0/helper_functions.c extension/fake_id0/fake_id0.c
        extension/hidden_files/hidden_files.c extension/mountinfo/mountinfo.c
        extension/port_switch/port_switch.c extension/sysvipc/sysvipc.c
        extension/sysvipc/sysvipc_msg.c extension/sysvipc/sysvipc_sem.c
        extension/sysvipc/sysvipc_shm.c extension/link2symlink/link2symlink.c
        extension/fix_symlink_size/fix_symlink_size.c
    )
    list(TRANSFORM PROOT_SOURCES PREPEND "${PROOT_ROOT}/")

    # 5) proot ARM64 executable (packaged as libproot_bin.so with $ORIGIN rpath)
    add_executable(proot ${PROOT_SOURCES} "${CMAKE_CURRENT_BINARY_DIR}/loader-info.c")
    target_include_directories(proot PRIVATE
        "${PROOT_ROOT}"
        "${CMAKE_CURRENT_BINARY_DIR}"
        "${TALLOC_ROOT}"
        "${SHM_ROOT}"
    )
    target_compile_definitions(proot PRIVATE
        _FILE_OFFSET_BITS=64
        _GNU_SOURCE
        ARG_MAX=131072
        WITH_LIBANDROID_SHMEM
        PROOT_UNBUNDLE_LOADER="."
    )
    target_compile_options(proot PRIVATE
        -O2 -w
        "SHELL:-include string.h"
        "SHELL:-include ${SHM_ROOT}/shm.h"
    )
    target_link_options(proot PRIVATE
        "-Wl,-z,noexecstack"
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384"
    )
    target_link_libraries(proot PRIVATE talloc android-shmem)
    set_target_properties(proot PROPERTIES OUTPUT_NAME "proot-bin" SUFFIX "")

    # AGP packages shared-library targets into lib/arm64-v8a/lib*.so.
    # Each carrier advertises the APK entry, then is overwritten by the real ARM64 executable.
    add_library(proot-carrier SHARED executable_carrier.c)
    set_target_properties(proot-carrier PROPERTIES OUTPUT_NAME "proot_bin" PREFIX "lib" SUFFIX ".so")
    add_dependencies(proot-carrier proot)
    add_custom_command(TARGET proot-carrier POST_BUILD
        COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:proot>" "$<TARGET_FILE:proot-carrier>"
    )

    add_library(prootloader-carrier SHARED executable_carrier.c)
    set_target_properties(prootloader-carrier PROPERTIES OUTPUT_NAME "proot_loader" PREFIX "lib" SUFFIX ".so")
    add_dependencies(prootloader-carrier prootloader)
    add_custom_command(TARGET prootloader-carrier POST_BUILD
        COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:prootloader>" "$<TARGET_FILE:prootloader-carrier>"
    )

    message(STATUS "[sandbox] Full PRoot ARM64 native targets configured (libpocketspawn.so, libandroid-shmem.so, libproot_bin.so, libproot_loader.so)")
else()
    message(STATUS "[sandbox] third_party sources missing — only libpocketspawn.so configured")
endif()
