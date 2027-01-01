package com.lanpage.app

/**
 * Small JNI bridge to cpp/lanpage_core.cpp.
 *
 * The native library only does pure path validation and MIME lookup, so a
 * missing/ABI-incompatible library can never break networking or the UI:
 * every call falls back to the Kotlin implementation below.
 */
object NativeCore {
    private val loaded: Boolean = try {
        System.loadLibrary("lanpage_core")
        true
    } catch (_: Throwable) {
        false
    }

    /** Exposed for diagnostics (2.4.0). */
    val available: Boolean get() = loaded

    private external fun nativeIsSafeRelativePath(path: String): Boolean
    private external fun nativeMimeType(path: String): String

    fun isSafeRelativePath(path: String): Boolean {
        if (path.isEmpty()) return false
        if (loaded) {
            try {
                return nativeIsSafeRelativePath(path)
            } catch (_: Throwable) {
            }
        }
        return fallbackIsSafePath(path)
    }

    fun mimeType(path: String): String {
        if (loaded) {
            try {
                val native = nativeMimeType(path)
                if (native.isNotEmpty()) return native
            } catch (_: Throwable) {
            }
        }
        return fallbackMimeType(path)
    }

    internal fun fallbackIsSafePath(path: String): Boolean {
        if (path.isEmpty() || path.length > 2048 || path[0] == '/') return false
        if (path.contains('\\')) return false
        val segments = path.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment.length > 255) return false
            if (segment[0] == '.') return false
            for (ch in segment) {
                if (ch.code < 0x20) return false
            }
        }
        return true
    }

    internal fun fallbackMimeType(path: String): String {
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return "application/octet-stream"
        return when (name.substring(dot + 1).lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "json", "map" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "eot" -> "application/vnd.ms-fontobject"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain; charset=utf-8"
            "md" -> "text/markdown; charset=utf-8"
            "xml" -> "application/xml; charset=utf-8"
            "wasm" -> "application/wasm"
            "zip" -> "application/zip"
            "csv" -> "text/csv; charset=utf-8"
            "webmanifest" -> "application/manifest+json; charset=utf-8"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz" -> "application/gzip"
            "flac" -> "audio/flac"
            "opus" -> "audio/opus"
            "weba" -> "audio/webm"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }
}