# Built-in console without Termux

The phone console previously relied on Termux's `tsu`, `useradd`, `setcap` and
`sudo`. This update makes the app's App profile use a bundled static BusyBox
for shell utilities and starts a command with `/system/bin/sh -c`, with an
explicit PATH that includes the app's own executable directory.

Files:

- `app/src/main/java/io/github/a6wjv/mobilerelapse/ConsoleBin.kt` (new)
- `app/src/main/java/io/github/a6wjv/mobilerelapse/TerminalSession.kt`
- `app/src/main/java/io/github/a6wjv/mobilerelapse/MainActivity.kt`
- `app/src/main/res/values/strings.xml`
- `tools/download_busybox.py`
- `app/src/main/assets/busybox` (downloaded by the script, or by the app on first use)

The app uses BusyBox as a fallback for `sh`, `ls`, `id`, `useradd`, `setcap`,
`su` discovery and other commands. If the bundled binary is missing, the app
looks for an installed BusyBox or downloads the pinned Android build.

No Termux is required. Root still requires the phone to be rooted, but the
App profile works on unrooted phones for normal shell commands.
