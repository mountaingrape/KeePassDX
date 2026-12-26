# CLAUDE.md

Fork of KeePassDX that adds KeeShare synchronization compatible with KeePassXC.
Work happens on the `claude/keeshare-sync` branch, based on upstream `0d061d3`
(release 4.6.2).

## Rules

- Follow `CONTRIBUTING.md` in every change. In particular:
  - No INTERNET permission and no network code: all file access goes through the
    Storage Access Framework (the remote container is reached through a document
    provider such as DAVx5).
  - No new dependencies without asking the user first.
  - Reuse existing code, never duplicate it; follow the existing architecture,
    style and naming.
  - Security first; every change must stay auditable and deterministic.
  - Small, logical commits with descriptive messages; library version bumps go
    in a separate commit.
  - Add unit tests for database-layer changes and document behaviour in comments.
  - A pull request must name its author and the code-generation tools used, and
    must not include unrelated changes (CI/CD files, this file,
    `KEESHARE_ANDROID_STUDIO.md`, the debug `applicationIdSuffix`).
- Never commit `local.properties`.
- GitHub refuses pushes that add files under `.github/workflows/` from this
  environment (missing `workflow` scope): leave workflows to the user.

## Build and test

```
./gradlew --no-daemon :database:testDebugUnitTest   # unit tests (Robolectric)
./gradlew --no-daemon :app:assembleLibreDebug       # APK
```

- JDK 17+ (21 works), AGP 8.13, Gradle 8.14, compileSdk 36.
- `crypto` builds native code: NDK 25.2.9519653 and CMake 3.22.1.
- Set `ANDROID_HOME` or `sdk.dir` in `local.properties`.
- Output: `app/build/outputs/apk/libre/debug/app-libre-debug.apk`.
- The debug build type uses `applicationIdSuffix = ".keeshare"` and the label
  "KeePassDX KeeShare" (`app/src/debug/res`), so it installs next to the
  official app.

## KeeShare format (KeePassXC)

- The group custom data key `KeeShare/Reference` holds Base64 of
  `<KeeShare><Type><Import/><Export/></Type><Group>b64 uuid</Group>
  <Path>b64</Path><Password>b64</Password><KeepGroups>True|False</KeepGroups></KeeShare>`.
  Import + Export means synchronize.
- The container is a plain password-only `.kdbx`. Its root is a copy of the
  shared group (same UUID, reference removed), with entries and history,
  subgroups only when KeepGroups is set, used custom icons and all deleted
  objects.
- `KeepGroups` exists since KeePassXC 2.8.0. Older versions (checked: 2.7.10)
  ignore it: they read the subgroups of a container but always write a flat one.
- The Path field is kept as read; on Android the container URI is stored
  per device in `KeeShareSettings` (key `sha256(database uri)|group uuid`).

## Design

Database layer (`database/`):
- `keeshare/KeeShareReference` parses and serializes the reference.
- `keeshare/KeeShareContainer` builds the container database and the content
  fingerprint (SHA-256 of UUIDs, paths, modification seconds and deleted
  objects) used to skip writing an unchanged container.
- `merge/DatabaseKDBXMerger` has a scoped mode (`targetGroup`): the container
  root maps onto the target group, database settings and header custom data are
  skipped, the target group keeps its properties, a node is moved only if its
  `locationChanged` is newer, deleted objects are added to the local database.
  Times are compared at second precision (KDBX stores seconds).
- `merge/EntryKDBXCopier` deep-copies entries and history across databases,
  remapping attachments.
- `element/Database`: `getKeeShareGroups`, `importKeeShareContainer`,
  `exportKeeShareContainer`, `isKeeShareAllowed`. `preservingKdfParameters`
  exists because the KDF engines in `KdfFactory` are shared singletons whose
  parameters are mutated when a KDBX 3.1 header is read.
- `crypto/.../AESTransformer` falls back to the JVM implementation on
  `UnsatisfiedLinkError` (needed by Robolectric tests).

