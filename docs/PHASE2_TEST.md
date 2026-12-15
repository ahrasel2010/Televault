# Phase 2 — Auto Backup + বড় ফাইল (split) ফোনে টেস্ট checklist

APK: GitHub Actions artifact থেকে নামিয়ে install করো।
**0.2.4-phase2 update:** আগেরটার ওপরেই update install হবে (stable
signing), uninstall লাগবে না, ডাটা/লগইন থাকবে। (Phase 2-র প্রথম build-এর
সময় একবার uninstall লেগেছিল; সেটা হয়ে গেছে।)

## ১. Auto Backup চালু করা
- [ ] Settings → Auto Backup: switch চালু করলে ছবি/ভিডিওর অনুমতি চায়;
  "Allow all" দিলে "permission: granted (all)" দেখায়
- [ ] অনুমতি না দিলে crash না করে পরিষ্কার বার্তা দেখায়
- [ ] (Android 14+) "Select photos" দিলে limited access সতর্কতা দেখায়,
  শুধু বেছে দেওয়া ছবি-ভিডিও ব্যাকআপ হয়
- [ ] Notification অনুমতির বোতাম কাজ করে; না দিলেও ব্যাকআপ চলে

## ২. প্রথম ব্যাকআপ ("Back up now")
- [ ] "Back up now" চাপলে notification-এ অগ্রগতি দেখায় (কতটির মধ্যে কতটি,
  বর্তমান ফাইলের নাম); Settings-এও progress bar চলে
- [ ] Camera-র ছবি "Camera (Photos)", ভিডিও "Camera (Videos)",
  Screenshot "Screenshots (Photos)", WhatsApp-এর ছবি
  "WhatsApp Images (Photos)" — এভাবে আলাদা ফোল্ডারে ওঠে
  (Telegram অ্যাপে একই নামে private channel দেখা যাবে)
- [ ] Photos/Videos মেশে না; Gallery-তে সব দেখা যায়
- [ ] শেষ হলে "Backed up: X • Remaining: 0" ও Last backup সময় দেখায়
- [ ] আবার "Back up now" দিলে একই ফাইল দ্বিতীয়বার ওঠে না
  (duplicate ধরা পড়ে)
- [ ] আগে manually আপলোড করা ছবি Auto Backup-এ আবার ওঠে না
- [ ] ফোনের আসল ছবি-ভিডিও মোছে না (Gallery-তে আগের মতোই আছে)
- [ ] Pause চাপলে থামে, Resume-এ আবার চলে; Cancel-এ থামে,
  পরে আবার চালালে বাকিগুলো ওঠে

## ৩. সময়সূচি ও নেট
- [ ] Schedule: Immediately / Daily / Every 2 days / Every 3 days /
  Weekly / Monthly বাছা যায়; Next backup আনুমানিক সময় দেখায়
- [ ] Network "Wi-Fi only" থাকলে মোবাইল ডাটায় ব্যাকআপ ওঠে না;
  Wi-Fi এলে নিজে থেকে শুরু হয় (বাদ যায় না, অপেক্ষা করে)
- [ ] "Mobile data only" বাছলে লাল সতর্কবার্তা আসে; Wi-Fi চালু থাকলে
  ব্যাকআপ অপেক্ষা করে, Wi-Fi বন্ধ করলে মোবাইল ডাটায় ওঠে
- [ ] "Only while charging" চালু থাকলে চার্জে না লাগালে scheduled
  ব্যাকআপ অপেক্ষা করে; চার্জে লাগালে চলে। "Back up now" চার্জ ছাড়াই চলে
- [ ] Immediately বেছে নতুন ছবি তুললে ~১৫ মিনিটের মধ্যে (অ্যাপ খোলা
  থাকলে আরও তাড়াতাড়ি) নিজে থেকে ব্যাকআপ হয়

## ৪. App kill / ফোন restart
- [ ] ব্যাকআপ চলার মাঝখানে অ্যাপ kill (recent থেকে সরিয়ে) করে আবার
  খুললে বাকি ফাইল পরে নিজে থেকে ওঠে, শেষ হওয়াগুলো আবার ওঠে না
