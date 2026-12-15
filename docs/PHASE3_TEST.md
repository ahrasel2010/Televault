# TeleVault Phase 3 — ফোন টেস্ট checklist (0.3.1-phase3)

Update install (uninstall/login লাগবে না)। প্রথম খোলায় পুরোনো login
থাকার কথা — TDLib directory rename হয়ে session বেঁচে থাকে। Login
চাইলে screenshot পাঠাও, এগিয়ো না।

## ১. Search
- [ ] Search ট্যাব: নামের অংশ লিখলে মিলে যাওয়া ফাইল আসে
- [ ] Folder chip, Photos/Videos/Files chip, তারিখ ও size filter কাজ করে
- [ ] ফলাফলে tap করলে ফাইল খোলে; long-press mark করে Trash/Share/Offline হয়
- [ ] Airplane mode-এও search চলে (offline index)

## ২. Dashboard (Settings)
- [ ] মোট GB, মোট ফাইল সংখ্যা ঠিক দেখায়
- [ ] Photos/Videos/Files আলাদা count+size, folder অনুযায়ী size
- [ ] Trash size, offline size, সবচেয়ে বড় ফাইল, এই মাসের upload
- [ ] ফোনের free space দেখায়

## ৩. Trash
- [ ] Gallery থেকে Delete -> "Move to Trash", ফাইল Gallery থেকে সরে
- [ ] Settings > Trash gallery-র মতো thumbnail grid: ছবি/ভিডিও (durationসহ),
      নাম ও বাকি দিন দেখা যায়; All/Photos/Videos/Files filter কাজ করে
- [ ] Trash-এ tap/long-press mark, Select all/Clear, একসঙ্গে Restore /
      Delete permanently হয়
- [ ] Restore করলে ফাইল আসল folder-এ ফিরে আসে
- [ ] আবার Trash করে Refresh/rescan — ফাইল Gallery-তে ফিরে আসে না
- [ ] Delete permanently (confirmationসহ) — Telegram থেকেও মোছে
- [ ] Split ফাইল Trash/restore/permanent delete — সব part একসঙ্গে
- [ ] Trashed ফাইল Auto Backup আবার upload করে না

## ৪. Album cover
- [ ] Folders > Cover: ছবি বেছে দিলে folder কার্ডে cover দেখায়
- [ ] Cover সরালে স্বয়ংক্রিয় প্রথম ছবি/কিছুই নয়
- [ ] Rescan-এর পর cover থাকে

## ৫. Multi-account
- [ ] Settings > Accounts: বর্তমান account Active দেখায়
- [ ] Add account: নিজের api_id/api_hash দিয়ে দ্বিতীয় account login হয়
- [ ] Switch করলে Gallery/folder ওই account-এরই দেখায়, আগেরটা নয়
- [ ] আবার main account-এ switch — login ছাড়াই ফিরে আসে, ফাইল অটুট
- [ ] "Backup here" দিয়ে backup target বদলানো যায়
- [ ] Remove account (main ছাড়া): local থেকে সরে, Telegram ফাইল থাকে
- [ ] এক account-এর Auto Backup অন্য account-এ upload করে না

## ৬. Share
- [ ] Gallery mark > Share to Telegram: contact খুঁজে পাঠালে বন্ধুর
      chat-এ ফাইল যায় (caption metadataসহ)
- [ ] Split ফাইল share — সব part পরপর যায়
- [ ] Folders > Share: invite link তৈরি, copy, revoke কাজ করে
- [ ] Member যোগ (view-only) — বন্ধু folder দেখতে পায়, upload পারে না
- [ ] Member যোগ (can upload) — বন্ধু upload করতে পারে
- [ ] Member remove — access কেটে যায়
- [ ] Shared folder কার্ডে "Shared" চিহ্ন

## ৭. Make available offline
- [ ] ফাইল offline করলে download হয়, airplane mode-এ খোলে
- [ ] Folder offline করলে সব ফাইল নামে, কার্ডে "Offline" চিহ্ন
- [ ] Offline বন্ধ করলে local copy মোছে, Telegram copy থাকে
- [ ] Dashboard-এ offline size মেলে

## ৮. Restore All
- [ ] Settings > Accounts > Restore index: progress দেখিয়ে শেষ হয়,
      folder/ফাইল তালিকা ঠিক থাকে
- [ ] Restore + download all (জায়গা থাকলে): সব ফাইল নামে

## ৯. Regression (Phase 2 ভাঙেনি তো)
- [ ] ভিডিও ছবিসহ streaming play (ছোট + বড়)
- [ ] Gallery upload picker, folder picker আগের মতো
- [ ] Auto Backup ছোট টেস্ট: নতুন ছবি উঠে, পুরোনো আবার ওঠে না
- [ ] Mark/Delete/Rename/Share (system) আগের মতো

## জানা সীমাবদ্ধতা
- Local file manager এই build-এ নেই (পরের ধাপে সিদ্ধান্ত হবে);
  folder upload আগের মতোই আছে।
- Auto Backup target account UI-তে active না থাকলে, অ্যাপ খোলা
  অবস্থায় backup অপেক্ষা করে; অ্যাপ বন্ধ থাকলে target account-এই চলে।
- Trash-এর ৩০ দিন পার হলে permanent delete অ্যাপ খোলার সময় হয়।
