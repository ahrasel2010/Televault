# TeleVault

Telegram-কে ক্লাউড স্টোরেজ হিসেবে ব্যবহার করা Android অ্যাপ — নিজের Telegram
অ্যাকাউন্টে MTProto/TDLib লগইন (বট নয়), ফোল্ডার = private channel, ফাইল
document হিসেবে (original quality)।

**সিদ্ধান্ত (২০২৬-১২-১৫):** TeleVault Play Store-এর জন্য নয় — শুধু মালিক ও
তাঁর বন্ধুদের জন্য। তাই Play policy-র সীমা প্রযোজ্য নয়: folder upload ও
ভবিষ্যৎ local file manager-এর জন্য `MANAGE_EXTERNAL_STORAGE` (All files
access) ব্যবহার করা হয়। তবে repo public, তাই কোনো secret/api_hash কোডে
বা build-এ থাকে না: **প্রত্যেকে নিজের api_id/api_hash বসাবে** (setup wizard
যেমন আছে তেমনই), embedded credential নেই।

পুরো পরিকল্পনা: `My-Storage-Plan.md` (Phase 0 → Phase 6)।

## অবস্থা: Phase 2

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
- **Auto Backup (Phase 2):** ফোনের সব ছবি-ভিডিও source folder অনুযায়ী
  আলাদা ফোল্ডারে (Camera (Photos), Screenshots (Photos), WhatsApp Images
  (Photos)…) নিজে থেকে ব্যাকআপ। সময়সূচি: সঙ্গে সঙ্গে (~১৫ মিনিট) /
  প্রতিদিন / ২ দিন / ৩ দিন / সাপ্তাহিক / মাসিক (default প্রতিদিন);
  নেট: শুধু Wi-Fi (default) / শুধু মোবাইল ডাটা / দুটোই; charging-only
  toggle (default চালু)। WorkManager + foreground notification, SHA-256
  dedup (manual upload-এর সঙ্গেও; নাম বদল/অন্য ফোল্ডারে কপি হলেও
  bytes আবার ওঠে না, তবে ফাইলটা ওই source ফোল্ডারেও দেখা যায়),
  প্রথমবার সব, পরে শুধু নতুন/বদলানো (incremental); ফোন থেকে মুছলে
  backup মোছে না; edit হলে নতুন version ওঠে, পুরোনোটা থাকে।
  App kill/restart-এর পর resume,
  HyperOS battery/autostart নির্দেশ অ্যাপের ভেতরে। লোকাল ফাইল মোছা হয় না।
- **বড় ফাইল split (Phase 2):** 1.9GB-র বেশি ফাইল part-এ ভাগ হয়ে ওঠে
  (প্রতি part-এর caption-এ মূল ফাইলের hash/নাম/আকার/part নম্বর);
  Gallery-তে একটাই item; ডাউনলোডে সব part জোড়া লেগে SHA-256 যাচাই
  হয়ে হুবহু আসল ফাইল ফেরত আসে।

- **0.2.1 fix:** Auto Backup আর app icon/resource ফোল্ডার (drawable-*,
  mipmap-*, cache, hidden, Android/data…) বা 10KB-র ছোট ছবি তোলে না;
  Settings-এ কোন কোন source folder ব্যাকআপ হবে tick দিয়ে বাছা যায়।
  Gallery-তে long-press করে mark/select, select-all, Delete (স্থায়ী,
  Trash Phase 3-তে), Rename, Download, Share/Open, Details। Video
  thumbnail আপলোডের সময় বানিয়ে document-এর সঙ্গে পাঠানো হয় +
  duration badge। **Folder upload:** Gallery → Upload folder → All files
  access দিয়ে যেকোনো ফোল্ডার বেছে পুরোটা (subfolderসহ) একই নামের
  TeleVault ফোল্ডারে ওঠে; system picker (SAF) fallback হিসেবেও আছে।

- **0.2.2 fix:** আপলোড করা ভিডিও Gallery/rescan-এ না দেখানোর বাগ
  fix (Telegram ভিডিওকে MessageVideo হিসেবে রাখলেও এখন index হয়;
  scan atomic + খালি scan পুরোনো index মোছে না; loading অবস্থায়
  "No videos yet" আসে না)। Main thread থেকে ভারী কাজ সরানো
  (folder listing/counting, gallery filter/group, thumbnail) —
  ANR fix। Transfer কার্ড auto-dismiss + Close বোতাম। **Video
  streaming:** download শেষের অপেক্ষা না করে ExoPlayer দিয়ে
  TDLib partial download থেকে সরাসরি play + seek (split ভিডিওতে
  download+join আগে)। পুরোনো ভিডিওর thumbnail ফোনের original
  থেকে (নাম+আকার মিলিয়ে) download ছাড়া বানিয়ে backfill হয়।
  **Upload picker** এখন gallery-ধাঁচের (Photos/Videos আলাদা
  thumbnail grid); folder picker-এ hidden ফোল্ডার লুকানো, পরিচিত
  ফোল্ডার আগে, storage root upload বন্ধ, বড় ফোল্ডারে confirmation।

Vault, Trash, Face Recognition ও পূর্ণ local file manager পরের
phase-গুলোতে আসবে (Phase 3: file manager + multi-account + Trash)।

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
`televault-phase2-debug-arm64`
(workflow ফাইলে নাম আপডেট না করা পর্যন্ত artifact নাম phase1-ই থাকতে পারে)।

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

`docs/PHASE2_TEST.md` checklist অনুসরণ করো (আগের phase-এর জন্য
`docs/PHASE1_TEST.md`)।
