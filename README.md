# KaliDesk — المرحلة 1: طرفية proot

تطبيق أندرويد يشغّل Kali Linux (arm64) داخل طرفية بدون روت، عبر `proot`.

## ما تفعله المرحلة 1

1. تختار ملف rootfs ‏(`*.tar.xz`، مثلاً `kali-nethunter-rootfs-nano-arm64.tar.xz` من
   `https://kali.download/nethunter-images/current/rootfs/`) عبر منتقي الملفات (SAF) — لا أذونات تخزين.
2. يُنسخ الملف إلى مساحة التطبيق الخاصة مع شريط تقدّم.
3. Rust يفك ضغط xz ويستخرج tar (مع تجاوز مجلد `kali-arm64/` العلوي، وتحويل الروابط الصلبة
   إلى روابط رمزية لأن أندرويد يمنع `link(2)` في مساحة التطبيق).
4. يُثبّت proot القادم من حزم Termux في `<filesDir>/usr/...` (مع RUNPATH معدّل بـ patchelf).
5. "دخول" يفتح PTY حقيقياً ويشغّل `proot --link2symlink -0 -r <rootfs> … /bin/bash -l`
   ويعرضه في xterm.js داخل WebView.

## البناء

- **CI (الموصى به):** ادفع المستودع إلى GitHub وشغّل `.github/workflows/android.yml`.
  الناتج: `kalidesk-debug-apk` في Artifacts.
- **محلياً على حاسوب:**
  ```bash
  sudo apt-get install -y patchelf python3
  cargo install cargo-ndk --locked
  rustup target add aarch64-linux-android
  python3 scripts/fetch-termux-proot.py
  bash scripts/fetch-xterm.sh
  (cd rust && cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release)
  gradle :app:assembleDebug      # Gradle 8.9+، JDK 17، NDK مثبّت عبر ANDROID_NDK_HOME
  ```

## الاختبار

1. ثبّت `app-debug.apk` على هاتف arm64.
2. نزّل `kali-nethunter-rootfs-nano-arm64.tar.xz` (170MB) أو `minimal` (120MB) على الهاتف.
3. افتح التطبيق → "اختيار ملف النظام" → اختر الملف → انتظر النسخ والاستخراج.
4. اضغط "دخول" → يجب أن تظهر دعابة كالي و`root@localhost:~#`.
5. جرّب: `id` (يجب `uid=0`)، `cat /etc/os-release`، `ls /`، `apt-get update`، `vim`, `htop`.

## استكشاف الأخطاء

- لمس شاشة الطرفية يعطيها التركيز ويفتح لوحة المفاتيح. شريط الأزرار (Ctrl/Alt/Esc/Tab/الأسهم) يبقى فوق لوحة المفاتيح.
- زر **سجل** أعلى الطرفية (أو "سجل التشخيص" في الشاشة الرئيسية) يعرض كل الأحداث:

  `APP` أحداث التطبيق والجلسة، `WEBVIEW` تحميل الصفحة والأخطاء، `CONSOLE` مخرجات console،
  `JS/I` `JS/E` سجلات term.js وأخطاء JavaScript، `BRIDGE` حركة البيانات في الاتجاهين مع المتغير `resize`،
  `TOUCH` نتيجة التركيز عند اللمس، `NATIVE` سطر أوامر proot وبيئته وأول مخرجاته ورمز خروجه.

  زر **نسخ** ينسخ السجل كاملاً للحافظة.
- إن فشل تحميل واجهة الطرفية أو لم تستجب خلال 7 ثوانٍ تظهر شاشة خطأ مع زر إعادة المحاولة بدل شاشة سوداء.
- إن ماتت جلسة proot تظهر لافتة "انتهت الجلسة" مع رمز الخروج وزر إعادة المحاولة.
- إن ظهر `proot error: ptrace ...` أو تجمّد على جهاز معيّن: أضف `PROOT_NO_SECCOMP=1` في
  `rust/src/session.rs` (مصفوفة `envs`).
- إن فشل `apt-get update` بالـ DNS: تحقق من `filesDir/resolv.conf`.

## حدود معروفة (مرحلة 1)

- لا روت حقيقي: `nmap -sS`، `iptables`، `mount`، monitor mode لا تعمل.
- QT/QEMU/سطح المكتب في مرحلة لاحقة.
