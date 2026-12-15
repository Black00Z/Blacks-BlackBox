#include "FileSystemHook.h"

#include "Dobby/dobby.h"
#include "IO.h"
#include "Log.h"
#include "xdl.h"

#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>

using OpenFunction = int (*)(const char *pathname, int flags, ...);
using OpenAtFunction = int (*)(int dirfd, const char *pathname, int flags, ...);
using FopenFunction = FILE *(*)(const char *pathname, const char *mode);

static OpenFunction orig_open = nullptr;
static OpenFunction orig_open64 = nullptr;
static OpenAtFunction orig_openat = nullptr;
static OpenAtFunction orig_openat64 = nullptr;
static FopenFunction orig_fopen = nullptr;
static FopenFunction orig_fopen64 = nullptr;

static bool isBlockedPath(const char *pathname) {
    return pathname != nullptr && (
            strstr(pathname, "resource-cache") != nullptr ||
            strstr(pathname, "@idmap") != nullptr ||
            strstr(pathname, ".frro") != nullptr ||
            strstr(pathname, "systemui") != nullptr ||
            strstr(pathname, "data@resource-cache@") != nullptr);
}

static bool isNativeSavePath(const char *pathname) {
    return pathname != nullptr && (
            strstr(pathname, "CCGameManager") != nullptr ||
            strstr(pathname, "CCLocalLevels") != nullptr);
}

static bool requiresMode(int flags) {
    if ((flags & O_CREAT) != 0) {
        return true;
    }
#ifdef O_TMPFILE
    return (flags & O_TMPFILE) == O_TMPFILE;
#else
    return false;
#endif
}

