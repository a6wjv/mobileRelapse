# Mobile Relapse

An Android port of the RELAPSE PS5 exploit chain. The phone runs a foreground
service that serves the **PS5 WebKit Autoloader** page over HTTP/HTTPS and a DNS
redirector on port 53, so a PS5 on the same Wi-Fi network can open the exploit
from *Settings > Guide & Tips, Health & Safety, and Other Information > Guide
and Tips > User's Guide* without any USB or PC involved.

This release is a full overhaul of the original build: the RELAPSE exploit chain
has been **replaced with the WebKit Autoloader**, and a **working Terminal /
console** has been added inside the app for debugging.

- Package: `io.github.a6wjv.mobilerelapse`
- Version: `1.3.0` (versionCode `5`)
- Minimum Android: 7.0 (API 24) · target SDK 37
- Phone and PS5 must be on the same network

## What's new in 1.3.0

### Exploit chain replaced

- The former RELAPSE exploit chain is gone; the app now ships the **PS5 WebKit
  Autoloader v0.9.1** by itsPLK, served as a modular web page.
- Bundled payloads and loaders: `ps5-unified-autoloader-v0.1.9-e026df9.elf`
  with **Payload Manager v0.6.7 embedded**, `elfldr-ps5-v0.28.1-8e1af35.elf`,
  `kexp-v0.8-24cf6e5.bin`, `payloads/pldmgr.elf` as a fallback, plus the
  `src/` and `vendor/wobkot/` JavaScript module tree.
- 35 firmware offset files covering PS5 system software 7.00 through 13.60,
  plus `shared/` files and the wobkot (ufm42) userland/kernel helper modules.
- `payloads/autoload.js` stages the autoloader ELF in PS5 memory and sends it
  to `elfldr` on port 9021, with chunked 64 KB writes and a 10 second retry
  window for the loader to come up.
