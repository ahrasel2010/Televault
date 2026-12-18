# TeleVault Phase 5 — ফোন টেস্ট (0.5.0-phase5)

Phase 5: **People** — ছবি/ভিডিও মুখ অনুযায়ী দলে ভাগ, পুরোটা ফোনেই।
Detection ML Kit (bundled, on-device), embedding Qualcomm AI Hub
MobileFaceNet (Apache-2.0)। ছবি People-এর জন্য কোথাও upload হয় না;
তবে ML Kit নিজে Google-কে usage metrics পাঠায় (ছবি নয়) — অ্যাপেও
এটা সৎভাবে লেখা আছে। **Vault-এর ছবি কখনো scan হয় না।**
APK আগের চেয়ে প্রায় 11 MB বড় হতে পারে (ML Kit + TFLite + মডেল)।

**Phase 4-এর ফোন-টেস্ট এখনো বাকি** (তুমি gate waive করে Phase 5
শুরু করতে বলেছিলে)। এই build-এ Phase 4-এর টেস্টগুলোও একবারে করে
নিও — বিশেষ করে Vault-এ আসল ফাইল ঢোকানোর আগে টেস্ট কপি দিয়ে।
People-এর জন্যও প্রথমে পরিচিত কয়েকজনের ছবি দিয়ে যাচাই করো।

একটা করে ধাপ করো, প্রতিটার পর ফল জানাও (screenshot দিলে ভালো)।

## ০. Install
1. CI artifact নামিয়ে update হিসেবে install করো (uninstall নয়)।
2. অ্যাপ খুলে দেখো পুরোনো login, Gallery, folder, Vault সব আগের
   মতো আছে (database migration v6→v7 শুধু নতুন table যোগ করে)।
3. Home → Library → **People** row-তে tap করো (আগে "Coming soon"
   ছিল, এখন আসল স্ক্রিন)।

## ১. Permission
1. Photo permission না দেওয়া থাকলে People স্ক্রিনে পরিষ্কার বার্তা +
   "Grant photo permission" বোতাম আসবে; crash হবে না।
2. Permission deny করে দেখো — বার্তা থাকে, অ্যাপ চলে।
3. Permission দাও (সম্ভব হলে full access; "selected photos" দিলে
   শুধু বাছাই করা ছবিই group হবে, স্ক্রিনে সেটা লেখা থাকবে)।

## ২. প্রথম scan
1. "Scan my photos" চাপো। প্রথম scan **charging + Wi-Fi** থাকলেই
   চলবে; না থাকলে অপেক্ষা করবে (WorkManager) — charger/Wi-Fi দিলে
   নিজে থেকে শুরু হওয়ার কথা।
2. Progress দেখা যাবে (কত of কত, কত face)। Pause চাপলে থামবে,
   Resume-এ আবার চলবে; Stop দিলে থামবে কিন্তু হয়ে যাওয়া অংশ
   থেকে যাবে — আবার Scan দিলে বাকিটা থেকে শুরু হবে, গোড়া থেকে নয়।
3. Scan চলার সময় অন্য tab-এ যাও, অ্যাপ বন্ধ করে আবার খোলো —
   scan background-এ চলা/শেষ হওয়ার কথা, notification-এ progress।
4. ফোন বেশি গরম হচ্ছে কিনা খেয়াল করো; scan শেষে summary আসবে।

## ৩. দল যাচাই
1. People grid-এ প্রতিটা দলে cover মুখ + ছবির সংখ্যা দেখা উচিত।
2. একই মানুষের ছবি এক দলে আছে কিনা দেখো; আলাদা মানুষ মিশে গেছে
   কিনা (ভুল দল) খেয়াল করো — threshold রক্ষণশীল রাখা, তাই একই
   মানুষ দুই দলে ভাগ হতে পারে (Merge দিয়ে জোড়া যাবে), কিন্তু
   দুই মানুষ এক দলে মেশার কথা কম।
3. **গ্রুপ ছবি**: দুজন একসঙ্গে থাকা ছবি দুজনের দলেই থাকা উচিত।
4. **ভিডিও**: মুখ দেখা যায় এমন ভিডিও সংশ্লিষ্ট দলে আসা উচিত
   (ভিডিও থেকে কয়েকটা frame scan হয়)।
5. দলে tap করে ভেতরের ছবি দেখো, একটা ছবিতে tap করে বড় করে দেখো।
6. Back: দল থেকে People-এ, People থেকে Home-এ ফেরা যাবে
   (বোতাম + ফোনের back gesture দুটোই)।

## ৪. নাম, Merge, সরানো, লুকানো
1. একটা দলে নাম দাও (Add name)। তারপর Search tab-এ ওই নাম লিখে
   দেখো — তার backed-up ছবি result-এ আসা উচিত, উপরে People chip-ও।
2. একই মানুষের দুটো দল থাকলে একটায় গিয়ে **Merge** → অন্য দল বেছে
   দাও; সব ছবি এক দলে আসবে, নাম থাকবে।
3. ভুল ছবি থাকলে long-press → Remove; ছবি দল থেকে যাবে, আবার scan
   করলেও ফিরবে না। আসল ছবি মুছবে না।