- [ ] ফোন restart-এর পর scheduled ব্যাকআপ নিজে থেকে আবার পরিকল্পনায় থাকে
- [ ] বড় ভিডিও আপলোডের মাঝখানে নেট বন্ধ/চালু করলে retry/resume হয়;
  FLOOD_WAIT এলে countdown দেখায়

## ৫. HyperOS (Xiaomi)
- [ ] Settings-এর Auto Backup অংশে Battery/Autostart নির্দেশ ও বোতাম আছে
- [ ] Battery settings-এ TeleVault "No restrictions" করা যায়
- [ ] Autostart বোতামে Xiaomi-র autostart স্ক্রিন খোলে (না খুললে
  App settings খোলে), সেখানে TeleVault চালু করে দাও
- [ ] এগুলো না করলে ব্যাকআপ দেরি হতে পারে — অ্যাপে Last/Next সময়
  দেখে বোঝা যাবে

## ৬. বড় ফাইল: 1.9GB-র বেশি ভিডিও (split upload)
- [ ] 1.9GB-র বেশি একটা ভিডিও থাকলে Auto Backup-এ সেটা part-এ ভাগ হয়ে
  ওঠে (progress-এ "Part 1 of 2" জাতীয় লেখা; Telegram channel-এ
  ".part1-of-2" নামে আলাদা message)
- [ ] Gallery-তে বড় ভিডিওটা একটাই item, নিচে "2/2 parts" লেখা থাকে
- [ ] মাঝপথে অ্যাপ kill করলে পরে শুধু বাকি part ওঠে, শেষ part আবার নয়
- [ ] Gallery থেকে ভিডিওটায় চাপ দিলে সব part নামিয়ে জোড়া লেগে
  তারপর play হয়; জোড়া লাগা ফাইল হুবহু আসলটা (SHA-256 যাচাই হয়)
- [ ] ফোনে অত বড় ফাইল না থাকলে: এই পথ ছোট ফাইলে টেস্ট করার জন্য
  developer build-এ threshold কমানো যায়
  (`-PtelevaultSplitThresholdBytes=10485760` দিয়ে build করলে 10MB-র
  বেশি ফাইলই split হবে)। সাধারণ/CI build-এ এই override থাকে না,
  threshold সবসময় 1.9GB। চাইলে এমন test APK বানিয়ে দেওয়া যাবে।

## ৭. ব্যাকআপের আচরণ (নিশ্চিত নিয়ম)
- [ ] প্রথমবার সব ছবি-ভিডিও ওঠে; এরপর প্রতিবার শুধু নতুন বা বদলানো
  ফাইল ওঠে (incremental) — পুরোনোগুলো আবার ওঠে না
- [ ] একই ছবি নাম বদলে বা অন্য ফোল্ডারে কপি করে রাখলেও bytes আবার
  ওঠে না (hash দিয়ে চেনে); তবে ছবিটা ওই source ফোল্ডারেও দেখা যায়
  (Telegram-এর ভেতরেই copy হয়, নতুন করে আপলোড নয়)
- [ ] ফোন থেকে ছবি মুছলে Telegram-এর backup মোছে না — কখনোই
  auto-delete হয় না
- [ ] ছবি edit করে বদলে গেলে নতুন version হিসেবে ওঠে; পুরোনো
  version-টা ফোল্ডারে থেকে যায় (Gallery-তে দুটোই দেখা যাবে)

## ৮. Log out অবস্থা
- [ ] Log out করে "Back up now" দিলে crash না করে "log in" বার্তা আসে;
  আবার লগইন করলে ব্যাকআপ আবার চলে

## ৯. Account বদল (এখনো multi-account নয়)
- [ ] Log out করে অন্য Telegram account-এ লগইন করলে আগের account-এর
  ফোল্ডার/backup state দেখা যায় না; নতুন account-এর নিজের ফোল্ডার
  আসে। আগের account-এ ফিরলে তার ফোল্ডার আবার restore হয়, তবে
  backup আবার যাচাই হয়ে (dedup hash দিয়ে) চলবে — ফাইল দ্বিতীয়বার
  উঠবে না। একসঙ্গে অনেক account switch Phase 3-তে আসবে।

