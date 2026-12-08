# CacheControl

Tracks the files our Java programs write (caches, configs, logs, downloads, build output, crash dumps) and lets you browse and delete them, per file, per kind or per program, from a Swing window or the command line. It also finds files that programs wrote before they used it. No runtime dependencies, Java 17+. See [DESIGN.md](DESIGN.md).

## Add it to a program

```groovy
repositories { maven { url 'https://jitpack.io' } }
dependencies { implementation 'com.github.EngineeringOV:cache-control:v0.2.0' }
```

While working on CacheControl itself, use `includeBuild '../cache-control'` in the program's `settings.gradle` together with `implementation 'com.github.EngineeringOV:cache-control'`.

## Use it

```java
CacheControl.write(Path.of("cache/thumb.png"), bytes, FileKind.CACHE);
CacheControl.writeStringAtomic(Path.of("config.cfg"), text, FileKind.CONFIG);   // temp file + move
try (BufferedWriter w = CacheControl.newBufferedWriter(Path.of("app.log"), FileKind.LOG)) { ... }
CacheControl.createDirectories(Path.of("assets"), FileKind.DEPENDENCY);          // later writes inside fold into it
CacheControl.track(Path.of("downloads/video.mp4"));      // written some other way; kind is guessed
Path tmp = CacheControl.createTempFile("job", ".tmp");   // forgotten again once deleted
CacheControl.delete(Path.of("cache/old"));               // deletes and forgets
menuItem.addActionListener(e -> CacheControl.openWindow());
```

There is no init call. The program is named after the git repo its code runs from; a jar outside any repo is named by its manifest (`CacheControl-Program`, else `Implementation-Title`) or file name, and its folder is the program folder. To name it yourself, call `CacheControl.setProgram("name")` first thing in `main`, or pass `-Dcachecontrol.program=Name` (and `-Dcachecontrol.root=path`). The index lives in `~/.cachecontrol/index.json` (override with `-Dcachecontrol.home`).

Tracking is off while JUnit, TestNG or Spock tests run, so tests don't fill your index; the methods still write. `-Dcachecontrol.off=true` turns it off anywhere, `-Dcachecontrol.off=false` forces it on.

## Standalone manager

```
gradlew build
java -jar build/libs/cache-control-0.2.0.jar
```

Use **Discover...** and pick the folder that holds your projects. Discovered items start as unconfirmed, and bulk deletes skip them until you confirm them.

Without a display (or with arguments) it is a command line:

```
java -jar cache-control-0.2.0.jar list --program YTV --type CACHE,TEMP
java -jar cache-control-0.2.0.jar programs
java -jar cache-control-0.2.0.jar clean --type TEMP --older 7d --permanent
java -jar cache-control-0.2.0.jar help
```

Programs can expose it too: `CacheControl.cli(args)` runs the same commands.

## Per-program rules

Put a `cachecontrol.rules` file in the program folder ("Edit rules..." in the window creates one):

```
include  downloads/**          USER_DATA
include  %LOCALAPPDATA%/ytv/** CACHE
exclude  presets/**
limit    CACHE 2GB             # at exit: delete the oldest CACHE items until they fit
expire   TEMP  7d              # at exit: delete TEMP items not written for 7 days
```

`limit` and `expire` take a kind or `ALL`. They delete for good, only items this program alone uses, and never items changed since they were recorded. `cache-control rules --program NAME` runs them on demand.