4. একটা দল **Hide** করো — grid থেকে সরে যাবে; "Show hidden" দিয়ে
   ফিরিয়ে Unhide করা যাবে। Search-এ লুকানো দলের নাম আসবে না।

## ৫. নতুন ছবি নিজে থেকে
1. নতুন একটা মুখের ছবি তোলো/যোগ করো, Auto Backup চলতে দাও
   (বা Back up now)।
2. কিছুক্ষণ পর People-এ দেখো — নতুন ছবি নিজে থেকে ঠিক দলে যাওয়ার
   কথা (আবার পুরো scan নয়, শুধু নতুনটা)।

## ৬. Vault নিরাপত্তা
1. Vault-এ একটা মুখের টেস্ট ছবি ঢোকাও (আসল ফাইল নয়)।
2. People scan আবার চালাও ("Scan new photos")।
3. ওই মুখ People-এর কোনো দলে আসা উচিত **নয়**। এলে সঙ্গে সঙ্গে জানাও।

## ৭. Theme
Settings থেকে প্রতিটা theme (Simple Classy, Dark Premium, Lavender,
Pure Black, System) বেছে People স্ক্রিন + দলের ভেতরটা দেখো —
লেখা পড়া যায় কিনা, রঙ ভাঙা কিনা।

## জানা সীমা (সৎভাবে)
- মুখ খুব ছোট/ঝাপসা/পাশ থেকে হলে ধরা নাও পড়তে পারে।
- একই মানুষ আলাদা দলে ভাগ হতে পারে — Merge আছে। দুই মানুষ এক
  দলে মিশলে ভুল ছবি Remove করে জানাও, threshold আরও কড়া করা যাবে।
- Search-এ নাম দিলে backed-up ছবিই আসে; backup হয়নি এমন ছবি
  People দলের ভেতরে পাবে (chip চাপলেই People খুলবে)।
- ML Kit metrics পাঠায় (ছবি নয়) — উপরে বলা আছে।

## ৮. এই fix build-এর বাড়তি টেস্ট (scroll / New folder / Upload routing)

1. **Settings scroll:** Settings-এ নিচে scroll করে একটা sub-page
   (যেমন Theme বা Trash) খোলো, Back দাও — Settings আগের scroll
   জায়গাতেই থাকা উচিত, উপরে উঠে যাওয়া নয়।
2. **Cloud/Search/Files/People/Vault scroll:** প্রতিটা স্ক্রিনে
   নিচে scroll করে অন্য tab/স্ক্রিনে গিয়ে ফিরে এসো — scroll আগের
   জায়গায় থাকবে। কিন্তু Cloud-এ Photos→Videos বা folder chip
   বদলালে, Search-এ filter বদলালে, Files-এ অন্য folder-এ গেলে
   তালিকা উপর থেকে শুরু হবে।
3. **Cloud-এ New folder:** Cloud স্ক্রিনে **New folder** বোতাম
   স্পষ্ট দেখা যাবে; নাম দিয়ে Create করলে folder তৈরি হয়ে chip-এ
   আসবে। একই নাম আবার দিলে "already exists" বলবে, duplicate হবে না।
4. **Upload সরাসরি picker:** Cloud-এ **Upload** চাপলেই সরাসরি
   Photos/Videos/Files picker খুলবে — আগে "Upload to folder" dialog
   আসবে না। Cancel করলে একই Cloud স্ক্রিনে ফিরবে, scroll/filter
   আগের মতো থাকবে।
5. **Source folder অনুযায়ী upload:** Download folder-এর একটা ছবি
   pick করলে TeleVault-এ **Download (Photos)** folder-এ যাবে
   (না থাকলে তৈরি হবে); Download-এর ভিডিও গেলে **Download
   (Videos)**-এ; Documents-এর PDF গেলে **Documents** folder-এ।
   একবারে কয়েকটা phone folder থেকে pick করলে প্রতিটা নিজের
   নামের folder-এ যাবে — Upload চাপার আগেই picker-এ destination
   দেখা যাবে, শেষে notice-এও কোন folder-এ কয়টা গেল লেখা থাকবে।
6. **System picker fallback:** Files → "Use system picker instead"
   দিয়ে এমন জায়গা থেকে ফাইল নাও যেখান থেকে phone folder-এর নাম
   জানা যায় না — ফাইল **Uploaded files / Uploaded (Photos)**
   folder-এ যাবে এবং notice-এ সেটা স্পষ্ট লেখা থাকবে।
7. **Card তালিকা:** Files স্ক্রিনে প্রতিটা folder/file আলাদা গোল
   card-এ (মাঝে ফাঁক, folder icon/thumbnail, নাম, তারিখ/size, ⋮
   menu card-এর ভেতরে) দেখা যাবে — divider-ওয়ালা plain তালিকা নয়।
   Folders, Trash, Search result, Cloud, Vault, People, file picker
   — সবখানে একই card ধাঁচ। প্রতিটা theme (Simple Classy, Dark
   Premium, Lavender, Pure Black, System) বদলে দেখো লেখা পড়া যায়
   কিনা। Long-press multi-select, scroll অবস্থান আর Back আগের
   মতোই কাজ করবে।
