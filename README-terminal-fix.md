# Terminal fix

The first terminal implementation kept one interactive shell alive and wrote
commands to its stdin. Some Android `sh` / `su` builds start with a piped
stdin that never responds, so nothing appeared to happen.

This update replaces `TerminalSession` with a command-per-submission runner:

- Each submitted command is started as its own process.
- `App` runs `/system/bin/sh -c <command>`.
- `Root (su)` runs `su -c <command>`.
- `dns-service` runs through `su`, using `sudo -u dns-service` when available,
  otherwise `su -s /system/bin/sh dns-service`.
- Standard output and standard error are captured and displayed.
- The exit code is shown after every command, and a start/IO error is shown if
  the process cannot be launched.
- Hardware Enter now submits the command in addition to the Send button.

Apply these files over the project:

```text
app/src/main/java/io/github/a6wjv/mobilerelapse/TerminalSession.kt
app/src/main/java/io/github/a6wjv/mobilerelapse/MainActivity.kt
app/src/main/res/values/strings.xml
```

Then rebuild with `./gradlew assembleDebug`.

Note: because each command is a separate process, `cd` does not persist
between submissions. Use `cd /path && command` as one line.
