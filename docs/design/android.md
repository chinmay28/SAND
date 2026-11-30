# SAND Vault for Android

The Android app (`apps/android`) has two modes. **Connect to a server** is the
vault's own web interface in a web view, in front of a server on another
machine. **Run on this phone** is a native app: a second implementation of the
vault format in Kotlin, with Compose screens, and no server and no web view at
all. This page is how both are put together and why. Using the app is in the
[guide](../guide/android.md).

```
 ┌──────────────────────────── the phone ─────────────────────────────┐
 │  Connect to a server                 Run on this phone              │
 │  MainActivity                        PhoneActivity (Compose)        │
 │   WebView ── the server's web UI      Lock · Browse · Accounts ·    │
 │     ▲ sand-bridge.js                  About                         │
 │     │ SandAndroid ⇄ PageBridge          │                           │
 │     │ save, share, settings           PhoneModel ── VaultEngine     │
 │     │                                   (:core, plain Kotlin)       │
 │     │                                   vault.sand · manifest.sand  │
 │     │                                   parts · placement · kits    │
 └─────┼───────────────────────────────────┼───────────────────────────┘
       ▼                                   ▼
  http(s)://server               the clouds (Drive, Dropbox, S3, WebDAV, folders)
```

## Two modes, and switching

`SetupActivity` is the first screen: two cards and Continue. The choice is
`AppConfig.mode` in `ConfigStore`; both modes' settings sit side by side (the
server's address, the phone's machine name), so a switch keeps both.

Every switch — the phone app's menu and lock screen, the settings switch, the
launcher's dynamic shortcut (`Shortcuts`, `SwitchModeActivity`) — goes through
`core/ModeSwitch`: to the phone always applies; to a server applies when an
address is set, and otherwise opens the address screen
(`SetupActivity.askForServer`), where only Continue switches and Back changes
nothing. A switch never deletes or moves data.

## The thin client

`MainActivity` shows the configured server's page and adds only what a web view
lacks. Unchanged from before the native mode:

**The page bridge.** A web view has no Downloads and no share sheet, and nothing
outside the page can read a `blob:` address — which is how the page hands over
every rebuilt file. `assets/sand-bridge.js` is added to the page at document
start and turns the page's two ways of handing over a file into messages on an
object the web view injects, `SandAndroid`:

| Page does | Bridge sends | App does |
|---|---|---|
| clicks `<a download href="blob:…">` (`saveBlob`) | `begin`, `chunk`…, `end` with action `save` | writes it to *Downloads/SAND Vault* through MediaStore |
| clicks `<a download href="/…">` on the origin (folder zip) | `fetch` | downloads it with the web view's cookies |
| `navigator.share({ files })` (which a web view lacks) | each file as `stage`, then `share` | opens the share sheet, *Save to Downloads* first |
| ⚙ App settings | `settings` | opens the settings screen |

It also defines `window.sandApp`, which is how the page knows to show the ⚙
buttons (`web/src/nativeApp.js`). A file crosses in base64 chunks of 768 KB;
`core/Transfers.kt` holds the page to what it announced and discards a transfer
that breaks it, so a half file never lands in Downloads.

**Trust.** The script and the `SandAndroid` object are given to the configured
origin alone, and the web view checks every page and message against it. A
`fetch` is refused unless it is on the origin.

