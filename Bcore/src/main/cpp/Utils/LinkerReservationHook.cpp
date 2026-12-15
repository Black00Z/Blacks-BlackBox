#include "LinkerReservationHook.h"

#include <android/dlext.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/types.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <limits>
#include <string>

#include "Dobby/dobby.h"

#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif

namespace {

constexpr char kTag[] = "ChromeLinkerCompat";
constexpr char kChromeLibraryName[] = "libchrome.so";

using AndroidDlopenExt = void *(*)(const char *, int, const android_dlextinfo *);
using Mmap = void *(*)(void *, size_t, int, int, int, off_t);

AndroidDlopenExt gOriginalAndroidDlopenExt = nullptr;
Mmap gOriginalMmap = nullptr;
std::string gNativeLibraryDirectory;
size_t gChromeLoadSize = 0;
std::atomic<uintptr_t> gExpandedReservationAddress{0};
std::atomic<size_t> gExpandedReservationSize{0};

constexpr size_t kMinimumChromiumReservationSize = 128 * 1024 * 1024;
constexpr size_t kMaximumChromiumReservationSize = 256 * 1024 * 1024;

void logMessage(int priority, const char *message) {
    __android_log_write(priority, kTag, message);
}

bool readAt(int fd, void *buffer, size_t size, off_t offset) {
    auto *bytes = static_cast<uint8_t *>(buffer);
    size_t bytesRead = 0;
    while (bytesRead < size) {
        ssize_t result = pread(fd, bytes + bytesRead, size - bytesRead,
                               offset + static_cast<off_t>(bytesRead));
        if (result < 0 && errno == EINTR) {
            continue;
        }
        if (result <= 0) {
            return false;
        }
        bytesRead += static_cast<size_t>(result);
    }
    return true;
}

template<typename Header, typename ProgramHeader>
size_t getLoadSize(int fd, const Header &header, size_t pageSize) {
    if (header.e_phnum == 0 || header.e_phentsize != sizeof(ProgramHeader)) {
        return 0;
    }

    const uint64_t programHeaderOffset = static_cast<uint64_t>(header.e_phoff);
    const uint64_t maxOffset = static_cast<uint64_t>(std::numeric_limits<off_t>::max());
    uint64_t minAddress = std::numeric_limits<uint64_t>::max();
    uint64_t maxAddress = 0;

    for (uint16_t i = 0; i < header.e_phnum; ++i) {
        const uint64_t entryOffset = programHeaderOffset
                + static_cast<uint64_t>(i) * sizeof(ProgramHeader);
        if (entryOffset > maxOffset || sizeof(ProgramHeader) > maxOffset - entryOffset) {
            return 0;
        }

        ProgramHeader programHeader{};
        if (!readAt(fd, &programHeader, sizeof(programHeader),
                    static_cast<off_t>(entryOffset))) {
            return 0;
        }
        if (programHeader.p_type != PT_LOAD) {
            continue;
        }

        const uint64_t start = static_cast<uint64_t>(programHeader.p_vaddr);
        const uint64_t memorySize = static_cast<uint64_t>(programHeader.p_memsz);
        if (memorySize > std::numeric_limits<uint64_t>::max() - start) {
            return 0;
        }
        minAddress = start < minAddress ? start : minAddress;
        const uint64_t end = start + memorySize;
        maxAddress = end > maxAddress ? end : maxAddress;
    }

    if (minAddress == std::numeric_limits<uint64_t>::max() || pageSize == 0
        || (pageSize & (pageSize - 1)) != 0
        || maxAddress > std::numeric_limits<uint64_t>::max() - (pageSize - 1)) {
        return 0;
    }

    const uint64_t pageMask = static_cast<uint64_t>(pageSize - 1);
    const uint64_t alignedMin = minAddress & ~pageMask;
    const uint64_t alignedMax = (maxAddress + pageMask) & ~pageMask;
    if (alignedMax <= alignedMin || alignedMax - alignedMin > std::numeric_limits<size_t>::max()) {
        return 0;
    }
    return static_cast<size_t>(alignedMax - alignedMin);
}

size_t getElfLoadSize(const char *path) {
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return 0;
    }

