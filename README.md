# jvm-updater

Self-updates for Java desktop apps, the way Chrome or Steam do it: new versions download in the
background, next to the installed one, and take over at the next start. If a new version crashes
right away, the previous one comes back by itself.

- No installer to run on each update, no admin rights.
- Releases are signed with Ed25519; nothing unsigned or modified ever runs.
- Only changed files are downloaded.
- A release can bring its own Java runtime: new JDK versions and modules update like the rest.
- The launcher updates itself too, and release keys can be rotated or revoked without reinstalling.
- Host releases anywhere: a public bucket (S3, B2, R2), GitHub Pages, any static web server, a
  folder. Or plug in your own source, for example a backend handing out private links.
- Works with JavaFX, the module path or the class path. Java 21+, no dependencies.

## How it works

Your installer (jpackage, a zip, anything) ships the Java runtime, the jvm-updater launcher and a
first release, the *baseline*. The launcher is the program users start:

```
launcher ──► picks the newest valid release ──► java --module-path ... your app
   ▲                                                   │
   └──── exit code 75: start again (new release) ◄─────┘
```

Releases are installed side by side under a folder of your choice:

```
~/.myapp/
  state                  current, previous, pending and bad versions
  versions/1.4.0/        the release in use
  versions/1.5.0/        downloaded, starts at the next launch
  logs/launcher.0.log
```

Before each start the launcher checks the release's signature and the hash of every file. A new
release that exits with an error before `--prove-after` (2 minutes by default) is marked bad and
the previous one starts instead. Once it has run that long, it becomes the current release.

## Publishing a release

Make a key pair once and keep the private key out of version control (a CI secret is fine):

```sh
java -cp jvm-updater.jar io.github.outcast292.jvmupdater.cli.Main keygen release
```

Then, for each version, put everything your app needs at run time in one folder (your jar and its
dependencies) and publish it into a feed folder:

```sh
java -cp jvm-updater.jar io.github.outcast292.jvmupdater.cli.Main publish \
  --files build/app --version 1.5.0 \
  --main-module com.example.app/com.example.app.Main \
  --runtime linux-x64 \
  --jvm-arg --enable-native-access=javafx.graphics \
  --key env:RELEASE_KEY --feed build/feed
```

`--key` takes a file or `env:VARIABLE`. Use `--main-class` instead of `--main-module` for an app
on the class path. The feed folder is plain files:

```
latest                        1.5.0
1.5.0/manifest                what the release contains and how to start it
1.5.0/manifest.sig
1.5.0/files/lib/app.jar
```

Upload it with whatever you like (`aws s3 sync`, `rclone`, a push to GitHub Pages). Upload
`latest` last, so nobody sees a version before its files are there. A `stable/` and a `beta/`
folder make two channels.

The `jvm-updater-<version>.jar` attached to each [GitHub release](../../releases) contains both
the launcher and this command line.

### Shipping the Java runtime with a release

By default a release runs on the runtime the installer put on the machine, so a new JDK, a JDK
security fix or a JDK module the app starts to use (`jdk.httpserver`, ...) needs a new installer.
Give the release its own runtime instead, a `jlink` image, and it updates like the rest:

```sh
jlink --add-modules java.se,jdk.unsupported --strip-debug --no-header-files --no-man-pages \
  --output build/runtime

java -cp jvm-updater.jar io.github.outcast292.jvmupdater.cli.Main publish \
  --files build/app --version 1.6.0 \
  --main-module com.example.app/com.example.app.Main \
  --runtime-dir build/runtime --platform linux-x64 \
  --key env:RELEASE_KEY --feed build/feed
```

- The runtime goes into the release's `runtime/` folder and the app is started with its
  `bin/java` (`javaw.exe` on Windows). Rolling back to the previous release also brings back the
  runtime it ran on.
