package io.github.outcast292.jvmupdater.launcher;

import com.sun.net.httpserver.HttpServer;
import io.github.outcast292.jvmupdater.DirectoryFeed;
import io.github.outcast292.jvmupdater.Manifest;
import io.github.outcast292.jvmupdater.Publisher;
import io.github.outcast292.jvmupdater.Signatures;
import io.github.outcast292.jvmupdater.Updater;
import io.github.outcast292.jvmupdater.internal.Release;
import io.github.outcast292.jvmupdater.internal.Store;
import io.github.outcast292.jvmupdater.testing.TestReleases;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StubTest {

    @TempDir
    Path dir;

    private TestReleases releases;
    private Path root;
    private Path marker;
    private Path baseline;
    private byte[] appJar;

    @BeforeEach
    void setUp() throws IOException {
        releases = new TestReleases(dir);
        root = dir.resolve("installed");
        marker = dir.resolve("ran.txt");
        appJar = fixtureJar();
        baseline = releases.publish("1.0.0", Map.of("lib/app.jar", appJar), builder -> app(builder));
    }

    private void app(Manifest.Builder builder) {
        builder.mainClass(FixtureApp.class.getName()).jvmArg("-Dfixture.marker=" + marker);
    }

    private static byte[] fixtureJar() throws IOException {
        String name = FixtureApp.class.getName().replace('.', '/') + ".class";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes);
             InputStream in = FixtureApp.class.getClassLoader().getResourceAsStream(name)) {
            jar.putNextEntry(new JarEntry(name));
            in.transferTo(jar);
        }
        return bytes.toByteArray();
    }

    /** A launcher jar made of this build's launcher and core classes, or an empty one when {@code broken}. */
    private Path launcherJar(String version, boolean broken) throws IOException {
        Path jar = dir.resolve("launcher-" + version + (broken ? "-broken" : "") + ".jar");
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            if (!broken) {
                copyClasses(Supervisor.class, out);
                copyClasses(Manifest.class, out);
            }
        }
        return jar;
    }

    private static void copyClasses(Class<?> from, JarOutputStream out) throws IOException {
        Path location;
        try {
            location = Path.of(from.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
        if (Files.isRegularFile(location)) {
            try (JarFile jar = new JarFile(location.toFile())) {
                for (JarEntry entry : (Iterable<JarEntry>) jar.stream()::iterator) {
                    if (entry.getName().endsWith(".class") && !entry.getName().endsWith("module-info.class")) {
                        out.putNextEntry(new JarEntry(entry.getName()));
                        try (InputStream in = jar.getInputStream(entry)) {
                            in.transferTo(out);
                        }
                    }
                }
            }
            return;
        }
        try (Stream<Path> files = Files.walk(location)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                String name = location.relativize(file).toString().replace('\\', '/');
                if (name.endsWith(".class") && !name.equals("module-info.class")) {
                    out.putNextEntry(new JarEntry(name));
                    Files.copy(file, out);
                }
            }
        }
    }

    private void publishWithLauncher(String version, Path launcher, String launcherVersion) {
        releases.publish(version, Map.of("lib/app.jar", appJar), new Publisher.Extras(null, launcher, launcherVersion, null),
                releases.keys().getPrivate(), this::app);
        releases.setLatest(version);
    }

    private void stageWithLauncher(String version, Path launcher, String launcherVersion) throws IOException {
        publishWithLauncher(version, launcher, launcherVersion);
        Updater updater = Updater.builder(root).trust(releases.keys().getPublic()).baseline(baseline).build();
        assertEquals(Updater.Status.STAGED, updater.checkAndStage(new DirectoryFeed(releases.feed())).status());
    }

    private Stub stub(String version, String... extraArgs) {
        List<String> args = new ArrayList<>(List.of("--root", root.toString(), "--baseline", baseline.toString(),
                "--public-key", Signatures.toBase64(releases.keys().getPublic()), "--prove-after", "30s"));
        args.addAll(List.of(extraArgs));
        return new Stub(Options.parse(args.toArray(String[]::new)), args, version);
    }

    private List<String> ran() throws IOException {
        return Files.exists(marker) ? Files.readAllLines(marker) : List.of();
    }

    @Test
    void withoutANewerLauncherItRunsItsOwn() throws IOException {
        assertEquals(0, stub("1.0.0").run());

        assertEquals(List.of("1.0.0"), ran());
        assertEquals("1.0.0", new Store(root).provenLauncher());
    }

    @Test
    void handsOverToTheNewerLauncherAReleaseCarries() throws IOException {
        stageWithLauncher("1.1.0", launcherJar("9.0.0", false), "9.0.0");

        assertEquals(0, stub("1.0.0").run());

        assertEquals(List.of("1.1.0"), ran());
        assertEquals("9.0.0", new Store(root).provenLauncher(), "the app was started by launcher 9.0.0");
    }

    @Test
    void aLauncherThatFailsIsMarkedBadAndTheBuiltInTakesOver() throws IOException {
        stageWithLauncher("1.1.0", launcherJar("9.0.0", true), "9.0.0");

        assertEquals(0, stub("1.0.0").run());

        assertEquals(List.of("1.1.0"), ran(), "the app still starts, the same run");
        assertTrue(new Store(root).badLaunchers().contains("9.0.0"));
        assertEquals(0, stub("1.0.0").run());
        assertEquals(List.of("1.1.0", "1.1.0"), ran(), "the bad launcher is not tried again");
    }

    @Test
    void ignoresLaunchersNotNewerThanItself() throws IOException {
        stageWithLauncher("1.1.0", launcherJar("9.0.0", false), "9.0.0");

        assertTrue(stub("9.0.0").newestLauncher().isEmpty());
        assertTrue(stub("8.0.0").newestLauncher().isPresent());
    }

    @Test
    void theHandOffKeepsTheArgumentsAndTellsTheLauncherWhoStartedIt() throws IOException {
        Path jar = dir.resolve("l.jar");
        List<String> command = stub("1.0.0").command(jar, false);

        assertTrue(command.contains("-D" + Updater.PROPERTY_BOOTSTRAP + "=1.0.0"));
        assertFalse(command.contains("-D" + Updater.PROPERTY_FEED_CHECKED + "=true"));
        assertEquals(List.of("-cp", jar.toString(), Supervisor.class.getName(), "--root"),
                command.subList(command.indexOf("-cp"), command.indexOf("-cp") + 4));
        assertTrue(stub("1.0.0").command(jar, true).contains("-D" + Updater.PROPERTY_FEED_CHECKED + "=true"));
    }

    @Test
    void aLauncherStagedFromTheFeedAtStartStartsTheAppWithoutCheckingTheFeedAgain() throws IOException {
        publishWithLauncher("1.1.0", launcherJar("9.0.0", false), "9.0.0");
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = SupervisorTest.serve(releases.feed(), 0, requests);
        try {
            String feed = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            assertEquals(0, stub("1.0.0", "--feed", feed, "--check-timeout", "10s").run());
        } finally {
            server.stop(0);
        }

        assertEquals(List.of("1.1.0"), ran());
        assertEquals("9.0.0", new Store(root).provenLauncher(), "the built-in staged it and handed over to 9.0.0");
        assertEquals(1, requests.stream().filter(requests.getFirst()::equals).count(), "one feed check: " + requests);
    }

    @Test
    void aLauncherHandsBackWhenTheNextReleaseCarriesANewerOne() throws IOException {
        stageWithLauncher("1.1.0", launcherJar("9.0.0", false), "9.0.0");
        Options options = Options.parse(new String[]{"--root", root.toString(), "--baseline", baseline.toString(),
                "--public-key", Signatures.toBase64(releases.keys().getPublic())});

        assertTrue(new Supervisor(options, "1.0.0", true).pendingCarriesNewerLauncher());
        assertTrue(!new Supervisor(options, "9.0.0", true).pendingCarriesNewerLauncher());
        new Store(root).markLauncherBad("9.0.0");
        assertTrue(!new Supervisor(options, "1.0.0", true).pendingCarriesNewerLauncher());
    }

    @Test
    void aChangedLauncherJarIsNotHandedBackToAndItsReleaseIsMarkedBad() throws IOException {
        stageWithLauncher("1.1.0", launcherJar("9.0.0", false), "9.0.0");
        Path installed = new Store(root).versionDir("1.1.0");
        String launcherPath = Release.peek(installed).orElseThrow().launcherPath().orElseThrow();
        Files.write(installed.resolve("files").resolve(launcherPath), new byte[]{0});
        Options options = Options.parse(new String[]{"--root", root.toString(), "--baseline", baseline.toString(),
                "--public-key", Signatures.toBase64(releases.keys().getPublic())});

        assertFalse(new Supervisor(options, "1.0.0", true).pendingCarriesNewerLauncher());
        assertEquals(0, stub("1.0.0").run());
        assertEquals(List.of("1.0.0"), ran());
        assertTrue(new Store(root).read().bad().contains("1.1.0"));
    }

    @Test
    void aReleaseStagedBeforeTheStartIsStartedByTheLauncherItCarries() throws IOException {
        stageWithLauncher("1.1.0", launcherJar("9.0.0", false), "9.0.0");
        Options options = Options.parse(new String[]{"--root", root.toString(), "--baseline", baseline.toString(),
                "--public-key", Signatures.toBase64(releases.keys().getPublic())});

        assertEquals(Updater.HANDOFF_EXIT_CODE, new Supervisor(options, "1.0.0", true).run());
        assertEquals(List.of(), ran(), "the old launcher does not start it");
        assertEquals(0, new Supervisor(options, "1.0.0", false).run(), "without a stub there is no one to hand back to");
        assertEquals(List.of("1.1.0"), ran());
    }
}
