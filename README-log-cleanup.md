# Log cleanup

Changes:

- removed the `PS5 dependency: ...` line before the port-53 refusal notes;
- the long `Port 53 is a privileged port ...` help line is now white;
- removed the `DNS ready: port 5353 only ...` summary line;
- consolidated the two Autoloader payload / Payload Manager lines into one:
  `Autoloader payload: ps5-unified-autoloader-v0.1.9-e026df9.elf (Payload Manager v0.6.7 embedded)`;
- removed the `HTTP listening on port ...` and `HTTPS listening on port ...` log entries.

Apply:

```text
app/src/main/java/io/github/a6wjv/mobilerelapse/AssetServer.kt
app/src/main/java/io/github/a6wjv/mobilerelapse/ServerService.kt
```

Rebuild with `./gradlew clean assembleDebug`.
