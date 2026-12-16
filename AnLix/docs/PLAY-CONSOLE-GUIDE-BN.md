# Play Console গাইড (বাংলা) — AnLix 2.0

এই গাইডটি ধাপে ধাপে অনুসরণ করলে নতুন অ্যাপ Play Store-এ প্রকাশ করা যাবে।
Play Console-এর নিজস্ব লগইন ও 2FA আপনার অ্যাকাউন্টে করতে হবে — সেটি শুধু আপনি করতে পারবেন।

---

## ০. আগে থেকে যা তৈরি আছে

| বিষয় | মান |
|---|---|
| Package name | `com.anlix.shell` |
| Version | 2.0.0 (versionCode 1) |
| আপলোড ফাইল | `C:\Users\udoym\MobileLinux-Signing\artifacts\AnLix-2.0.0.aab` |
| Sideload APK | `C:\Users\udoym\MobileLinux-Signing\artifacts\AnLix-2.0.0.apk` |
| Upload keystore | `C:\Users\udoym\MobileLinux-Signing\mobilelinux-release.jks` (2.0 upload key, rebrand-এ rotate হয়নি) |
| Certificate SHA-256 | `CF:A9:3A:96:07:C0:37:DE:4A:57:F3:1C:46:88:28:6B:96:78:15:76:EC:C0:ED:05:17:55:5C:5B:05:F6:06:EE` |
| Privacy policy | `docs/privacy-policy.html` (host করার নিয়ম নিচে) |

**গুরুত্বপূর্ণ:** `mobilelinux-release.jks` ও `credentials.env` কখনো GitHub, Drive বা
কারো সাথে শেয়ার করবেন না। এগুলো repo-র বাইরে আছে; ব্যাকআপ ছাড়া ফাইল দুটো হারাবেন না।

---

## ১. নতুন অ্যাপ তৈরি

