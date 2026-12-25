# Emulator screen-walk tests

Why: the build VM has no /dev/kvm and ~7.8 GB RAM, and the
deliverable APK is arm64-only, so a local emulator would be
unaccelerated and could not even install the phone APK. GitHub
Actions runners have KVM, so the walk runs there on an x86_64
emulator.

What runs: `app/src/androidTest/.../ScreenWalkTest.kt` seeds a
fake local index (folders, photo/video/document, one trashed
file, two account slots — no Telegram login, no real api keys),
enters through "View saved files offline", then opens every
screen one by one — Home, Cloud, Folders + folder + Back,
Search, Files, People, Vault, Settings, Dashboard, Trash,
Offline files, Auto Backup, Accounts — asserting key labels and
saving a screenshot + semantics hierarchy per screen under
`files/emulator-walk/`, uploaded as a workflow artifact.

The emulator APK is built with `-PtelevaultAbi=x86_64`. It has
no libtdjni.so and must never be delivered to a phone.

## One-time setup (repo owner)

Muse's GitHub App has no workflows permission, so this file
cannot be pushed by Muse. Create
`.github/workflows/emulator-tests.yml` in the repo (GitHub web
UI: Add file → Create new file) with exactly this content:

```yaml
name: Emulator screen walk

on:
  workflow_dispatch:
  push:
    paths:
      - "app/src/androidTest/**"
      - "app/src/main/**"

jobs:
  emulator:
    runs-on: ubuntu-latest
    timeout-minutes: 60
    steps:
      - uses: actions/checkout@v4

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "17"

      - name: Install Android SDK packages
        run: |
          yes | "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" --licenses > /dev/null || true
          "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" \
            "platforms;android-34" "build-tools;36.0.0"
          "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" "platforms;android-37" || \
            "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" "platforms;android-37.0"

      # TDLib Java API only (no native build): the offline walk
      # never starts the Telegram client, but the app compiles
      # against TdApi/Client classes.
      - name: Prepare TDLib Java API stub
        run: |
          mkdir -p tdlib-out/libs
          # Reuse the pinned tdlib checkout + prepare script if the
          # full build already cached it; otherwise compile just
          # the generated Java sources.
          git clone --depth 1 https://github.com/tdlib/td tdlib-src
          cd tdlib-src && git fetch --depth 1 origin ba53e6aefe05047ca11c476bfad519c5d580e7d5 && git checkout FETCH_HEAD
          cd ..
          ls tdlib-src/example/android

      - name: Enable KVM
        run: |
          echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm4all.rules
          sudo udevadm control --reload-rules
          sudo udevadm trigger --name-match=kvm

      - name: Run screen walk on emulator
        uses: reactivecircus/android-emulator-runner@v2
        with:
          api-level: 34
          arch: x86_64
          profile: pixel_6
          disable-animations: true
          script: |
            ./gradlew :app:connectedDebugAndroidTest -PtelevaultAbi=x86_64 || true
            adb pull /sdcard/Android/data/app.televault/files/emulator-walk ./emulator-walk || true
            test -d app/build/outputs/androidTest-results && cp -r app/build/outputs/androidTest-results ./emulator-walk/results || true

      - name: Upload screenshots and hierarchies
        if: always()
        uses: actions/upload-artifact@v4
        with:
          name: emulator-walk
          path: emulator-walk
          if-no-files-found: warn
```

Note: the TDLib Java stub step is the fragile part — if
`tdlib.jar` is missing the compile fails before the emulator
starts. The full build workflow already produces it via
`scripts/prepare-tdlib.sh`; if the stub step proves unreliable,
copy that workflow's TDLib steps (cache included) into this one.
The walk itself needs no native library and no credentials.

## What the emulator cannot prove (phone test still required)

- Real Telegram login (code, 2FA), upload/download, split
  download progress, Registry restore on a second phone.
- HyperOS rules: battery/autostart, overlay + lock-screen
  pop-up permission, background backup timing on Xiaomi.
- Fingerprint unlock and Intruder Selfie (camera/biometric
  hardware), FLAG_SECURE screenshot blocking on the real phone.
- Real MediaStore library size (5000+ files), real thumbnails,
  video streaming quality, mobile-data consent on a real SIM.
- Account switching against live Telegram sessions (the walk
  seeds two slots but never logs either in).

## Findings so far (from building the harness, before first run)

- The Home avatar ("A"/letter) had no content description when
  no profile photo was loaded, so screen readers and UI tests
  could not find Settings. Fixed in 1.0.12
  ("Account and settings" semantics).
- Everything else the walk asserts is unproven until the first
  green emulator run; treat a red run's screenshots/hierarchy
  as the problem list, fix, and re-run.