## ১০. 0.2.1 cleanup: জঞ্জাল ফোল্ডার (drawable-*) মোছা
আগের build app icon/resource ফোল্ডারও তুলে ফেলেছিল
(যেমন "drawable-hdpi-v4 (Photos)")। 0.2.1-এ এগুলো আর উঠবে না।
- [ ] নতুন APK update install করো (uninstall নয়)
- [ ] Folders ট্যাবে "drawable-hdpi-v4 (Photos)"-এর মতো জঞ্জাল
  ফোল্ডারগুলোতে Delete চাপো → confirmation-এ Delete দাও
  (Telegram channel-সহ স্থায়ীভাবে মুছবে)। একসঙ্গে অনেকগুলো delete
  দিলেও queue-তে একটা একটা করে হবে; Telegram 429/flood limit দিলে
  (যেমন "retry after 842") অ্যাপ countdown দেখিয়ে নিজে থেকেই পরে
  retry করবে — বারবার চাপতে হবে না, অ্যাপ বন্ধ করে খুললেও বাকি
  delete নিজে থেকে চলবে
- [ ] Settings → Auto Backup → "Folders to back up" তালিকায়
  drawable/mipmap/cache জাতীয় কোনো ফোল্ডার নেই; Camera/Screenshots/
  WhatsApp ইত্যাদি আসল ফোল্ডার সংখ্যাসহ আছে, tick দিয়ে বাছা যায়
- [ ] কোনো ফোল্ডার untick করে "Back up now" দিলে ওই ফোল্ডারের
  ফাইল ওঠে না; আবার tick করলে পরের run-এ ওঠে
- [ ] "Back up now" দিলে জঞ্জাল ফোল্ডার আর তৈরি হয় না, icon
  জাতীয় ছোট PNG ওঠে না; আসল ছবি-ভিডিও আগের মতোই ওঠে
- [ ] (ঐচ্ছিক) "Include very small photos" চালু করলে 10KB-র ছোট
  ছবিও তালিকা/ব্যাকআপে আসে; বন্ধ থাকলে আসে না
- [ ] Battery/Autostart/App settings বোতামগুলোর লেখা আর লম্বালম্বি
  ভাঙে না

## ১১. 0.2.1 Gallery: select/delete/rename/thumbnail/folder upload
- [ ] Gallery-তে ছবি/ভিডিও long-press করলে mark হয় (টিক চিহ্ন),
  উপরে action bar আসে; একাধিক mark করা যায়, Select all/Clear কাজ করে
- [ ] Delete: confirmation-এ "স্থায়ী, Trash এখনো নেই" স্পষ্ট লেখা;
  মুছলে Gallery ও Telegram দুটো থেকেই যায়; split ফাইল মুছলে সব part যায়
- [ ] Auto Backup করা ছবি Gallery থেকে মুছলে পরের backup-এ আবার ওঠে না
- [ ] Rename: নাম বদলালে Gallery-তে নতুন নাম; Refresh/rescan-এর পরও
  নতুন নামই থাকে (caption আপডেট হয়)
- [ ] Download/Share/Open/Details কাজ করে (Share = download হয়ে
  system share sheet; Telegram-এ সরাসরি forward/folder share Phase 3-তে); Details-এ নাম/আকার/তারিখ/
  ফোল্ডার দেখায়
- [ ] নতুন আপলোড করা ভিডিওর thumbnail Gallery-তে দেখায়, duration
  badge (▶ 1:23) থাকে; split (বড়) ভিডিওরও thumbnail থাকে
- [ ] পুরোনো ভিডিও: একবার Download করলে তারপর thumbnail এসে যায়
  (এরপর rescan-এও থাকে)
- [ ] Upload folder: All files access চায় → অনুমতি দিয়ে ফিরে এলে
  ফোল্ডার browse করা যায়; একটা ফোল্ডার বেছে "Upload this folder"
  দিলে subfolderসহ সব ফাইল একই নামের TeleVault ফোল্ডারে ওঠে,
  Details-এ subfolder path দেখায়; duplicate আবার ওঠে না