- `InternetBrowser-PS5.pkg` from
  [ps5xploit/WBrowser](https://github.com/ps5xploit/WBrowser) must already be
  installed on the PS5 for the chain to work.

### Fully working Terminal / console

- New **Terminal / console** button opens an in-app console built on a bundled
  static **BusyBox** — no Termux, no `tsu`, no external binaries required.
- Three shell profiles: **App** (`/system/bin/sh` as the app UID),
  **Root (su)** (`su -c <command>`), and **dns-service** (`sudo -u dns-service`
  or `su -s /system/bin/sh dns-service`).
- Each submitted command runs as its own process with stdout and stderr
  captured, the exit code printed, and a clear error if the process cannot
  launch. `help`, `id`, `pwd`, `ls`, `busybox --list`, `cd /sdcard` work out of
  the box.
- `cd` is remembered across commands (plain `cd` returns to HOME), and the
  PATH includes the app's own applet directory.
- If `su` is missing, Root and dns-service **fall back to the App shell** and
  say so instead of failing.
- BusyBox works around Android 10+ W^X: the executable ships as
  `jniLibs/arm64-v8a/libbusybox.so` and is read from the native library
  directory, with applet symlinks in `files/bin`. `useLegacyPackaging = true`
  and `android:extractNativeLibs="true"` keep it extracted on install.
- Hardware Enter and the Send button both submit a command.

### Servers and networking

- **Asset server** on HTTP `80` (fallback `8000`) and HTTPS `443` (fallback
  `8443`) using a bundled self-signed certificate (`cert.pem` / `key.pem`),
  with request logging deduplicated per peer/path/outcome.
- **DNS redirector** on port `53` (console) and always-on debug port `5353`.
  The redirector resolves the local address so the PS5 User Guide opens the
  exploit page.
- Identity detection on every start — root, dns-service, rooted app, or
  unrooted — with colour-coded guidance for each case.
- Android 17 local-network permission and Android 13+ notification permission
  are requested from the Start button when needed.
- Foreground service with a wake lock and a Stop action in the notification;
  status and reachable URLs are shown on the main screen and in the log.
- Log lines are colour-coded (white, green, yellow, red) and the view
  auto-scrolls.

### Startup log cleanup

- Removed the `PS5 dependency: ...` line (the unrooted guidance already links
  WBrowser).
- The long `Port 53 is a privileged port ...` help line is now white.
- Removed the `DNS ready: ...` summary block.
- Consolidated the Autoloader and Payload Manager lines into one:
  `Autoloader payload: <elf> (Payload Manager v0.6.7 embedded[; fallback])`.
- Removed the `HTTPS listening on port ...` and `HTTP listening on port ...`
  lines; only a port-refusal fallback note is printed.

## Using the app

1. Install the APK and connect the phone to the same Wi-Fi as the PS5.
2. Press **Start server**. Grant local-network and notification permissions if
   asked.
3. The screen shows the address to open, e.g. `http://192.168.1.21/`.
   Port 80 needs no port number; if it falls back to 8000 the address includes
   it.
4. On the PS5, open the User's Guide and let it load the exploit page.
5. For debugging, open **Terminal / console** and pick a shell profile.

Port 53 is privileged. Without root the app still serves HTTP/HTTPS and the
debug DNS port 5353, but a stock PS5 reaches the exploit through the User Guide
only when DNS is answered on port 53 — run the server as root or as
`dns-service` for that.

### Terminal tips

```text
busybox --list
echo $PATH
id
pwd
cd /sdcard
ls
```

Creating the `dns-service` user from the Root profile needs a rooted phone:

```text
tsu
useradd -r -s /bin/false dns-service
setcap 'cap_net_bind_service=+ep' /path/to/dns-binary
sudo -u dns-service /path/to/dns-binary
```

## Building

```bash
./gradlew assembleDebug      # debug APK
./gradlew installDebug       # install on the connected device
./gradlew assembleRelease    # unsigned release APK
```

Note: the release build type has no `signingConfig`, so the release APK is
unsigned and must be signed before installing on a phone.

The bundled assets are committed to the repository, so no asset script is
needed to build. `python3 tools/sync_assets.py` re-fetches them from the pinned
upstream revisions (WebKit Autoloader v0.9.1, remote-loader 1d866c4, wobkot
728f988); `--check` verifies the committed files without writing. The
`syncAutoloaderAssets` Gradle task runs the same script. The older
`tools/download_busybox.py` helper is not in the repo; the BusyBox binary is
committed under `assets/busybox` and `jniLibs/arm64-v8a/libbusybox.so`.

## Project layout

```text
app/src/main/java/io/github/a6wjv/mobilerelapse/
  MainActivity.kt      UI, log rendering, permissions, terminal dialog
  ServerService.kt     foreground service: identity, DNS, HTTP/HTTPS, inventory
  AssetServer.kt       HTTP/HTTPS asset server
  DnsRedirector.kt     DNS responder for the PS5
  TerminalSession.kt   command runner and shell profiles
  ConsoleBin.kt        bundled BusyBox setup, su lookup, PATH
  ServerState.kt       observable status and log buffer
app/src/main/assets/   autoloader page, payloads, offsets, shared files, certs,
                       vendored wobkot sources, BusyBox binary, licences
app/src/main/jniLibs/arm64-v8a/libbusybox.so
app/src/main/keepRules/rules.keep
```

## Credits and licences

- **PS5 WebKit Autoloader v0.9.1** and **Payload Manager v0.6.7** by itsPLK
- **Wobkot** by ufm42
- **Relapse** by soniciso1 and ntfargo
- **ps5-webkit-remote-loader** by itsPLK
- **elfldr** by john-tornblom

Licence texts ship inside the app as `assets/LICENSE` (GPLv3) and
`assets/licenses/` (remote-loader MIT, wobkot MIT), and are shown in the
**Credits and licences** dialog.