    unsigned char ident[EI_NIDENT]{};
    if (!readAt(fd, ident, sizeof(ident), 0)
        || std::memcmp(ident, ELFMAG, SELFMAG) != 0) {
        close(fd);
        return 0;
    }

    const long systemPageSize = sysconf(_SC_PAGESIZE);
    if (systemPageSize <= 0) {
        close(fd);
        return 0;
    }

    size_t loadSize = 0;
    if (ident[EI_CLASS] == ELFCLASS64) {
        Elf64_Ehdr header{};
        if (readAt(fd, &header, sizeof(header), 0)) {
            loadSize = getLoadSize<Elf64_Ehdr, Elf64_Phdr>(
                    fd, header, static_cast<size_t>(systemPageSize));
        }
    } else if (ident[EI_CLASS] == ELFCLASS32) {
        Elf32_Ehdr header{};
        if (readAt(fd, &header, sizeof(header), 0)) {
            loadSize = getLoadSize<Elf32_Ehdr, Elf32_Phdr>(
                    fd, header, static_cast<size_t>(systemPageSize));
        }
    }

    close(fd);
    return loadSize;
}

bool isChromiumLinkerCaller(void *returnAddress, const char **callerPath) {
    Dl_info callerInfo{};
    if (dladdr(returnAddress, &callerInfo) == 0 || callerInfo.dli_fname == nullptr) {
        if (callerPath != nullptr) {
            *callerPath = nullptr;
        }
        return false;
    }

    if (callerPath != nullptr) {
        *callerPath = callerInfo.dli_fname;
    }
    return std::strstr(callerInfo.dli_fname, "chromium") != nullptr
            && std::strstr(callerInfo.dli_fname, "linker") != nullptr;
}

void *hookedMmap(void *address, size_t length, int protection, int flags, int fd,
                 off_t offset) {
    if (gOriginalMmap == nullptr) {
        return MAP_FAILED;
    }

    const bool looksLikeLargeAnonymousReservation = protection == PROT_NONE
            && (flags & MAP_PRIVATE) != 0
            && (flags & MAP_ANONYMOUS) != 0
            && fd == -1
            && offset == 0
            && length >= kMinimumChromiumReservationSize
            && length <= kMaximumChromiumReservationSize;
    if (!looksLikeLargeAnonymousReservation || gChromeLoadSize <= length
            || gChromeLoadSize > kMaximumChromiumReservationSize) {
        return gOriginalMmap(address, length, protection, flags, fd, offset);
    }

    // Chromium may reserve less address space than libchrome's PT_LOAD segments need.
    // Grow only the Chromium linker's PROT_NONE reservation here: once it has chosen
    // an address, a later adjacent extension can collide with another mapping.
    const char *callerPath = nullptr;
    if (!isChromiumLinkerCaller(__builtin_return_address(0), &callerPath)) {
        char message[224];
        std::snprintf(message, sizeof(message),
                      "Left unrelated large address reservation unchanged (caller=%s, size=%zu bytes).",
                      callerPath == nullptr ? "unknown" : callerPath, length);
        logMessage(ANDROID_LOG_INFO, message);
        return gOriginalMmap(address, length, protection, flags, fd, offset);
    }

    void *expanded = gOriginalMmap(address, gChromeLoadSize, protection, flags, fd, offset);
    if (expanded == MAP_FAILED || (address != nullptr && expanded != address)) {
        if (expanded != MAP_FAILED) {
            munmap(expanded, gChromeLoadSize);
        }
        return gOriginalMmap(address, length, protection, flags, fd, offset);
    }

    gExpandedReservationSize.store(gChromeLoadSize, std::memory_order_release);
    gExpandedReservationAddress.store(reinterpret_cast<uintptr_t>(expanded),
                                      std::memory_order_release);

    char message[160];
    std::snprintf(message, sizeof(message),
                  "Reserved %zu bytes for Chromium before its linker mapped the library (request was %zu bytes).",
                  gChromeLoadSize, length);
    logMessage(ANDROID_LOG_INFO, message);
    return expanded;
}

