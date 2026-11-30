package io.github.outcast292.jvmupdater;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The keys a machine trusts: the ones its installer gave, changed by a chain of signed key lists.
 * Lists let you add a release key, and revoke one that leaked, without a new installer.
 *
 * <pre>
 * sequence=2
 * trust=MCowBQYDK2VwAyEA...      a key to trust from now on
 * revoke=MCowBQYDK2VwAyEA...     a key never to trust again
 * </pre>
 *
 * List {@code n} must be signed by a key trusted after lists 1 to {@code n-1}, and is applied only
 * after them, so an old list can't be replayed and a revoked key can't sign the next one. Lists
 * travel in releases ({@code keys/<n>.keys} and {@code keys/<n>.keys.sig}) and are kept in the
 * launcher's root, in a {@code keys} folder.
 */
public final class Keys {

    public static final String DIR = "keys";
    public static final int MAX_LIST_BYTES = 64 * 1024;

    private final Map<String, PublicKey> trusted;
    private final int sequence;

    private Keys(Map<String, PublicKey> trusted, int sequence) {
        this.trusted = trusted;
        this.sequence = sequence;
    }

    /** The installer's keys, before any list. */
    public static Keys of(Collection<PublicKey> installerKeys) {
        Map<String, PublicKey> trusted = new LinkedHashMap<>();
        for (PublicKey key : installerKeys) {
            trusted.put(Signatures.toBase64(key), key);
        }
        return new Keys(trusted, 0);
    }

    /** The installer's keys changed by the lists saved in {@code dir}, applied in order until one is missing or invalid. */
    public static Keys load(Collection<PublicKey> installerKeys, Path dir) {
        Keys keys = of(installerKeys);
        while (true) {
            int next = keys.sequence + 1;
            try {
                Optional<Keys> applied = keys.apply(Files.readAllBytes(dir.resolve(listName(next))),
                        Files.readAllBytes(dir.resolve(signatureName(next))));
                if (applied.isEmpty()) {
                    return keys;
                }
                keys = applied.get();
            } catch (IOException e) {
                // No list n (the usual end), or one that can't be read: the keys so far.
                return keys;
            }
        }
    }

    public List<PublicKey> trusted() {
        return List.copyOf(trusted.values());
    }

    /** Number of the last list applied; 0 when none. */
    public int sequence() {
        return sequence;
    }

    /**
     * The keys after {@code list}, when it is the next list ({@code sequence} one higher) and signed
     * by a key trusted now; empty otherwise.
     */
    public Optional<Keys> apply(byte[] list, byte[] signature) {
        if (list.length > MAX_LIST_BYTES || !Signatures.verify(list, signature, trusted())) {
            return Optional.empty();
        }
        Map<String, PublicKey> next = new LinkedHashMap<>(trusted);
        int listSequence = -1;
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(list)).toString();
            List<String> revoked = new ArrayList<>();
            for (String rawLine : text.split("\n")) {
                String line = rawLine.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eq = line.indexOf('=');
                String key = eq > 0 ? line.substring(0, eq) : line;
                String value = eq > 0 ? line.substring(eq + 1) : "";
                switch (key) {
                    case "sequence" -> listSequence = Integer.parseInt(value);
                    case "trust" -> {
                        PublicKey publicKey = Signatures.readPublicKey(value);
                        next.put(Signatures.toBase64(publicKey), publicKey);
                    }
                    case "revoke" -> revoked.add(Signatures.toBase64(Signatures.readPublicKey(value)));
                    default -> {
                        return Optional.empty();
                    }
                }
            }
            revoked.forEach(next::remove);
        } catch (CharacterCodingException | IllegalArgumentException e) {
            return Optional.empty();
        }
        if (listSequence != sequence + 1 || next.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Keys(next, listSequence));
    }

    /** Writes a list and its signature as list {@code sequence} of {@code dir}. */
    public static void save(Path dir, int sequence, byte[] list, byte[] signature) throws IOException {
        Files.createDirectories(dir);
        write(dir.resolve(signatureName(sequence)), signature);
        write(dir.resolve(listName(sequence)), list);
    }

    private static void write(Path target, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
        Files.write(temp, bytes);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public static String listName(int sequence) {
        return sequence + ".keys";
    }

    public static String signatureName(int sequence) {
        return sequence + ".keys.sig";
    }
}
