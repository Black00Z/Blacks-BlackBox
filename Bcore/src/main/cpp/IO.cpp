



#include "IO.h"
#include "Log.h"
#include <cstring>

jmethodID getAbsolutePathMethodId;

list<IO::RelocateInfo> relocate_rule;

const char *IO::redirectPath(const char *__path) {
    if (__path == nullptr) {
        return nullptr;
    }

    if (strstr(__path, "resource-cache")) {
        ALOGD("Blocking resource-cache path: %s", __path);
        return "/dev/null";
    }
    
    
    if (strstr(__path, "@idmap")) {
        ALOGD("Blocking idmap path: %s", __path);
        return "/dev/null";
    }
    
    
    if (strstr(__path, "systemui") && (strstr(__path, ".frro") || strstr(__path, "-accent-") || strstr(__path, "-dynamic-") || strstr(__path, "-neutral-"))) {
        ALOGD("Blocking systemui problematic path: %s", __path);
        return "/dev/null";
    }
    
    
    if (strstr(__path, "data@resource-cache@")) {
        ALOGD("Blocking data@resource-cache@ pattern: %s", __path);
        return "/dev/null";
    }
    
    
    if (strstr(__path, ".frro")) {
        ALOGD("Blocking .frro file: %s", __path);
        return "/dev/null";
    }
    
    
    if (strstr(__path, "systemui")) {
        ALOGD("Blocking systemui path: %s", __path);
        return "/dev/null";
    }

    static thread_local std::string redirectedPath;
    for (const IO::RelocateInfo &info : relocate_rule) {
        const size_t targetLength = info.targetPath.length();
        if (targetLength == 0 || strncmp(__path, info.targetPath.c_str(), targetLength) != 0
                || (__path[targetLength] != '\0' && __path[targetLength] != '/')
                || strstr(__path, "/blackbox/") != nullptr) {
            continue;
        }

        redirectedPath = info.relocatePath;
        redirectedPath.append(__path + targetLength);
        return redirectedPath.c_str();
    }
    return __path;
}

jstring IO::redirectPath(JNIEnv *env, jstring path) {




    return BoxCore::redirectPathString(env, path);
}

jobject IO::redirectPath(JNIEnv *env, jobject path) {






    return BoxCore::redirectPathFile(env, path);
}

void IO::addRule(const char *targetPath, const char *relocatePath) {
    if (targetPath == nullptr || relocatePath == nullptr || targetPath[0] == '\0') {
        return;
    }
    IO::RelocateInfo info{};
    info.targetPath = targetPath;
    info.relocatePath = relocatePath;
    relocate_rule.push_back(info);
}

void IO::init(JNIEnv *env) {
    jclass tmpFile = env->FindClass("java/io/File");
    getAbsolutePathMethodId = env->GetMethodID(tmpFile, "getAbsolutePath", "()Ljava/lang/String;");
}