- `--platform` (default: the machine running the command) says where the runtime runs:
  `linux-x64`, `windows-x64`, `mac-aarch64`... Machines of another platform don't download it.
  Publish a Linux or macOS runtime from Linux or macOS, so its programs keep their executable bit.
- Machines download only the runtime files that changed. Releases installed side by side share
  identical files through hard links, so three versions with the same runtime take the disk space
  of one. The installer's baseline never shares its files: it stays intact as the last resort.
- This is also how to move to a newer JDK, 21 to 25 for example: build the app for 25, publish it
  with a JDK 25 runtime, and it runs on 25 while machines that haven't updated stay on 21. Each
  release's `--jvm-arg`s go with its own runtime, so flags of the new JDK are fine. The launcher
  keeps running on the installer's runtime, which only needs to be Java 21 or newer. A move to
  another platform (x64 to ARM) still needs an installer.
- Such a release is written as manifest format 2. Launchers older than this feature refuse it and
  keep running what they have; the app's `Updater` doesn't even download it
  (`Status.INCOMPATIBLE`). Machines need this launcher once, through one new installer.

## Using it from an app

### Zero code: update at start

Give the launcher a feed. It checks it before starting the app, for at most `--check-timeout`
(10 s), so a slow or offline machine still starts right away; the download then continues in the
background and is used at the next start.

```sh
java -jar jvm-updater.jar \
  --root ~/.myapp --baseline /opt/myapp/lib/app/bundle \
  --public-key MCowBQYDK2VwAyEA... \
  --feed https://downloads.example.com/myapp/stable/
```

### Choose when to switch

To check while the app runs and restart at a good moment (no unsaved work, a quiet hour), use the
`Updater` the launcher prepared:

```java
Optional<Updater> updater = Updater.fromSystemProperties(); // empty when not started by the launcher
if (updater.isPresent()) {
    Updater.Result result = updater.get().checkAndStage(new HttpFeed(URI.create(FEED_URL)));
    if (result.status() == Updater.Status.STAGED) {
        // later, when it suits the user:
        System.exit(Updater.RESTART_EXIT_CODE);
    }
}
```

`checkAndStage` takes a `ProgressListener` for a progress bar. `Status.INCOMPATIBLE` means the
release can't run here: it needs another installed runtime (`--runtime` differs), brings a runtime
for another platform, or needs a newer launcher. Only a new installer can bring it.

### Updating the launcher

The program your installer starts is a small *stub* that never changes. It hands over to the
newest launcher an installed release carries, so launcher fixes reach machines like app updates:

```sh
java -cp jvm-updater.jar io.github.outcast292.jvmupdater.cli.Main publish \
  --files build/app --version 1.7.0 --main-class com.example.app.Main \
  --launcher jvm-updater-0.3.0.jar \
  --key env:RELEASE_KEY --feed build/feed
```

- The stub picks the newest launcher among the installed releases that is newer than itself, checks
  its signature and hash, and starts it on the installer's runtime. A launcher therefore has to run
  on Java 21.
- A launcher that fails before it has kept a release (doesn't start, can't start the app) is marked
  bad and never tried again; the stub runs its own built-in launcher instead, in the same start.
- Before any start, the first one included, a launcher whose pending release carries a newer
  launcher (checked like the stub checks it) exits with 76, and the stub hands over to the new one
  right away. That covers a release staged by the feed check at start as well as an app restart.
- The hand-off is a contract every launcher keeps: the launcher's `Supervisor` is started with the
  stub's arguments and `-Djvmupdater.bootstrap=<stub version>`, records `launcher=<version>` in
  `state` once it has kept a release, and exits 76 to hand back. Right after a hand-off the stub
  also passes `-Djvmupdater.feed-checked=true`, and the launcher starts the app without checking
  the feed again.

### Rotating and revoking keys

Machines trust the keys their installer gave, changed by a chain of signed key lists. List `n`
must be signed by a key trusted after lists 1 to `n-1`:

