# Phase 1 — ফোনে টেস্ট checklist

APK: GitHub Actions artifact `televault-phase1-debug-arm64` থেকে নামিয়ে install করো
(Phase 0 অ্যাপের ওপরেই install হবে, ডাটা থাকবে)।

## ১. Setup wizard ও লগইন (public build)
- [ ] প্রথমবার খুললে বাংলা/English setup wizard আসে (ধাপ ১/৩), ভাষা বদলানো যায়
- [ ] ধাপ ২-তে "my.telegram.org খুলুন" বোতামে browser-এ সাইট খোলে;
  App title / Short name copy বোতামে copy হয়
- [ ] ধাপ ৩-তে api_id/api_hash paste করা যায়; ভুল দিলে পরিষ্কার error,
  ঠিক দিলে ফোন নম্বরের স্ক্রিন আসে (আগে থেকে key থাকলে "ইতিমধ্যে আছে" পথ)
- [ ] ফোন নম্বর + কোডে লগইন হয়; অ্যাপ আবার খুললে লগইন থাকে
- [ ] Settings-এ API credentials: "your own" দেখায়; api_hash কাউকে
  না দেওয়ার সতর্কতা wizard-এ আছে

## ২. ফোল্ডার ও Registry
- [ ] প্রথম লগইনে "My Files" ফোল্ডার নিজে তৈরি হয়; Phase0 Test ফোল্ডারও দেখা যায়
- [ ] Telegram অ্যাপে "TeleVault Registry" নামে private channel তৈরি হয়েছে
- [ ] নতুন ফোল্ডার তৈরি করলে Telegram-এ একই নামে private channel হয়
- [ ] ফোল্ডার rename করলে channel-এর নামও বদলায়
- [ ] ফোল্ডার delete করলে channel মুছে যায় (সতর্কতা দেখায়)
- [ ] অ্যাপের ডাটা মুছে (Clear data) আবার লগইন করলে সব ফোল্ডার Registry থেকে ফিরে আসে

## ৩. আপলোড
- [ ] একসাথে কয়েকটা ছবি/ভিডিও/ফাইল বেছে ফোল্ডারে আপলোড হয় (queue একে একে)
- [ ] অগ্রগতি, গতি, pause/resume/cancel কাজ করে; FLOOD_WAIT এলে countdown দেখায়
- [ ] আপলোড শেষে ফাইল Gallery-তে আসে; Telegram channel-এ document + MS1 caption থাকে

## ৪. Smart Gallery
- [ ] Photos / Videos / Files আলাদা ট্যাবে থাকে, মেশে না
- [ ] তারিখ অনুযায়ী গ্রুপ হয়ে সাজানো; ফোল্ডার filter কাজ করে
- [ ] ছবির thumbnail দেখা যায়; ছবিতে চাপ দিলে বড় করে দেখা যায়
- [ ] ভিডিও download করে অ্যাপের ভেতরেই চলে; দৈর্ঘ্য দেখায়
- [ ] ফাইল (PDF ইত্যাদি) download করে অন্য অ্যাপে খোলে
- [ ] Refresh/rescan চাপলে channel থেকে index আবার তৈরি হয়

## ফল জানানো
কোন ধাপে আটকালে Settings-এর Diagnostics screenshot পাঠাও
(গোপন তথ্য auto-hide করা থাকে)।
