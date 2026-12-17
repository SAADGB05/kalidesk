# KaliDesk — المراحل 1–2: طرفية proot + سطح مكتب XFCE (noVNC)

تطبيق أندرويد يشغّل Kali Linux (arm64) داخل مساحة التطبيق الخاصة بدون روت:
طرفية proot، وسطح مكتب XFCE عبر VNC/WebSocket على `127.0.0.1` فقط، داخل WebView.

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

## المرحلة 1: rootfs والطرفية

1. تختار ملف rootfs ‏(`*.tar.xz`) عبر منتقي الملفات (SAF) — لا أذونات تخزين.
2. يُنسخ الملف إلى مساحة التطبيق الخاصة مع شريط تقدّم.
3. Rust يفك ضغط xz ويستخرج tar (يتجاوز مجلد `kali-arm64/` العلوي، ويحوّل الروابط الصلبة
   إلى روابط رمزية لأن أندرويد يمنع `link(2)` في مساحة التطبيق).
4. يُثبّت proot القادم من حزم Termux في `<filesDir>/usr/...` (مع RUNPATH معدّل بـ patchelf).
5. زر **"الطرفية (proot)"** يفتح PTY حقيقياً ويشغّل
   `proot --link2symlink -0 --kill-on-exit -r <rootfs> -b /dev -b /proc -b /sys -b <tmp>:/tmp -b resolv.conf:/etc/resolv.conf -w /root /usr/bin/env -i … /bin/bash -l`
   ويعرضه في xterm.js داخل WebView.
6. **إصلاحات v0.1.2:**
   - حجم WebView: الحاوية في CSS صارت `position: fixed; inset: 0`، والطرفية لا ترسل `ready()`
     ولا تبدأ جلسة proot إلا بعد أن يصبح ارتفاع الحاوية > 40px وصفوف الطرفية ≥ 3
     (السبب السابق للشاشة السوداء: `container=411x0` و`rows=1`).
   - أُزيل `safeDrawingPadding()`/`imePadding()` المزدوج من شاشة الطرفية، والاعتماد على
     `adjustResize` في النشاط (targetSdk 28) بحيث يرفع النظام النافذة فوق لوحة المفاتيح.
   - أُزيلت استدعاءات `showSoftInput`/`evaluateJavascript` من مستمع اللمس (كانت تُغلق لوحة
     المفاتيح فور فتحها)؛ التركيز يحدث من `touchstart` داخل الصفحة، وزر **⌨** أعلى الشاشة
     يفتح لوحة المفاتيح عند الحاجة.
   - WebView يبقى دائماً داخل شجرة Compose (لا يُعاد إنشاؤه عند ظهور لوحة الخطأ)؛ لوحة
     الخطأ تُرسم فوقه فقط.
   - سجل `LAYOUT` يسجّل أبعاد العمود وWebView عند كل تغيير.

## المرحلة 2: سطح المكتب XFCE عبر noVNC

1. زر **"دخول"** في الشاشة الرئيسية يفتح سطح المكتب. أول مرة:
   - يفحص المساحة الحرة (يلزم ≥ 2.5GB) ويعرض المتاح.
   - يثبّت تلقائياً داخل rootfs: `xfce4 xfce4-terminal tigervnc-standalone-server
     tigervnc-common dbus dbus-x11 xauth x11-utils x11-xkb-utils xkb-data novnc
     fonts-dejavu-core xfonts-base` (و`websockify` عند الحاجة) مع شريط تقدّم ومرحلة
     وسطر حيّ من apt، ثم `apt-get clean` وعلامة `/root/.kalidesk-desktop`.
   - يمكن الرجوع للشاشة الرئيسية أثناء التثبيت؛ يكمل في الخلفية ويظهر تقدّمه هناك.
2. التشغيل:
   - كلمة مرور VNC عشوائية (14 حرفاً) تُحفظ في SharedPreferences الخاصة بالتطبيق،
     ويُولَّد `/root/.config/tigervnc/passwd` عبر `vncpasswd -f` ثم يُحذف الملف المؤقت.
   (وضع TigerVNC الجديد `~/.config/tigervnc` — مجلد `~/.vnc` القديم يسبب فشل الهجرة.)
   - `/root/.config/tigervnc/xstartup` يشغّل `dbus-launch --exit-with-session startxfce4` (أو `startxfce4`) مع `GLYCIN_DISABLE_SANDBOX=i-know-the-risks` (bwrap لا يعمل داخل proot).
   - `Xvnc :1 -geometry 1024x768 -depth 24 -SecurityTypes VncAuth -PasswordFile /root/.config/tigervnc/passwd -localhost -ac -nolisten tcp -rfbport 5901` ثم تشغيل `xstartup` يدوياً
   (تجنّباً لسكربت `vncserver` الذي يرفض العرض :1 بسبب عمليات Xvnc يتيمة)
     (X TigerVNC على 127.0.0.1:5901 فقط، VncAuth بكلمة مرور).
   - `websockify --web=/usr/share/novnc 127.0.0.1:6080 127.0.0.1:5901`
     (بديل: `/usr/share/novnc/utils/novnc_proxy`).
