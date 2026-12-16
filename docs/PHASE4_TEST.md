# TeleVault Phase 4 — ফোন টেস্ট (0.4.4-phase4)

0.4.4 fix: আসল কারণ ছিল biometric-এর পুরোনো fragment library — সব
system picker/permission launcher-ই "lower 16 bits for requestCode"
error-এ নীরবে ব্যর্থ হতো; fragment pin করে ঠিক করা হয়েছে। সঙ্গে
Vault/Gallery documents-এর জন্য অ্যাপের ভেতরের file browser (system
picker fallback হিসেবে আছে), transfer চলাকালীন idle auto-lock হবে
না, Settings খুলে রেখে গেলে auto-lock হবে, Recovery Key তৈরি/unlock-এ
progress, ভুল টাইপ করা Recovery Key-তে আলাদা বার্তা, move-out-এ
MediaStore fallback, Settings-এর দুই API form collapsed ও স্পষ্ট
শিরোনাম ("Current account's API keys" বনাম "Add a new Telegram
account")। টেস্ট: Add documents (in-app browser + system picker
দুটোই), Add photos/videos, move in/out, Trash restore/delete,
screenshot toggle, Immediately/1/5/15/Never (idle), Back সব স্ক্রিনে,
Recovery regenerate, decoy, fingerprint, Files tab, Gallery/Search/
Folders/Settings, Trash grid/share/offline/multi-account।

0.4.3 fix: Vault **Add documents** picker HyperOS-এ খুলবে (আগে "Could not open the file picker" আসত আর Vault lock হয়ে যেত)। Picker cancel/ব্যর্থ হলেও Vault unlock থাকবে। Auto-lock-এ **Immediately** অপশন (অন্য tab/background-এ গেলেই lock, picker খোলা থাকলে নয়)। Unlocked Vault-এর **Recovery Key** বোতামে Settings-এর সবার উপরে Recovery Key কার্ড (current PIN দিয়ে নতুন key)। Add photos, Add videos, Add documents — তিনটাই আলাদা করে টেস্ট: খোলে কিনা, বাছাই, cancel করে একই স্ক্রিনে ফেরা।

0.4.1 fix: Vault-এর সব স্ক্রিনে **← Back** বোতাম + ফোনের back gesture (unlocked থেকে back = lock করে Gallery-তে ফেরা; Trash/selection থেকে back আগে সেটাই বন্ধ করে)। Recovery Key: setup-এ Step 2 হিসেবে বাধ্যতামূলক dialog, unlock স্ক্রিনে **Forgot PIN? Use Recovery Key** বোতাম, Vault Settings → **Recovery Key** অংশে current PIN দিয়ে নতুন key তৈরি (পুরোনো বাতিল) — 0.4.0-তে key কখনো দেখাই হয়নি, তাই আগে Settings থেকে নতুন key বানিয়ে লিখে রাখো। Documents picker
থেকে ফিরলে Vault unlock থাকবে। Files tab-এর header compact (⋮ menu-তে
sort/hidden/new folder/download/refresh), ছবি/ভিডিও thumbnail দেখাবে,
scroll করলে search সরে যাবে। Full audit fix: setup double-tap guard,
manifest tombstone/merge/dirty-retry, PIN/recovery rotation sync, decoy
recovery unlock, wrong-PIN delay+intruder count persistent, fingerprint
key cancel-এ নষ্ট হবে না, delete সৎ message, file manager symlink/
overwrite-atomic/case-rename/state-saveable।

একটা করে ধাপ করো, প্রতিটার পর ফল জানাও (screenshot দিলে ভালো)।
**আসল দরকারি ফাইল দিয়ে প্রথমে টেস্ট কোরো না** — আগে কপি/টেস্ট ফাইল।

## ০. Install
1. CI artifact নামিয়ে update হিসেবে install করো (uninstall নয়)।
2. অ্যাপ খুলে দেখো পুরোনো login, Gallery, folder সব আগের মতো আছে।
3. নিচে/উপরে tab: Gallery, Search, Folders, **Vault**, **Files**, Settings।

## ১. Vault তৈরি
1. Vault tab → PIN দাও (কমপক্ষে ৪ ডিজিট), confirm করো → Create Vault।
2. **Recovery Key লিখে রাখো** (কাগজে/নিরাপদ জায়গায়; screenshot নয় —
   Vault স্ক্রিনে screenshot বন্ধ থাকার কথা, চেষ্টা করে দেখো)।
3. "I saved the Recovery Key" tick দিয়ে Done।

