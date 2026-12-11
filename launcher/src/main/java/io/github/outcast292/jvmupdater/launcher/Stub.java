package io.github.outcast292.jvmupdater.launcher;

import io.github.outcast292.jvmupdater.Keys;
import io.github.outcast292.jvmupdater.Manifest;
import io.github.outcast292.jvmupdater.Updater;
import io.github.outcast292.jvmupdater.Versions;
import io.github.outcast292.jvmupdater.internal.Release;
import io.github.outcast292.jvmupdater.internal.Store;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.FileHandler;
import java.util.logging.Logger;

/**
 * The program the installer starts. It never updates, so it does as little as it can: it hands over
 * to the newest launcher an installed release carries, and runs its own built-in {@link Supervisor}
 * when there is none or that launcher fails before it ever kept a release.
 *
 * <p>The hand-off is a contract every launcher keeps: the newer launcher's {@code Supervisor} is
 * started on this JVM's runtime with the same arguments and {@code -Djvmupdater.bootstrap=<version>},
 * plus {@code -Djvmupdater.feed-checked=true} right after a hand-off; it records itself in {@code state} once it has kept a release, and exits with
 * {@link Updater#HANDOFF_EXIT_CODE} when the next release carries an even newer launcher.
 */
public final class Stub {

    private static final Logger LOG = Logger.getLogger("jvmupdater");
    private static final int MAX_HANDOFFS = 5;

    private final Options options;
    private final List<String> args;
    private final String version;
    private final Store store;
    private final AtomicReference<Process> launcher = new AtomicReference<>();
    private final AtomicReference<Supervisor> builtIn = new AtomicReference<>();
    // The log file is handed to the launcher that runs, so all lines land in one file.
    private FileHandler log;

    Stub(Options options, List<String> args, String version) {
        this.options = options;
        this.args = List.copyOf(args);
        this.version = version;
        this.store = new Store(options.root());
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
        Stub stub = new Stub(options, List.of(args), Supervisor.ownVersion());
        stub.log = Supervisor.logToFile(options.root().resolve("logs"));
        Runtime.getRuntime().addShutdownHook(new Thread(stub::stop, "jvmupdater-stub-shutdown"));
        System.exit(stub.run());
    }

    /** A launcher jar of an installed release, checked against its signed manifest. */
    record Launcher(Path jar, String version, String release) {
    }

    int run() {
        // A launcher hands back right after a feed check (at start, or once the app staged an update).
        boolean feedChecked = false;
        for (int handoffs = 0; ; handoffs++) {
            Optional<Launcher> next = handoffs < MAX_HANDOFFS ? newestLauncher() : Optional.empty();
            if (next.isEmpty()) {
                Supervisor supervisor = new Supervisor(options, version, handoffs < MAX_HANDOFFS, feedChecked);
                builtIn.set(supervisor);
                int code = supervisor.run();
                if (code != Updater.HANDOFF_EXIT_CODE) {
                    return code;
                }
                feedChecked = true;
                continue;
            }
            String launcherVersion = next.get().version();
            int code;
            try {
                LOG.info("Handing over to launcher " + launcherVersion + " of release " + next.get().release());
                releaseLog();
                Process process = new ProcessBuilder(command(next.get().jar(), feedChecked)).inheritIO().start();
                launcher.set(process);
                code = process.waitFor();
            } catch (IOException e) {
                code = -1;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 1;
            } finally {
                launcher.set(null);
                takeLog();
            }
            if (code == Updater.HANDOFF_EXIT_CODE) {
                feedChecked = true;
                continue;
            }
            if (code != 0 && !launcherVersion.equals(proven())) {
                LOG.warning("Launcher " + launcherVersion + " failed (exit " + code + ") before keeping a release; using launcher "
                        + version + " instead");
                markBad(launcherVersion);
                continue;
            }
            return code;
        }
    }

    /** The launcher jar of the newest installed release that carries a newer, valid, not failed launcher. */
    Optional<Launcher> newestLauncher() {
        Store.State state;
        Set<String> badLaunchers;
        try {
            state = store.read();
            badLaunchers = store.badLaunchers();
        } catch (IOException e) {
            return Optional.empty();
        }
        record Offer(Path dir, Manifest manifest) {
        }
        List<Offer> offers = new ArrayList<>();
        for (String release : state.installed()) {
            Path dir = store.versionDir(release);
            Release.peek(dir).filter(m -> !state.bad().contains(m.version()))
                    .filter(m -> m.launcherVersion().filter(v -> Versions.isNewer(v, version) && !badLaunchers.contains(v)).isPresent())
                    .ifPresent(m -> offers.add(new Offer(dir, m)));
        }
        offers.sort(Comparator.comparing((Offer o) -> o.manifest().launcherVersion().orElseThrow(), Versions::compare).reversed());
        List<PublicKey> keys = Keys.load(options.trustedKeys(), store.root().resolve(Keys.DIR)).trusted();
        for (Offer offer : offers) {
            try {
                Path jar = Release.verifyFile(offer.dir(), keys, offer.manifest().launcherPath().orElseThrow());
                return Optional.of(new Launcher(jar, offer.manifest().launcherVersion().orElseThrow(), offer.manifest().version()));
            } catch (IOException e) {
                LOG.warning("Skipping the launcher of " + offer.manifest().version() + ": " + e.getMessage());
            }
        }
        return Optional.empty();
    }

    List<String> command(Path jar, boolean feedChecked) {
        List<String> command = new ArrayList<>();
        command.add(javaExecutable());
        command.add("-Xmx" + Math.max(16, Runtime.getRuntime().maxMemory() >> 20) + "m");
        command.add("-D" + Updater.PROPERTY_BOOTSTRAP + "=" + version);
        if (feedChecked) {
            command.add("-D" + Updater.PROPERTY_FEED_CHECKED + "=true");
        }
        command.add("-cp");
        command.add(jar.toString());
        command.add(Supervisor.class.getName());
        command.addAll(args);
        return command;
    }

    private static String javaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        if (File.separatorChar == '\\') {
            Path javaw = bin.resolve("javaw.exe");
            return (Files.exists(javaw) ? javaw : bin.resolve("java.exe")).toString();
        }
        return bin.resolve("java").toString();
    }

    private void releaseLog() {
        if (log != null) {
            LOG.removeHandler(log);
            log.close();
        }
    }

    private void takeLog() {
        if (log != null) {
            log = Supervisor.logToFile(options.root().resolve("logs"));
        }
    }

    private String proven() {
        try {
            return store.provenLauncher();
        } catch (IOException e) {
            return null;
        }
    }

    private void markBad(String launcherVersion) {
        try {
            store.markLauncherBad(launcherVersion);
        } catch (IOException e) {
            LOG.warning("Could not record launcher " + launcherVersion + " as failed: " + e.getMessage());
        }
    }

    private void stop() {
        Process process = launcher.get();
        if (process != null && process.isAlive()) {
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();
        }
        Supervisor supervisor = builtIn.get();
        if (supervisor != null) {
            supervisor.stopChild();
        }
    }
}