**Navigation.** `core/NavigationPolicy.kt` decides every navigation: the
origin's pages and `blob:`/`data:` previews stay in the app; other `http(s)`
addresses (a cloud's sign-in above all) go to the phone's browser; `intent:`
addresses (VLC) are launched stripped of any component, as Chrome does;
`javascript:`, `file:`, `content:` are refused.

## The native app

### Why a second implementation

Running the Go server on the phone worked, but it was a server on a phone: a
foreground service, a supervisor restarting a child process, a DNS file Android
does not have, a cross-compile per ABI, and a web page in front of it all. The
native app is smaller in every one of those, and the cost is the one named
here: the vault format now has two implementations, and a security-critical
format with two implementations is only as good as the proof that they agree.

So the port is narrow and exact, and the proof is part of the build.

### What is ported (`core/src/main/kotlin/…/core/vault`)

| Kotlin | Go | Notes |
|---|---|---|
| `SandCrypto` | `internal/crypto` | Argon2id v1.3 (Bouncy Castle), AES-256-GCM (JCA), HKDF-SHA256, `DeriveChunkKey`, `DerivePurposeKey`, constant-time compare |
| `Erasure` | `internal/splitter` | SAND's own systematic Cauchy Reed–Solomon over GF(2⁸), poly 0x11d, parity row p column j = 1/(p⊕j); the XOR code of formats 1–3 for reading |
| `SandFile` | `internal/sandfile` | part formats 3 and 4, header as associated data; 1 and 2 (whole files) refused, as `OpenReader` refuses them |
| `ChunkCodec`, `Zstd3` | `internal/archive`, `internal/compress` | one zstd frame per chunk (zstd-jni; Go writes with klauspost — different bytes, same format, each reads the other) |
| `Scheme`, `Placement` | `archive/scheme.go`, `vault/placement.go`, `transfer.go` | k ≥ 2, n ≤ 255, the 2m-of-3m default family, strict/redundant, seeded selection and rotation |
| `VaultFile`, `OpenVault` | `vault/store.go` | `vault.sand` v2–4, written as v4, atomically |
| `Manifest`, `Entry` | `vault/manifest.go`, `merge.go`, `instance.go` | the index, with the multi-machine bookkeeping |
| `ManifestBackup` | `vault/backup.go` | `manifest.sand`, the snapshot, the two refusals |
| `RecoveryKit`, `KitCode` | `vault/kit*.go` | inspect, open, import as a recovery |
| `Stores` | `internal/provider` | local folder (and a picked SAF folder), WebDAV, S3 (SigV4), Dropbox, Google Drive, OAuth token refresh |
| `VaultEngine` | `vault/vault.go`, `transfer.go`, `chunked.go`, `reader.go`, `sync.go`, `kitimport.go` | the operations, below |

**JSON is a tree, never classes.** The Go server writes many fields the phone
has no use for (film details, automations, replication, the register, sub-vault
inventories, retired keys, kit bookkeeping). The Kotlin side reads `vault.sand`,
the index, account configs and snapshots as JSON objects and changes only the
fields it means to, so nothing it does not know about is dropped. Sealed
sections it never opens (settings, sub vaults) are carried as ciphertext. This
is checked: a Go vault edited on the phone keeps its film-database key and every
file the phone did not touch, read back by Go.

**What the engine does.** Create; unlock (the check block, then every section);
list a folder; make, rename, remove an empty folder; upload (SHA-256 first, then
each chunk compressed, cut, sealed and put, committing when every chunk reached
k distinct shards, erasing everything below that); download (each chunk a race:
every shard asked at once, the first k that open as the right archive, chunk and
shard number win, the whole file held to its SHA-256); delete (every part,
replica parts too, then the row and a tombstone); add an account (defaults, the
machine for a local folder, a ping first); disconnect an account that holds
nothing; push the index to every account; take a newer index; import a kit.

**Multi-machine.** Every write is stamped as the server stamps it: changed rows
get `indexed_at` (and `placed_at` when their bytes moved), the clock counts the
write under the phone's machine name, the register records the phone with
`phone: true`, deletes leave tombstones, tombstones older than 90 days go. A
pull takes another machine's copy when its clock is ahead of the phone's (with
the key generations and sub-vault records it carries), and refuses one written
under the phone's own name. What is **not** ported is the merge of two copies
that have both changed (`combine`, 300 lines of rules): the phone keeps its own
and pushes it, and the next server to pull merges both — tombstones and stamps
make that safe — after which the phone takes the merged copy. That is also why
the lock screen has no *second machine* door: a phone that cannot merge should
not be the one starting a shared vault.

**Deliberate differences.** An upload is offered only the accounts the phone can
reach (the server offers every connected one). Disconnecting an account is
refused while it holds parts (the server re-plans them). Pushes are debounced by
5 s, not paced by the server's full rules.

### The proof: vectors in both directions

`internal/vault/androidvectors_test.go` is the contract.

- **`TestWriteAndroidVectors`** (run with `SAND_ANDROID_VECTORS_OUT`) writes
  `apps/android/core/src/test/resources/vectors/go/`: `primitives.json`
  (Argon2id at three cost settings, HKDF chunk and purpose keys, AES-GCM with
  associated data, erasure shards for ten k-of-n codes, klauspost zstd frames,
  recovery codes typed four ways and three bad ones), a real vault made by the
  Go package on six local-folder accounts — files at 2-of-3, 4-of-6 and 3-of-5,
  an empty file, a deleted one, nested empty folders, a sealed settings section —
  with every account's `manifest.sand`, and a recovery kit with its code.
- **`PrimitiveVectorsTest`** and **`VaultVectorsTest`** (Kotlin) reproduce every
  primitive byte for byte, rebuild each erasure input from every k-subset,
  unlock the Go vault and read every file to its SHA-256 (also with two of a
  4-of-6 file's accounts gone), open every `manifest.sand` with the password
  alone, refuse a shard replayed at another chunk, import the kit onto an empty
  phone, and edit the Go vault. With `-Psand.writeVectors` they write
  `vectors/kotlin/`: a vault the phone made from nothing, and the edited Go vault.
- **`TestReadsKotlinVectors`** (Go) opens both with the real `internal/vault`,
  reads every file back to its SHA-256, checks deleted files are gone and
  tombstoned, folders exist, the settings section still opens, the phone signed
  its writes in the register and the clock, and every account's copy of the
  index opens with the password and lists the same files.

Both committed sets are tested on every run (`go test ./...`, `:core:test`), and
`android.yml` also regenerates both into a scratch directory and runs each side
against the other's fresh output, so a change to either implementation that
breaks the other fails CI. Regenerating the committed sets:

```bash
SAND_ANDROID_VECTORS_OUT=apps/android/core/src/test/resources/vectors/go \
  go test ./internal/vault -run TestWriteAndroidVectors -count=1
cd apps/android && ./gradlew :core:test --tests '*VectorsTest*' --rerun \
  -Psand.writeVectors=$PWD/core/src/test/resources/vectors/kotlin
```

### The screens (`app/…/phone`)

Compose and Material 3, in the web interface's tokens (`Theme.kt` mirrors
`web/src/theme.js`: navy surfaces, the amber accent, account colours handed out
by ID as the web does) and monospace for titles and names. `PhoneModel` holds
the state for the life of the process and runs every engine call off the main
thread; the screens only read it.

- **Lock**: unlock, or with no vault, create one or import a recovery kit (the
  code is normalised and check-summed as it is typed, as `ImportKit.jsx` does).
- **Browse**: breadcrumbs, folders, files with their code and a part badge per
  shard in its account's colour; a sheet per file (preview for pictures, save to
  Downloads, share, rename, delete); upload with a choice of clouds and k-of-n.
