# CacheControl

Tracks the files our Java programs write (caches, configs, logs, downloads, build output, crash dumps) and gives you a Swing window to browse and delete them: per file, per type or per program. It also finds files that programs wrote before they used it. No runtime dependencies. See [DESIGN.md](DESIGN.md).

## Add it to a program

```groovy
repositories { maven { url 'https://jitpack.io' } }
dependencies { implementation 'com.github.EngineeringOV:cache-control:v0.1.0' }
```

While working on CacheControl itself, use `includeBuild '../CacheControl'` in the program's `settings.gradle` together with `implementation 'com.github.EngineeringOV:cache-control'`.

## Use it

```java
CacheControl.write(Path.of("cache/thumb.png"), bytes, Type.CACHE);
try (BufferedWriter w = CacheControl.newBufferedWriter(Path.of("config.cfg"), Type.CONFIG)) { ... }
CacheControl.track(Path.of("downloads/video.mp4"));      // written some other way; type is guessed
menuItem.addActionListener(e -> CacheControl.openWindow());
```

There is no init call. The program is named after its folder (the git repo root, or the working directory). Override with `-Dcachecontrol.program=Name` and `-Dcachecontrol.root=path`. The index lives in `~/.cachecontrol/index.json` (override with `-Dcachecontrol.home`).

## Standalone manager

```
gradlew build
java -jar build/libs/cache-control-0.1.0.jar
```

Use **Discover...** and pick the folder that holds your projects. Discovered items start as unconfirmed, and bulk deletes skip them until you confirm them.

## Per-program rules

Put a `cachecontrol.rules` file in the program folder ("Edit rules..." in the window creates one):

```
include  downloads/**          USER_DATA
include  %LOCALAPPDATA%/ytv/** CACHE
exclude  presets/**
```
