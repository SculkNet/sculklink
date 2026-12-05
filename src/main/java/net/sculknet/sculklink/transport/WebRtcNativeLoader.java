package net.sculknet.sculklink.transport;

import dev.onvoid.webrtc.internal.NativeLoader;
import net.sculknet.sculklink.SculkLink;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class WebRtcNativeLoader {
    private static final String WEBRTC_VERSION = "1.0.2";
    private static final String MAVEN_BASE =
        "https://repo1.maven.org/maven2/dev/onvoid/webrtc/webrtc-java/" + WEBRTC_VERSION + "/webrtc-java-" + WEBRTC_VERSION + "-";

    private static final long MAX_JAR_BYTES = 32L * 1024 * 1024;
    private static final long MAX_LIBRARY_BYTES = 64L * 1024 * 1024;
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(120);

    // A new WEBRTC_VERSION needs new SHA-256 values.
    private static final Map<String, Pin> PINS = Map.of(
        "linux-x86_64", new Pin(
            "1042b42ae204c7dac838ee3eb4824bdea0df9e52be353a25d335486fc6aefef3",
            "af90e142d23acf6d00da8b06fab86fcc512562f154ddc4c00384e86c94a8956c"),
        "linux-aarch64", new Pin(
            "5e63bd27d6b9b22af2278bbecafe7651f6f84bafb2c3997f7eb41f6bd6e0a1ed",
            "f1dd0b23aea9e6f994986388dd6ef3aa3aa2636ec31af502142bb855d51bfbf0"),
        "windows-x86_64", new Pin(
            "8a8107f184e5ef6ca39e523b6207fbef99a32d5fc296e8befc1a72e8204ad25d",
            "d9c2130bca05d7342eab6a206d76c3698198514bc29dcaba226576de99f3b2b2"),
        "windows-aarch64", new Pin(
            "e686ff13e7973c0be9f70a962ad802ba8fd73167923c04f0eda9c68a3d12ba67",
            "6870cb45ebf4373674f7a29e170e20ccb7e9309f6c7e8c4bc569be8e8187ed74"),
        "macos-x86_64", new Pin(
            "8e802b145c92dc4aac49695b91bf66a49ba327532cb743ca4aee60c402617002",
            "fa14d8ab8bbe1269e4c3964fc42e50dbce4bb26031156a9e699f4cf200807955"),
        "macos-aarch64", new Pin(
            "e408a0eaba75d557d69fc6bd5a4add3d5c382fe889e4e0e4a5c62af25e26ed01",
            "c811987ca8b5f32f634bdb99d2db6cb6ad85dfc81e98fd84ea68aeaab118067f")
    );

    private record Pin(String jarSha256, String librarySha256) {
    }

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
        Pin pin = classifier != null ? PINS.get(classifier) : null;
        if (pin == null) {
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
            if (!matches(targetLib, pin.librarySha256())) {
                downloading = true;
                try {
                    Files.deleteIfExists(targetLib);
                    Files.createDirectories(nativeDir);
                    install(httpClient, classifier, pin, nativeDir, targetLib);
                } finally {
                    downloading = false;
                }
            }

            System.setProperty(NativeLoader.LIBRARY_DIR_PROPERTY, nativeDir.toString());
            ready = true;
            lastError = null;
            SculkLink.LOGGER.info("WebRTC native library ready at {}", nativeDir);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lastError = "WebRTC native library download interrupted";
            return false;
        } catch (Exception e) {
            lastError = e.getMessage();
            SculkLink.LOGGER.warn("Failed to prepare WebRTC native library", e);
            return false;
        }
    }

    private static void install(HttpClient httpClient, String classifier, Pin pin, Path nativeDir, Path targetLib)
        throws IOException, InterruptedException, ExecutionException, TimeoutException {
        String url = MAVEN_BASE + classifier + ".jar";
        SculkLink.LOGGER.info("Downloading WebRTC native library ({}) from {}", classifier, url);
        Path tempJar = Files.createTempFile(nativeDir, "download-", ".jar");
        Path tempLibrary = null;
        try {
            download(httpClient, url, tempJar);
            if (!matches(tempJar, pin.jarSha256())) {
                throw new IOException("The downloaded WebRTC native JAR does not match the expected SHA-256");
            }
            tempLibrary = Files.createTempFile(nativeDir, "library-", ".tmp");
            try (ZipFile zip = new ZipFile(tempJar.toFile())) {
                ZipEntry entry = zip.getEntry(targetLib.getFileName().toString());
                if (entry == null || entry.isDirectory()) {
                    throw new IOException("The WebRTC native JAR has no library for this platform");
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    copyLimited(in, tempLibrary, MAX_LIBRARY_BYTES);
                }
            }
            if (!matches(tempLibrary, pin.librarySha256())) {
                throw new IOException("The extracted WebRTC native library does not match the expected SHA-256");
            }
            try {
                Files.move(tempLibrary, targetLib, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                // Another game instance can have installed and loaded the same file.
                if (!matches(targetLib, pin.librarySha256())) {
                    throw e;
                }
            }
        } finally {
            Files.deleteIfExists(tempJar);
            if (tempLibrary != null) {
                Files.deleteIfExists(tempLibrary);
            }
        }
    }

    private static void download(HttpClient httpClient, String url, Path target)
        throws IOException, InterruptedException, ExecutionException, TimeoutException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(60))
            .GET()
            .build();
        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("Failed to download WebRTC native jar (HTTP " + response.statusCode() + ")");
            }
            // Closing the stream ends a download that takes too long.
            CompletableFuture<Void> copy = CompletableFuture.runAsync(() -> {
                try {
                    copyLimited(body, target, MAX_JAR_BYTES);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            copy.get(DOWNLOAD_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static void copyLimited(InputStream in, Path target, long maxBytes) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        try (OutputStream out = Files.newOutputStream(target)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("A WebRTC native file is larger than the limit");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private static boolean matches(Path file, String sha256) throws IOException {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest()).equals(sha256);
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
