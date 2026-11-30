package io.github.outcast292.jvmupdater.cli;

import io.github.outcast292.jvmupdater.Keys;
import io.github.outcast292.jvmupdater.Manifest;
import io.github.outcast292.jvmupdater.Platform;
import io.github.outcast292.jvmupdater.Publisher;
import io.github.outcast292.jvmupdater.Signatures;
import io.github.outcast292.jvmupdater.internal.Release;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Command line for build pipelines: make keys, publish releases, check a release directory. */
public final class Main {

    private static final String USAGE = """
            Usage:
              jvm-updater keygen <name>
                  Writes <name>.key (private, keep it secret) and <name>.pub.

              jvm-updater publish --files <dir> --version <version> --feed <dir> --key <file|env:VAR>
                                  (--main-module <module/main.Class> | --main-class <main.Class>)
                                  [--runtime <id> | --runtime-dir <jlink image> [--platform <os-arch>]]
                                  [--launcher <jvm-updater-launcher-all.jar> [--launcher-version <version>]]
                                  [--keys <key list folder>] [--jvm-arg <arg>]... [--no-latest]
                  Signs the files as a release in the feed folder and points 'latest' at it.
                  --runtime-dir ships a Java runtime with the release; the app then runs on it.
                  --platform defaults to this machine's (such as linux-x64).
                  --launcher ships a newer launcher that installed launchers hand over to.
                  --keys ships the folder of signed key lists (see 'keys').
                  Upload the feed folder afterwards (aws s3 sync, rclone, ...).

              jvm-updater keys <folder> --sequence <n> [--trust <key>]... [--revoke <key>]... --key <file|env:VAR>
                  Writes key list n, signed by a key machines trust after list n-1: keys to trust
                  from now on, keys never to trust again. Ship the folder with every release.

              jvm-updater verify <release-dir> --public-key <file|base64> [--runtime <id>] [--platform <os-arch>]
                  Checks the signature and every file of a release directory.
            """;

    private static final Set<String> FLAGS = Set.of("--no-latest");

    private final PrintStream out;
    private final PrintStream err;

    Main(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        System.exit(new Main(System.out, System.err).run(args));
    }

