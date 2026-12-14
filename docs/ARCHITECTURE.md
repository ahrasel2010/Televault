# TeleVault — Architecture নোট

Package: `app.televault` · Kotlin + Jetpack Compose · TDLib (MTProto)

## Layer

- `core/` — pure logic (hash, caption metadata, redaction, speed, diagnostics)।
  Android/TDLib নির্ভরতা নেই, পুরোটা unit-testable।
- `data/` — গোপন তথ্য সংরক্ষণ (Keystore AES-256-GCM)।
  Phase 1-এ Room index/queue এখানে আসবে।
- `td/` — TDLib wrapper ও repository। TDLib type এই layer-এর বাইরে যাবে না,
  যাতে UI/gallery/vault TDLib বদলালেও অটুট থাকে।
- `ui/` — Compose স্ক্রিন + ViewModel (StateFlow)।

## ভবিষ্যৎ ফিচারের জায়গা (ব্যবহারকারীর নির্দেশ, ২০২৬-১২-১৪)

এখন বানানো হচ্ছে না; architecture-এ জায়গা রাখা আছে:

### Phase 2 — Auto Backup সময়সূচি
সব ছবি-ভিডিওর Auto Backup-এ সময়সূচি বাছার অপশন থাকবে:
**সঙ্গে সঙ্গে / প্রতিদিন / ২ দিন পরপর / ৩ দিন পরপর / সাপ্তাহিক / মাসিক**,
সঙ্গে চার্জে থাকলে ও Wi-Fi শর্ত। বাস্তবায়ন: WorkManager periodic work
(interval = বাছাই করা সময়সূচি, constraints = charging/unmetered),
MediaStore scan + hash dedup, queue Room-এ স্থায়ী। Phase 0-র upload
পথ (preliminary upload → pause/resume → send) এই queue-তেই পুনঃব্যবহার হবে।

### Phase 4 — পূর্ণ Vault (আড়াল/Aaral-এর মতো)
অ্যাপের ভেতরে আলাদা Vault ট্যাব: PIN + fingerprint unlock, Decoy PIN,
Recovery Key, Photos/Videos/Documents আলাদা। ফাইল Telegram-এ ওঠার
আগেই client-side এনক্রিপ্ট (AES-256-GCM chunked, Argon2id PIN KDF —
Aaral-এ প্রমাণিত পথ); Telegram-এ শুধু এনক্রিপ্ট করা blob, আসল নামও
লুকানো। Vault-এর channel আলাদা, registry-তে চিহ্নিত থাকবে যাতে
সাধারণ gallery/search-এ vault ফাইল কখনো না মেশে।