- [ ] Folders ট্যাবে প্রতিটি ফোল্ডারে Rename/Delete বোতাম স্পষ্ট আছে

## ১২. 0.2.2 fix: ভিডিও হারানো, ANR, streaming, picker
- [ ] Videos ট্যাবে আগের 68.4MB ভিডিও আর নতুন upload করা ভিডিও
  দুটোই দেখায় (All folders-এ); app বন্ধ করে আবার খুললেও থাকে,
  "No videos yet" ভুল করে আসে না (loading-এ "Loading your files…")
- [ ] নতুন ছোট ভিডিও Upload করলে "Uploaded and sent"-এর পরপরই
  Videos তালিকায় thumbnailসহ আসে; Refresh/rescan-এর পরও থাকে
- [ ] Upload চাপলে gallery-র মতো picker আসে: Photos/Videos আলাদা
  tab, thumbnail grid, tap করে select, সংখ্যা+আকার দেখায়,
  "Upload selected" কাজ করে; "Choose files / documents instead"
  দিয়ে আগের system picker-ও খোলে
- [ ] Upload folder: hidden (dot) ফোল্ডার দেখায় না; DCIM/Pictures/
  Movies/Download আগে আসে; phone storage root-এ "Upload this
  folder" বন্ধ থাকে (সতর্কবার্তা দেখায়); 200-র বেশি ফাইলের
  ফোল্ডারে সংখ্যাসহ confirmation চায়; কোনো "isn't responding" আসে না
- [ ] Upload শেষে উপরের কার্ড কয়েক সেকেন্ডে নিজে সরে যায়;
  "✕ Close" চাপলেও সরে; queue-তে আরও ফাইল থাকলে কার্ড থাকে
- [ ] Download না করা ভিডিওতে tap করলেই streaming play শুরু হয়
  (buffering ঘূর্ণি দেখাতে পারে), seek করা যায়, পেছনে download
  হয়; পুরো download হয়ে গেলে পরের বার সরাসরি local থেকে চলে
- [ ] Split (বড়) ভিডিওতে streaming নেই বলে স্পষ্ট লেখা থাকে,
  Download দিলে join হয়ে play হয়
- [ ] পুরোনো ভিডিওর thumbnail: ফোনে original থাকলে download
  ছাড়াই Gallery-তে thumbnail+duration এসে যায়

## ১৩. 0.2.2 full review + offline
- [ ] Offline (airplane mode) app খুললে Gallery/Folders তালিকা,
  thumbnail দেখায়; download করা ছবি/ভিডিও খোলে; offline banner আসে
- [ ] Auto Backup Pause করে app বন্ধ/খুললেও paused থাকে; Resume-এ চলে
- [ ] Backup চলার সময় manual upload cancel হয় না (আর উল্টোটাও না)
- [ ] নতুন app-এর তৈরি নতুন media folder নিজে থেকে backup হয় না;
  Settings-এ "new folder, tick to back up" দেখায়, tick করলে হয়
- [ ] ফোন থেকে মুছে ফেলা ফাইল backup queue-তে আটকে থাকে না
- [ ] বারবার fail হওয়া ফাইল থাকলে "Everything is backed up" মিথ্যা
  দেখায় না; Back up now দিলে আবার চেষ্টা করে
- [ ] Download মাঝপথে network গেলে অনন্ত spinner নয়, error আসে;
  download শেষে hash যাচাই হয়

## ফল জানানো
কোন ধাপে আটকালে Settings-এর Diagnostics screenshot পাঠাও
(গোপন তথ্য auto-hide করা থাকে)।

## 0.2.4 — ভিডিও কালো স্ক্রিন fix টেস্ট
- [ ] Videos ট্যাবে ছোট ভিডিও (WhatsApp) চাপ দিলে ছবিসহ play হয়, শুধু শব্দ নয়
- [ ] বড় ভিডিও (68 MB) চাপ দিলে streaming-এ ছবিসহ play শুরু হয়
- [ ] Player-এর নিচে codec লাইন (যেমন H.264 • 1920×1080) দেখায়
- [ ] Seek করলে ছবি আটকে থাকে না
