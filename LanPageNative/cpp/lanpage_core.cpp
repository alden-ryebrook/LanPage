#include <jni.h>
#include <cstddef>
#include <cstring>

namespace {

bool ascii_equal_fold(const char* a, const char* b) {
    while (*a && *b) {
        char ca = *a++;
        char cb = *b++;
        if (ca >= 'A' && ca <= 'Z') ca = static_cast<char>(ca - 'A' + 'a');
        if (cb >= 'A' && cb <= 'Z') cb = static_cast<char>(cb - 'A' + 'a');
        if (ca != cb) return false;
    }
    return *a == '\0' && *b == '\0';
}

// Mirrors NativeCore.fallbackIsSafePath: relative, forward-slash separated,
// no empty / "." / ".." / hidden segments, no backslashes or control chars.
bool is_safe_relative_path(const char* path) {
    if (path == nullptr || path[0] == '\0') return false;
    const size_t total = std::strlen(path);
    if (total > 2048 || path[0] == '/') return false;

    const char* seg = path;
    size_t seg_len = 0;
    for (const char* p = path;; ++p) {
        const char c = *p;
        if (c == '/' || c == '\\' || c == '\0') {
            if (c == '\\') return false;
            if (seg_len == 0 || seg_len > 255) return false;
            if (seg[0] == '.') return false;
            for (size_t i = 0; i < seg_len; ++i) {
                if (static_cast<unsigned char>(seg[i]) < 0x20) return false;
            }
            if (c == '\0') break;
            seg = p + 1;
            seg_len = 0;
        } else {
            ++seg_len;
        }
    }
    return true;
}

const char* mime_for(const char* path) {
    if (path == nullptr) return "application/octet-stream";
    const char* slash = std::strrchr(path, '/');
    const char* name = slash ? slash + 1 : path;
    const char* dot = std::strrchr(name, '.');
    if (dot == nullptr || dot[1] == '\0') return "application/octet-stream";
    const char* ext = dot + 1;

    if (ascii_equal_fold(ext, "html") || ascii_equal_fold(ext, "htm")) return "text/html; charset=utf-8";
    if (ascii_equal_fold(ext, "css")) return "text/css; charset=utf-8";
    if (ascii_equal_fold(ext, "js") || ascii_equal_fold(ext, "mjs")) return "text/javascript; charset=utf-8";
    if (ascii_equal_fold(ext, "json") || ascii_equal_fold(ext, "map")) return "application/json; charset=utf-8";
    if (ascii_equal_fold(ext, "svg")) return "image/svg+xml";
    if (ascii_equal_fold(ext, "png")) return "image/png";
    if (ascii_equal_fold(ext, "jpg") || ascii_equal_fold(ext, "jpeg")) return "image/jpeg";
    if (ascii_equal_fold(ext, "gif")) return "image/gif";
    if (ascii_equal_fold(ext, "webp")) return "image/webp";
    if (ascii_equal_fold(ext, "avif")) return "image/avif";
    if (ascii_equal_fold(ext, "bmp")) return "image/bmp";
    if (ascii_equal_fold(ext, "ico")) return "image/x-icon";
    if (ascii_equal_fold(ext, "woff")) return "font/woff";
    if (ascii_equal_fold(ext, "woff2")) return "font/woff2";
    if (ascii_equal_fold(ext, "ttf")) return "font/ttf";
    if (ascii_equal_fold(ext, "otf")) return "font/otf";
    if (ascii_equal_fold(ext, "eot")) return "application/vnd.ms-fontobject";
    if (ascii_equal_fold(ext, "mp3")) return "audio/mpeg";
    if (ascii_equal_fold(ext, "wav")) return "audio/wav";
    if (ascii_equal_fold(ext, "ogg")) return "audio/ogg";
    if (ascii_equal_fold(ext, "m4a")) return "audio/mp4";
    if (ascii_equal_fold(ext, "mp4")) return "video/mp4";
    if (ascii_equal_fold(ext, "webm")) return "video/webm";
    if (ascii_equal_fold(ext, "mov")) return "video/quicktime";
    if (ascii_equal_fold(ext, "pdf")) return "application/pdf";
    if (ascii_equal_fold(ext, "txt")) return "text/plain; charset=utf-8";
    if (ascii_equal_fold(ext, "md")) return "text/markdown; charset=utf-8";
    if (ascii_equal_fold(ext, "xml")) return "application/xml; charset=utf-8";
    if (ascii_equal_fold(ext, "wasm")) return "application/wasm";
    if (ascii_equal_fold(ext, "zip")) return "application/zip";
    if (ascii_equal_fold(ext, "csv")) return "text/csv; charset=utf-8";
    if (ascii_equal_fold(ext, "webmanifest")) return "application/manifest+json; charset=utf-8";
    if (ascii_equal_fold(ext, "rar")) return "application/vnd.rar";
    if (ascii_equal_fold(ext, "7z")) return "application/x-7z-compressed";
    if (ascii_equal_fold(ext, "tar")) return "application/x-tar";
    if (ascii_equal_fold(ext, "gz")) return "application/gzip";
    if (ascii_equal_fold(ext, "flac")) return "audio/flac";
    if (ascii_equal_fold(ext, "opus")) return "audio/opus";
    if (ascii_equal_fold(ext, "weba")) return "audio/webm";
    if (ascii_equal_fold(ext, "mkv")) return "video/x-matroska";
    if (ascii_equal_fold(ext, "3gp")) return "video/3gpp";
    if (ascii_equal_fold(ext, "heic")) return "image/heic";
    if (ascii_equal_fold(ext, "heif")) return "image/heif";
    if (ascii_equal_fold(ext, "apk")) return "application/vnd.android.package-archive";
    return "application/octet-stream";
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_lanpage_app_NativeCore_nativeIsSafeRelativePath(JNIEnv* env, jobject, jstring jpath) {
    if (jpath == nullptr) return JNI_FALSE;
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    if (path == nullptr) return JNI_FALSE;
    const bool ok = is_safe_relative_path(path);
    env->ReleaseStringUTFChars(jpath, path);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_lanpage_app_NativeCore_nativeMimeType(JNIEnv* env, jobject, jstring jpath) {
    if (jpath == nullptr) return env->NewStringUTF("application/octet-stream");
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    if (path == nullptr) return env->NewStringUTF("application/octet-stream");
    const char* mime = mime_for(path);
    env->ReleaseStringUTFChars(jpath, path);
    return env->NewStringUTF(mime);
}