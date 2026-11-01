# CacheControl – Design

CacheControl is a small Java library that our programs add as a dependency. It keeps track of every file a program writes to disk (caches, configs, logs, downloaded dependencies, temp files, crash dumps and so on). Its own Swing window lets you browse that data and delete files individually, by program or by type.

Out of scope: git pull and git push. They stay manual.

---

## 1. Goals

- One index of all files written by all our Java programs.
- Very little setup in each program: add the dependency, call it where files are written, done.
- Pick up files that programs wrote before they used CacheControl.
- Delete safely: preview first, use the recycle bin, never touch source code or `.git`.
- No runtime dependencies beyond the JDK (Swing included).

## 2. Repo and distribution

- CacheControl has its own GitHub repo: `https://github.com/EngineeringOV/cache-control`.
- It uses a plain Gradle build with Java 17+ and produces one jar.
- Programs fetch the library at build time from **JitPack**, which builds straight from GitHub tags. There is no separate publishing step.

Gradle:

```groovy
repositories {
    mavenCentral()
    maven { url 'https://jitpack.io' }
}
dependencies {
    implementation 'com.github.EngineeringOV:cache-control:v0.1.0'
}
```

Maven:

```xml
<repositories>
  <repository>
    <id>jitpack.io</id>
    <url>https://jitpack.io</url>
  </repository>
</repositories>
<dependency>
  <groupId>com.github.EngineeringOV</groupId>
  <artifactId>cache-control</artifactId>
  <version>v0.1.0</version>
</dependency>
```

- Releases are git tags (`v0.1.0`, `v0.2.0`, ...). Programs pin a tag.
- While developing, use `main-SNAPSHOT` or a local composite build (`includeBuild '../CacheControl'` in `settings.gradle`) so changes show up without tagging.
- Alternative considered: GitHub Packages. Rejected because it needs a token even to read public packages.

## 3. Usage

There is no init call. `CacheControl` is a lazy singleton: the first call to any method sets up the index, the program name and the shutdown hook.

```java
// write through CacheControl (recorded automatically)
CacheControl.write(Path.of("cache/thumbs/abc.png"), bytes, Type.CACHE);
try (OutputStream out = CacheControl.newOutputStream(Path.of("config.cfg"), Type.CONFIG)) { ... }

// file written some other way (library, ProcessBuilder, native code)
CacheControl.track(Path.of("downloads/video.mp4"), Type.USER_DATA);

// open the manager window, e.g. from a menu item or dropdown
menuItem.addActionListener(e -> CacheControl.openWindow());
```

- **Program name**: defaults to the program root's folder name, which is the same name Discover uses, so recorded and discovered files end up under one program. Override it with `-Dcachecontrol.program=YTV`.
- **Program root**: defaults to the working directory, or the nearest parent folder that has a `.git`. Override it with `-Dcachecontrol.root=...`.
- **Shutdown hook**: registered on first use. It runs the end-of-run scan (section 4) and saves the index.
- `Type` can be left out. The type rules then decide (section 6).
- All methods are thread-safe. Recording is cheap: entries go to an in-memory map, which is saved in the background every few seconds and at shutdown.

## 4. Recording

There are two layers, because no single method catches everything.