bool isChromeLibrary(const char *path) {
    if (path == nullptr) {
        return false;
    }
    const char *baseName = std::strrchr(path, '/');
    baseName = baseName == nullptr ? path : baseName + 1;
    return std::strcmp(baseName, kChromeLibraryName) == 0;
}

void *hookedAndroidDlopenExt(const char *filename, int flags,
                             const android_dlextinfo *extInfo) {
    if (gOriginalAndroidDlopenExt == nullptr) {
        return nullptr;
    }

    std::string resolvedPath;
    const char *libraryPath = filename;
    if (isChromeLibrary(filename)) {
        if (filename != nullptr && std::strchr(filename, '/') == nullptr
                && !gNativeLibraryDirectory.empty()) {
            resolvedPath = gNativeLibraryDirectory + "/" + filename;
            libraryPath = resolvedPath.c_str();
        }

        char message[192];
        const unsigned long long extFlags = extInfo == nullptr
                ? 0ULL : static_cast<unsigned long long>(extInfo->flags);
        const size_t reservedSize = extInfo == nullptr ? 0 : extInfo->reserved_size;
        std::snprintf(message, sizeof(message),
                      "Intercepted libchrome.so load (flags=0x%llx, reserved=%zu bytes, path=%s).",
                      extFlags, reservedSize, libraryPath == nullptr ? "<null>" : libraryPath);
        logMessage(ANDROID_LOG_INFO, message);
    }

    if (!isChromeLibrary(filename) || extInfo == nullptr
        || (extInfo->flags & ANDROID_DLEXT_RESERVED_ADDRESS) == 0
        || extInfo->reserved_addr == nullptr || extInfo->reserved_size == 0) {
        return gOriginalAndroidDlopenExt(libraryPath, flags, extInfo);
    }

    const size_t requiredSize = getElfLoadSize(libraryPath);
    const uintptr_t reservedAddress = reinterpret_cast<uintptr_t>(extInfo->reserved_addr);
    const uintptr_t expandedAddress = gExpandedReservationAddress.load(std::memory_order_acquire);
    const size_t expandedSize = gExpandedReservationSize.load(std::memory_order_acquire);
    if (expandedAddress == reservedAddress && expandedSize > extInfo->reserved_size) {
        android_dlextinfo expandedInfo = *extInfo;
        expandedInfo.reserved_size = expandedSize;
        void *handle = gOriginalAndroidDlopenExt(libraryPath, flags, &expandedInfo);
        if (handle != nullptr) {
            logMessage(ANDROID_LOG_INFO,
                       "Loaded libchrome.so into the reservation expanded before Chromium requested it.");
        }
        return handle;
    }

    if (requiredSize == 0 || requiredSize > kMaximumChromiumReservationSize) {
        logMessage(ANDROID_LOG_WARN, requiredSize == 0
                ? "Could not determine a valid libchrome.so load size; using the original linker call."
                : "Refusing an oversized libchrome.so reservation extension; using the original linker call.");
        return gOriginalAndroidDlopenExt(libraryPath, flags, extInfo);
    }

    if (requiredSize <= extInfo->reserved_size) {
        return gOriginalAndroidDlopenExt(libraryPath, flags, extInfo);
    }

    const size_t extensionSize = requiredSize - extInfo->reserved_size;
    if (extensionSize == 0 || reservedAddress > std::numeric_limits<uintptr_t>::max()
            - extInfo->reserved_size) {
        return gOriginalAndroidDlopenExt(libraryPath, flags, extInfo);
    }

    void *extensionAddress = reinterpret_cast<void *>(reservedAddress + extInfo->reserved_size);
    void *extension = mmap(extensionAddress, extensionSize, PROT_NONE,
                           MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    if (extension != extensionAddress) {
        if (extension != MAP_FAILED) {
            munmap(extension, extensionSize);
        }
        logMessage(ANDROID_LOG_WARN,
                   "Could not safely extend the reserved range for libchrome.so; using the original linker call.");
        return gOriginalAndroidDlopenExt(libraryPath, flags, extInfo);
    }

    android_dlextinfo expandedInfo = *extInfo;
    expandedInfo.reserved_size = requiredSize;
    void *handle = gOriginalAndroidDlopenExt(libraryPath, flags, &expandedInfo);
    if (handle == nullptr) {
        munmap(extensionAddress, extensionSize);
        logMessage(ANDROID_LOG_WARN,
                   "Expanded libchrome.so reservation was accepted, but loading still failed.");
        return nullptr;
    }

    char message[160];
    std::snprintf(message, sizeof(message),
                  "Extended libchrome.so reserved range from %zu to %zu bytes.",
                  extInfo->reserved_size, requiredSize);
    logMessage(ANDROID_LOG_INFO, message);
    return handle;
}

}  // namespace

