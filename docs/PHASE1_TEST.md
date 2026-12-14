# Phase 1 — ফোনে টেস্ট checklist

APK: GitHub Actions artifact `televault-phase1-debug-arm64` থেকে নামিয়ে install করো
(Phase 0 অ্যাপের ওপরেই install হবে, ডাটা থাকবে)।

## ১. লগইন
- [ ] Secrets বসানো build হলে: শুধু ফোন নম্বর + কোডে লগইন (api বসাতে হয় না)
- [ ] Secrets ছাড়া build হলে: আগের মতো নিজের api বসানোর স্ক্রিন আসে
- [ ] Settings-এ API credentials-এর উৎস ঠিক দেখায় (built-in / your own)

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