App layer (`app/`):
- `database/action/KeeShareSyncRunnable`: reads the container outside the
  database lock (with timeouts), merges and exports under the lock, checks the
  document metadata did not change before writing (max 3 attempts), saves the
  main database if modified and auto-save is allowed. Per-share status:
  SUCCESS, OFFLINE (unreachable container, skipped), ERROR.
  DAVx5 uploads after the stream is closed and reports no failure, so a written
  container is read again until its content is the expected one (60 s at most):
  a truncated upload is written again, a missing one is OFFLINE. A container
  not readable, incomplete or damaged (`CorruptedDatabaseException`) is read
  again after 2, 5 and 10 s. If it stays damaged it is an ERROR and is never
  overwritten. DAVx5 answers `EIO` if the file, or only its date, changes between
  its HEAD and GET requests (HTTP 412). The debug build logs every attempt.
  Containers of an old DAVx5 (authority `at.bitfire.davdroid.webdav`) are refused:
  before 4.4.5 it returns the old content of a file modified by another device
  (checked with 4.3.8), whose changes were then overwritten.
  The database can be used and locked during the synchronization, except during
  the operations on the database itself (`DatabaseSession`).
- `services/DatabaseTaskNotificationService`: action
  `ACTION_DATABASE_KEESHARE_SYNC_TASK`, run silently; a fair `ReentrantLock`
  serializes it with the other database actions, whose progress dialog must not
  wait for it (`mSilentActionRunning`). A sync is requested after
  load, merge, reload and every save; a request during a running sync is queued.
- `GroupActivity`: drawer item "Synchronize KeeShare", sync on resume throttled
  to 60 s and not started while a group is edited. The edit dialog of an existing
  group (`GroupEditDialogFragment`) has a collapsible panel, `KeeShareEditView` (type,
  password, keep groups, container chosen or created with SAF), initially open only if
  the share is active. Its "?" button opens the help in a bottom sheet
  (`KeeShareHelpDialogFragment`). A single OK saves the group and the share, only validated and saved if
  modified; Cancel discards both.
- `GroupDialogFragment` shows the share read-only, without its password.
- `SortedGroupInfo.isShared` (active reference) shows a badge on the icon of the group
  in the list and in the breadcrumb.
- The interface uses the words of KeePassXC: Type, Path, Password, Keep group structure,
  and "share file" for the container.
- `PreferencesUtil.isKeeShareEnabled`: app setting "KeeShare", disabled by default. When
  disabled no synchronization starts and the drawer item, the panel, the badges and the
  read-only information are hidden; the references and the containers already configured are kept.
- `UpdateGroupRunnable` keeps the current custom data of the group: the group
  info of the edit dialog can hold an older KeeShare reference.
- `utils/UriUtil` keeps the persisted permissions of container URIs.

## Status and known limits

- Unit tests pass (12 in `database/src/test/.../keeshare/KeeShareTest.kt`).
- Tested on 2026-12-23 in an emulator (Android 16, API 36), with the container
  on a WebDAV server reached through DAVx5 4.5.24.1, against the KeePassXC 2.8.0
  and 2.7.10 GUIs. Not yet tested on a physical device.
- Works with both versions, whichever side creates the container: new entries,
  edits, permanent deletions, conflicts (the newest wins, the other goes to the
  history). A wrong password leaves the container untouched, an unreachable
  server is recovered at the next synchronization. Slow, truncated and refused
  uploads were simulated with a proxy in front of the WebDAV server.
- With KeePassXC 2.7.10 only the position in the subgroups is unreliable, no
  entry is lost: an entry created or moved in a subgroup by 2.7.10 arrives in the
  root of the shared group. Existing subgroups are kept on the device, which
  writes them again in the container after each flat export of 2.7.10.
- KeePassXC 2.7.10 crashed once when started with `--pw-stdin` while the container
  did not exist; opening the database from its window works.
- Moving an entry to the recycle bin is not propagated as a deletion (same as
  KeePassXC). Field references `{REF:...}` are copied as text, not resolved.
- Containers are written with AES-KDF, 500000 rounds.
