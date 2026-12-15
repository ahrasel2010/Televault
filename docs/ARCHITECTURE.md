# TeleVault — Architecture নোট

Package: `app.televault` · Kotlin + Jetpack Compose · TDLib (MTProto)

## Layer

- `core/` — pure logic (hash, caption metadata, redaction, speed, diagnostics)।
  Android/TDLib নির্ভরতা নেই, পুরোটা unit-testable।
- `data/` — গোপন তথ্য সংরক্ষণ (Keystore AES-256-GCM), Room index
  (folders/files/file_parts), Auto Backup state (backup_items/
  backup_folders/backup_parts) ও settings।
- `backup/` — Phase 2 Auto Backup: MediaStore scanner, WorkManager
  scheduler/worker, notification, permission। একটাই
  TelegramRepository process-জুড়ে shared (UI + worker), নইলে দুটো
  TDLib client একই database নষ্ট করবে।
- `td/` — TDLib wrapper ও repository। TDLib type এই layer-এর বাইরে যাবে না,
  যাতে UI/gallery/vault TDLib বদলালেও অটুট থাকে।
- `ui/` — Compose স্ক্রিন + ViewModel (StateFlow)।
- `media/` — thumbnail তৈরি (video frame/photo → ছোট JPEG, hash নামে
  `filesDir/thumbnails/<sha256>.jpg`)। Document হিসেবে ওঠা ফাইলে
  Telegram নিজে thumbnail বানায় না, তাই আপলোডের সময় অ্যাপ বানিয়ে
  document thumbnail হিসেবে পাঠায় (rescan/নতুন ফোনেও ফিরে আসে) আর
  local cache-ও রাখে। Duration caption-এ `dur=`, folder-upload-এর
  subfolder path `rp=` হিসেবে থাকে (পুরোনো caption-ও decode হয়)।

## সিদ্ধান্ত (২০২৬-১২-১৫, ব্যবহারকারী)

- TeleVault **Play Store-এর জন্য নয়** — শুধু মালিক ও বন্ধুদের জন্য।
  Play policy-র সীমা মানতে হবে না: `MANAGE_EXTERNAL_STORAGE`
  (All files access) ব্যবহার করা যাবে এবং করা হচ্ছে (folder upload;
  Phase 3 file manager-ও এই ভিত্তিতে)। Permission runtime-এ system
  settings screen থেকে চাওয়া হয়; SAF picker fallback থাকে।
- Repo public বলে **কোনো secret/api_hash কোডে/build-এ নয়**।
  Embedded credential হবে না: প্রত্যেকে setup wizard-এ নিজের
  api_id/api_hash বসাবে (বর্তমান ব্যবস্থাই চূড়ান্ত)।

## ভবিষ্যৎ ফিচারের জায়গা (ব্যবহারকারীর নির্দেশ, ২০২৬-১২-১৪)

এখন বানানো হচ্ছে না; architecture-এ জায়গা রাখা আছে:

### Phase 2 — Auto Backup (বাস্তবায়িত)
সময়সূচি: **সঙ্গে সঙ্গে / প্রতিদিন / ২ দিন / ৩ দিন / সাপ্তাহিক / মাসিক**
(default প্রতিদিন), নেট: Wi-Fi only (default) / mobile only / দুটোই,
charging-only toggle (default চালু — ব্যাটারি বাঁচাতে; "Back up now"
schedule+charging বাইপাস করে, network choice কখনো নয়)।
- WorkManager periodic (flex windowসহ) + constraints; শর্ত না মিললে
  run বাদ যায় না, অপেক্ষা করে। "সঙ্গে সঙ্গে" = ১৫ মিনিট periodic
  (WorkManager-এর সর্বনিম্ন) + অ্যাপ process বেঁচে থাকলে MediaStore
  ContentObserver। "শুধু মোবাইল ডাটা"-র WorkManager constraint নেই —
  worker নিজে transport যাচাই করে retry করে।
- Dedup: mediaKey (volume+id) + size/dateModified মিললে hash ছাড়াই
  skip (incremental: প্রথমবার সব, পরে শুধু নতুন/বদলানো); নইলে
  SHA-256 (copy-র সঙ্গে এক pass-এ) দিয়ে manual/backup সব upload-এর
  সঙ্গে মিলিয়ে দেখা — নাম বদল বা অন্য ফোল্ডারে কপি হলেও bytes আবার
  ওঠে না। কপিটা অন্য source ফোল্ডারে থাকলে existing Telegram file
  re-send করে ওই ফোল্ডারেও দেখানো হয় (split হলে part অনুযায়ী)।
  ফোন থেকে ফাইল মুছলে backup কখনো auto-delete হয় না (scan শুধু
  যোগ/আপডেট করে, মোছে না)। Edit-এ hash বদলালে নতুন version ওঠে,
  পুরোনো message থেকে যায়। Queue ও folder mapping Room-এ।
