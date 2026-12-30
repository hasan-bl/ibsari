# Hexagon (HTP) — ما جرّبناه، ولماذا توقفنا

الجهاز: هاتف حسن، Snapdragon، أندرويد 16 (targetSdk 36). التطبيق `com.hasanbelal.ibsari`.
الهدف كان تشغيل النموذج على معالج Hexagon NPU بدل CPU.

**الخلاصة: الطريق مسدود على هذا الجهاز من داخل تطبيق عادي. لا روت، ولا التفاف.**

## المحاولات بالترتيب

### 0.1.4 — تضمين مكتبات Hexagon وفحص الجهاز
ضمّنّا `libggml-hexagon.so` و`libggml-htp-v73/v75/v79.so` داخل الحزمة، وطلبنا من ggml سرد الأجهزة.
النتيجة: `be=CPU`، والتطبيق يعمل. وفي السجل:
```
ggml_backend_load_best: failed to enumerate /system/bin/: Permission denied
```
أي أن أول محاولة تحميل تذهب إلى مسار التنفيذ `/system/bin/`، وهو ممنوع على التطبيقات.

### 0.1.5 — محاولة تحميل Hexagon كإضافة dl
النتيجة: صفر أجهزة، والتطبيق توقف عن العمل.
```
loadall devs=0
failed to find ggml_backend_init in .../libggml-hexagon.so
```
السبب: `libggml-hexagon.so` في إصدار llama.cpp هذا لا يصدّر `ggml_backend_init`، بل
`ggml_backend_hexagon_reg` و`ggml_backend_is_hexagon`. فمحمّل الإضافات يرفضه.
والسبب الثاني: `ggml_backend_load_all()` الافتراضي يفحص مسار التنفيذ، لا مجلد مكتبات التطبيق.

### 0.1.6 — النموذج خارج الحزمة
أُخرج النموذج من الـAPK (363 → 40.5 ميغا). لكن الحزمة حملت **ملف `libibsari.so` نفسه من 0.1.5**
بدون إعادة ترجمة، فبقيت `devs=0`:
```
after load_all devs=0
```
هذا خطأ بناء لا خطأ Hexagon. عولج في 0.1.7 بأربعة فحوص إلزامية في `build.sh`.

### 0.1.7 — التحميل الصريح لمجلد مكتبات التطبيق + استدعاء دالة التسجيل بأنفسنا
`ggml_backend_load_all_from_path(nativeLibraryDir)` ثم `dlopen(libggml-hexagon.so)` و
`dlsym("ggml_backend_hexagon_reg")` واستدعاؤها وتسجيل الناتج.
النتيجة: CPU يعمل بشكل سليم (٢١ إطاراً، `devs=1`، `be=CPU`)، ومحاولة Hexagon وصلت أبعد من أي مرة:
```
hex dlopen ok
ggml-hex: Loading driver libcdsprpc.so
ggml-hex: failed to load libcdsprpc.so: dlopen failed: library "libcdsprpc.so" not found
hex reg returned NULL (htpdrv_init failed)
hex not registered, skipping session probe
```
`libcdsprpc.so` هي مكتبة كوالكوم لمشغّل CDSP. التحميل بالاسم يفشل لأن نطاق روابط التطبيق
لا يبحث في `/vendor/lib64`.

### 0.1.8 — تجربة المسار الكامل
جرّبنا `dlopen` بالمسار الكامل على `/vendor/lib64/libcdsprpc.so` و`/vendor/lib64/hw/` و
`/system/lib64/` و`/vendor/lib/`، مع `stat` وسرد `/vendor/lib64`. النتيجة القاطعة:
```
rpc stat /vendor/lib64/libcdsprpc.so ok size=467608
rpc dlopen /vendor/lib64/libcdsprpc.so fail: ... is not accessible for the namespace "clns-10"
hex reg returned NULL (htpdrv_init failed)
```
الملف **موجود** (467,608 بايت)، لكن النظام يمنع تحميله لأن `/vendor/lib64` ليس ضمن المسارات
المتاحة لنطاق التطبيق (`clns-10`). هذا قيد **linker namespace** في أندرويد، يُفرض من النظام
ولا يتأثر بصلاحيات الملف ولا بكود التطبيق.

## لماذا لا حل بكود عادي

1. مكتبات `/vendor` تُحمَّل للتطبيقات فقط إذا كانت مسجّلة في `/vendor/etc/public.libraries.txt`،
   و`libcdsprpc.so` ليست مسجّلة.
2. `LD_LIBRARY_PATH` و`dlopen` بمسار كامل لا يتجاوزان الـnamespace.
3. الطرق التي تتجاوز ذلك تحتاج إمّا روت، أو توقيع النظام، أو مكتبة يوفّرها المصنّع بواجهة مسموحة.

## البديل الرسمي لو أردنا المتابعة لاحقاً

QNN SDK من كوالكوم (`libQnnHtp.so` و`libQnnHtpV73Skel.so`) — تُوزَّع كجزء من التطبيق، وهي
الطريق الذي تسلكه مشاريع مثل MLC. تحتاج تنزيل SDK بحساب مطوّر، وبناء backend مختلف، وقياساً
مستقلاً. لم يُجرَّب، ولم يُقرَّر.

## الحالة في الكود

محاولات Hexagon موجودة في `app/jni/ibsari_jni.cpp` خلف مفتاح بناء:
`#define IBSARI_HEX_PROBE 0`.
مطفأة، فلا فحص معالج ولا تأخير عند الإقلاع. لتشغيلها على جهاز يسمح بذلك: غيّرها إلى 1 وأعد البناء.

## قياسات CPU المرجعية (من جهاز حسن)

| النسخة | الإطارات | المقاس | total وسيط | pre وسيط |
|---|---|---|---|---|
| 0.1.3 | 21 | 800×600 | 4971 ms | 2945 ms |
| 0.1.4 | 18 | 800×600 | 5123 ms | 3537 ms |
| 0.1.7 | 21 | 800×600 | 5083 ms | 3322 ms |