1. **Explicit calls**: `write`, `writeString`, `newOutputStream`, `newBufferedWriter`, `createDirectories`, `copy`, `move` and `track`. These are exact and carry a type. They are the main way files get recorded.
2. **Scans**: on first use (in the background), CacheControl takes a snapshot of the program's known locations. At shutdown it scans them again and records whatever is new or changed compared with the snapshot:
   - the program root: its untracked and ignored paths from `git status` (or known output folder names when it isn't a repo)
   - `%APPDATA%\<program>`, `%LOCALAPPDATA%\<program>`, `~/.<program>`
   - files in `java.io.tmpdir` whose names start with the program name
   - any extra paths or globs in the program's rules (section 5)

   Files found this way catch writes that bypass the API, such as third-party libraries, native code, child processes and runtime dependency downloads.

Folders that are untracked or ignored as a whole (for example `build/` or `downloads/`), and the AppData and home folders, are stored as one entry each, with their total size. This keeps the index small and matches how they are usually deleted.

**Limits**: writes outside the scanned locations that don't go through the API are missed. Add the location to the program's rules or call `track()`. Shared caches such as `~/.gradle` and `~/.m2` are not attributed by scanning, because every program uses them. They can be added with explicit rules if wanted.

## 5. Finding files retroactively ("Discover")

The **Discover** button in the window builds entries for files that programs wrote before they used CacheControl. It also works for programs that never adopt the library.

- **Git repos under `code/`**: for each repo, `git status --ignored --porcelain` lists files that are untracked or gitignored. Those are, almost by definition, not source: build output (`build/`, `out/`, `bin/`, `target/`), logs, `hs_err_pid*.log`, downloads, generated images and sounds, local configs. The repo folder name is used as the program name.
- **Folders that aren't repos** (for example old Eclipse projects): known output patterns only, such as `bin/`, `out/`, `*.log` and `hs_err_pid*`. Nothing else, so loose source files are never picked up.
- **Locations outside the repos**: `%APPDATA%\<name>`, `%LOCALAPPDATA%\<name>`, `~/.<name>`, and temp files with the program name as prefix, compared case-insensitively.
- **Rules per program**: an optional `cachecontrol.rules` file in the program root (or entries edited in the window) adds extra paths and globs, or excludes some:

  ```
  include  downloads/**          USER_DATA
  include  %LOCALAPPDATA%/ytv/** CACHE
  exclude  presets/**
  ```

- Discovered files get `source = DISCOVERED` and show up in the window with a marker. Bulk deletes ("all of type", "all for program") skip them until you **confirm** them, either per file or with "confirm all shown". Single-file delete always works.
- Running Discover again only adds new files and updates size and date on existing ones. It never removes entries.

## 6. Types

```
CACHE, CONFIG, DEPENDENCY, LOG, TEMP, USER_DATA, CRASH_DUMP, BUILD_OUTPUT, OTHER
```

How a file gets its type, first match wins:

1. The type passed in the call, or in a rules line.
2. Built-in rules:
   - `hs_err_pid*.log`, `*.dmp`, `*.mdmp` → CRASH_DUMP
   - `*.log`, `logs/**` → LOG
   - `*.cfg`, `*.properties`, `*.ini`, `*.conf`, `config/**`, `settings.*` → CONFIG
   - `*.jar`, `*.dll`, `*.so`, `lib/**`, `libs/**`, `natives/**` → DEPENDENCY
   - `build/**`, `out/**`, `bin/**`, `target/**`, `*.class` → BUILD_OUTPUT
   - `cache/**`, `.cache/**`, `*.cache`, anything under `%LOCALAPPDATA%` → CACHE
   - anything under `java.io.tmpdir`, `*.tmp` → TEMP
   - `downloads/**` → USER_DATA
3. Otherwise OTHER. You can change the type in the window, and the change is kept.

## 7. Storage

One shared index for all programs, at `~/.cachecontrol/index.json`:

```json
{
  "version": 1,
  "files": [
    {
      "path": "D:/.../YTV/downloads/abc.mp4",
      "programs": ["YTV"],
      "type": "USER_DATA",
      "size": 123456789,
      "firstWrite": "2026-10-30T12:00:00Z",
      "lastWrite": "2026-11-01T09:12:44Z",
      "source": "RECORDED",
      "confirmed": true,
      "gone": false
    }
  ],
  "programs": {
    "YTV": { "root": "D:/.../YTV", "lastRun": "2026-11-01T09:00:00Z" }
  }
}
```

- Paths are absolute and normalized: forward slashes, and drive letters compared case-insensitively on Windows.
- Several programs can run at once:
  - Writes take an OS file lock (`FileChannel.lock()` on `index.lock`).
  - Each program reads the file again, merges its own changes in, then writes to a temp file and renames it over the index.
  - Merge rule: lists of programs are combined, and the newest `lastWrite` wins.
- **Shared files**: a file can belong to several programs. "Delete everything for program X" only removes X from the file's `programs` list. The file is deleted only when that list ends up empty. You can still delete any shared file explicitly, and the confirmation lists every program that uses it.
- JSON is read and written with a tiny built-in reader and writer, so the library needs no dependencies. If the index grows past what JSON handles comfortably, SQLite is the fallback (open question).

## 8. Swing window

`CacheControl.openWindow()` opens one non-modal `JFrame`. Calling it again brings the existing window to the front. It also has its own `main` method, so the jar can be started on its own as a manager: `java -jar CacheControl.jar`.

Layout:

- **Top bar**:
  - Program dropdown: "All programs" plus each program with its total size.
  - Type dropdown: "All types" plus each type.
  - Source filter: All / Recorded / Discovered / Unconfirmed.
  - Search field that filters on path.
  - Checkbox to show files that are gone.
- **Table**: path, program(s), type, size, last write, source. Sortable columns, multi-select, double-click to open the containing folder.
- **Summary row**: total size and file count for the current filter, plus a breakdown by type.
- **Buttons and actions**:
  - Discover
  - Delete selected
  - Delete all of type... (within the current program filter)
  - Delete everything for program...
  - Delete older than N days...
  - Confirm selected (discovered files)
  - Change type...
  - Edit rules... (per program)
  - Refresh, which checks the disk again for size and gone status
- A right-click menu on rows has the same actions as the buttons.

## 9. Safety

- **Preview**: every delete opens a dialog with the full list of files, the total size, and the other programs that share any of them. Nothing is deleted until you confirm.
- **Recycle bin**: files go to the recycle bin by default (`Desktop.moveToTrash`). "Delete permanently" is a checkbox in the confirmation dialog.
- **Never deleted**:
  - anything inside a `.git` folder
  - files tracked by git (checked with `git ls-files` before every delete)
  - anything that isn't in the index
  - the index itself
- **Changed since recorded**: if a file's size or modification time no longer matches the index, it is flagged in the preview and left out unless you tick it.
- **Gone files**: files missing from disk are marked `gone` instead of being dropped. "Clean up gone" removes those entries.
- **Running programs**: each running program saves a heartbeat in the index every 30 seconds. A delete that affects a program with a recent heartbeat shows a warning that the program seems to be running.
- **Program folders**: an item that is, or contains, a known program folder or the home folder is never deleted, and neither is a folder that contains a git repo.

## 10. Package layout

```
CacheControl/
  build.gradle
  settings.gradle
  DESIGN.md
  src/main/java/cachecontrol/
    CacheControl.java   // public API (static methods) + main for the standalone window
    Type.java           // public
    Tracker.java        // lazy per-program state: recording, saver, heartbeat, exit scan
    Entry.java          // one file or folder in the index
    Index.java          // load, merge, save, locking
    Json.java           // minimal JSON reader/writer
    Glob.java           // ** / * / ? globs on normalized paths
    Classifier.java     // built-in type rules
    Rules.java          // cachecontrol.rules parsing
    Git.java            // git status / ls-files
    Scan.java           // a program's locations (used by Tracker and Discover)
    Discover.java       // finding files retroactively
    Deleter.java        // preview, trash, safety checks
    ManagerWindow.java  // Swing window
    FileTableModel.java
  src/test/java/cachecontrol/...
```

## 11. Open questions

Everything except `CacheControl` and `Type` is package-private, so the public API stays small.

- GitHub repo: `EngineeringOV/cache-control` (JitPack: `com.github.EngineeringOV:cache-control:<tag>`).
- JSON index or SQLite? JSON is the starting point.
- Which program goes first? Candidates: `YTV` (downloads, cache) or `MassParser`.
- Should Discover scan everything under `code/` by default, or only folders you pick?
