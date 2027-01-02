# Console fallback when su is missing

Your output shows the BusyBox console is working. Two things caused the
errors:

1. `cd /data/user/0/.../files/bin/busybox` is a file, not a directory. Use
   `cd /data/user/0/.../files/bin` or `cd /sdcard`.
2. `command -v su` is empty. After selecting Root (su) or dns-service, every
   command still tried to start `su`, producing:
   `Cannot run program "su": error=2, No such file or directory`.

This update makes Root and dns-service fall back to the App shell when no `su`
binary exists, and prints a note. Tap App to explicitly return to the App
shell.

Apply:

```text
app/src/main/java/io/github/a6wjv/mobilerelapse/TerminalSession.kt
```

Then `./gradlew assembleDebug` and reinstall.
