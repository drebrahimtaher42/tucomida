# TuComida POS — Android App (Capacitor)

تطبيق أندرويد خفيف مبني بـ **Capacitor** يجمع شاشات **الكاشير** و**الأونر** لتوكوميدا في APK واحد، ويفتح مباشرة النظام اللايف `https://tucomida-pos.web.app`. أي تعديل أو تحديث يتعمل على موقع توكوميدا بيوصل للتطبيق فوراً **من غير ما تحتاج تبني APK جديد**.

- **اسم التطبيق:** TuComida POS
- **Package ID:** `food.tucomida.pos`
- **User Agent:** `TuComidaApp/<version>` (الرقم من `package.json`)
- **دعم الطابعة الحرارية البلوتوث (Xprinter 58mm BLE):** مدمج بشكل أصلي (Native Android BLE Bridge) متوافق مع `bt-printer.js` في شاشة الكاشير.
- **الطباعة وتحميل الملفات:** أي أمر `window.print()` يفتح نافذة الطباعة في أندرويد (أو حفظ PDF)، وأي ملف (Excel/CSV/JSON) بيتحفظ مباشرة في مجلد `Downloads`.
- **روابط واتساب والاتصال:** أي رابط خارجي (`wa.me`, `tel:`, `mailto:`) بيفتح تلقائياً في التطبيق المناسب على الموبايل.
- **شاشة عدم اتصال:** عند انقطاع الإنترنت تظهر شاشة أوفلاين أنيقة بهوية توكوميدا مع زر إعادة المحاولة أو تبديل الدور.

---

## تحميل الـ APK من GitHub Actions

الـ APK بيتبني أوتوماتيكياً مع كل push على فرع `main` (أو يدوياً من زر Run workflow):

1. افتح الـ repo على GitHub ← تاب **Actions** ← **Android APK** ← أحدث run عليه علامة ✅.
2. انزل لآخر الصفحة لقسم **Artifacts** ← دوس على `TuComidaPOS-<version>-build<N>-*.apk` لتحميل ملف الـ zip.
3. فك الضغط: هتلاقي ملف `.apk` جاهز للتثبيت.

*(يتم الاحتفاظ بالملف لمدة 30 يوم على GitHub.)*

---

## التثبيت على موبايل أو تابلت أندرويد

1. انقل ملف الـ `.apk` للجهاز (USB أو Google Drive أو تليجرام — تجنب واتساب لأنه أحياناً يغيّر الامتداد).
2. افتحه من تطبيق **Files** وفعّل «السماح بالتثبيت من هذا المصدر» إذا طلب.
3. لو ظهر تحذير Play Protect اضغط **Install anyway** (طبيعي لأن التطبيق مش منشور على Google Play).
4. افتح **TuComida POS** واختر **الكاشير** أو **الأونر**. التطبيق يتذكر اختيارك تلقائياً في المرات القادمة، مع زر **«تبديل الدور»** في شاشة تسجيل الدخول.

---

## التوقيع الدائم (Release Keystore — اختياري ومُوصى به)

بدون Secrets، الـ workflow بيبني **Debug APK** شغال وجاهز للتثبيت والتجربة فوراً.  
لو عايز تبني **Release APK** موقّع بمفتاحك الخاص بحيث كل تحديث يتثبت فوق النسخة القديمة من غير ما تمسح التطبيق أو تفقد تسجيل الدخول:

1. أنشئ مفتاح keystore مرة واحدة (على جهازك بعد تثبيت Java JDK):
   ```bash
   keytool -genkey -v -keystore tucomida-pos.keystore -alias tucomida-pos -keyalg RSA -keysize 2048 -validity 10000
   ```
2. حوّله إلى Base64:
   - على Windows PowerShell:
     ```powershell
     [Convert]::ToBase64String([IO.File]::ReadAllBytes("tucomida-pos.keystore")) | Set-Clipboard
     ```
   - على Linux/macOS:
     ```bash
     base64 -w 0 tucomida-pos.keystore
     ```
3. أضف الـ 4 Secrets دول في GitHub ← **Settings ← Secrets and variables ← Actions ← New repository secret**:

| الاسم | القيمة |
|---|---|
| `TUCOMIDA_KEYSTORE_BASE64` | النص الـ Base64 الناتج من ملف الـ keystore |
| `TUCOMIDA_KEYSTORE_PASSWORD` | كلمة مرور الـ keystore |
| `TUCOMIDA_KEY_ALIAS` | `tucomida-pos` |
| `TUCOMIDA_KEY_PASSWORD` | نفس كلمة المرور |

> **مهم:** احتفظ بنسخة احتياطية آمنة من ملف `tucomida-pos.keystore` وكلمة المرور خارج الـ repo (الملف متجاهَل في `.gitignore`).

---

## أماكن الملفات لو احتجت تعدّل التطبيق

| الغرض | الملف |
|---|---|
| عنوان البورتال، الـ appId، الـ user agent | `capacitor.config.ts` |
| رقم النسخة (`versionName`) | `package.json` ← `version` |
| شاشة اختيار الكاشير / الأونر | `www/index.html` |
| شاشة عدم الاتصال بالنت | `www/offline.html` |
| الكود الأصلي للأندرويد (الرجوع، البلوتوث، الطباعة، التحميل) | `android/app/src/main/java/food/tucomida/pos/` |
| توليد الأيقونة والـ splash | `python scripts/make-assets.py` ثم `npm run assets` |

بعد أي تعديل في `capacitor.config.ts` أو `www/` شغّل:
```bash
npm run sync
```
