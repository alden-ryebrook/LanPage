import com.lanpage.app.NativeCore;
import java.lang.reflect.Field;

/** Host-JVM check that the C++ JNI library exports match the Kotlin contract. */
public class HostNativeCheck {
    private static int checks = 0;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError("CHECK FAILED: " + message);
    }

    public static void main(String[] args) throws Exception {
        Field loadedField = NativeCore.class.getDeclaredField("loaded");
        loadedField.setAccessible(true);
        boolean nativeLoaded = loadedField.getBoolean(null);
        check(nativeLoaded, "native library loaded on host JVM");

        String[] safe = {
            "index.html", "assets/style.css", "中文 页面.html", "a/b/c.txt",
            "sub dir/file name.js", "a.b.c", "x".repeat(255)
        };
        String[] unsafe = {
            "", "/abs", "../a", "a/../b", ".", "..", ".hidden", "a/.h",
            "a//b", "a/", "a\\b", "a/./b", "a/\u0001b", "x".repeat(256)
        };
        NativeCore core = NativeCore.INSTANCE;
        for (String path : safe) {
            check(core.isSafeRelativePath(path), "safe path accepted by native: " + path);
        }
        for (String path : unsafe) {
            check(!core.isSafeRelativePath(path), "unsafe path rejected by native: " + path);
        }

        check("text/html; charset=utf-8".equals(core.mimeType("index.html")), "html mime");
        check("text/html; charset=utf-8".equals(core.mimeType("dir/INDEX.HTM")), "htm mime uppercase");
        check("text/css; charset=utf-8".equals(core.mimeType("a/b/style.css")), "css mime");
        check("text/javascript; charset=utf-8".equals(core.mimeType("app.mjs")), "mjs mime");
        check("image/svg+xml".equals(core.mimeType("logo.svg")), "svg mime");
        check("image/avif".equals(core.mimeType("pic.AVIF")), "avif mime uppercase");
        check("application/wasm".equals(core.mimeType("game.wasm")), "wasm mime");
        check("application/octet-stream".equals(core.mimeType("noext")), "no extension");
        check("application/octet-stream".equals(core.mimeType("a/b.unknown")), "unknown extension");
        check("application/octet-stream".equals(core.mimeType("a.html/weird")), "dot in directory ignored");

        System.out.println("HOST NATIVE JNI CHECK PASSED (" + checks + " checks, nativeLoaded=" + nativeLoaded + ")");
    }
}