## ২. ছবি ঢোকানো
1. Vault → Add photos/videos → একটা টেস্ট ছবি বেছে দাও।
2. Upload শেষ হলে ছবি Photos tab-এ thumbnailসহ দেখা উচিত।
3. ফোনের Gallery-তে গিয়ে দেখো ওই ছবিটা **মুছে গেছে** কিনা।
4. Vault-এ ছবিটায় tap করে বড় করে দেখো।

## ৩. ভিডিও ও document
1. একটা ছোট ভিডিও ঢোকাও → Videos tab → tap → ছবিসহ চলা উচিত।
2. একটা PDF/document ঢোকাও → Documents tab → Open document।

## ৪. Lock/unlock
1. Lock বোতাম → ভুল PIN দাও → "Wrong PIN" আসা উচিত।
2. ঠিক PIN দিয়ে unlock।
3. অ্যাপ থেকে বেরিয়ে (home) আবার ঢোকো → Vault locked থাকা উচিত।
4. Settings (Vault-এর) → fingerprint চালু করে lock/unlock টেস্ট।
5. Forgot PIN → Recovery Key দিয়ে unlock → নতুন PIN বসাও।

## ৫. Gallery থেকে Vault
1. Gallery-তে একটা টেস্ট ফাইল long-press mark → **Move to Vault**।
   (আগে Vault unlock করে রাখতে হবে।)
2. ফাইলটা Gallery তালিকা থেকে সরে Vault-এ যাওয়া উচিত।

## ৬. বের করা (Move out)
1. Vault-এ টেস্ট ছবি mark → Move out।
2. ছবি আগের জায়গায় (বা Pictures/TeleVault-এ) ফিরেছে কিনা দেখো,
   Vault থেকে সরে গেছে কিনা দেখো।

## ৭. Vault Trash
1. একটা ফাইল mark → Trash → Trash বোতামে গিয়ে দেখো (দিন বাকি লেখা)।
2. Restore করো। আবার Trash করে Delete permanently টেস্ট (টেস্ট ফাইলেই)।

## ৮. Decoy
1. Vault Settings → Decoy PIN বসিয়ে Create decoy Vault।
2. Lock করে decoy PIN দাও → খালি Vault খুলবে, আসল ফাইল দেখা যাবে না।
3. Lock করে আসল PIN দাও → আসল ফাইল ফিরবে।

## ৯. Intruder selfie (ঐচ্ছিক)
1. Vault Settings → Intruder selfie চালু করো (camera permission দাও)।
2. Lock করে পরপর ৩ বার ভুল PIN দাও।
3. আসল PIN-এ unlock → Settings → View intruder photos।

## ১০. Dashboard
1. Vault locked অবস্থায় Settings → Storage: Vault-এর কোনো সারি থাকবে না।
2. Vault unlock করে Settings-এ ফিরলে "Private Vault (encrypted)" সারি
   ও আকার দেখা উচিত। (Decoy unlock-এ দেখাবে না।)

## ১১. Files tab (file manager)
1. Files tab → All files access চাইলে Settings থেকে অনুমতি দাও।
2. Download folder-এ ঢোকো, search/sort টেস্ট করো।
3. একটা টেস্ট ফাইল long-press → Copy → অন্য folder-এ Paste।
4. Rename, new folder, Properties, Delete (টেস্ট ফাইল) টেস্ট।
5. একটা ফাইল mark → Upload → TeleVault folder বেছে দাও → Gallery-তে
   উঠেছে কিনা দেখো।
6. "Download TeleVault file here" দিয়ে একটা ফাইল নামিয়ে দেখো।
7. একটা টেস্ট ফাইল Upload → "Move into Vault" (Vault unlock থাকতে হবে)
   → ফাইলটা phone থেকে মুছে Vault-এ গেছে কিনা দেখো।

## ১২. পুরোনো ফিচার regression
1. Gallery ছবি/ভিডিও খোলে কিনা, Search, Trash, Dashboard আগের মতো কিনা।
2. একটা সাধারণ upload + download টেস্ট।
3. Auto Backup settings আগের মতো আছে কিনা (চালু করার দরকার নেই)।

## জানা সীমাবদ্ধতা
- Vault ভিডিও আগে encrypted blob নামিয়ে তারপর decrypt-stream হয়
  (network streaming decrypt নয়); বড় ভিডিওতে অপেক্ষা লাগতে পারে।
- PIN + Recovery Key দুটোই হারালে Vault আর খুলবে না।
- Document অন্য অ্যাপে খুললে সেই অ্যাপ নিজের কপি রাখতে পারে।
- Manifest channel থেকে মুছে ফেললে নতুন ফোনে তালিকা ফিরবে না।

