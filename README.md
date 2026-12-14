# TeleVault

Telegram-কে ক্লাউড স্টোরেজ হিসেবে ব্যবহার করা Android অ্যাপ — নিজের Telegram
অ্যাকাউন্টে MTProto/TDLib লগইন (বট নয়), ফোল্ডার = private channel, ফাইল
document হিসেবে (original quality)। ব্যবহারকারী ও তাঁর বন্ধুদের ছোট দলের জন্য;
Play Store নয়।

পুরো পরিকল্পনা: `My-Storage-Plan.md` (Phase 0 → Phase 6)।

## অবস্থা: Phase 0 (ঝুঁকি যাচাই)

টেস্ট অ্যাপে যা আছে:

- নিজের api_id/api_hash বসানোর সেটআপ (Keystore দিয়ে এনক্রিপ্ট করে সংরক্ষণ)
- ফোন নম্বর + OTP + 2FA লগইন, সেশন টিকে থাকা, লগআউট, setup reset
- private test channel (`TeleVault: Phase0 Test`) তৈরি/খুঁজে পাওয়া
- ফাইল বেছে document হিসেবে আপলোড — অগ্রগতি, গতি, pause/resume/cancel
- ডাউনলোড করে SHA-256 মিলিয়ে যাচাই
- diagnostics স্ক্রিন (গোপন তথ্য auto-hide; screenshot পাঠানো নিরাপদ)

Phase 1-এর gallery/auto backup/vault/face এখনো নয়।

## TDLib কীভাবে আসে

কোনো অজানা উৎসের prebuilt binary নয়। GitHub Actions-এ অফিসিয়াল
`tdlib/td` repo-র pinned commit থেকে source build হয় (cacheসহ):

- Commit: `ba53e6aefe05047ca11c476bfad519c5d580e7d5` (2026-12-10, TDLib 1.8.72)
- NDK 23.2.8568313 (tdlib-এর নিজের script-এর default), OpenSSL 1.1.1w, arm64-v8a, API 26+
- `scripts/prepare-tdlib.sh` build output `tdlib-out/`-এ কপি করে
  `PROVENANCE.txt`-তে commit + SHA-256 checksum লিখে রাখে
- `tdlib-out/` git-এ যায় না (.gitignore)

## Build

CI: push বা workflow_dispatch-এ `.github/workflows/build-apk.yml` চলে —
TDLib build/cache → unit test → debug APK (arm64) → artifact
`televault-phase0-debug-arm64`।

লোকাল: TDLib Java API তৈরি থাকলে (`tdlib-out/java`) compile/test/APK
assemble চলে, কিন্তু native `libtdjni.so` ছাড়া APK ফোনে চলবে না
(অ্যাপ সেটা diagnostics-এ স্পষ্ট করে বলবে, crash করবে না)।

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

## নিরাপত্তা নোট

- api_hash/OTP/2FA password কখনো log, diagnostics বা কোডে যায় না
- api credentials + TDLib database key: Android Keystore (AES-256-GCM) দিয়ে এনক্রিপ্ট
- `allowBackup=false`, cleartext traffic বন্ধ
- প্রত্যেকে নিজের Telegram অ্যাকাউন্ট ও নিজের api_id/api_hash ব্যবহার করবে

## ফোনে টেস্ট

`docs/PHASE0_TEST.md` checklist অনুসরণ করো।
