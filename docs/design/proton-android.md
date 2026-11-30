# Proton Drive on a phone that runs the vault

> **Status: removed.** "Run on this phone" is now a native app with no server
> in it ([android.md](android.md)), so there is no `sand serve` on the phone for
> this bridge to serve, and the Proton SDK left the APK with it. The server side
> (`SAND_APP_BRIDGE`, the app route) is still in Go and inert; this page is kept
> as the record of the design, should Proton come to the native app.

The `protoncli` backend reaches Proton through Proton's own command-line
client (see [cloud-backends.md](cloud-backends.md#tier-4--driving-the-services-own-client--done-for-proton)).
That client runs on Bun, and Bun has no Android build, so a phone running the
whole vault had no way to Proton. This is the way: the Android app holds
Proton's own Drive SDK, and the vault reaches Proton through the app.

## Shape

```
 sand serve (Go, child process of the app)            SAND Vault app (Kotlin)
 ─────────────────────────────────────────            ─────────────────────────────────
 Proton Drive account, app route                     app bridge  (127.0.0.1:<random port>)
   Put/Get/Stat/Delete/List/Ping/Usage  ── HTTP ──▶      bearer token check
   session from the vault, in a header                   ProtonStore
   rotated session ◀── response header ──                 ├─ sign-in by link (session fork)
                                                          ├─ session refresh
                                                          └─ me.proton.drive:sdk
                                                               (encryption, upload, download)
```

- **One account, two routes.** There is one Proton Drive account type
  (`protoncli`, "Proton Drive (signed in)"), and each machine reaches it by the
  route it has: Proton's command-line client on a computer, the app's bridge
  inside the Android app (`provider.ProtonRouteHere`). See
  [one account on every machine](#one-account-on-every-machine).
- **The bridge** is an HTTP server in the app, on loopback, on a port the
  system picks. The app starts it before the server, and hands the server
  `SAND_APP_BRIDGE` (its address) and `SAND_APP_BRIDGE_TOKEN` (32 random
  bytes) in the environment, which no other app can read. Loopback is
  reachable by every app on the phone, which is what the token is for.
- **The session lives in the vault**, as the `session` secret, encrypted
  under the vault password like every other cloud credential. It is sent with
  each request and kept by the app only in memory. A locked vault reaches
  nothing; a recovery kit carries the account.
- **Rotation.** Proton's access token expires and is refreshed with a refresh
  token that is single-use. When the app refreshes, it answers with the new
  session in `X-Sand-Proton-Session`, and the backend hands it to the vault
  through `CredentialRotator`, exactly as Box's refresh token travels.

The app's own session, inside the envelope, is opaque to Go. The app writes and reads it as JSON:
`{"v":1,"uid","access_token","refresh_token","key_password","user_id","email"}`.
`key_password` is what Proton's web sign-in hands over: it unlocks the
account's keys. It is the same secret Proton's own CLI keeps in its session.

## One account on every machine

A vault opened on a Raspberry Pi and on a phone has one Proton Drive account,
under one ID, and both machines read the parts on it.

- **Each machine signs in for itself.** A Proton session's refresh token is
  single-use: two machines sharing one would spend it in turn and sign each
  other out, and the two routes do not share a session format anyway. So the
  stored `session` is an envelope, `{"sand_proton":1,"route","machine",
  "session"}`, naming the route and the machine (the vault's instance name) of
  the sign-in it holds. A session from before envelopes is the client's own,
  and belongs to the machine the account records (`Config.Host`).
- **A machine uses only its own.** `Spec.SignedInOn` reports whose sign-in an
  account holds and whether this machine's route could use it; the vault
  reaches the account only when both say so (`signedInHere`). Everywhere else
  the account is *signed in elsewhere*: not pinged, not counted as down, and
  shown as **signed in on raspberrypi — Sign in here**. Signing in there
  replaces that machine's copy of the session with its own.
- **Credentials do not travel**, so each machine's vault file keeps its own
  sign-in. A recovery kit carries the session of the machine it came from,
  tagged as that machine's, and the machine importing it signs in for itself.
- **Readable from every machine that has signed in.** The machine register
  records which accounts each machine reaches, so a listing on the Pi counts
  the parts the phone can read and the reverse, as for any cloud.

The phone needs nothing from the Pi to sign in, and the Pi nothing from the
phone: the account's ID, folder and parts are already shared through the index.

## Wire protocol

Every request carries `Authorization: Bearer <token>`. Account requests also
carry `X-Sand-Proton-Session` (the session, base64) and
`X-Sand-Proton-Folder` (where in Proton Drive the parts go). Keys are path
segments, escaped.

| Request | Answer |
|---|---|
| `GET /proton/v1/ping` | `204` |
| `GET /proton/v1/account` | `{"email"}` |
| `GET /proton/v1/usage` | `{"used","total"}`, from the account's own quota |
| `GET /proton/v1/objects?prefix=` | `[{"key","size"}]` |
| `GET /proton/v1/objects/{key}` | the bytes |
| `GET /proton/v1/objects/{key}?stat=1` | `{"key","size"}` |
| `PUT /proton/v1/objects/{key}` | `204` once Proton has the part |
| `DELETE /proton/v1/objects/{key}` | `204`, also when it was not there |
| `POST /proton/v1/signin` | `{"id","url"}` |
| `GET /proton/v1/signin/{id}` | `{"state":"pending"}`, `{"state":"done","session","email"}` or `{"state":"failed","error"}` |

Errors are `{"error","code"}` with `code` one of `not_found` (404),
`signed_out` (401), `bad_request` (400), `proton` (502: Proton said no) and
`internal` (500). `signed_out` is what a revoked session or a refresh token
that no longer works becomes, and it is the one a person has to act on.

## Signing in

Proton's sign-in for third-party clients is a *session fork*, the same one
its CLI uses ([incubating/account/js](https://github.com/ProtonDriveApps/sdk/tree/main/incubating/account/js)):

1. `GET /auth/v4/sessions/forks` → a user code and a selector.
2. The link `https://account.proton.me/desktop/login?app=drive&pv=3#payload=0:<code>:<key>:external-drive`,
   where `<key>` is 32 random bytes the app keeps.
3. The person opens it, signs in to Proton, approves.
4. `GET /auth/v4/sessions/forks/<selector>` answers 422 until then, and then a
   session and a payload: AES-256-GCM under `<key>`, nonce first, tag last,
   associated data `fork`, holding `{"keyPassword"}`.

The app never sees a password, a second factor or a CAPTCHA: Proton's own page
deals with all three.

## Proton's terms for third-party clients

The SDK is open to personal, non-commercial projects that follow
[Proton's rules](https://github.com/ProtonDriveApps/sdk#usage-guidelines-for-personal-projects).
What that means here:

- Every request says what it is: `x-pm-appversion: external-drive-sand_vault@<year>.<month>.<patch>-stable`.
- No Proton logo anywhere. The account is "Proton Drive" in words.
- The sign-in says it is a third-party application not officially supported by Proton.
- Requests go to Proton's own API host and nowhere else.

## Where the code is

| Part | File |
|---|---|
| Route choice, the session envelope, per-machine sign-in | `internal/provider/proton.go` |
| The app's route | `internal/provider/protonapp.go` |
| The client's route | `internal/provider/protoncli.go` |
| Reached here or signed in elsewhere | `internal/vault/instance.go` (`signedInHere`) |
| The sign-in endpoint, choosing the route | `internal/server/handlers_proton.go` |
| The session, and the book of spent refresh tokens | `apps/android/core/.../proton/ProtonSession.kt` |
| The sign-in link and its payload; the app version | `apps/android/core/.../proton/ForkSignIn.kt` |
| Proton's account API and the refresh keeper | `apps/android/core/.../proton/ProtonApi.kt` |
| Sign-ins under way | `apps/android/core/.../proton/SignInFlows.kt` |
| The bridge server | `apps/android/core/.../proton/ProtonBridge.kt` |
| The Drive SDK store, key unlocking, the SDK's HTTP | `apps/android/app/.../proton/` |

Everything in `core` is plain Kotlin with JVM tests. The `app` part needs
Proton's native libraries, so it runs only on a phone. They are packaged only
for the ABIs that carry a server (arm64, and x86_64 for an emulator when
built with it), about 20 MB on top of the APK.

## First run on a phone

None of the Proton side can run where this was written: Proton's API is not
reachable from there and there is no emulator. The first real run is on a
phone:

1. Install the debug APK, run the vault on the phone, unlock it.
2. Connect a cloud → **Proton Drive (signed in)** → Sign in. A link appears;
   it opens in the browser. Sign in to Proton and approve.
3. Back in the app, the account is listed under the email Proton gave, and
   the folder `/my-files/sand` exists in Proton Drive.
4. Upload a file. Its parts appear in that folder in Proton's own app.
5. Open the file: it downloads back through Proton.
6. Delete it: its part leaves Proton (into Proton's trash, then gone).
7. Leave the phone for an hour or more, then open a file again. The access
   token has expired by then; it must refresh, and the account must still work
   after a restart of the app (the rotated session reached the vault).
8. **Server log** in the app's settings: no `signed_out`, no `proton` errors.
9. **Two machines.** With the vault also on a computer that has a Proton
   account (the CLI's), the phone lists it as **signed in on <computer> — Sign
   in here**. Sign in there; a file whose parts are on that account then opens
   on the phone, and still opens on the computer — neither signed the other
   out.

What to send back if a step fails: the step, the message the page showed, and
the server log.
