package io.github.outcast292.jvmupdater;

import java.util.Locale;

/**
 * Operating system and processor a release with its own runtime was built for, such as
 * {@code linux-x64}, {@code windows-x64} or {@code mac-aarch64}.
 */
public final class Platform {

    private Platform() {
    }

    /** The platform of the running JVM. */
    public static String current() {
        return of(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    static String of(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String system = os.contains("win") ? "windows" : os.contains("mac") ? "mac" : os.contains("linux") ? "linux"
                : os.replaceAll("[^a-z0-9]", "");
        String arch = switch (osArch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "x64";
            case "aarch64", "arm64" -> "aarch64";
            default -> osArch.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
        };
        return system + "-" + arch;
    }
}