- বড় ফাইল (>1.9GB): part-এ split, প্রতি part caption-এ group hash/
  part নম্বর/মূল metadata; Gallery-তে এক item (file_parts table),
  অর্ধেক ওঠা group incomplete হিসেবে চিহ্নিত, dedup-এ complete ধরা
  হয় না। ডাউনলোডে part জোড়া + মূল SHA-256 যাচাই; মিল না হলে
  joined ফাইল মুছে error। Trash/delete পরে file_parts ধরে সব part
  একসঙ্গে সামলাবে।
- ফোন restart: WorkManager নিজের boot receiver দিয়ে reschedule করে,
  অ্যাপে আলাদা RECEIVE_BOOT_COMPLETED লাগে না।

### Phase 4 — পূর্ণ Vault (আড়াল/Aaral-এর মতো)
অ্যাপের ভেতরে আলাদা Vault ট্যাব: PIN + fingerprint unlock, Decoy PIN,
Recovery Key, Photos/Videos/Documents আলাদা। ফাইল Telegram-এ ওঠার
আগেই client-side এনক্রিপ্ট (AES-256-GCM chunked, Argon2id PIN KDF —
Aaral-এ প্রমাণিত পথ); Telegram-এ শুধু এনক্রিপ্ট করা blob, আসল নামও
লুকানো। Vault-এর channel আলাদা, registry-তে চিহ্নিত থাকবে যাতে
সাধারণ gallery/search-এ vault ফাইল কখনো না মেশে।

### Phase 3 — একাধিক Telegram account (Phase 2-তে ভিত্তি তৈরি)
Phase 2 single-account, কিন্তু data model account-scoped হওয়ার জন্য তৈরি:
- সব Room entity-তে `accountId` কলাম (folders/files/file_parts/
  backup_items/backup_folders/backup_parts); নতুন row-তে বর্তমান
  account-এর Telegram user id, জানা না থাকলে `"default"` placeholder
  (Phase 3 migration placeholder row-গুলো stored current account দিয়ে
  ভরবে)।
- নিরাপত্তা: অন্য account লগইন করলে আগের account-এর local index/
  backup state ও registry/test channel id মুছে যায়, যাতে এক account-এর
  dedup অন্য account-এ ব্যবহৃত না হয়। Telegram-এর ফাইল মোছে না;
  নতুন account নিজের Registry থেকে restore করে।
- Phase 3-তে যা লাগবে: (১) TDLib database directory account অনুযায়ী
  (`tdlib/<accountId>`; বর্তমান `tdlib/` rename করে session রাখা),
  (২) credentials/registry id/settings/backup schedule per-account
  সংরক্ষণ, (৩) DAO query-তে `accountId` filter ও primary key-তে
  accountId যোগ (chatId/mediaKey accountভেদে মিলে যেতে পারে),
  (৪) account switch UI + কোন account-এ backup চলবে তার নিয়ম,
  (৫) placeholder row migration।


### Phase 3 — Local file manager (নকশা, ২০২৬-১২-১৫)
TeleVault ফোনের file manager হিসেবেও কাজ করবে। ভিত্তি All files access
(উপরের সিদ্ধান্ত অনুযায়ী; SAF শুধু fallback):
- Internal storage (+ SD card) সরাসরি path দিয়ে browse: folder/file
  তালিকা, sort, search, hidden দেখানো toggle।
- Copy/move/rename/delete/create folder (local), একাধিক select,
  properties/details।
- Local ↔ TeleVault: যেকোনো ফাইল/folder upload (0.2.1-এ folder upload
  এসেছে), Gallery থেকে download নির্দিষ্ট local folder-এ।
- সতর্কতা: system/Android/data-র সংবেদনশীল জায়গায় delete-এ বাড়তি
  confirmation; বড় copy/move-তে progress + cancel; একই নামে overwrite
  হলে জিজ্ঞেস করা।
- একই Phase 3-তে Trash (Gallery delete তখন স্থায়ী না হয়ে Trash-এ
  যাবে; এখন delete স্থায়ী, confirmation-এ স্পষ্ট লেখা থাকে) ও
  multi-account (উপরে)।