    int run(String[] args) {
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h")) {
            out.print(USAGE);
            return args.length == 0 ? 2 : 0;
        }
        try {
            Options options = Options.parse(args);
            return switch (args[0]) {
                case "keygen" -> keygen(options);
                case "publish" -> publish(options);
                case "verify" -> verify(options);
                case "keys" -> keys(options);
                default -> throw new UsageException("Unknown command: " + args[0]);
            };
        } catch (UsageException e) {
            err.println(e.getMessage());
            err.print(USAGE);
            return 2;
        } catch (IOException | IllegalArgumentException e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    private int keygen(Options options) throws IOException {
        String name = options.single();
        Path privateFile = Path.of(name + ".key");
        Path publicFile = Path.of(name + ".pub");
        if (Files.exists(privateFile) || Files.exists(publicFile)) {
            throw new IOException(privateFile + " or " + publicFile + " already exists");
        }
        KeyPair keys = Signatures.generateKeyPair();
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(privateFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Files.writeString(privateFile, Signatures.toPem(keys.getPrivate()), StandardCharsets.US_ASCII);
        Files.writeString(publicFile, Signatures.toPem(keys.getPublic()), StandardCharsets.US_ASCII);
        out.println("Private key: " + privateFile + " (keep it out of version control)");
        out.println("Public key:  " + publicFile);
        out.println("Public key for --public-key: " + Signatures.toBase64(keys.getPublic()));
        return 0;
    }

    private int publish(Options options) throws IOException {
        Manifest.Builder manifest = Manifest.builder(options.required("--version"));
        String mainModule = options.optional("--main-module");
        String mainClass = options.optional("--main-class");
        if ((mainModule == null) == (mainClass == null)) {
            throw new UsageException("Give exactly one of --main-module and --main-class");
        }
        if (mainModule != null) {
            manifest.mainModule(mainModule);
        } else {
            manifest.mainClass(mainClass);
        }
        manifest.runtime(options.optional("--runtime"));
        manifest.jvmArgs(options.all("--jvm-arg"));
        String runtimeDir = options.optional("--runtime-dir");
        if (runtimeDir == null && options.optional("--platform") != null) {
            throw new UsageException("--platform goes with --runtime-dir");
        }
        if (runtimeDir != null) {
            if (!Files.isRegularFile(Path.of(runtimeDir, "bin", "java")) && !Files.isRegularFile(Path.of(runtimeDir, "bin", "java.exe"))) {
                throw new UsageException(runtimeDir + " is not a Java runtime (no bin/java)");
            }
            String platform = options.optional("--platform");
            manifest.platform(platform != null ? platform : Platform.current());
        }

        Path feed = Path.of(options.required("--feed"));
        Files.createDirectories(feed);
        String launcher = options.optional("--launcher");
        if (launcher == null && options.optional("--launcher-version") != null) {
            throw new UsageException("--launcher-version goes with --launcher");
        }
        String keyLists = options.optional("--keys");
        Publisher.Extras extras = new Publisher.Extras(runtimeDir == null ? null : Path.of(runtimeDir),
                launcher == null ? null : Path.of(launcher), options.optional("--launcher-version"),
                keyLists == null ? null : Path.of(keyLists));
        Path release = Publisher.publish(Path.of(options.required("--files")), extras, manifest,
                Signatures.readPrivateKey(readKey(options.required("--key"))), feed);
        String version = release.getFileName().toString();
        if (!options.flag("--no-latest")) {
            Publisher.setLatest(feed, version);
        }
        out.println("Published " + version + " in " + release);
        return 0;
    }

    private int keys(Options options) throws IOException {
        Path dir = Path.of(options.single());
        int sequence;
        try {
            sequence = Integer.parseInt(options.required("--sequence"));
        } catch (NumberFormatException e) {
            throw new UsageException("--sequence must be a number");
        }
        if (sequence < 1) {
            throw new UsageException("--sequence starts at 1");
        }
        List<String> trust = options.all("--trust");
        List<String> revoke = options.all("--revoke");
        if (trust.isEmpty() && revoke.isEmpty()) {
            throw new UsageException("Give at least one --trust or --revoke");
        }
        StringBuilder list = new StringBuilder("sequence=" + sequence + "\n");
        for (String key : trust) {
            list.append("trust=").append(Signatures.toBase64(readPublicKey(key))).append('\n');
        }
        for (String key : revoke) {
            list.append("revoke=").append(Signatures.toBase64(readPublicKey(key))).append('\n');
        }
        byte[] bytes = list.toString().getBytes(StandardCharsets.UTF_8);
        if (Files.exists(dir.resolve(Keys.listName(sequence)))) {
            throw new IOException(dir.resolve(Keys.listName(sequence)) + " already exists; a list must never change");
        }
        Keys.save(dir, sequence, bytes, Signatures.sign(bytes, Signatures.readPrivateKey(readKey(options.required("--key")))));
        out.println("Wrote key list " + sequence + " in " + dir + "; publish it with every release (--keys " + dir + ")");
        return 0;
    }

    private static PublicKey readPublicKey(String keyText) throws IOException {
        return Signatures.readPublicKey(Files.isRegularFile(Path.of(keyText)) ? Files.readString(Path.of(keyText)) : keyText);
    }

    private int verify(Options options) throws IOException {
        Path dir = Path.of(options.single());
        String keyText = options.required("--public-key");
        PublicKey key = Signatures.readPublicKey(Files.isRegularFile(Path.of(keyText)) ? Files.readString(Path.of(keyText)) : keyText);
        Release release = Release.verify(dir, List.of(key), options.optional("--runtime"), options.optional("--platform"));
        out.println("OK: " + release.version() + ", " + release.manifest().files().size() + " files");
        return 0;
    }

    private static String readKey(String source) throws IOException {
        if (source.startsWith("env:")) {
            String value = System.getenv(source.substring(4));
            if (value == null || value.isBlank()) {
                throw new IOException("Environment variable " + source.substring(4) + " is empty");
            }
            return value;
        }
        return Files.readString(Path.of(source), StandardCharsets.US_ASCII);
    }

    static final class UsageException extends IllegalArgumentException {
        UsageException(String message) {
            super(message);
        }
    }

    /** {@code --name value}, {@code --name=value}, flags and positional arguments after the command. */
    record Options(Map<String, List<String>> named, List<String> positional) {

        static Options parse(String[] args) {
            Map<String, List<String>> named = new HashMap<>();
            List<String> positional = new ArrayList<>();
            for (int i = 1; i < args.length; i++) {
                String arg = args[i];
                if (!arg.startsWith("--")) {
                    positional.add(arg);
                    continue;
                }
                String name = arg;
                String value;
                int eq = arg.indexOf('=');
                if (eq > 0) {
                    name = arg.substring(0, eq);
                    value = arg.substring(eq + 1);
                } else if (FLAGS.contains(arg)) {
                    value = "true";
                } else if (i + 1 < args.length) {
                    // Taken as is, so JVM arguments like --enable-native-access=... work as values.
                    value = args[++i];
                } else {
                    throw new UsageException(arg + " needs a value");
                }
                named.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
            }
            return new Options(named, positional);
        }

        String required(String name) {
            String value = optional(name);
            if (value == null) {
                throw new UsageException("Missing " + name);
            }
            return value;
        }

        String optional(String name) {
            List<String> values = named.get(name);
            if (values == null) {
                return null;
            }
            if (values.size() > 1) {
                throw new UsageException(name + " can only be given once");
            }
            return values.getFirst();
        }

        List<String> all(String name) {
            return named.getOrDefault(name, List.of());
        }

        boolean flag(String name) {
            return named.containsKey(name);
        }

        String single() {
            if (positional.size() != 1) {
                throw new UsageException("Expected one argument, got " + positional.size());
            }
            return positional.getFirst();
        }
    }
}
