# mobileRelapse complete modified files

Extract over the existing repository root, then:

```bash
cd ~/AndroidStudioProjects/MobileRelapse
python3 tools/sync_assets.py
python3 tools/download_busybox.py
./gradlew clean assembleDebug
./gradlew installDebug
```

## Included changes

- PS5 WebKit Autoloader v0.9.1 assets and pinned sync script
- AssetServer serving the modular autoloader tree with cleaned request logs
- DNS port 53 and always-open debug port 5353
- colored identity startup log for root / dns-service / rooted / unrooted
- cleaned startup log: no PS5 dependency line, no HTTP/HTTPS listening logs,
  no DNS ready summary; privileged-port help line is white; payload entries
  consolidated
- bundled BusyBox asset plus jniLibs native library for Android 10+ W^X
- in-app Terminal/console with persistent cd and root/dns-service fallback
- manifest and Gradle native library extraction settings
