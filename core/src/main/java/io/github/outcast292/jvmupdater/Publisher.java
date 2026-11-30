package io.github.outcast292.jvmupdater;

import io.github.outcast292.jvmupdater.internal.Hashing;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Turns a folder of files into a signed release inside a feed folder (see {@link Layout}). Upload
 * the feed folder with any tool afterwards: {@code aws s3 sync}, rclone, a git push to Pages...
 */
public final class Publisher {

    private Publisher() {
    }

    /**
     * Copies every file under {@code filesDir} into {@code feedDir/<version>/files}, then writes
     * the manifest and its signature. The {@code latest} pointer is not touched.
     *
     * @param manifest version, main class or module, runtime and JVM arguments; the files are added here
     * @return the release directory, which can also be shipped as an installer's baseline
     */
    public static Path publish(Path filesDir, Manifest.Builder manifest, PrivateKey key, Path feedDir) throws IOException {
        return publish(filesDir, null, manifest, key, feedDir);
    }

    /**
     * Same, with a Java runtime for the release to run on: the jlink image {@code runtimeImage} is
     * copied into the release's {@code runtime/} folder. Give the manifest the runtime's platform
     * ({@link Manifest.Builder#platform}). Symbolic links in the image are replaced by the files they
     * point to. Its programs are marked executable when this machine's file system says they are,
     * so publish a Linux or macOS runtime from Linux or macOS.
     *
     * @param runtimeImage the runtime folder, or null for a release that runs on the installed runtime
     */
    public static Path publish(Path filesDir, Path runtimeImage, Manifest.Builder manifest, PrivateKey key,
                               Path feedDir) throws IOException {
        List<Path> sources = listFiles(filesDir, false);
        for (Path source : sources) {
            String path = filesDir.relativize(source).toString().replace(File.separatorChar, '/');
            manifest.file(path, Hashing.sha256(source), Files.size(source));
        }
        if (runtimeImage != null) {
            if (Files.exists(filesDir.resolve(RUNTIME_DIR))) {
                throw new IOException(filesDir.resolve(RUNTIME_DIR) + " is where the runtime goes; rename it");
            }
            manifest.runtimeDir(RUNTIME_DIR);
            for (Path source : listFiles(runtimeImage, true)) {
                String path = RUNTIME_DIR + "/" + runtimeImage.relativize(source).toString().replace(File.separatorChar, '/');
                manifest.file(path, Hashing.sha256(source), Files.size(source));
                if (isPosixExecutable(source)) {
                    manifest.executable(path);
                }
                sources.add(source);
            }
        }
        Manifest built = manifest.build();

        Path releaseDir = feedDir.resolve(built.version());
        if (Files.exists(releaseDir)) {
            throw new IOException(releaseDir + " already exists; a published version must never change");
        }
        Path files = releaseDir.resolve(Layout.FILES);
        for (int i = 0; i < sources.size(); i++) {
            Path target = files.resolve(built.files().get(i).path());
            Files.createDirectories(target.getParent());
            Files.copy(sources.get(i), target, StandardCopyOption.COPY_ATTRIBUTES);
        }
        Files.createDirectories(releaseDir);
        byte[] manifestBytes = built.toBytes();
        Files.write(releaseDir.resolve(Layout.MANIFEST), manifestBytes);
        Files.write(releaseDir.resolve(Layout.SIGNATURE), Signatures.sign(manifestBytes, key));
        return releaseDir;
    }

    /** Points the feed at {@code version}. Upload this file last, after the release itself. */
    public static void setLatest(Path feedDir, String version) throws IOException {
        Versions.requireValid(version);
        if (!Files.isDirectory(feedDir.resolve(version))) {
            throw new IOException("Version " + version + " is not published in " + feedDir);
        }
        Path temp = Files.createTempFile(feedDir, Layout.LATEST, ".tmp");
        Files.writeString(temp, version + "\n", StandardCharsets.UTF_8);
        Files.move(temp, feedDir.resolve(Layout.LATEST), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Folder of a release that holds the runtime it brings. */
    public static final String RUNTIME_DIR = "runtime";

    private static boolean isPosixExecutable(Path file) throws IOException {
        PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        return view != null && view.readAttributes().permissions().contains(PosixFilePermission.OWNER_EXECUTE);
    }

    private static List<Path> listFiles(Path dir, boolean followLinks) throws IOException {
        List<Path> files = new ArrayList<>();
        FileVisitOption[] options = followLinks ? new FileVisitOption[]{FileVisitOption.FOLLOW_LINKS} : new FileVisitOption[0];
        try (Stream<Path> walk = Files.walk(dir, options)) {
            for (Path path : (Iterable<Path>) walk.sorted()::iterator) {
                if (!followLinks && Files.isSymbolicLink(path)) {
                    throw new IOException("Symbolic links are not supported in a release: " + path);
                }
                if (Files.isRegularFile(path)) {
                    files.add(path);
                }
            }
        }
        if (files.isEmpty()) {
            throw new IOException("No files to publish in " + dir);
        }
        return files;
    }
}