- **Accounts**: what the phone reaches and why not; connect Google Drive and
  Dropbox (the person's own OAuth app; the redirect is caught by
  `OAuthCallback` on `127.0.0.1:8123`, the address the Go server on the phone
  used, or pasted), S3, WebDAV, a picked folder or one in the app.
- **About**: the version, and `PhoneScope.NOT_YET`, the same list as the guide.

A vault the Go server kept on the phone is the same file
(`files/sand/vault.sand`) under the same machine name, so it opens as it is.

### Dependencies

All permissive: Bouncy Castle (Argon2id; MIT-style), kotlinx-serialization-json
(Apache-2.0), OkHttp (Apache-2.0), zstd-jni (BSD-2-Clause), AndroidX/Compose
(Apache-2.0). The Proton Drive SDK and its crypto library (GPLv3) left the APK
with the server they served.

## Code layout

```
apps/android/
├── core/        plain Kotlin, JVM-tested, no Android:
│                vault/ (the format, the pipeline, the providers, the engine),
│                Origin, NavigationPolicy, AppConfig, ModeSwitch, MachineName,
│                Bridge, Transfers, FileNames, DiscoveryProtocol, BackPress
└── app/         the Android around it:
                 MainActivity (web view), PageBridge + assets/sand-bridge.js,
                 phone/ (PhoneActivity, PhoneModel, the Compose screens,
                 DocumentTreeStore), SetupActivity, SettingsActivity, Shortcuts,
                 Downloads, Sharing, SaveToDownloadsActivity, LanDiscovery,
                 ConfigStore
```

Anything the app decides lives in `:core` and is tested there
(`./gradlew -PcoreOnly :core:test`, no Android SDK needed); `:app` is the
platform glue. The bridge's page side is tested against the real web client in
[`tests/test_android_app.py`](../../tests/test_android_app.py).

## Not built

- Everything in the guide's [not yet](../guide/android.md#not-in-the-phone-app-yet)
  list, in the native app.
- Folder uploads: Android's file picker has no folder mode.
- iOS.
