package io.github.outcast292.jvmupdater;

import io.github.outcast292.jvmupdater.internal.Release;
import io.github.outcast292.jvmupdater.internal.Store;
import io.github.outcast292.jvmupdater.testing.TestReleases;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpdaterTest {

    @TempDir
    Path dir;

    private TestReleases releases;
    private Path root;

    @BeforeEach
    void setUp() {
        releases = new TestReleases(dir);
        root = dir.resolve("installed");
    }

    private Updater updater(String runningVersion) {
        return Updater.builder(root)
                .trust(releases.keys().getPublic())
                .runtime("linux-x64-25")
                .runningVersion(runningVersion)
                .build();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void stagesANewerRelease() throws IOException {
        releases.publishLatest("1.1.0", Map.of("lib/app.jar", bytes("app 1.1"), "conf/app.properties", bytes("x=1")));
        Updater updater = updater("1.0.0");

        Updater.Result result = updater.checkAndStage(new DirectoryFeed(releases.feed()));

        assertEquals(Updater.Status.STAGED, result.status());
        assertEquals("1.1.0", result.version());
        assertEquals(Optional.of("1.1.0"), updater.pendingVersion());
        Release staged = Release.verify(new Store(root).versionDir("1.1.0"), List.of(releases.keys().getPublic()), "linux-x64-25");
        assertArrayEquals(bytes("app 1.1"), Files.readAllBytes(staged.filesDir().resolve("lib/app.jar")));
        assertFalse(Files.exists(new Store(root).stagingDir("1.1.0")));
    }

    @Test
    void nothingToDoWhenTheFeedIsEmptyOrNotNewer() throws IOException {
        Updater updater = updater("1.0.0");
        assertEquals(Updater.Status.UP_TO_DATE, updater.checkAndStage(new DirectoryFeed(releases.feed())).status());

        releases.publishLatest("1.0.0", Map.of("a.jar", bytes("a")));
        assertEquals(Updater.Status.UP_TO_DATE, updater.checkAndStage(new DirectoryFeed(releases.feed())).status());
        assertEquals(Optional.empty(), updater.pendingVersion());
    }

    @Test
    void doesNotDownloadTwice() throws IOException {
        releases.publishLatest("1.1.0", Map.of("a.jar", bytes("a")));
        Updater updater = updater("1.0.0");
        updater.checkAndStage(new DirectoryFeed(releases.feed()));

        Updater.Result again = updater.checkAndStage(new DirectoryFeed(releases.feed()));
        assertEquals(Updater.Status.UP_TO_DATE, again.status());
    }

    @Test
    void refusesReleasesSignedByAnotherKey() {
        releases.publishLatest("1.1.0", Map.of("a.jar", bytes("a")));
        Updater stranger = Updater.builder(root)
                .trust(Signatures.generateKeyPair().getPublic())
                .runningVersion("1.0.0")
                .build();

        assertThrows(UpdateException.class, () -> stranger.checkAndStage(new DirectoryFeed(releases.feed())));
        assertFalse(Files.exists(new Store(root).versionDir("1.1.0")));
    }

    @Test
    void refusesFilesChangedAfterSigning() throws IOException {
        Path release = releases.publishLatest("1.1.0", Map.of("lib/app.jar", bytes("original")));
        Files.write(release.resolve("files/lib/app.jar"), bytes("tampered"));
        Updater updater = updater("1.0.0");

        assertThrows(UpdateException.class, () -> updater.checkAndStage(new DirectoryFeed(releases.feed())));
        assertEquals(Optional.empty(), updater.pendingVersion());
        assertFalse(Files.exists(new Store(root).versionDir("1.1.0")));
    }

    @Test
    void refusesAManifestPublishedUnderAnotherVersion() throws IOException {
        Path old = releases.publish("1.0.0", Map.of("a.jar", bytes("a")));
        Path replayed = Files.createDirectories(releases.feed().resolve("9.0.0"));
        Files.copy(old.resolve("manifest"), replayed.resolve("manifest"));
        Files.copy(old.resolve("manifest.sig"), replayed.resolve("manifest.sig"));
        Files.writeString(releases.feed().resolve("latest"), "9.0.0");

        assertThrows(UpdateException.class, () -> updater("0.9.0").checkAndStage(new DirectoryFeed(releases.feed())));
    }

    @Test
    void downloadsOnlyWhatChanged() throws IOException {
        releases.publishLatest("1.0.0", Map.of("lib/shared.jar", bytes("same in both"), "lib/app.jar", bytes("app 1.0")));
        Updater first = updater(null);
        first.checkAndStage(new DirectoryFeed(releases.feed()));
        new Store(root).update(state -> state.promote("1.0.0"));

        releases.publishLatest("1.1.0", Map.of("lib/shared.jar", bytes("same in both"), "lib/app.jar", bytes("app 1.1")));
        List<String> downloaded = new ArrayList<>();
        Feed counting = new CountingFeed(new DirectoryFeed(releases.feed()), downloaded);
        List<long[]> progress = new ArrayList<>();

        Updater.Result result = updater("1.0.0").checkAndStage(counting, (done, total) -> progress.add(new long[]{done, total}));

        assertEquals(Updater.Status.STAGED, result.status());
        assertEquals(List.of("lib/app.jar"), downloaded);
        long[] last = progress.getLast();
        assertEquals(bytes("app 1.1").length, last[0]);
        assertEquals(last[0], last[1]);
    }

    @Test
    void reusesFilesFromTheBaseline() throws IOException {
        Path baseline = releases.publish("1.0.0", Map.of("lib/shared.jar", bytes("shared")));
        releases.publishLatest("1.1.0", Map.of("lib/shared.jar", bytes("shared"), "lib/new.jar", bytes("new")));
        List<String> downloaded = new ArrayList<>();

        Updater updater = Updater.builder(root).trust(releases.keys().getPublic()).baseline(baseline).build();
        updater.checkAndStage(new CountingFeed(new DirectoryFeed(releases.feed()), downloaded));

        assertEquals(List.of("lib/new.jar"), downloaded);
    }

    @Test
    void doesNotInstallOlderThanTheBaseline() throws IOException {
        Path baseline = releases.publish("2.0.0", Map.of("a.jar", bytes("a")));
        releases.publishLatest("1.5.0", Map.of("a.jar", bytes("b")));

        Updater updater = Updater.builder(root).trust(releases.keys().getPublic()).baseline(baseline).build();
        assertEquals(Updater.Status.UP_TO_DATE, updater.checkAndStage(new DirectoryFeed(releases.feed())).status());
    }

    @Test
    void reportsReleasesForAnotherRuntime() throws IOException {
        releases.publish("1.1.0", Map.of("a.jar", bytes("a")), builder -> builder.runtime("windows-x64-25"));
        releases.setLatest("1.1.0");

        Updater.Result result = updater("1.0.0").checkAndStage(new DirectoryFeed(releases.feed()));

        assertEquals(Updater.Status.INCOMPATIBLE, result.status());
        assertTrue(result.detail().contains("windows-x64-25"), result.detail());
        assertNull(new Store(root).read().pending());
    }

    @Test
    void skipsVersionsThatFailedBefore() throws IOException {
        releases.publishLatest("1.1.0", Map.of("a.jar", bytes("a")));
        new Store(root).update(state -> state.markBad("1.1.0"));

        assertEquals(Updater.Status.UP_TO_DATE, updater("1.0.0").checkAndStage(new DirectoryFeed(releases.feed())).status());
    }

    @Test
    void startsOverAfterAnInterruptedDownload() throws IOException {
        releases.publishLatest("1.1.0", Map.of("lib/app.jar", bytes("app")));
        Path leftover = new Store(root).stagingDir("1.1.0").resolve("files/lib/app.jar");
        Files.createDirectories(leftover.getParent());
        Files.write(leftover, bytes("half"));

        assertEquals(Updater.Status.STAGED, updater("1.0.0").checkAndStage(new DirectoryFeed(releases.feed())).status());
    }

    @Test
    void pendingMustBeNewerThanTheRunningVersion() throws IOException {
        new Store(root).update(state -> state.withPending("1.0.0"));
        assertEquals(Optional.empty(), updater("1.0.0").pendingVersion());
        assertEquals(Optional.of("1.0.0"), updater("0.9.0").pendingVersion());
    }

    @Test
    void notManagedWithoutLauncherProperties() {
        assertEquals(Optional.empty(), Updater.fromSystemProperties());
    }

    @Test
    void needsATrustedKey() {
        assertThrows(IllegalArgumentException.class, () -> Updater.builder(root).build());
    }

    private record CountingFeed(Feed delegate, List<String> downloaded) implements Feed {
        @Override
        public Optional<String> latestVersion() throws IOException {
            return delegate.latestVersion();
        }

        @Override
        public byte[] manifest(String version) throws IOException {
            return delegate.manifest(version);
        }

        @Override
        public byte[] signature(String version) throws IOException {
            return delegate.signature(version);
        }

        @Override
        public InputStream open(String version, Manifest.Entry file) throws IOException {
            downloaded.add(file.path());
            return delegate.open(version, file);
        }
    }

    private static final Map<String, byte[]> RUNTIME = Map.of("bin/java", bytes("java"), "lib/modules", bytes("modules"));

    private Updater runtimeUpdater(boolean launcherRunsOwnRuntime) {
        return Updater.builder(root)
                .trust(releases.keys().getPublic())
                .runtime("linux-x64-25")
                .runningVersion("1.0.0")
                .launcherRunsOwnRuntime(launcherRunsOwnRuntime)
                .build();
    }

    private void publishWithRuntime(String version, String app, String platform) {
        releases.publishWithRuntime(version, Map.of("lib/app.jar", bytes(app)), RUNTIME, java.util.Set.of("bin/java"),
                platform, builder -> { });
        releases.setLatest(version);
    }

    @Test
    void aReleaseWithItsOwnRuntimeNeedsALauncherThatCanStartIt() throws IOException {
        publishWithRuntime("1.1.0", "app 1.1", Platform.current());

        Updater.Result old = runtimeUpdater(false).checkAndStage(new DirectoryFeed(releases.feed()));
        assertEquals(Updater.Status.INCOMPATIBLE, old.status());
        assertFalse(Files.exists(new Store(root).versionDir("1.1.0")));

        assertEquals(Updater.Status.STAGED, runtimeUpdater(true).checkAndStage(new DirectoryFeed(releases.feed())).status());
    }

    @Test
    void aRuntimeForAnotherPlatformIsNotDownloaded() throws IOException {
        publishWithRuntime("1.1.0", "app 1.1", "solaris-sparc");
        assertEquals(Updater.Status.INCOMPATIBLE, runtimeUpdater(true).checkAndStage(new DirectoryFeed(releases.feed())).status());
    }

    @Test
    void anUnchangedRuntimeIsLinkedNotDownloadedAgain() throws IOException {
        publishWithRuntime("1.1.0", "app 1.1", Platform.current());
        runtimeUpdater(true).checkAndStage(new DirectoryFeed(releases.feed()));
        publishWithRuntime("1.2.0", "app 1.2", Platform.current());

        List<String> downloaded = new ArrayList<>();
        Feed feed = new CountingFeed(new DirectoryFeed(releases.feed()), downloaded);
        assertEquals(Updater.Status.STAGED, runtimeUpdater(true).checkAndStage(feed).status());

        assertEquals(List.of("lib/app.jar"), downloaded);
        Store store = new Store(root);
        Path java11 = store.versionDir("1.1.0").resolve("files/runtime/bin/java");
        Path java12 = store.versionDir("1.2.0").resolve("files/runtime/bin/java");
        assertTrue(Files.isSameFile(java11, java12), "one copy on disk for both releases");
        Release staged = Release.verify(store.versionDir("1.2.0"), List.of(releases.keys().getPublic()), null);
        if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
            assertTrue(Files.isExecutable(java12));
        }
        assertEquals(java12, staged.javaExecutable().orElseThrow());
    }

    @Test
    void filesOfTheBaselineAreCopiedNeverShared() throws IOException {
        Path baseline = releases.publishWithRuntime("1.0.0", Map.of("lib/app.jar", bytes("app 1.0")), RUNTIME,
                java.util.Set.of("bin/java"), Platform.current(), builder -> { });
        publishWithRuntime("1.1.0", "app 1.1", Platform.current());
        Updater updater = Updater.builder(root).trust(releases.keys().getPublic()).runningVersion("1.0.0")
                .baseline(baseline).launcherRunsOwnRuntime(true).build();

        assertEquals(Updater.Status.STAGED, updater.checkAndStage(new DirectoryFeed(releases.feed())).status());

        Path installed = new Store(root).versionDir("1.1.0").resolve("files/runtime/bin/java");
        assertFalse(Files.isSameFile(installed, baseline.resolve("files/runtime/bin/java")),
                "damage to an installed release must not reach the baseline");
    }

    @Test
    void aNewKeyIntroducedByAKeyListSignsTheRelease() throws IOException {
        java.security.KeyPair next = Signatures.generateKeyPair();
        Path lists = Files.createDirectories(dir.resolve("lists"));
        byte[] list = bytes("sequence=1\ntrust=" + Signatures.toBase64(next.getPublic())
                + "\nrevoke=" + Signatures.toBase64(releases.keys().getPublic()) + "\n");
        Keys.save(lists, 1, list, Signatures.sign(list, releases.keys().getPrivate()));
        releases.publish("1.1.0", Map.of("lib/app.jar", bytes("app 1.1")), new Publisher.Extras(null, null, null, lists),
                next.getPrivate(), builder -> { });
        releases.setLatest("1.1.0");
        Updater updater = updater("1.0.0");

        assertEquals(Updater.Status.STAGED, updater.checkAndStage(new DirectoryFeed(releases.feed())).status());

        assertEquals(1, updater.keys().sequence());
        assertEquals(List.of(next.getPublic()), updater.keys().trusted());
        // The old key is revoked: a release it signs is now refused.
        releases.publishLatest("1.2.0", Map.of("lib/app.jar", bytes("app 1.2")));
        assertThrows(UpdateException.class, () -> updater.checkAndStage(new DirectoryFeed(releases.feed())));
    }
}
