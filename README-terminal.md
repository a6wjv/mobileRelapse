# In-app terminal and port-53 dependency notes

Apply these files over the existing `mobileRelapse` project (after the previous
WebKit Autoloader overlay):

```text
app/src/main/java/io/github/a6wjv/mobilerelapse/TerminalSession.kt
app/src/main/java/io/github/a6wjv/mobilerelapse/MainActivity.kt
app/src/main/java/io/github/a6wjv/mobilerelapse/ServerService.kt
app/src/main/res/layout/activity_main.xml
app/src/main/res/layout/dialog_terminal.xml
app/src/main/res/values/strings.xml
app/build.gradle.kts
```

Then rebuild with `./gradlew assembleDebug`.

## Phone log changes

- On every server start the log now prints the PS5 dependency:
  `InternetBrowser-PS5.pkg` from https://github.com/ps5xploit/WBrowser is
  required for the exploit chain.
- When port 53 is refused, the log prints the full requirement: run the
  server either as root or as `dns-service`, access the exploit on the PS5
  via Settings > Guide & Tips, Health & Safety, and Other Information >
  Guide and Tips > User's Guide, plus the Termux example commands
  (`tsu`, `useradd`, `setcap`, `sudo -u dns-service`).

## Terminal window

A `Terminal / console` button opens a console with output, command input and
three shell identities:

- `App`: `/system/bin/sh` as the app uid.
- `Root (su)`: interactive `su` shell.
- `dns-service`: attempts `su -s /system/bin/sh dns-service`.

Commands are written to the shell's stdin and output is shown in the window.
The window also shows the port-53 setup example. The dns-service profile needs
that user to exist first; create it from the root profile or Termux.