```sh
# add a new release key, signed with the current one
java -cp jvm-updater.jar io.github.outcast292.jvmupdater.cli.Main keys keys/ --sequence 1 \
  --trust new-release.pub --key env:OLD_RELEASE_KEY
# later, revoke the old one, signed with the new one
java -cp jvm-updater.jar io.github.outcast292.jvmupdater.cli.Main keys keys/ --sequence 2 \
  --revoke old-release.pub --key env:NEW_RELEASE_KEY
```

Publish the folder with every release (`publish --keys keys/`). A machine applies the lists it
hasn't seen before it checks the release's signature, so a release may already be signed by a key
that only its lists introduce. Lists can't be replayed or skipped, and a revoked key can't sign the
next one. The installer's baseline release is always checked against the installer's own keys, so
it stays usable as the last resort.

### Private releases

Implement `Feed` to fetch releases your own way, for example from a backend that checks who is
asking and returns short-lived links to a private bucket. The launcher and `Updater` still check
the signature and every hash, so the feed doesn't need to be trusted. `HttpFeed` also accepts
extra headers for a token.

### Dependency

Through [JitPack](https://jitpack.io/#outcast292/jvm-updater):

```groovy
repositories { maven { url 'https://jitpack.io' } }
dependencies { implementation 'com.github.outcast292.jvm-updater:jvm-updater-core:v0.3.0' }
```

The module name is `io.github.outcast292.jvmupdater`.

## Packaging with jpackage

Ship the launcher as the main jar and the baseline release next to it:

```sh
jpackage --name myapp --input dist --main-jar jvm-updater.jar \
  --main-class io.github.outcast292.jvmupdater.launcher.Stub \
  --runtime-image build/runtime \
  --java-options -Xmx32m \
  --arguments '--root ~/.myapp --baseline $APPDIR/bundle --public-key MCowBQYDK2VwAyEA... --runtime linux-x64'
```

where `dist/bundle` is a release directory from your feed. Build the runtime with `jlink` and
only JDK modules (`java.se`, `jdk.unsupported`, ...): your libraries, JavaFX included, travel in
the releases, so they update too. When your releases bring their own runtime, the installer's
runtime only runs the launcher and can be small: `java.base,java.logging,java.net.http` plus
`jdk.crypto.ec` on Java 21 (Ed25519 lives there before Java 22).

On Windows the app is started with `javaw`, so no console window opens.

## Options

| Launcher option | |
|---|---|
| `--root <dir>` | where releases are installed (`~` is the user's home) |
| `--baseline <dir>` | release shipped with the installer |
| `--public-key <key>` | trusted key, base64 or a `.pub` file; repeat it while rotating keys |
| `--runtime <id>` | refuse releases built for another runtime |
| `--prove-after <time>` | how long a new release must run before it is kept (`120s`) |
| `--feed <url>` | check this feed before each start |
| `--feed-header 'Name: value'` | extra header for the feed |
| `--check-timeout <time>` | longest wait for the feed at start (`10s`) |
| `-- <args>` | passed to the app |

The app receives `jvmupdater.version`, `jvmupdater.root`, `jvmupdater.app-dir` (its files) and the
other settings as system properties.

## Example

[`examples/hello-fx`](examples/hello-fx) is a JavaFX app you can update from your machine with
the JDK's `jwebserver`.

## Limits

- The stub never updates, by design: it is the part that can always start something. It only reads
  the state, checks one signature and one hash, and starts a launcher. If it ever had to change, or
  launchers had to move past Java 21, the way out is a new installer, which the app itself can
  download and run (a signed MSI upgrade on Windows, a `.deb` through a polkit rule on Linux).
- A release that starts fine and misbehaves later is not rolled back automatically: publish a
  fixed, higher version.
- Files are compared whole: a changed jar is downloaded again in full.

## Building

```sh
./gradlew build
```

## License

[Apache License 2.0](LICENSE)