3. WebView يفتح `http://127.0.0.1:6080/vnc.html?autoconnect=1&resize=remote&reconnect=1&password=…`
   — cleartext مسموح فقط لـ `127.0.0.1`/`localhost` عبر `res/xml/network_security_config.xml`.
   - اللمس = نقرة/سحب (فأرة)، إصبعان = تمرير، قرص = تكبير/تصغير (إيماءات noVNC 1.6).
   - `resize=remote` يجعل دقة سطح المكتب بحجم WebView (خفيفة على Galaxy A03s).
   - زر **⌨** في الشريط العلوي يفتح لوحة مفاتيح أندرويد (`UI.rfb.focus()` + `showSoftInput`).
   - زر **"الطرفية"** يفتح طرفية proot كزر جانبي دون إيقاف سطح المكتب، و**"تحديث"** يعيد تحميل noVNC.
   - الرجوع أو إعادة المحاولة يوقف Xvnc وwebsockify ويقتل أي عملية متبقية (فحص `/proc/*/exe` داخل rootfs) ويمسح قفل `/tmp/.X1-lock` وملفات pid.
4. حالات الفشل تظهر كرسالة + زر إعادة المحاولة + عرض السجل (لا شاشة سوداء صامتة).

## الاختبار

1. ثبّت `app-debug.apk` على هاتف arm64.
2. **الطرفية:** "الطرفية (proot)" → يجب أن تظهر دعابة كالي و`root@localhost:~#`؛ اكتب `id`، `ls /`.
3. **سطح المكتب:** رجوع → "دخول" → انتظر شريط التثبيت (أول مرة فقط) ثم سطح مكتب XFCE.
   - المس سطح المكتب، افتح تطبيقاً (مثلاً Terminal من قائمة XFCE)، واكتب بلوحة المفاتيح.
   - جرّب: `id`، `apt-get update`، ثم استخدم زر "الطرفية" للعودة إلى proot.
4. إن ظهر خطأ: **عرض السجل** ← **نسخ** وأرسل السجل كاملاً.

## استكشاف الأخطاء

- زر **سجل** يعرض كل الأحداث بوسوم: `APP`، `WEBVIEW`، `CONSOLE`، `JS/I`، `JS/E`، `BRIDGE`،
  `NATIVE` (أمر proot ومخرجاته ورمز الخروج)، `LAYOUT` (أبعاد العمود/WebView)، `DESK`
  (سطور apt وVNC/websockify)، `IME` (فتح لوحة المفاتيح). زر **نسخ** ينسخ السجل كاملاً.
- `desk install`: يتطلب ≥ 2.5GB حرة؛ إن نقصت المساحة تظهر القيمة المتاحة والمطلوبة.
- إن فشل `vncserver`: ابحث في السجل عن `DESK`/`NATIVE` (`Xvnc`، `vncserver`، `passwd`).
  `Xvnc` يحتاج `/tmp/.X11-unix` (يُنشأ في السكربت) ولا نربط `/dev/shm` إلا إذا كان موجوداً على الجهاز.
- إن فشل `apt-get update` بالـ DNS: تحقق من `filesDir/resolv.conf`.
- إن ظهر `proot error: ptrace ...`: أضف `PROOT_NO_SECCOMP=1` في `rust/src/session.rs`.
- علامة اكتمال تثبيت سطح المكتب: `<rootfs>/root/.kalidesk-desktop`.

## حدود معروفة

- لا روت حقيقي: `nmap -sS`، `iptables`، `mount`، monitor mode لا تعمل.
- سطح المكتب يعمل داخل WebView؛ ملء الشاشة عبر زر noVNC غير مفعّل (`onShowCustomView` غير منفّذ).
- المراحل التالية: تثبيت أدوات كالي (3)، QEMU aarch64 TCG (4)، USB/wi-fi passthrough (5).
