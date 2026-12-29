package com.tencent.wework;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 加载企微 Finance JNI 原生库。
 * <p>
 * Windows：{@code WeWorkFinanceSdk.dll}；Linux：{@code libWeWorkFinanceSdk_Java.so}
 *（通常还需同目录下的 {@code libWeWorkFinanceSdk.so}）。
 * 从企微管理后台「管理工具 → 聊天内容存档 → 下载 SDK」获取。
 */
public final class FinanceNativeLibrary {

    private static final AtomicBoolean LOADED = new AtomicBoolean(false);

    private FinanceNativeLibrary() {}

    public static void ensureLoaded(String nativeLibDir) {
        if (LOADED.get()) {
            return;
        }
        synchronized (FinanceNativeLibrary.class) {
            if (LOADED.get()) {
                return;
            }
            loadOnce(nativeLibDir);
            LOADED.set(true);
        }
    }

    private static void loadOnce(String nativeLibDir) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("windows")) {
            loadWindows(nativeLibDir);
            return;
        }
        if (os.contains("mac") || os.contains("darwin")) {
            throw new UnsatisfiedLinkError(
                    "当前 OS 未内置 Finance SDK 加载规则，请使用 Linux 或 Windows 部署，或通过 wework.finance.native-lib-dir 指定库目录");
        }
        loadLinux(nativeLibDir);
    }

    private static void loadWindows(String nativeLibDir) {
        if (hasText(nativeLibDir)) {
            Path lib = Path.of(nativeLibDir.trim(), "WeWorkFinanceSdk.dll");
            requireExists(lib, "Windows Finance SDK");
            System.load(lib.toAbsolutePath().normalize().toString());
            return;
        }
        System.loadLibrary("WeWorkFinanceSdk");
    }

    private static void loadLinux(String nativeLibDir) {
        if (hasText(nativeLibDir)) {
            Path dir = Path.of(nativeLibDir.trim()).toAbsolutePath().normalize();
            Path core = dir.resolve("libWeWorkFinanceSdk.so");
            if (Files.exists(core)) {
                System.load(core.toString());
            }
            Path jni = dir.resolve("libWeWorkFinanceSdk_Java.so");
            requireExists(jni, "Linux Finance SDK JNI");
            System.load(jni.toString());
            return;
        }
        try {
            System.loadLibrary("WeWorkFinanceSdk_Java");
        } catch (UnsatisfiedLinkError e) {
            throw new UnsatisfiedLinkError(
                    e.getMessage()
                            + "。Linux 部署请将 SDK 中的 libWeWorkFinanceSdk_Java.so（及 libWeWorkFinanceSdk.so）"
                            + " 放到服务器目录，并在 application.yml 配置 wework.finance.native-lib-dir，"
                            + " 或启动时加 -Djava.library.path=/path/to/sdk");
        }
    }

    private static void requireExists(Path lib, String label) {
        if (!Files.isRegularFile(lib)) {
            throw new UnsatisfiedLinkError(
                    label + " 未找到: " + lib + "；请从企微后台下载聊天内容存档 SDK 并配置 wework.finance.native-lib-dir");
        }
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
