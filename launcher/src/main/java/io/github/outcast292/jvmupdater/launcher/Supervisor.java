package io.github.outcast292.jvmupdater.launcher;

import io.github.outcast292.jvmupdater.HttpFeed;
import io.github.outcast292.jvmupdater.Keys;
import io.github.outcast292.jvmupdater.Manifest;
import io.github.outcast292.jvmupdater.Signatures;
import io.github.outcast292.jvmupdater.Updater;
import io.github.outcast292.jvmupdater.Versions;
import io.github.outcast292.jvmupdater.internal.Release;
import io.github.outcast292.jvmupdater.internal.Store;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.stream.Collectors;

/**
 * Starts the newest valid release in a child JVM and watches it.
 *
 * <ul>
 *   <li>Exit code 0: the launcher stops too.</li>
 *   <li>Exit code {@link Updater#RESTART_EXIT_CODE}: the launcher starts again, on the pending
 *       release if the app downloaded one.</li>
 *   <li>Any other exit before {@code --prove-after} on a release that never ran that long: the
 *       release is marked bad and the previous one is started instead.</li>
 * </ul>
 *
 * Every release is checked (signature, runtime, each file's hash) before each start. A release
 * that brings its own Java runtime runs on it; the others run on the launcher's runtime.
 */
public final class Supervisor {

    private static final Logger LOG = Logger.getLogger("jvmupdater");
    private static final int MAX_RESTARTS_PER_MINUTE = 5;

    private final Options options;
    private final Store store;
    private final String version;
    private final boolean underStub;
    private final boolean feedChecked;
    private final AtomicReference<Process> child = new AtomicReference<>();
    private final Deque<Long> restarts = new ArrayDeque<>();

    public Supervisor(Options options) {
        this(options, ownVersion(), System.getProperty(Updater.PROPERTY_BOOTSTRAP) != null,
                Boolean.getBoolean(Updater.PROPERTY_FEED_CHECKED));
    }

    Supervisor(Options options, String version, boolean underStub) {
        this(options, version, underStub, false);
    }

    /**
     * @param version     this launcher's version
     * @param underStub   started by the installed {@link Stub}: records itself as proven once a release
     *                    is kept, and exits with {@link Updater#HANDOFF_EXIT_CODE} to let the stub start
     *                    a newer launcher
     * @param feedChecked the launcher that handed back has just checked the feed: don't check it again
     */
    Supervisor(Options options, String version, boolean underStub, boolean feedChecked) {
        this.options = options;
        this.store = new Store(options.root());
        this.version = version;
        this.underStub = underStub;
        this.feedChecked = feedChecked;
    }

    /** Version of this launcher's jar, or 0.0.0 when it runs from classes (tests). */
    static String ownVersion() {
        String version = Supervisor.class.getPackage().getImplementationVersion();
        return version != null && Versions.isValid(version) ? version : "0.0.0";
    }

