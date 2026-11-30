package io.github.outcast292.jvmupdater.internal;

import io.github.outcast292.jvmupdater.Layout;
import io.github.outcast292.jvmupdater.Manifest;
import io.github.outcast292.jvmupdater.Platform;
import io.github.outcast292.jvmupdater.Signatures;
import io.github.outcast292.jvmupdater.UpdateException;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.PublicKey;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** A release directory on disk whose signature and files have been checked. */
public record Release(Path dir, Manifest manifest) {

    public String version() {
        return manifest.version();
    }

    public Path filesDir() {
        return dir.resolve(Layout.FILES);
    }

    /**
     * The {@code java} program of the release's own runtime ({@code javaw.exe} on Windows when
     * there is one, so no console opens), or empty when the release runs on the launcher's runtime.
     */
    public Optional<Path> javaExecutable() {
        return manifest.runtimeDir().map(runtime -> {
            Path bin = filesDir().resolve(runtime).resolve("bin");
            for (String name : new String[]{"javaw.exe", "java.exe", "java"}) {
                if (Files.isRegularFile(bin.resolve(name))) {
                    return bin.resolve(name);
                }
            }
            return bin.resolve("java");
        });
    }

    /**
     * Makes the manifest's {@code exec} files executable, on file systems with POSIX permissions.
     * A download or a copy writes plain files; the runtime's programs need the bit to start.
     */
    public void makeExecutable() throws IOException {
        makeExecutable(filesDir(), manifest);
    }

    public static void makeExecutable(Path files, Manifest manifest) throws IOException {
        for (String path : manifest.executables()) {
            Path file = files.resolve(path);
            PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) {
                return;
            }
            Set<PosixFilePermission> permissions = view.readAttributes().permissions();
            if (!permissions.containsAll(EXECUTABLE)) {
                permissions.addAll(EXECUTABLE);
                view.setPermissions(permissions);
            }
        }
    }

    private static final Set<PosixFilePermission> EXECUTABLE = PosixFilePermissions.fromString("r-xr-xr-x");

    /**
     * The app's jars, for its module or class path. The runtime's own jars ({@code lib/jrt-fs.jar})
     * and the launcher a release carries are not part of the app: on the module path they would
     * clash with the app's modules.
     */
    public List<Path> jars() {
        Optional<String> runtimePrefix = manifest.runtimeDir().map(runtime -> runtime + "/");
        Optional<String> launcher = manifest.launcherPath();
        return manifest.files().stream()
                .filter(Manifest.Entry::isJar)
                .filter(entry -> runtimePrefix.filter(entry.path()::startsWith).isEmpty())
                .filter(entry -> launcher.filter(entry.path()::equals).isEmpty())
                .map(entry -> filesDir().resolve(entry.path()))
                .toList();
    }

    /**
     * Checks that {@code dir} holds exactly the release its signed manifest describes, and that a
     * release bringing its own runtime was built for this machine's platform.
     *
     * @param runtime the launcher's runtime, or null to accept any
     */
    public static Release verify(Path dir, Collection<PublicKey> trustedKeys, String runtime) throws IOException {
        return verify(dir, trustedKeys, runtime, Platform.current());
    }

    /**
     * @param platform the platform a release with its own runtime must be built for, or null to
     *                 accept any (checking a release built for another machine)
     */
    public static Release verify(Path dir, Collection<PublicKey> trustedKeys, String runtime, String platform) throws IOException {
        byte[] manifestBytes = Files.readAllBytes(dir.resolve(Layout.MANIFEST));
        byte[] signature = Files.readAllBytes(dir.resolve(Layout.SIGNATURE));
        if (!Signatures.verify(manifestBytes, signature, trustedKeys)) {
            throw new UpdateException(dir + " is not signed by a trusted key");
        }
        Manifest manifest;
        try {
            manifest = Manifest.parse(manifestBytes);
        } catch (IllegalArgumentException e) {
            throw new UpdateException("Invalid manifest in " + dir + ": " + e.getMessage(), e);
        }
        if (!manifest.runsOn(runtime)) {
            throw new UpdateException(dir + " was built for runtime " + manifest.runtime().orElseThrow()
                    + ", this one is " + runtime);
        }
        if (platform != null && manifest.platform().isPresent() && !manifest.platform().get().equals(platform)) {
            throw new UpdateException(dir + " brings a runtime for " + manifest.platform().get()
                    + ", this machine is " + platform);
        }

        Path files = dir.resolve(Layout.FILES);
        Set<String> expected = new HashSet<>();
        for (Manifest.Entry entry : manifest.files()) {
            expected.add(entry.path());
            Path file = files.resolve(entry.path());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new UpdateException("Missing file in " + dir + ": " + entry.path());
            }
            if (Files.size(file) != entry.size() || !Hashing.sha256(file).equals(entry.sha256())) {
                throw new UpdateException("Changed file in " + dir + ": " + entry.path());
            }
        }
        if (Files.isDirectory(files)) {
            try (Stream<Path> walk = Files.walk(files)) {
                for (Path path : (Iterable<Path>) walk::iterator) {
                    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        String relative = files.relativize(path).toString().replace(File.separatorChar, '/');
                        if (!expected.contains(relative)) {
                            throw new UpdateException("Unexpected file in " + dir + ": " + relative);
                        }
                    }
                }
            }
        }
        return new Release(dir, manifest);
    }

    /**
     * Checks the signature of {@code dir}'s manifest and the one file at {@code path}, without
     * hashing the rest of the release. For a launcher choosing which launcher jar to start.
     *
     * @return the checked file
     */
    public static Path verifyFile(Path dir, Collection<PublicKey> trustedKeys, String path) throws IOException {
        byte[] manifestBytes = Files.readAllBytes(dir.resolve(Layout.MANIFEST));
        if (!Signatures.verify(manifestBytes, Files.readAllBytes(dir.resolve(Layout.SIGNATURE)), trustedKeys)) {
            throw new UpdateException(dir + " is not signed by a trusted key");
        }
        Manifest manifest;
        try {
            manifest = Manifest.parse(manifestBytes);
        } catch (IllegalArgumentException e) {
            throw new UpdateException("Invalid manifest in " + dir + ": " + e.getMessage(), e);
        }
        Manifest.Entry entry = manifest.files().stream().filter(e -> e.path().equals(path)).findFirst()
                .orElseThrow(() -> new UpdateException(path + " is not a file of " + dir));
        Path file = dir.resolve(Layout.FILES).resolve(entry.path());
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != entry.size()
                || !Hashing.sha256(file).equals(entry.sha256())) {
            throw new UpdateException("Changed or missing file in " + dir + ": " + path);
        }
        return file;
    }

    /** The manifest of {@code dir} without any check, or empty when it can't be read. */
    public static Optional<Manifest> peek(Path dir) {
        try {
            return Optional.of(Manifest.parse(Files.readAllBytes(dir.resolve(Layout.MANIFEST))));
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
