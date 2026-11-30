# SAND Vault on Android

The SAND Vault app puts your vault on an Android phone. It works one of two
ways, and you can switch between them at any time, in one tap:

| Mode | What runs where | Use it when |
|---|---|---|
| **Connect to a server** (thin client) | The vault runs on another machine — a Raspberry Pi, a desktop, a server. The phone opens its web interface, as a browser would. | You already run SAND Vault somewhere, and want all of it on your phone. |
| **Run the vault on this phone** (native) | SAND Vault runs on the phone as a native app: the vault file, the keys, the connections to your clouds, and the screens. No server, no web page. | You want a vault with no other machine, or a vault in your pocket for when home is out of reach. |

The thin client is the vault's own web interface, so everything the browser app
does it does. The native app does the day-to-day — unlock, browse, upload,
download, share, preview, delete, accounts, recovery kits — in the same format a
server writes, so a vault made on the phone opens on a server and a server's
recovery kit opens on the phone. What it does not do yet is
[listed below](#not-in-the-phone-app-yet). How it works inside is in
[the app's design](../design/android.md).

## Install the app

Every [release](https://github.com/chinmay28/SandHarbor/releases) attaches it as
`sand-vault.apk`, and the latest is always at:

```
https://github.com/chinmay28/SandHarbor/releases/latest/download/sand-vault.apk
```

Open that address on the phone, download the APK, and open it. Android asks once
to let your browser install apps; allow it. A newer release installs over the
old one, keeping your settings and the vault on the phone.

It needs Android 10 or newer, on any processor.

## The first screen

The app asks where your vault is.

- **Connect to a server.** Type the server's address — `192.168.1.20`,
  `pi.local`, or `https://vault.example.com` — or tap **Find on this network**,
  which lists every SAND server that answers on your Wi-Fi (the same discovery
  SAND TV uses, so the server must not have been started with
  `--tv-discovery-port 0`). An address with no `http://` or `https://` means
  `http://` on SAND's own port, 8123.
- **Run the vault on this phone.** You land on the phone's lock screen. With no
  vault yet there are two ways in:
  - **Create a new vault** — a new, empty vault under a password you choose.
  - **I have a recovery kit** — restore a vault from its
    [recovery kit](recovery.md#importing-a-kit): pick the kit's zip, type its
    recovery code (or the vault password, for a kit made with it), and choose
    a password for the vault on the phone. Every cloud the kit carries comes
    back connected under the ID it had, and the newest copy of the index on
    those clouds is taken, so an old kit still comes back current. Opening a
    kit costs about a second and half a gigabyte of memory, by design.

## Switching between the two

Each mode keeps its own state — the phone's vault and the server's address —
and switching never moves or deletes either.

- **From the phone's vault:** the menu (⋮) has **Use the server at …** (or
  **Use a server**, when no address is set yet). The lock screen has the same
  button.
- **From the server's page:** **⚙ App settings** (in the vault's header, and on
  its lock screen) opens the app's settings, whose first switch is **Run the
  vault on this phone**.
- **From the launcher:** long-press the app's icon: **Switch to phone** or
  **Switch to server**, whichever you are not in.

Switching to a server with no address set yet opens the address screen first;
**Continue** there switches, **Back** leaves the phone's vault as it was. The
mode you are in is always shown: the phone's vault says *On this phone · name*
under its title.

## The vault on the phone

- **Accounts** (⋮ › Accounts) lists the vault's clouds and says which ones the
  phone can reach. **Connect** adds one:
  - **Google Drive** and **Dropbox**, signed in through the phone's browser
    with your own OAuth app, as on a server — SAND ships no client ID. Create
    the app (the form says where), add the redirect address it shows,
    `http://127.0.0.1:8123/api/providers/oauth/callback`, and type its client
    ID and secret. After signing in the browser comes back to the app by
    itself; if it is left on a page that does not load, paste that page's
    address into the form instead.
  - **S3-compatible storage** (Amazon S3, R2, B2, Wasabi, MinIO, …) and
    **WebDAV / Nextcloud**, with the same settings as on a server.
  - **A folder you pick** (phone storage, an SD card, a USB drive, through
    Android's picker), or **a folder in the app** — private to SAND Vault, and
    deleted with the app, so pair it with real clouds.

  Accounts a server connected (OneDrive, Box, SFTP, Proton Drive, …) stay in
  the vault and are listed as not used here; files with enough parts on the
  clouds the phone does reach still read.
- **Uploading.** **Upload** opens Android's file picker; pick several at once.
  Before they go up you choose the clouds and the code: no clouds chosen means
  the vault's default, or three picked for each file; three give 2-of-3, six
  give 4-of-6, and any k-of-n can be named — the same rules as the web upload
  form, with strict placement never putting two shards of a file on one cloud.
- **A file's sheet** (tap it): **Preview** for pictures, **Save to Downloads**
  (into *Downloads/SAND Vault*), **Share**, **Rename** and **Delete**, which
  erases its parts from every cloud. Every download is rebuilt from the first
  shards to arrive and held to the file's SHA-256 before it is saved.
- **The index on your clouds.** Every change is copied, encrypted, to each
  cloud the phone reaches as `manifest.sand`, exactly as a server does, so your
  password alone recovers the vault on any machine.
- **Locking.** ⋮ › Lock, or after half an hour out of sight.

### A vault that was already on the phone

Earlier versions ran the Go server inside the app for this mode. The vault it
kept is the same file in the same format, so the native app opens it with the
same password: nothing to do. Its local-folder accounts are still this phone's,
under the same machine name. The two exceptions:

- **Proton Drive** accounts connected through the app are not in the native app
  yet; their files read from your other clouds where those hold enough parts.
- A vault the app says it **cannot read** (written by a newer SAND) needs a
  recovery kit: export one from the version that wrote it, or from a server
  that shares the vault, and import it here.

### Not in the phone app yet

Everything below works on a SAND server; connect to one from the menu. The
app's **About** screen carries the same list.

- Maintenance and repair: health checks, the deep check, stray and lost parts,
  reattaching shards.
- Snapshots, sub vaults and replicas (a file's replica is erased with it, but
  none is made).
- Changing the password, paced re-encryption and reclaiming an inherited key.
- Opening a vault that runs elsewhere as a **second machine**, and merging two
  indexes that both changed. The phone takes a newer index another machine
  wrote; when both have changed, a SAND server that shares the vault merges
  them and the phone picks the result up.
- Exporting a recovery kit (importing one works).
- Sandy, the assistant.
- Streaming, films and the VLC hand-off, folder art and thumbnails.
- Git mirrors, the WebDAV share and drive mounts.
- Serving other devices, SAND TV included.
- Files stored before chunking: convert them on a server.
- Moving or re-coding files between clouds, folder uploads, organizing and date
  fixing.
- OneDrive, Box, SFTP, Proton Drive, iCloud and the other backends.

### What to know

- **Where the vault lives.** In the app's private storage, which no other app
  can read and Android's backups leave out. **Uninstalling the app deletes the
  vault file.** Your files are on your clouds and survive that, and every cloud
  carries an encrypted copy of the index, so your password recovers the vault
  ([recovery](recovery.md#recovering-from-your-accounts)).
- **Big files** go up and come down a chunk at a time; keep the app open (or the
  phone charging) for large uploads.
- **Mobile data.** The vault talks to your clouds over whatever network the
  phone has.

## Thin client: what to know

- **Files.** The page's upload opens Android's file picker. A file's Download
  opens the share sheet, with **Save to Downloads** first; files saved there,
  and folders downloaded as a zip, land in *Downloads/SAND Vault*. Films play in
  the app; **Open in VLC** hands one to VLC. Signing in to a cloud opens the
  phone's browser, because Google and others refuse to sign in inside an app.
- **HTTPS with a private certificate.** If your server's certificate is from
  your own CA, install that CA in Android (*Settings › Security › Encryption &
  credentials › Install a certificate › CA certificate*); the app trusts it. A
  certificate nothing on the phone trusts is refused, not clicked through.
- **Plain HTTP** is allowed, as for SAND on a home network, with the same
  caveat as in a browser: the vault password crosses the network in the clear.
  See [security](../security.md).
- **Can't reach the server?** The app says so, with **Retry** and **App
  settings**. Check the phone is on the same network, or on your VPN.

## Troubleshooting

| Symptom | What to do |
|---|---|
| An account says *not used here* | It is a backend the phone app has no client for yet, or a local folder on another machine. Its files read from the other clouds. |
| *Wrong password* for a vault you know | The password is the vault's own; a recovery code opens only a kit. |
| *That code has a typo in it* | A recovery code is 25 characters; the last one checks the rest. `I`/`L` read as `1` and `O` as `0`. |
| Google says the redirect does not match | Add `http://127.0.0.1:8123/api/providers/oauth/callback` to your OAuth client's redirect URIs. |
| The ⚙ button is missing on a server's page | The server is older than the app. Long-press the app's icon and pick **Settings**. |