1. [Play Console](https://play.google.com/console) → **Create app**।
2. App name: **AnLix: Ubuntu 24.04 ARM64** (২৫ অক্ষর, ৩০-এর মধ্যে)।
3. Default language: **English (United States)** (পরে Bangla listing যোগ করা যাবে)।
4. App or game: **App**। Free or paid: **Free**।
5. Declarations-এ দুটি চেকবক্স টিক দিন → **Create app**।

---

## ২. App content (বাধ্যতামূলক ফর্ম)

বাম মেনুতে **Policy → App content** খুলে সব ফর্ম পূরণ করুন:

- **Privacy policy**: `https://udoymistry2024.github.io/MobileLinux/privacy-policy.html`
  (কীভাবে host করবেন — নিচে ধাপ ৭)
- **Ads**: No, my app does not contain ads.
- **App access**: All functionality is available without special access / login.
- **Content rating**: Utility / Productivity / Communication → questionnaire-এ
  violence, sex, drugs, gambling, profanity — সব **No**। Rating সাধারণত Everyone/PEGI 3 আসবে।
- **Target audience**: **13+**; "Is your app designed for children?" → **No**।
- **Data safety**:
  - Does your app collect or share required user data? → **No**
  - Data collected: **None**; Data shared: **None**
  - Ad ID ব্যবহার হয় না → **No advertising ID**
  - Data deletion: app uninstall করলে সব app data মুছে যায়; workspace export করার সুবিধা আছে।
- **News app**: No
- **Government app**: No
- **Financial features**: No
- **Health**: No
- **Foreground service**: ব্যবহার হয় — "long-running Linux environment / terminal sessions"।

---

## ৩. Store listing

**নাম:** `AnLix: Ubuntu 24.04 ARM64`

**Short description (ঠিক ৮০ অক্ষর):**
```
Real Ubuntu 24.04 ARM64 terminal, code IDE, XFCE desktop and Jupyter on Android.
```

**Full description (কপি করুন):**
```
AnLix turns your Android phone into a real Ubuntu 24.04 LTS ARM64 computer — no root required.

• REAL LINUX — Ubuntu 24.04 ARM64 userland runs locally on your device via PRoot. Rooted phones can use chroot instead.
• TERMINAL — Multi-session terminal with a tmux-like sidebar, 40+ extra keys, full UTF-8 support (Bangla, CJK, emoji), and background sessions that survive switching apps.
• CODE IDE — Ace editor with file tree, integrated terminal, Python kernel, and .mle extensions protected by a permission gate.
• XFCE DESKTOP — Full XFCE4 desktop over TigerVNC, bound to 127.0.0.1:5901 (loopback only).
• JUPYTER — JupyterLab and Notebook on 127.0.0.1:8888 (loopback only, no password).
• PACKAGE STORE — One-tap installation of git, Python, Node.js, Java, databases, and 380+ tools from official Ubuntu repositories.
• STORAGE — Full phone/SD-card access when the user grants all-files access, with an app-private workspace fallback and Storage Access Framework import/export.
• OPEN SOURCE — Apache License 2.0.

REQUIREMENTS
• ARM64 (arm64-v8a) Android 8.0 or newer.
• About 5 GB of free storage for the initial Ubuntu setup.
• Internet connection for package downloads.

PRIVACY
No analytics, no ads, no telemetry. The Linux environment runs entirely on your device.
VNC and Jupyter listen only on loopback (127.0.0.1) and are not reachable from the network.

NOTES
This is a local Linux environment, not a remote server. Some desktop applications may be limited on mobile; a keyboard and mouse are recommended for desktop mode.
```

**Bangla listing (ঐচ্ছিক, ভাষা Bangla যোগ করে):**
- Short: `আপনার Android ফোনে আসল Ubuntu 24.04 ARM64 টার্মিনাল, কোড IDE, ডেস্কটপ ও Jupyter।`
- Full: উপরের ইংরেজি বর্ণনার বাংলা অনুবাদ ব্যবহার করুন।

**Graphics (Play-তে বাধ্যতামূলক):**

| ফাইল | সাইজ | কোথায় |
|---|---|---|
| App icon | 512×512 PNG | `MobileLinux-Signing\play-assets\icon-512.png` |
| Feature graphic | 1024×500 PNG | `MobileLinux-Signing\play-assets\feature-1024x500.png` |
| Phone screenshots | কমপক্ষে ২টি (সর্বোচ্চ ৮) | আপনি ফোন থেকে তুলুন (নিচে ধাপ ৬) |

---

## ৪. Signing (Play App Signing)

AnLix-এর জন্য নতুন key নয় — আগের 2.0 upload key (`mobilelinux-release.jks`,
alias `mobilelinux`) সবসময়ের মতোই ব্যবহার হবে। নতুন Play অ্যাপে Play App
Signing **বাধ্যতামূলক**। প্রথম AAB আপলোডের সময়:

1. **Use Google Play App Signing** বেছে নিন — Google নিজে app signing key তৈরি ও সংরক্ষণ করবে।
2. আমাদের `mobilelinux-release.jks` হবে আপনার **upload key** — AAB ইতিমধ্যে এই key দিয়ে signed।
3. Play Console-এর App signing পেজে দেখানো upload certificate-এর SHA-256
   উপরের টেবিলের সাথে মিললেই upload key সঠিক। Certificate-এর DN-এ এখনো
   `CN=MobileLinux` দেখাবে — key rotate না করায় এটি প্রত্যাশিত; অ্যাপের
   user-visible নাম/package সম্পূর্ণ AnLix।

⚠️ **Sideload ও Play-এর signature আলাদা হবে।** এক channel থেকে আরেকটায় গেলে
আগে workspace export → uninstall → নতুন version install → import করতে হবে।
একই signature চাইলে PEPK দিয়ে এই keystore-কে app signing key হিসেবে আপলোড করা যায়
(advanced; Play Console-এর encrypted key সহ)। সাধারণ ব্যবহারে Google-managed key-ই ভালো।

Upload key হারালে: Play Console → **Test and release → Setup → App signing → Request upload key reset**।
নতুন keystore বানিয়ে আবার AAB আপলোড করা যাবে; app আপডেট বন্ধ হবে না।

---

## ৫. AAB আপলোড ও টেস্ট

1. **Test and release → Testing → Internal testing → Create new release**।
2. `AnLix-2.0.0.aab` আপলোড করুন।
3. Release notes দিন, e.g. `AnLix 2.0 — new AnLix identity and package (com.anlix.shell), same 2.0 upload key. MobileLinux users can export their workspace and import it here.`
4. আপনার নিজের email tester হিসেবে যোগ করে link নিয়ে ফোনে install করে দেখুন।
5. এরপর **Closed testing** → **Production**।
6. নতুন personal developer account হলে Play নিয়ম অনুযায়ী production-এর আগে
   12 tester দিয়ে 14 দিন closed testing লাগতে পারে — Play Console নিজেই দেখাবে।

---

## ৬. Screenshots কীভাবে নেবেন

1. ফোনে Play থেকে নয়, সরাসরি `AnLix-2.0.0.apk` install করুন।
2. Setup শেষ করে কয়েকটি screenshot নিন:
   - Terminal-এ `uname -a` / `python3 --version` (prompt `ubuntu@anlix`)
   - Session sidebar সহ multi-session terminal
   - Code IDE-এ একটি ফাইল খোলা অবস্থায়
   - XFCE Desktop
   - Jupyter Notebook
   - Package Store
3. Power + Volume Down দিয়ে screenshot নিন। কমপক্ষে ২টি (ভালো হয় ৪–৬টি)।
4. Play Console → Store listing → Phone screenshots-এ আপলোড করুন।

---

## ৭. Privacy policy host করা

`docs/privacy-policy.html` ফাইলটি repo-তে আছে। GitHub Pages চালু করুন:

1. GitHub → আপনার repo → **Settings → Pages**।
2. **Source: Deploy from a branch** → Branch: **main** (আপনার repo-র default branch, প্রয়োজনে `master`) → Folder: **/docs** → Save।
3. কয়েক মিনিট পর URL: `https://udoymistry2024.github.io/MobileLinux/privacy-policy.html`
4. এই URL Play Console → App content → Privacy policy-তে দিন।

(URL-এ আপনার GitHub username/repo অনুযায়ী সামান্য পার্থক্য হতে পারে। এখনো
repo-র নাম `MobileLinux`; repo rename/push পরের ধাপে হবে — URL ততক্ষণ একই থাকবে।)

---

## ৮. পুরোনো অ্যাপ deprecate করা

1. পুরোনো MobileLinux 1.x এবং পুরোনো 2.0 (`com.mobilelinux.shell`) listing-এর
   Play Console page → **Publishing overview** → **Unpublish**।
   (Delete করবেন না — পুরোনো install করা ব্যবহারকারীদের অ্যাপ চলতে থাকবে।)
2. পুরোনো listing-এর description-এ যোগ করুন:
   `This app has been replaced by "AnLix: Ubuntu 24.04 ARM64" (package com.anlix.shell). Please install the new app, use Settings → Export workspace in this app, then Import in AnLix.`
3. নতুন listing-এ পুরোনো ব্যবহারকারীদের migration নির্দেশনা দিন (Settings → Export/Import)।

---

## ৯. যা শুধু আপনি করতে পারবেন

- Play Console-এ লগইন ও 2FA
- AAB আপলোড ও release rollout
- ফোন থেকে আসল screenshots
- পুরোনো 1.x অ্যাপে Export patch (পুরোনো সোর্স নেই)
- চাইলে GitHub Actions secrets (`ML_KEYSTORE_BASE64` ইত্যাদি) সেট করা

---

## ১০. চূড়ান্ত চেকলিস্ট

- [ ] নতুন অ্যাপ তৈরি (**AnLix: Ubuntu 24.04 ARM64**, `com.anlix.shell` আলাদা listing)
- [ ] App content ফর্ম সব পূরণ
- [ ] Privacy policy URL live
- [ ] Icon 512 (নতুন AnLix লোগো), feature graphic 1024×500 আপলোড
- [ ] কমপক্ষে ২টি screenshot আপলোড (prompt `ubuntu@anlix`)
- [ ] AAB আপলোড + Play App Signing চালু (একই 2.0 upload key)
- [ ] Internal testing-এ install করে smoke test (launcher নাম/লোগো, notification, workspace)
- [ ] Closed/Production rollout
- [ ] পুরোনো listing unpublish + migration note
- [ ] Keystore + credentials.env-এর ২টি backup (USB + password manager)
