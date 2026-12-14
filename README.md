# TeleVault

Telegram-কে ক্লাউড স্টোরেজ হিসেবে ব্যবহার করা Android অ্যাপ — নিজের Telegram
অ্যাকাউন্টে MTProto/TDLib লগইন (বট নয়), ফোল্ডার = private channel, ফাইল
document হিসেবে (original quality)। Public-এ ছাড়ার উপযোগী করে বানানো হচ্ছে:
প্রত্যেক ব্যবহারকারী নিজের api_id/api_hash ব্যবহার করবে, public APK-তে কারো
credential embedded থাকবে না।

পুরো পরিকল্পনা: `My-Storage-Plan.md` (Phase 0 → Phase 6)।

## অবস্থা: Phase 1

অ্যাপে যা আছে:

- প্রথমবারের বাংলা/English setup wizard: কেন নিজের api লাগবে, my.telegram.org
  খোলার বোতাম, ফর্মে কী লিখতে হবে (copy বোতামসহ), তারপর api_id/api_hash
  paste (Keystore দিয়ে এনক্রিপ্ট করে সংরক্ষণ) ও ফোন নম্বর + OTP + 2FA লগইন
- ফোল্ডার = private channel (তৈরি/rename/delete), Registry channel থেকে
  নতুন লগইনে ফোল্ডারের তালিকা restore
- Smart Gallery: Photos/Videos/Files আলাদা ট্যাব, তারিখ অনুযায়ী group,
  thumbnail, ভিডিও অ্যাপের ভেতরে play, ফাইল অন্য অ্যাপে open
- একাধিক ফাইল queue আপলোড (document, original quality) — অগ্রগতি, গতি,
  pause/resume/cancel/retry, FLOOD_WAIT countdown; Room index + rescan
- diagnostics স্ক্রিন (গোপন তথ্য auto-hide; screenshot পাঠানো নিরাপদ)

Auto Backup, Vault, Trash, Face Recognition পরের phase-গুলোতে আসবে।
Public release-এর আগে signing key, privacy policy ও Play Store প্রস্তুতি বাকি।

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
`televault-phase1-debug-arm64`।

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
- প্রত্যেকে নিজের Telegram অ্যাকাউন্ট ও নিজের api_id/api_hash ব্যবহার করবে;
  public build-এ কোনো embedded credential থাকে না (APK থেকে বের করে
  অপব্যবহার হলে ওই api পরিচয় বন্ধ হয়ে যেতে পারে)

## ফোনে টেস্ট

`docs/PHASE1_TEST.md` checklist অনুসরণ করো।
