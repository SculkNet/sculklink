package net.sculknet.sculklink.transport;

import dev.onvoid.webrtc.internal.NativeLoader;
import net.sculknet.sculklink.SculkLink;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public final class WebRtcNativeLoader {
    private static final String WEBRTC_VERSION = "1.0.2";
    private static final String MAVEN_BASE =
        "https://repo1.maven.org/maven2/dev/onvoid/webrtc/webrtc-java/" + WEBRTC_VERSION + "/webrtc-java-" + WEBRTC_VERSION + "-";

    private static volatile boolean ready;
    private static volatile boolean downloading;
    private static volatile String lastError;

    private WebRtcNativeLoader() {
    }

    public static boolean isReady() {
        return ready;
    }

    public static boolean isDownloading() {
        return downloading;
    }

    public static String getLastError() {
        return lastError;
    }

    public static synchronized boolean ensureLoaded(HttpClient httpClient, Path configDir) {
        if (ready) {
            return true;
        }
        String classifier = detectClassifier();
        if (classifier == null) {
            lastError = "Unsupported OS/architecture for WebRTC: "
                + System.getProperty("os.name") + " / " + System.getProperty("os.arch");
            SculkLink.LOGGER.warn(lastError);
            return false;
        }

        Path baseConfigDir = configDir != null ? configDir : Path.of("config");
        Path nativeDir = baseConfigDir.resolve("sculklink").resolve("natives").resolve(WEBRTC_VERSION).resolve(classifier).toAbsolutePath();
        String expectedFile = expectedLibraryName(classifier);
        Path targetLib = nativeDir.resolve(expectedFile);

        try {
            if (!Files.isRegularFile(targetLib) || Files.size(targetLib) == 0) {
                downloading = true;
                Files.createDirectories(nativeDir);
                String url = MAVEN_BASE + classifier + ".jar";
                SculkLink.LOGGER.info("Downloading WebRTC native library ({}) from {}", classifier, url);
                Path tempJar = Files.createTempFile("sculklink-webrtc-", ".jar");
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(60))
                        .GET()
                        .build();
                    HttpResponse<Path> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofFile(tempJar));
                    if (resp.statusCode() != 200) {
                        lastError = "Failed to download WebRTC native jar (HTTP " + resp.statusCode() + ")";
                        SculkLink.LOGGER.warn(lastError);
                        return false;
                    }
                    extractNativeLibraries(tempJar, nativeDir);
                } finally {
                    Files.deleteIfExists(tempJar);
                    downloading = false;
                }
            }

            if (!Files.isRegularFile(targetLib)) {
                lastError = "WebRTC native library missing after extraction: " + targetLib;
                SculkLink.LOGGER.warn(lastError);
                return false;
            }

            System.setProperty(NativeLoader.LIBRARY_DIR_PROPERTY, nativeDir.toString());
            ready = true;
            lastError = null;
            SculkLink.LOGGER.info("WebRTC native library ready at {}", nativeDir);
            return true;
        } catch (Exception e) {
            downloading = false;
            lastError = e.getMessage();
            SculkLink.LOGGER.warn("Failed to prepare WebRTC native library", e);
            return false;
        }
    }

    private static void extractNativeLibraries(Path jarPath, Path destDir) throws IOException {
        try (InputStream fis = Files.newInputStream(jarPath);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = Path.of(entry.getName()).getFileName().toString();
                if (name.endsWith(".so") || name.endsWith(".dll") || name.endsWith(".dylib")) {
                    Path out = destDir.resolve(name);
                    Files.copy(zis, out, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static String detectClassifier() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean isArm64 = arch.contains("aarch64") || arch.contains("arm64");
        boolean isX64 = arch.contains("amd64") || arch.contains("x86_64");

        if (os.contains("linux")) {
            if (isX64) return "linux-x86_64";
            if (isArm64) return "linux-aarch64";
        } else if (os.contains("win")) {
            if (isX64) return "windows-x86_64";
            if (isArm64) return "windows-aarch64";
        } else if (os.contains("mac") || os.contains("darwin")) {
            if (isArm64) return "macos-aarch64";
            if (isX64) return "macos-x86_64";
        }
        return null;
    }

    private static String expectedLibraryName(String classifier) {
        if (classifier.startsWith("windows-")) {
            return "webrtc-java-" + classifier + ".dll";
        }
        if (classifier.startsWith("macos-")) {
            return "libwebrtc-java-" + classifier + ".dylib";
        }
        return "libwebrtc-java-" + classifier + ".so";
    }
}
