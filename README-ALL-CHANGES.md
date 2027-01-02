# mobileRelapse all changes

Apply this archive over the existing `MobileRelapse` repository root, then:

```bash
cd ~/AndroidStudioProjects/MobileRelapse
python3 tools/sync_assets.py
python3 tools/download_busybox.py
./gradlew clean assembleDebug
./gradlew installDebug
```

`download_busybox.py` writes both:

```text
app/src/main/assets/busybox
app/src/main/jniLibs/arm64-v8a/libbusybox.so
```

The app targets SDK 37, so Android 10+ W^X blocks execution from `files/`.
`ConsoleBin` prefers `nativeLibraryDir/libbusybox.so`; applet links in
`files/bin` point to it. `useLegacyPackaging = true` and
`android:extractNativeLibs="true"` make Android extract it.

Verify after install in the App profile:

```text
busybox --list
ls
id
pwd
cd /sdcard
pwd
ls
```

The phone currently has no `su`, so Root and dns-service fall back to the App
shell until Magisk, KernelSU, or APatch provides `su`.