static int callOriginalOpen(OpenFunction original, const char *pathname, int flags,
                            va_list args) {
    if (original == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    if (requiresMode(flags)) {
        const mode_t mode = va_arg(args, mode_t);
        return original(pathname, flags, mode);
    }
    return original(pathname, flags);
}

static int callOriginalOpenAt(OpenAtFunction original, int dirfd, const char *pathname,
                              int flags, va_list args) {
    if (original == nullptr) {
        errno = ENOSYS;
        return -1;
    }
    if (requiresMode(flags)) {
        const mode_t mode = va_arg(args, mode_t);
        return original(dirfd, pathname, flags, mode);
    }
    return original(dirfd, pathname, flags);
}

static void logSaveFileAttempt(const char *operation, const char *originalPath,
                               const char *redirectedPath, const char *details,
                               int result, int savedErrno) {
    if (!isNativeSavePath(originalPath)) {
        return;
    }
    ALOGD("FileSystemHook: %s %s -> %s %s result=%d errno=%d", operation,
          originalPath, redirectedPath == nullptr ? "(null)" : redirectedPath,
          details == nullptr ? "" : details, result, result < 0 ? savedErrno : 0);
}

static int new_open(const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access: %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = callOriginalOpen(orig_open, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("open", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static int new_open64(const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access (64): %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = callOriginalOpen(orig_open64, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("open64", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static int new_openat(int dirfd, const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access (at): %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = callOriginalOpenAt(orig_openat, dirfd, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("openat", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static int new_openat64(int dirfd, const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic file access (at64): %s", pathname);
        errno = ENOENT;
        return -1;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    va_list args;
    va_start(args, flags);
    const int result = callOriginalOpenAt(orig_openat64, dirfd, redirectedPath, flags, args);
    va_end(args);
    const int savedErrno = errno;
    if (isNativeSavePath(pathname)) {
        char details[24];
        snprintf(details, sizeof(details), "flags=0x%x", flags);
        logSaveFileAttempt("openat64", pathname, redirectedPath, details, result, savedErrno);
    }
    errno = savedErrno;
    return result;
}

static FILE *new_fopen(const char *pathname, const char *mode) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic fopen access: %s", pathname);
        errno = ENOENT;
        return nullptr;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    FILE *result = orig_fopen == nullptr ? nullptr : orig_fopen(redirectedPath, mode);
    if (orig_fopen == nullptr) {
        errno = ENOSYS;
    }
    const int savedErrno = errno;
    logSaveFileAttempt("fopen", pathname, redirectedPath, mode,
                       result == nullptr ? -1 : 0, savedErrno);
    errno = savedErrno;
    return result;
}

static FILE *new_fopen64(const char *pathname, const char *mode) {
    if (isBlockedPath(pathname)) {
        ALOGD("FileSystemHook: Blocking problematic fopen64 access: %s", pathname);
        errno = ENOENT;
        return nullptr;
    }

    const char *redirectedPath = IO::redirectPath(pathname);
    FILE *result = orig_fopen64 == nullptr ? nullptr : orig_fopen64(redirectedPath, mode);
    if (orig_fopen64 == nullptr) {
        errno = ENOSYS;
    }
    const int savedErrno = errno;
    logSaveFileAttempt("fopen64", pathname, redirectedPath, mode,
                       result == nullptr ? -1 : 0, savedErrno);
    errno = savedErrno;
    return result;
}

template<typename Function>
static bool installHook(void *target, void *replacement, Function *original,
                        const char *symbolName) {
    if (target == nullptr) {
        ALOGD("FileSystemHook: libc %s symbol was not found", symbolName);
        return false;
    }

    void *trampoline = nullptr;
    const int result = DobbyHook(target, replacement, &trampoline);
    if (result != 0 || trampoline == nullptr) {
        *original = reinterpret_cast<Function>(target);
        ALOGE("FileSystemHook: Could not hook libc %s (result=%d)", symbolName, result);
        return false;
    }

    *original = reinterpret_cast<Function>(trampoline);
    ALOGD("FileSystemHook: Hooked libc %s", symbolName);
    return true;
}

void FileSystemHook::init() {
    ALOGD("FileSystemHook: Initializing native path redirection");

    void *handle = xdl_open("libc.so", XDL_DEFAULT);
    if (handle == nullptr) {
        ALOGE("FileSystemHook: Failed to open libc.so");
        return;
    }

    void *openAddress = xdl_sym(handle, "open", nullptr);
    void *open64Address = xdl_sym(handle, "open64", nullptr);
    installHook(openAddress, reinterpret_cast<void *>(new_open), &orig_open, "open");
    if (open64Address == openAddress && orig_open != nullptr) {
        orig_open64 = orig_open;
    } else if (open64Address != nullptr) {
        installHook(open64Address, reinterpret_cast<void *>(new_open64), &orig_open64, "open64");
    } else {
        orig_open64 = orig_open;
    }

    void *openatAddress = xdl_sym(handle, "openat", nullptr);
    void *openat64Address = xdl_sym(handle, "openat64", nullptr);
    installHook(openatAddress, reinterpret_cast<void *>(new_openat), &orig_openat, "openat");
    if (openat64Address == openatAddress && orig_openat != nullptr) {
        orig_openat64 = orig_openat;
    } else if (openat64Address != nullptr) {
        installHook(openat64Address, reinterpret_cast<void *>(new_openat64),
                    &orig_openat64, "openat64");
    } else {
        orig_openat64 = orig_openat;
    }

    void *fopenAddress = xdl_sym(handle, "fopen", nullptr);
    void *fopen64Address = xdl_sym(handle, "fopen64", nullptr);
    installHook(fopenAddress, reinterpret_cast<void *>(new_fopen), &orig_fopen, "fopen");
    if (fopen64Address == fopenAddress && orig_fopen != nullptr) {
        orig_fopen64 = orig_fopen;
    } else if (fopen64Address != nullptr) {
        installHook(fopen64Address, reinterpret_cast<void *>(new_fopen64),
                    &orig_fopen64, "fopen64");
    } else {
        orig_fopen64 = orig_fopen;
    }

    xdl_close(handle);
}