### Phase 3 — Share (বন্ধুর সঙ্গে folder/file, নকশা ২০২৬-১২-১৫)
- **এখনই যা হয় (0.2.1):** Gallery-তে file select করে Share চাপলে ফাইলটা
  download হয়ে system share sheet খোলে — Telegram-সহ যেকোনো অ্যাপে
  পাঠানো যায়। এটা সহজ পথ; সরাসরি Telegram-এর ভেতরে forward নয়।
- **File share (Phase 3):** বন্ধুর chat বেছে সরাসরি forward/copy
  (bytes আবার upload নয়, existing Telegram file re-send)। Split ফাইলে
  হয় সব part পরপর পাঠাতে হবে (বন্ধুর TeleVault join করবে), নয়তো
  download+join করে এক ফাইল পাঠাতে হবে — UI-তে বেছে নেওয়ার অপশন।
  Caption metadata (hash/নাম) সঙ্গে যাবে যাতে বন্ধুর index-এ ঠিকমতো ওঠে।
- **Folder share (Phase 3):** folder = private channel, তাই বন্ধুকে
  member হিসেবে যোগ করা বা invite link দেওয়া। Permission বাছা যাবে:
  শুধু দেখা/download (subscriber) বনাম upload-ও করতে পারবে (admin
  অধিকার সীমিত করে)। Member সরানো ও invite link revoke করার UI
  থাকবে; share করা folder Registry-তে "shared" হিসেবে চিহ্নিত থাকবে
  যাতে Auto Backup-এর folder ভুল করে share না হয় — share করার আগে
  স্পষ্ট confirmation।
- **Vault সতর্কতা:** Vault-এর encrypted ফাইল সরাসরি share হবে না
  (বন্ধুর কাছে শুধু blob যেত, খুলতে পারত না; আর key share করা নিরাপদ
  নয়)। Share করতে হলে আগে decrypt করে export করতে হবে — এই
  সতর্কতা Vault UI-তে স্পষ্ট লেখা থাকবে, share বোতাম Vault-এ থাকবে না।

### 0.2.2 — ভিডিও index বাগ, ANR, streaming, picker (২০২৬-১২-১৫)
- **Root cause (ভিডিও হারানো):** index/scan শুধু `MessageDocument`
  চিনত। Thumbnail/durationসহ ওঠা ভিডিও Telegram `MessageVideo`
  হিসেবে ফেরত দিলে handleSent-ও index করত না, rescan-ও বাদ দিত —
  তাই "Uploaded and sent" দেখালেও Videos তালিকায় আসত না। এখন
  `mediaOf()` document/video/animation/audio/photo সব চেনে।
  সঙ্গে: scan replace এক transaction-এ (মাঝখানে খালি gallery নয়),
  খালি scan পুরোনো index মোছে না (`GalleryLogic.shouldReplaceIndex`),
  index loading অবস্থায় "No videos yet" নয়, SendMessage ফেরার আগে
  আসা `UpdateMessageSendSucceeded` stash করে মেলানো হয়, অজানা
  chat-এ upload গেলে folder হিসেবে adopt হয়।
- **ANR:** folder browser-এর listing/file-count main thread-এ ছিল
  (root-এ 10,017 ফাইল) — এখন IO + loading; transfer progress
  MainScreen recompose করত — এখন শুধু TransferCard collect করে;
  gallery filter/group memoized; thumbnail/dedup/delete IO-তে;
  video frame scaled decode।
- **Streaming:** Media3 ExoPlayer + custom DataSource; TDLib
  `DownloadFile(offset)` partial download, downloaded prefix-এর
  বাইরে পড়তে গেলে wait (buffering), seek-এ নতুন offset থেকে
  download। শেষ হলে localPath index-এ বসে। Split ভিডিও stream হয়
  না — UI-তে স্পষ্ট, download+join আগে।
- **পুরোনো thumbnail:** নাম+আকার মিলিয়ে MediaStore original থেকে
  thumbnail+duration বানিয়ে cache + Telegram backfill, download
  ছাড়া; না মিললে আগের মতো download-এর সময়।
- **Picker:** Upload = gallery-ধাঁচের media picker (Photos/Videos
  আলাদা thumbnail grid, multi-select); documents-এর জন্য system
  picker পাশাপাশি। Folder picker-এ hidden লুকানো, পরিচিত ফোল্ডার
  আগে, storage root upload বন্ধ, >200 ফাইলে confirmation।

