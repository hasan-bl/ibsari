# إبصاري

تطبيق أندرويد للوصف المستمر بالعربية، يعمل بلا إنترنت. شاشة واحدة وزر واحد: اضغط ليبدأ الوصف،
واضغط مرة ثانية ليوقف. ضغطة مطوّلة تسمعك آخر زمن إطار والمتوسط وعدد الإطارات وحالة إرسال السجل.

- المحرك: llama.cpp مع نموذج LFM2.5-VL-450M (نص + رؤية)، على المعالج (CPU).
- النموذجان (٣٢٢ ميغا) ما عادوا جوّا التطبيق: يُنزَّلان مرة واحدة عند أول تشغيل من إصدار
  [`model-v1`](../../releases/tag/model-v1)، ويتحققان ببصمة sha256، ويبقيان على الجهاز بعد كل تحديث.
- الحزمة: `com.hasanbelal.ibsari`.

## بنية المشروع

```
app/AndroidManifest.xml                  المانيفست (الحزمة، الأذونات، النشاط الوحيد)
app/src/com/hasanbelal/ibsari/
    MainActivity.java                    الشاشة، الكاميرا، حلقة الوصف، النطق، القياسات
    ModelStore.java                      تنزيل النموذج القابل للاستكمال والتحقق ببصمة
    Trace.java                           إرسال سجل مختصر إلى مسار التقارير
app/jni/ibsari_jni.cpp                   غلاف JNI فوق llama.cpp + mtmd، ومسبار Hexagon
build.sh                                 البناء الكامل بلا Gradle
VERSIONS.md                              كل إصدار: رقم النسخة، بصمة الملف، ملاحظاته
```

## البناء

لا يستعمل المشروع Gradle. يحتاج:

- JDK 17
- Android SDK: `build-tools;36.0.0` و`platforms;android-36`
- NDK r27c أو أحدث
- llama.cpp release `b13810` بنسختيه: `bin-android-arm64` (CPU) و`bin-android-arm64-snapdragon`
  (مكتبات Hexagon)

```bash
export ANDROID_HOME=/path/to/sdk NDK=/path/to/ndk LLAMA_DIR=/path/to/plain LLAMA_HEX_DIR=/path/to/snapdragon
export VERSION=0.1.7 VERSION_CODE=8
export KEYSTORE=/path/to/release.jks KS_PASS=... KS_ALIAS=ibsari
./build.sh
```

`build.sh` يفشل عمداً إذا لم تطابق مكتبة `libibsari.so` داخل الـAPK البناء الطازج، أو إذا لم تصدّر
٩ دوال JNI. هذا الفحص أُضيف بعد خطأ حقيقي: نسخة 0.1.0 شُحنت بمكتبة قديمة بلا دالة `nativeInitStats`،
فكان التطبيق يقول «تعذر تجهيز المحرك» رغم أن النموذج حُمِّل بنجاح.

## ملاحظات تقنية

- مكتبات `libggml-hexagon.so` و`libggml-htp-v*.so` مضمّنة للتجربة على معالج Hexagon، لكنها لا تُفعّل
  تلقائياً: الملف لا يصدّر `ggml_backend_init` الذي يطلبه محمّل الإضافات، فيُسجَّل بنداء دالته
  `ggml_backend_hexagon_reg` بعد `dlopen`.
- تحميل المكاتب داخل تطبيق أندرويد يحتاج المسار الصريح `ggml_backend_load_all_from_path(nativeLibraryDir)`؛
  المسح الافتراضي لا يجد شيئاً داخل العملية.
- كل المكتبات محاذاة 16 كيلوبايت، والـAPK ينجح في `zipalign -c -P 16`.

## مفتاح التوقيع

مفتاح الإصدار **ليس** في هذا المستودع، ولا يجوز رفعه. بدونه لا يمكن إصدار تحديث يركب فوق نسخة مثبّتة.
