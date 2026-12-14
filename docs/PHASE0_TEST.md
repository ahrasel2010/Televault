# Phase 0 — ফোনে টেস্ট checklist

APK: GitHub Actions artifact `televault-phase0-debug-arm64` থেকে নামিয়ে install করো।
api_id/api_hash আগে তৈরি রাখো (গাইড: `api-id-guide.md`) — চ্যাটে পাঠাবে না,
সরাসরি অ্যাপে বসাবে।

প্রতিটা ধাপে ফল লিখে রাখো; কোথাও আটকালে Diagnostics অংশের screenshot পাঠাও
(গোপন তথ্য auto-hide করা থাকে)।

## ১. সেটআপ ও লগইন
- [ ] অ্যাপ খুললে "Step 1: Your Telegram API keys" স্ক্রিন আসে
- [ ] ভুল api_hash দিলে পরিষ্কার error দেখায়
- [ ] ঠিক api_id/api_hash দিলে ফোন নম্বরের স্ক্রিন আসে
- [ ] ফোন নম্বর দিলে কোড আসে (Telegram অ্যাপে/SMS-এ), কোড বসালে লগইন হয়
- [ ] 2FA চালু থাকলে password স্ক্রিন আসে, ঠিক password-এ ঢোকে
- [ ] "Logged in" কার্ডে নিজের নাম ও Premium কিনা ঠিক দেখায়
- [ ] অ্যাপ বন্ধ করে আবার খুললে লগইন করা অবস্থাতেই থাকে (সেশন টিকে আছে)

## ২. Test channel
- [ ] "Test channel: TeleVault: Phase0 Test" দেখায়
- [ ] Telegram অ্যাপে গিয়ে দেখো সত্যিই একটা private channel তৈরি হয়েছে
      (username নেই, শুধু তুমি আছো)

## ৩. ছোট ফাইল আপলোড/ডাউনলোড
- [ ] ছোট একটা ছবি/ফাইল বেছে আপলোড করো — অগ্রগতি ও গতি দেখায়
- [ ] "Uploaded and sent" আসে; Telegram channel-এ ফাইলটা document হিসেবে দেখা যায়,
      caption-এ `MS1|name=...` লেখা থাকে
- [ ] "Download back and verify SHA-256" চাপলে শেষে
      "Verified: byte-for-byte identical" আসে

## ৪. বড় ফাইল + pause/resume (সবচেয়ে গুরুত্বপূর্ণ পরীক্ষা)
- [ ] বড় ফাইল (যত বড় পারো, যেমন 500MB–1.5GB ভিডিও) আপলোড শুরু করো
- [ ] মাঝপথে Pause → Resume: diagnostics-এ "already uploaded=..." কত দেখায় লিখে রাখো
      (resume সত্যিই মাঝখান থেকে শুরু হয় কিনা এটাই প্রমাণ)
- [ ] আপলোডের মাঝখানে অ্যাপ kill করে (recent থেকে সরিয়ে) আবার খুলে
      একই ফাইল আবার বেছে আপলোড দাও — কোথা থেকে শুরু হয় লিখে রাখো
- [ ] আপলোড ও ডাউনলোডের গতি (MB/s) লিখে রাখো
- [ ] শেষে SHA-256 verify মিলেছে কিনা দেখো

## ৫. লগআউট / reset
- [ ] Log out করলে সেশন বন্ধ হয়
- [ ] Reset setup করলে আবার Step 1 স্ক্রিন আসে

## ফল জানানো
কোন ধাপে কী হলো, গতি কত, resume-এ কত byte থেকে শুরু হলো — এগুলো জানালেই
Phase 0-র go/no-go সিদ্ধান্ত ও Phase 1-এর ডিজাইন ঠিক করা যাবে।