### Offline ব্যবহার + Phase 3 "Make available offline" (নকশা, ২০২৬-১২-১৫)
- **এখনই যা হয় (0.2.2):** Gallery/Folders তালিকা Room index থেকে,
  thumbnail hash-cache থেকে, download করা ফাইল local copy থেকে —
  সব offline চলে। App খোলার সময় connection না থাকলেও saved index
  থাকলে Gallery দেখায় ("Connecting… showing your saved files"
  bannerসহ); Ready অবস্থায় connection গেলে offline banner আসে।
  Offline-এ server thumbnail download চেষ্টা হয় না (cell আটকে থাকে
  না); ফোনের original থাকলে সেখান থেকে thumbnail বানায়। Upload/
  download/streaming-এর জন্য connection লাগবেই — সেটা UI-তে স্পষ্ট।
- **Phase 3 — Make available offline:** file/folder-এ "Make
  available offline" toggle; চালু থাকলে Wi-Fi-তে আগেই download করে
  local copy রাখে (split joinসহ), offline badge দেখায়, মোট offline
  আকার Settings/Dashboard-এ দেখায়, toggle বন্ধ করলে local copy
  মোছে (Telegram copy থাকে)। Folder-level toggle নতুন ফাইলেও
  প্রযোজ্য হবে। Storage সীমা সতর্কতা থাকবে যাতে ফোন ভরে না যায়।

### Phase 3 — Search/Dashboard/Trash/multi-account/share/offline (বাস্তবায়িত 0.3.0)
- **Search:** Room index থেকে offline; নাম/folder-এর সব শব্দ মিলতে হবে,
  folder/kind/তারিখ/size filter (`Phase3Logic.matchesSearch`)।
- **Dashboard:** মোট GB (`formatGb`), Photos/Videos/Files ও folder
  অনুযায়ী, Trash/offline size, বড় ফাইল, এই মাসের upload, free space।
- **Trash:** UI gallery-র মতো thumbnail grid (0.3.2; All/Photos/Videos/Files
  filter, tap/long-press mark, একসঙ্গে Restore/Delete permanently)।
  Delete এখন `files.trashedAtMs` বসায়; Telegram message
  ৩০ দিন থাকে, Restore-এ ফিরে আসে, মেয়াদ পার হলে অ্যাপ খোলার সময়
  permanent delete (split সব part + duplicate messageসহ)। Rescan
  trashed অবস্থা ধরে রাখে (hash মিললেও), Auto Backup tombstone
  Trash-এ পাঠানোর সময়ই বসে। Folder delete Trash-এ যায় না —
  confirmation-এ স্পষ্ট লেখা।
- **Album cover:** `folders.coverMessageId/coverThumbPath`; না বাছলে
  প্রথম ছবি। Registry sync/rename-এ cover/offline/shared টিকে থাকে।
- **Restore All:** Registry থেকে folder + সব folder rescan, progress
  UI-তে; চাইলে সব ফাইল download-ও।
- **Multi-account:** slot-ভিত্তিক (`slot1` মূল, তারপর `slot2`…)।
  প্রতি slot-এর আলাদা TDLib directory (`tdlib-<slot>`; মূল account-এর
  পুরোনো `tdlib/` প্রথম Phase 3 launch-এ rename হয়ে session বাঁচে),
  আলাদা credentials/registry id (SecretStore per slot, slot1-এর
  preference নাম আগেরটাই), আলাদা backup settings। Room v4 migration-এ
  সব primary key-তে `accountId` যোগ হয়েছে (table recreate + row copy,
  ডাটা হারায় না), placeholder row login-এর পর আসল user id পায়।
  Switch = client close (logout নয়) + slot-এর client start; transfer/
  backup চললে switch হয় না। Auto Backup target account বেছে দেওয়া
  যায়: অ্যাপ বন্ধ থাকলে worker target slot-এর client-ই চালু করে;
  UI অন্য account-এ থাকলে backup অপেক্ষা করে (client বদলে দেওয়া হয়
  না)। Account remove শুধু local session/credentials/row মোছে,
  Telegram ফাইল অটুট; main account remove করা যায় না।
- **Share:** ফাইল mark করে contact খুঁজে সরাসরি Telegram chat-এ copy
  forward (caption metadata থাকে, split সব part পরপর)। Folder share:
  invite link তৈরি/revoke, member যোগ (view-only subscriber বনাম
  শুধু post অধিকারসহ admin), member remove (ban+unban)। Shared
  folder চিহ্নিত (`folders.shared`)।
- **Make available offline:** ফাইল/folder toggle; download করে local
  copy, বন্ধ করলে copy মোছে (Telegram copy থাকে)। Login-এর পর
  offline-marked অনুপস্থিত ফাইল নিজে থেকে নামে।
- **Local file manager:** এই build-এ আসেনি; folder upload (All files
  access) আগের মতোই আছে। সিদ্ধান্ত বাকি।