bool installChromiumLinkerReservationHook(const char *nativeLibraryDirectory) {
    if (gOriginalAndroidDlopenExt != nullptr && gOriginalMmap != nullptr) {
        return true;
    }

    if (nativeLibraryDirectory != nullptr) {
        gNativeLibraryDirectory = nativeLibraryDirectory;
        const std::string chromePath = gNativeLibraryDirectory + "/" + kChromeLibraryName;
        gChromeLoadSize = getElfLoadSize(chromePath.c_str());
    }

    if (gOriginalMmap == nullptr) {
        void *mmapTarget = dlsym(RTLD_DEFAULT, "mmap");
        if (mmapTarget == nullptr) {
            logMessage(ANDROID_LOG_WARN,
                       "mmap could not be resolved; Chromium reservation will use the late extension fallback.");
        } else {
            void *originalMmap = nullptr;
            const int mmapHookResult = DobbyHook(
                    mmapTarget, reinterpret_cast<void *>(hookedMmap), &originalMmap);
            if (mmapHookResult == 0 && originalMmap != nullptr) {
                gOriginalMmap = reinterpret_cast<Mmap>(originalMmap);
                logMessage(ANDROID_LOG_INFO,
                           "Chromium address-reservation hook installed.");
            } else {
                logMessage(ANDROID_LOG_WARN,
                           "mmap could not be hooked; Chromium reservation will use the late extension fallback.");
            }
        }
    }

    if (gOriginalAndroidDlopenExt == nullptr) {
        void *target = dlsym(RTLD_DEFAULT, "android_dlopen_ext");
        if (target == nullptr) {
            logMessage(ANDROID_LOG_WARN, "android_dlopen_ext could not be resolved; compatibility hook not installed.");
            return false;
        }

        void *original = nullptr;
        const int result = DobbyHook(target, reinterpret_cast<void *>(hookedAndroidDlopenExt), &original);
        if (result != 0 || original == nullptr) {
            logMessage(ANDROID_LOG_WARN, "android_dlopen_ext could not be hooked; compatibility hook not installed.");
            return false;
        }

        gOriginalAndroidDlopenExt = reinterpret_cast<AndroidDlopenExt>(original);
    }

    const bool hookReady = gOriginalMmap != nullptr;
    logMessage(ANDROID_LOG_INFO, hookReady
            ? "Chromium library reservation compatibility hook installed for this guest process."
            : "Chromium library linker hook installed; late reservation extension remains enabled.");
    return hookReady || gOriginalAndroidDlopenExt != nullptr;
}