    public static void main(String[] args) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (RuntimeException e) {
            System.err.println(e.getMessage());
            System.err.print(Options.USAGE);
            System.exit(2);
            return;
        }
        logToFile(options.root().resolve("logs"));
        Supervisor supervisor = new Supervisor(options);
        Runtime.getRuntime().addShutdownHook(new Thread(supervisor::stopChild, "jvmupdater-shutdown"));
        System.exit(supervisor.run());
    }

    /** Runs releases until one exits for good; returns the exit code to use. */
    public int run() {
        if (!feedChecked) {
            checkFeed();
        }
        boolean restarting = false;
        while (true) {
            // Before each start, the first one included: a release staged by the feed check above
            // or while the app ran may carry a newer launcher, which should be the one to start it.
            if (underStub && pendingCarriesNewerLauncher()) {
                LOG.info("The next release carries a newer launcher; handing back to the installed launcher");
                return Updater.HANDOFF_EXIT_CODE;
            }
            if (restarting && tooManyRestarts()) {
                LOG.severe("The app asked to restart more than " + MAX_RESTARTS_PER_MINUTE + " times in a minute; stopping");
                return 1;
            }
            Optional<Candidate> candidate = chooseRelease();
            if (candidate.isEmpty()) {
                LOG.severe("No valid release to start, not even the baseline in " + options.baseline());
                return 1;
            }
            Outcome outcome;
            try {
                outcome = runAndWatch(candidate.get());
            } catch (IOException e) {
                LOG.log(Level.SEVERE, "Could not start " + candidate.get().release().version(), e);
                return 1;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 1;
            }
            if (!outcome.rolledBack() && outcome.code() != Updater.RESTART_EXIT_CODE) {
                return outcome.code();
            }
            restarting = !outcome.rolledBack();
        }
    }

    boolean pendingCarriesNewerLauncher() {
        String pending;
        Set<String> bad;
        try {
            pending = store.read().pending();
            bad = store.badLaunchers();
        } catch (IOException e) {
            return false;
        }
        if (pending == null) {
            return false;
        }
        Path dir = store.versionDir(pending);
        Optional<Manifest> manifest = Release.peek(dir).filter(m -> m.launcherVersion()
                .filter(launcher -> Versions.isNewer(launcher, version) && !bad.contains(launcher))
                .isPresent());
        if (manifest.isEmpty()) {
            return false;
        }
        // Check the jar as the stub does. If the stub would skip it, handing back only gets this
        // launcher started again; starting the release here runs the full check, which marks it bad.
        try {
            Release.verifyFile(dir, installedKeys(), manifest.get().launcherPath().orElseThrow());
            return true;
        } catch (IOException e) {
            LOG.warning("Not handing back for the launcher of " + pending + ": " + e.getMessage());
            return false;
        }
    }

    /** Keys for installed releases: the installer's, changed by the key lists accepted since. */
    private List<PublicKey> installedKeys() {
        return Keys.load(options.trustedKeys(), store.root().resolve(Keys.DIR)).trusted();
    }

    private void proven() {
        if (!underStub) {
            return;
        }
        try {
            store.recordLauncher(version);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not record launcher " + version + " as working", e);
        }
    }

    private record Candidate(Release release, boolean baseline) {
    }

    private record Outcome(int code, boolean rolledBack) {
        static Outcome exited(int code) {
            return new Outcome(code, false);
        }

        static Outcome rolledBack(int code) {
            return new Outcome(code, true);
        }
    }

    private Optional<Candidate> chooseRelease() {
        Store.State state;
        try {
            state = store.read();
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Cannot read " + store.root() + ", using the baseline", e);
            state = Store.State.EMPTY;
        }

        record Choice(String version, Path dir, boolean baseline) {
        }
        List<Choice> choices = new ArrayList<>();
        for (String version : state.installed()) {
            if (!state.bad().contains(version)) {
                choices.add(new Choice(version, store.versionDir(version), false));
            }
        }
        Path baseline = options.baseline();
        Release.peek(baseline).ifPresent(manifest -> choices.add(new Choice(manifest.version(), baseline, true)));
        // Newest first; the installed copy before the baseline when both have the same version.
        Comparator<Choice> newestFirst = Comparator.comparing(Choice::version, Versions::compare).reversed();
        choices.sort(newestFirst.thenComparing(Choice::baseline));

        for (Choice choice : choices) {
            try {
                // The baseline came with the installer: only the installer's keys, never revoked.
                Release release = Release.verify(choice.dir(),
                        choice.baseline() ? options.trustedKeys() : installedKeys(), options.runtime());
                if (!release.version().equals(choice.version())) {
                    throw new IOException(choice.dir() + " holds " + release.version() + ", not " + choice.version());
                }
                return Optional.of(new Candidate(release, choice.baseline()));
            } catch (IOException e) {
                LOG.warning("Skipping " + choice.version() + ": " + e.getMessage());
                if (!choice.baseline()) {
                    markBad(choice.version());
                }
            }
        }
        if (choices.stream().noneMatch(Choice::baseline)) {
            LOG.severe("Cannot read the baseline manifest in " + baseline);
        }
        return Optional.empty();
    }

    private Outcome runAndWatch(Candidate candidate) throws IOException, InterruptedException {
        Release release = candidate.release();
        boolean trusted = candidate.baseline() || release.version().equals(store.read().current());
        List<String> command = command(release);
        LOG.info("Starting " + release.version() + (candidate.baseline() ? " (baseline)" : "")
                + " on " + command.getFirst());
        try {
            release.makeExecutable();
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not make the runtime of " + release.version() + " executable", e);
        }

        long started = System.nanoTime();
        Process process = new ProcessBuilder(command).inheritIO().start();
        child.set(process);
        try {
            if (!process.waitFor(options.proveAfter().toMillis(), TimeUnit.MILLISECONDS)) {
                if (!trusted) {
                    keep(release.version());
                }
                proven();
                return Outcome.exited(process.waitFor());
            }
            int code = process.exitValue();
            if (code == 0 || code == Updater.RESTART_EXIT_CODE) {
                if (!trusted) {
                    keep(release.version());
                }
                proven();
                return Outcome.exited(code);
            }
            if (trusted) {
                LOG.warning(release.version() + " exited with code " + code);
                return Outcome.exited(code);
            }
            Duration ran = Duration.ofNanos(System.nanoTime() - started);
            LOG.warning(release.version() + " exited with code " + code + " after " + ran.toMillis()
                    + " ms; marking it bad and starting the previous release");
            markBad(release.version());
            return Outcome.rolledBack(code);
        } finally {
            child.set(null);
        }
    }

    List<String> command(Release release) {
        Manifest manifest = release.manifest();
        List<String> command = new ArrayList<>();
        command.add(release.javaExecutable().map(Path::toString).orElseGet(Supervisor::javaExecutable));
        command.addAll(manifest.jvmArgs());
        command.add("-D" + Updater.PROPERTY_FEATURES + "=" + Updater.FEATURE_RUNTIME_DIR);
        command.add("-D" + Updater.PROPERTY_ROOT + "=" + store.root());
        command.add("-D" + Updater.PROPERTY_VERSION + "=" + release.version());
        command.add("-D" + Updater.PROPERTY_APP_DIR + "=" + release.filesDir());
        command.add("-D" + Updater.PROPERTY_BASELINE + "=" + options.baseline().toAbsolutePath());
        command.add("-D" + Updater.PROPERTY_KEYS + "=" + options.trustedKeys().stream()
                .map(Signatures::toBase64).collect(Collectors.joining(",")));
        if (options.runtime() != null) {
            command.add("-D" + Updater.PROPERTY_RUNTIME + "=" + options.runtime());
        }
        String path = release.jars().stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
        if (manifest.mainModule().isPresent()) {
            command.add("--module-path");
            command.add(path);
            command.add("--module");
            command.add(manifest.mainModule().get());
        } else {
            command.add("--class-path");
            command.add(path);
            command.add(manifest.mainClass().orElseThrow());
        }
        command.addAll(options.appArgs());
        return command;
    }

    // javaw on Windows: a GUI app started from a launcher without console must not open one.
    private static String javaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        if (File.separatorChar == '\\') {
            Path javaw = bin.resolve("javaw.exe");
            return (Files.exists(javaw) ? javaw : bin.resolve("java.exe")).toString();
        }
        return bin.resolve("java").toString();
    }

    private void checkFeed() {
        if (options.feed() == null) {
            return;
        }
        Updater.Builder builder = Updater.builder(options.root())
                .runtime(options.runtime())
                .baseline(options.baseline())
                .launcherRunsOwnRuntime(true);
        options.trustedKeys().forEach(builder::trust);
        Updater updater = builder.build();
        HttpFeed feed = new HttpFeed(options.feed(), options.feedHeaders(), options.checkTimeout());

        // A daemon thread: past the timeout the app starts and the download goes on next to it,
        // to be used at the following start.
        Thread check = Thread.ofPlatform().daemon().name("jvmupdater-check").start(() -> {
            try {
                Updater.Result result = updater.checkAndStage(feed);
                LOG.info("Update check: " + result.status() + " (" + result.detail() + ")");
            } catch (IOException | RuntimeException e) {
                LOG.warning("Update check failed: " + e);
            }
        });
        try {
            if (!check.join(options.checkTimeout())) {
                LOG.info("Update check takes longer than " + options.checkTimeout().toMillis()
                        + " ms; starting the installed release meanwhile");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void keep(String version) {
        try {
            store.update(state -> state.promote(version));
            store.prune();
            LOG.info(version + " is now the current release");
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not record " + version + " as current", e);
        }
    }

    private void markBad(String version) {
        try {
            store.update(state -> state.markBad(version));
            store.prune();
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not mark " + version + " as bad", e);
        }
    }

    private boolean tooManyRestarts() {
        long now = System.nanoTime();
        restarts.addLast(now);
        while (now - restarts.getFirst() > TimeUnit.MINUTES.toNanos(1)) {
            restarts.removeFirst();
        }
        return restarts.size() > MAX_RESTARTS_PER_MINUTE;
    }

    void stopChild() {
        Process process = child.get();
        if (process == null || !process.isAlive()) {
            return;
        }
        // On Windows destroy() kills without running the child's own hooks: stop what it started too.
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
        }
    }

    /** Sends the launcher's log to {@code dir}; returns the handler, or null when the folder can't be written. */
    static FileHandler logToFile(Path dir) {
        System.setProperty("java.util.logging.SimpleFormatter.format", "%1$tF %1$tT %4$s %5$s%6$s%n");
        try {
            Files.createDirectories(dir);
            FileHandler handler = new FileHandler(dir.resolve("launcher.%g.log").toString(), 1 << 20, 2, true);
            handler.setFormatter(new SimpleFormatter());
            LOG.addHandler(handler);
            return handler;
        } catch (IOException e) {
            LOG.warning("Cannot write logs to " + dir + ": " + e.getMessage());
            return null;
        }
    }
}
