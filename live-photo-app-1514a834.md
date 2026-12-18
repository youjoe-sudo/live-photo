# تطبيق Live Photo لأندرويد — الفكرة كاملة وإزاي يتبني

ده ملف واحد فيه كل حاجة: التطبيق بيعمل إيه، و Motion Photo بيشتغل إزاي من جوه، والاختيارات التقنية، وشكل الريبو، وملف GitHub Actions اللي بيبني الـAPK ببلاش، وخطوات التركيب على الفون، وإيه اللي ممكن يبوظ.

الهدف: تطبيق كاميرا بسيط بيصور Live Photo بنفس طريقة الآيفون (فيديو قصير + صورة، وتختار انت الفريم اللي يبقى الغلاف) ويحفظها Motion Photo JPEG بتتشغل في Google Photos و Samsung Gallery. والبناء كله على GitHub من غير Android Studio.

---

## 1. التطبيق بيعمل إيه

شاشة كاميرا عادية فيها زرار تصوير. لما تدوس:

1. يبدأ يسجل فيديو قصير (افتراضيًا ٣ ثواني: ١.٥ قبل الضغطة و ١.٥ بعدها).
2. في نفس اللحظة ياخد صورة ثابتة بالجودة الكاملة لو الجهاز سامح، ولو مش سامح بياخد فريم من الفيديو نفسه.
3. يفتحلك شاشة اختيار الفريم: بتسحب على شريط (slider) وبتشوف الفريمات، وتختار الفريم اللي يبقى الصورة الثابتة.
4. يبني ملف واحد: صورة JPEG وفي آخرها الفيديو ملزوق، ومعاها الـXMP اللي بيقول للجاليري إن ده Motion Photo وفين الفيديو.
5. يحفظه في الاستوديو باسم منتهي بـ `MP.jpg`.

النتيجة: صورة عادية في الجاليري، ولما تدوس مطوّل عليها أو تفتحها في Google Photos بتلعب الفيديو بالصوت.

## 2. اللي مش هيعمله في النسخة الأولى

- مش هيعمل زوم ولا HDR ولا Night mode. الكاميرا هتشتغل بإعداداتها الافتراضية.
- مش هيدعم Ultra HDR ولا Gain Map. صورة SDR عادية.
- مش هيسجل 4K. 1080p للفيديو، والصورة الثابتة على قد ما الجهاز يسمح.
- مش هيبقى فيه معرض جوه التطبيق ولا مشاركة ولا تعديل. تصور وتحفظ وخلاص.
- مش هيعمل مونتاج للفيديو. الفيديو زي ما اتسجل بالظبط.
- مش هيشتغل على أندرويد أقدم من 10 (API 29). ده مقصود، هيشرح تحت ليه.
- مش هيتنشر على Play Store. APK debug تتركبه بإيدك.

---

## 3. Motion Photo بيشتغل إزاي (أهم جزء في الملف)

الجزء ده هو اللي بيحدد إذا كان التطبيق هيشتغل ولا هيطلع صور عادية. لو غلطت في أي حاجة هنا، الجاليري هتشوف صورة JPEG سليمة وتتجاهل الفيديو بصمت، ومفيش error هيظهرلك.

### 3.1 ملف واحد، مش ملفين

Motion Photo = ملف JPEG واحد، وفي آخره بايتات MP4 ملزوقة (concatenated). مفيش أي فاصل ولا header بينهم. آخر بايت في الصورة هو أول بايت في الفيديو.

```
[ SOI ][ APP0 ][ APP1 (XMP) ][ باقي segments الصورة ][ بيانات JPEG ][ EOI ][ MP4 كامل ]
                                                                  ↑
                                                          من هنا الفيديو
```

عشان كده أي حد بيعمل قص للملف من الآخر بيفصل الفيديو. والقارئ بيعرف مكانه من الـXMP اللي جوه الصورة، مش من اسم ملف تاني.

**الفرق عن iPhone:** الآيفون مش بيعمل كده. Live Photo عند آبل ملفين منفصلين (HEIC/JPG + MOV) ومتربطين بـUUID واحد: الصورة فيها `apple-fi:AssetIdentifier` والفيديو فيه `com.apple.quicktime.content.identifier` بنفس القيمة. عشان كده لو نسخت صورة Live Photo من آيفون لأندرويد، بتوصل صورة ساكنة لوحدها. إحنا مش بنقلد ده، إحنا بنعمل فورمات جوجل لأن ده اللي Google Photos و Samsung Gallery بيقروا.

### 3.2 الـXMP: هو اللي بيقول "ده Motion Photo"

الـXMP عبارة عن بلوك XML بيتحط جوه الصورة في segment اسمه APP1 (نفس المكان اللي بيتحط فيه أي XMP). العنوان اللي بيبدأ بيه الـsegment:

```
http://ns.adobe.com/xap/1.0/\0
```

وبعده XML عادي. الفورمات الرسمي (Motion Photo 1.0 من جوجل) بيستخدم تلات namespaces:

| prefix | namespace URI | بيعمل إيه |
|---|---|---|
| `Camera` (في ملفات البيكسل اسمه `GCamera`) | `http://ns.google.com/photos/1.0/camera/` | يقول إن ده Motion Photo وإصداره |
| `Container` | `http://ns.google.com/photos/1.0/container/` | فيه `Directory` اللي بيسرد مكونات الملف |
| `Item` | `http://ns.google.com/photos/1.0/container/item/` | وصف كل مكوّن: نوعه ودلالته وطوله |

ملاحظة مهمة: اسم الـprefix مش مهم، اللي مهم هو الـURI. `Camera:` و `GCamera:` بيشاوروا على نفس الحاجة.

الحقول الأساسية:

| الحقل | النوع | معناه |
|---|---|---|
| `Camera:MotionPhoto` | Integer | `1` = اعتبرها Motion Photo. `0` أو سالب = صورة عادية حتى لو فيه فيديو ملزوق |
| `Camera:MotionPhotoVersion` | Integer | إصدار الفورمات، القيمة الحالية `1` |
| `Camera:MotionPhotoPresentationTimestampUs` | Long | توقيت الفريم في الفيديو (بالميكروثانية) اللي بيمثل الصورة الثابتة. `-1` = مش محدد |
| `Container:Directory` → `rdf:Seq` → `rdf:li` | Structs | عنصر أول `Item:Semantic="Primary"` و `Item:Mime="image/jpeg"`، وعنصر تاني `Item:Semantic="MotionPhoto"` و `Item:Mime="video/mp4"` و `Item:Length` = طول الفيديو بالبايت |

شكل الـXMP اللي هنكتبه (ده اللي بيتحط في APP1 بالظبط):

```xml
<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LivePhoto/1.0">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
    xmlns:Container="http://ns.google.com/photos/1.0/container/"
    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
    GCamera:MotionPhoto="1"
    GCamera:MotionPhotoVersion="1"
    GCamera:MotionPhotoPresentationTimestampUs="1500000"
    GCamera:MicroVideo="1"
    GCamera:MicroVideoVersion="1"
    GCamera:MicroVideoOffset="9876543"
    GCamera:MicroVideoPresentationTimestampUs="1500000">
   <Container:Directory>
    <rdf:Seq>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0"/>
     </rdf:li>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="9876543"/>
     </rdf:li>
    </rdf:Seq>
   </Container:Directory>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
```

### 3.3 إزاي القارئ بيلاقي الفيديو

فيه طريقتين، والملفات الحقيقية من البيكسل بتكتب الاتنين مع بعض:

1. **الطريقة الحديثة (Motion Photo 1.0):** بيقرأ `Item:Length` بتاع عنصر الفيديو. الفيديو هو آخر حاجة في الملف، فبيبدأ من `حجم الملف − Item:Length`. الطريقة دي مش بتتأثر لو حصل أي تغيير في حجم الصورة، لأنها بتحسب من الآخر.
2. **الطريقة القديمة (MicroVideo V1):** `GCamera:MicroVideoOffset` = عدد البايتات من آخر الملف لبداية الفيديو. بما إن الفيديو آخر حاجة، القيمة دي بتساوي طول الفيديو بالظبط.

الفورمات الرسمي بيقول إن حقول `MicroVideo*` اتشالت ومفروض القارئات الجديدة تتجاهلها. لكن في الواقع فيه تطبيقات وجاليريهات قديمة لسه بتقراها، والبيكسل نفسه لسه بيكتبها. عشان كده **هنكتب الاتنين**: لو القارئ حديث هيقرا `Container:Directory`، ولو قديم هيلاقي `MicroVideoOffset`. تكلفتها كام بايت في الـXMP ومفيش ضرر.

حاجة مهمة: عشان الـ`MicroVideoOffset` بتتحسب من الآخر، لازم الـXMP يتحط في الصورة **قبل** ما تلزق الفيديو، وطول الفيديو لازم يكون معروف ساعتها. الترتيب: صورة → احسب طول الفيديو → ابني الـXMP → احقن الـXMP في الصورة → الزق الفيديو في الآخر.

### 3.4 اسم الملف مش تفصيلة

الفورمات بيحدد pattern للاسم:

```
^([^\s\/\\][^\/\\]*MP)\.(JPG|jpg|JPEG|jpeg|HEIC|heic|AVIF|avif)$
```

يعني الاسم لازم ينتهي بـ `MP` قبل الامتداد. مثال: `LIVE_20261218_153012MP.jpg`. الفورمات بيقول صريح إن القارئ ممكن يتجاهل الـXMP أو الفيديو أو محتواه لو الاسم مش متوافق. عشان كده الكود بيسمّي كل ملف بـ`MP` في الآخر، وده مش قابل للنقاش.

### 3.5 الفريم اللي بيبقى الغلاف

فيه حقلين بيمثلوا نفس الحكاية من ناحيتين:

- الصورة الثابتة نفسها (الـJPEG) هي اللي بتظهر في الجاليري كصورة.
- `MotionPhotoPresentationTimestampUs` بيقول للجاليري أنهي فريم في الفيديو بيقابل الصورة دي، فبيبدأ العرض من عنده.

يعني اختيار الفريم بيتم بطريقتين مع بعض:

- لو اختار الفريم الافتراضي (الصورة اللي اتاخدت بالكاميرا): الصورة الثابتة تفضل بجودتها الكاملة، والتوقيت بيتحدد على أقرب فريم في الفيديو للحظة الضغط.
- لو سحب واختار فريم تاني من الفيديو: بنستخرج الفريم ده بـ`MediaMetadataRetriever` ونستخدمه هو نفسه كصورة JPEG، والتوقيت بيبقى توقيت الفريم ده. كده اللي هيشوفه في الجاليري هو الفريم اللي اختاره، مش حاجة تانية.

### 3.6 ليه بنحقن الـXMP بإيدينا

مفيش API في أندرويد بتكتب Motion Photo. `ExifInterface` بيقرا XMP لكن الكتابة بتاعة الـXMP فيها سلوك مش مضمون عبر الإصدارات. الحقن المباشر لـsegment APP1 حاجة صغيرة ومفهومة وبتشتغل على كل الإصدارات: بتقرا بايتات الصورة، بتدور على أول segment مش APP0/APP1، وبتزق segment جديد فيه الـXMP. الكود في القسم 6.

---

## 4. الاختيارات التقنية وليه

### Kotlin
لغة أندرويد الرسمية، وأقصر وأوضح من Java في شغل الـcallbacks والـcoroutines اللي التطبيق ده كله معتمد عليها (تصوير → معالجة → حفظ، كله async).

### CameraX مش Camera2
Camera2 هي الـAPI الأصلية وبتديك تحكم كامل، بس فيها شغل كتير على كل جهاز لوحده. CameraX بتغلف فوقها وبتديك:
- `PreviewView` جاهز للعرض.
- `VideoCapture` + `Recorder` بيسجلوا MP4 (H.264 + AAC) من غير ما تلمس MediaRecorder ولا MediaCodec.
- `ImageCapture` بيطلع JPEG بجودة الكاميرا الكاملة.
- إدارة الـlifecycle والـrotation واختلاف الأجهزة.

النسخة المستقرة الحالية `1.5.2` (ديسمبر ٢٠٢٥). المهم إن من `1.5.1` بقى ممكن تربط `Preview` + `ImageCapture` + `VideoCapture` مع بعض. لكن ده مضمون على أجهزة hardware level `LIMITED` أو أعلى. الأجهزة القديمة `LEGACY` مش هتقبل التلاتة، وساعتها CameraX بيرمي exception وقت الـbinding. عشان كده الكود بيحاول يربط التلاتة، ولو فشل بيرجع لطريقة أبسط (فيديو بس + استخراج الفريم منه). أي جهاز بيقبل `Preview` + `VideoCapture` من غير مشاكل.

### Views + XML مش Compose
ده اختيار مقصود لتقليل احتمالات فشل البناء. Compose بيجيب معاه compose-compiler plugin مربوط بإصدار Kotlin، وأي عدم توافق بينهم بيوقف الـbuild برسالة مش واضحة. الشاشات هنا بسيطة (معاينة كاميرا + زرار + slider)، و`PreviewView` أصلاً View، فمفيش داعي لـCompose. النتيجة: build أسرع، APK أصغر، وملفات Gradle أقصر.

### MediaMetadataRetriever لاختيار الفريم
موجود في النظام من غير أي مكتبة. بيطلع `Bitmap` من أي توقيت في الـMP4. لتقليل استهلاك الذاكرة في شريط الاختيار بنستخدم `getScaledFrameAtTime` (API 27+) بعرض صغير للـthumbnails، وبنجيب الفريم النهائي بالحجم الكامل بـ`getFrameAtTime(us, OPTION_CLOSEST)`.

### حقن الـXMP بإيدينا
مفيش مكتبة رسمية بتعمل Motion Photo، والاعتماد على `ExifInterface` في كتابة XMP فيه مخاطرة. الحقن المباشر في APP1 بيدينا تحكم كامل في البايتات، وهو الجزء اللي لو غلط فيه حرف واحد الملف كله بيبقى صورة عادية.

### MediaStore للحفظ
من أندرويد 10، الحفظ الصح إنك تكتب في `MediaStore` مش في مسار على الـstorage. من غير أي permission للتخزين، والملف بيتعمله index فورًا فالاستوديو والجاليري بيشوفوه على طول. `IS_PENDING` بيمنع أي تطبيق تاني يشوف الملف نص كتابة.

### إصدارات مثبتة ومتوافقة مع بعض

| الحاجة | الإصدار | السبب |
|---|---|---|
| JDK | 17 | المطلوب لـAGP 8.13 |
| Gradle | 8.13 | الحد الأدنى والمفضل لـAGP 8.13 |
| Android Gradle Plugin | 8.13.0 | بيدعم لحد API 36.1 |
| Kotlin | 2.1.20 | متوافق مع AGP 8.13 |
| compileSdk / targetSdk | 36 | |
| minSdk | 29 | أندرويد 10، عشان MediaStore من غير legacy permissions |
| CameraX | 1.5.2 | فيها ربط ImageCapture+VideoCapture وفيها إصلاح crash على أندرويد 17 |

الأرقام دي متوافقة مع بعض ومتأكد منها. لو حبيت تحدثها بعدين، خدها من صفحة إصدارات AGP وصفحة إصدارات CameraX على developer.android.com، ومتغيرش AGP من غير ما تتأكد من إصدار Gradle المطلوب معاه.

---

## 5. شكل الريبو، ملف ملف

```
live-photo/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
├── .gitignore
├── .github/
│   └── workflows/
│       └── build-apk.yml
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/hamoudi/livephoto/
        │   ├── MainActivity.kt
        │   ├── CaptureController.kt
        │   ├── CoverPickerActivity.kt
        │   ├── FrameExtractor.kt
        │   ├── MotionPhotoWriter.kt
        │   └── MediaStoreSaver.kt
        └── res/
            ├── layout/activity_main.xml
            ├── layout/activity_cover_picker.xml
            ├── values/strings.xml
            └── values/themes.xml
```

| الملف | بيعمل إيه |
|---|---|
| `settings.gradle.kts` | اسم المشروع ومستودعات الـplugins والـdependencies (google + mavenCentral) |
| `build.gradle.kts` (الجذر) | بس بيعلن إصدارات الـplugins، مفيش كود |
| `gradle.properties` | `android.useAndroidX=true` وإعدادات الذاكرة للـbuild |
| `.gitignore` | `build/` و `.gradle/` و `local.properties` |
| `.github/workflows/build-apk.yml` | اللي بيبني الـAPK على GitHub (القسم 7) |
| `app/build.gradle.kts` | إعدادات الموديول: SDK levels، الـdependencies، buildTypes |
| `app/src/main/AndroidManifest.xml` | صلاحية الكاميرا والميكروفون، وتسجيل الشاشتين |
| `MainActivity.kt` | شاشة الكاميرا: preview + زرار التصوير + بدء التسجيل والالتقاط |
| `CaptureController.kt` | ربط الـuse cases، ومحاولة ImageCapture+VideoCapture والرجوع للخطة الب |
| `CoverPickerActivity.kt` | شريط اختيار الفريم + معاينة + زرار حفظ |
| `FrameExtractor.kt` | استخراج فريم من الـMP4 بـ`MediaMetadataRetriever` (thumbnails وللفريم النهائي) |
| `MotionPhotoWriter.kt` | بناء الـXMP + حقنه في الـJPEG + لزق الـMP4 + التحقق من النتيجة |
| `MediaStoreSaver.kt` | الكتابة في `MediaStore` باسم منتهي بـ`MP.jpg` مع `IS_PENDING` |
| `res/layout/activity_main.xml` | `PreviewView` + زرار دائري + مؤشر تسجيل |
| `res/layout/activity_cover_picker.xml` | `ImageView` للمعاينة + `SeekBar` + زرارين (حفظ / رجوع) |
| `res/values/strings.xml` | كل النصوص، عربي |
| `res/values/themes.xml` | ثيم بسيط بدون ActionBar |

---

## 6. الأجزاء الحرجة بالكود

الأربع أجزاء دول هما اللي لو غلطوا التطبيق بيطلع صور عادية. الباقي (شاشات، أزرار) عادي.

### 6.1 بناء الـXMP

```kotlin
object MotionPhotoWriter {

    fun buildXmp(videoLength: Long, presentationUs: Long): String = """
<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LivePhoto/1.0">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
    xmlns:Container="http://ns.google.com/photos/1.0/container/"
    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
    GCamera:MotionPhoto="1"
    GCamera:MotionPhotoVersion="1"
    GCamera:MotionPhotoPresentationTimestampUs="$presentationUs"
    GCamera:MicroVideo="1"
    GCamera:MicroVideoVersion="1"
    GCamera:MicroVideoOffset="$videoLength"
    GCamera:MicroVideoPresentationTimestampUs="$presentationUs">
   <Container:Directory>
    <rdf:Seq>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0"/>
     </rdf:li>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$videoLength"/>
     </rdf:li>
    </rdf:Seq>
   </Container:Directory>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
""".trimIndent()
}
```

ملاحظة: `videoLength` هو طول الفيديو بالبايت. بيتحسب من الملف قبل الحقن، مش بعد.

### 6.2 حقن الـXMP في الـJPEG

```kotlin
private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)

fun injectXmp(jpeg: ByteArray, xmp: String): ByteArray {
    require(jpeg.size > 4 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) { "مش JPEG" }

    val payload = XMP_HEADER + xmp.toByteArray(Charsets.UTF_8)
    // طول الـsegment = 2 بايت للطول نفسه + المحتوى. الحد الأقصى 65533
    require(payload.size + 2 <= 0xFFFF) { "XMP أكبر من segment واحد" }

    val app1 = ByteArray(4 + payload.size)
    app1[0] = 0xFF.toByte(); app1[1] = 0xE1.toByte()
    val segLen = payload.size + 2
    app1[2] = ((segLen shr 8) and 0xFF).toByte()
    app1[3] = (segLen and 0xFF).toByte()
    payload.copyInto(app1, 4)

    // نحط الـXMP بعد SOI، وبعد APP0 (JFIF) لو موجود، عشان نسيب ترتيب JFIF سليم
    var insertAt = 2
    if (jpeg.size > 5 && jpeg[2] == 0xFF.toByte() && jpeg[3] == 0xE0.toByte()) {
        val len = ((jpeg[4].toInt() and 0xFF) shl 8) or (jpeg[5].toInt() and 0xFF)
        insertAt = 4 + len
    }

    val out = ByteArray(jpeg.size + app1.size)
    jpeg.copyInto(out, 0, 0, insertAt)
    app1.copyInto(out, insertAt)
    jpeg.copyInto(out, insertAt + app1.size, insertAt, jpeg.size)
    return out
}
```

### 6.3 لزق الفيديو والتحقق

```kotlin
fun mux(stillWithXmp: ByteArray, video: ByteArray): ByteArray =
    stillWithXmp + video

// تحقق إن الفيديو فعلاً MP4 سليم وواقف في المكان الصح
fun looksLikeMp4(b: ByteArray, offset: Int): Boolean {
    if (offset + 8 > b.size) return false
    val boxSize = ((b[offset].toInt() and 0xFF) shl 24) or
                  ((b[offset + 1].toInt() and 0xFF) shl 16) or
                  ((b[offset + 2].toInt() and 0xFF) shl 8) or
                  (b[offset + 3].toInt() and 0xFF)
    val type = String(b, offset + 4, 4, Charsets.US_ASCII)
    return boxSize >= 8 && type == "ftyp"
}
```

`looksLikeMp4` بتتنادى على `stillWithXmp.size` بعد اللزق. لو رجعت `false`، الفيديو مش MP4 سليم والملف لازم يترمي بدل ما يتحفظ على أنه شغال.

### 6.4 الحفظ في MediaStore

```kotlin
fun save(context: Context, bytes: ByteArray, baseName: String): Uri {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "${baseName}MP.jpg")  // MP قبل الامتداد
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MotionPhoto")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: error("MediaStore رفض إنشاء الملف")

    resolver.openOutputStream(uri)?.use { it.write(bytes) }
        ?: error("مش قادر أكتب في الملف")

    values.clear()
    values.put(MediaStore.Images.Media.IS_PENDING, 0)
    resolver.update(uri, values, null, null)
    return uri
}
```

الاسم الافتراضي: `LIVE_` + `yyyyMMdd_HHmmss` من وقت الضغط، وبعدها `MP.jpg`. لو الاسم مش منتهي بـ`MP` قبل `.jpg` فيه قارئات هتتجاهل الفيديو.

### 6.5 ترتيب العملية في `CaptureController`

```
1. cameraProvider.bindToLifecycle(preview, imageCapture, videoCapture)   // جرّب التلاتة
   catch → bindToLifecycle(preview, videoCapture) وعلّم fallback = true
2. videoCapture.startRecording(...) في ملف مؤقت في cacheDir
3. لو مش fallback: imageCapture.takePicture(...) وخذ الـJPEG
4. استنى ١.٥ ثانية بعد الضغط → stopRecording
5. افتح CoverPickerActivity بالمسارين (JPEG لو موجود + MP4)
6. عند الحفظ: الفريم المختار (أو الـJPEG) → XMP → حقن → لزق → تحقق → MediaStore
7. امسح الملفات المؤقتة
```

---

## 7. البناء على GitHub من غير Android Studio

الفكرة: GitHub عنده runners مجانية فيها Android SDK وجافا. بنخلي GitHub يشغّل Gradle ويطلع الـAPK، وانت بتنزله من صفحة الـActions. مفيش أي أداة محتاجة تتسطّب على جهازك.

### 7.1 ملف الـworkflow كامل

`.github/workflows/build-apk.yml`:

```yaml
name: Build debug APK

on:
  push:
    branches: [ main ]
  workflow_dispatch:

jobs:
  build:
    runs-on: ubuntu-latest
    timeout-minutes: 30

    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '17'

      - name: Set up Android SDK
        uses: android-actions/setup-android@v3
        with:
          packages: 'platforms;android-36 build-tools;35.0.0'

      - name: Set up Gradle 8.13
        uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: '8.13'

      - name: Build debug APK
        run: gradle :app:assembleDebug --no-daemon --stacktrace

      - name: Upload APK
        uses: actions/upload-artifact@v4
        with:
          name: live-photo-debug-apk
          path: app/build/outputs/apk/debug/app-debug.apk
          if-no-files-found: error
          retention-days: 30
```

تفاصيل مهمة في الملف ده:

- **مفيش `./gradlew`** عن قصد. Gradle wrapper محتاج ملف `gradle-wrapper.jar` موجود في الريبو، وانت مش هتولده من غير Gradle على جهازك. `gradle/actions/setup-gradle` بينزّل Gradle 8.13 بنفسه ويحطه على الـPATH، فالملف بيستخدم `gradle` مباشرة.
- **`android-actions/setup-android`** بيضمن إن `platforms;android-36` موجود على الـrunner. الـrunner فيه SDK جاهز بس ممكن يكون ناقص الـplatform اللي انت محتاجه.
- **`if-no-files-found: error`** بتخلي الـjob تفشل لو الـAPK مش موجود، بدل ما تطلعلك artifact فاضي وتضيع وقتك.
- الـjob بتاخد تقريبًا ٣–٦ دقايق أول مرة، وأقل بعد كده بسبب الـcaching.
- لو خطوة `android-actions/setup-android` عملت مشكلة (تغيير في الـaction نفسه)، امسحها ببساطة: الـrunner بتاع `ubuntu-latest` جاي ومعاه Android SDK جاهز. ساعتها بس لازم تتأكد إن `compileSdk` عندك نسخة موجودة على الـrunner.

### 7.2 ملفات البناء المطلوبة

`settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "live-photo"
include(":app")
```

`build.gradle.kts` (في الجذر):

```kotlin
plugins {
    id("com.android.application") version "8.13.0" apply false
    id("org.jetbrains.kotlin.android") version "2.1.20" apply false
}
```

`gradle.properties`:

```properties
org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
android.useAndroidX=true
android.nonTransitiveRClass=true
kotlin.code.style=official
```

`app/build.gradle.kts`:

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hamoudi.livephoto"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hamoudi.livephoto"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug { isMinifyEnabled = false }
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
}

dependencies {
    val camerax = "1.5.2"

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")

    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
```

`app/src/main/AndroidManifest.xml`:

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <uses-feature android:name="android.hardware.camera.any" android:required="true" />

    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />

    <application
        android:label="Live Photo"
        android:theme="@style/Theme.LivePhoto">

        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:screenOrientation="portrait">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <activity
            android:name=".CoverPickerActivity"
            android:exported="false"
            android:screenOrientation="portrait" />
    </application>
</manifest>
```

ملاحظات على المانيفست:
- `RECORD_AUDIO` مطلوبة لو هتسجل صوت مع الفيديو. لو مش عايزها، شيلها وامنع الصوت في `Recorder`.
- مفيش أي permission للـstorage، لأن الحفظ في `MediaStore` على API 29+ مش محتاج.
- مفيش `android:icon`، فالتطبيق هياخد الأيقونة الافتراضية. لو عايز أيقونة، ضيف `mipmap` واكتب `android:icon="@mipmap/ic_launcher"`.

### 7.3 إزاي تحط الملفات على GitHub من غير أي أداة

1. اعمل ريبو جديد اسمه `live-photo`. **خليه Public** — الريبو العام بياخد دقايق Actions غير محدودة ببلاش، والخاص بيديك ٢٠٠٠ دقيقة في الشهر بس.
2. أسهل طريقة تضيف الملفات: افتح الريبو وادوس على النقطة `.` في الكيبورد. هيفتحلك `github.dev` وهو محرر كود كامل في المتصفح فيه شجرة ملفات. اعمل الملفات والمجلدات من هناك واعمل commit.
3. لو مش عايز المحرر، من صفحة الريبو: `Add file` → `Create new file`، واكتب المسار كامل في خانة الاسم زي `app/src/main/java/com/hamoudi/livephoto/MotionPhotoWriter.kt`. الشرطة المائلة `/` بتعمل فولدرات لوحدها.
4. أول ما تعمل commit على `main`، الـworkflow بيشتغل لوحده.

### 7.4 تنزيل الـAPK وتركيبه على الفون

1. افتح GitHub من متصفح الفون (مش تطبيق GitHub — التطبيق مش بيعرض الـActions). لو الصفحة مضغوطة، فعّل **Request desktop site**.
2. ادخل الريبو → تبويب **Actions** → اختار آخر run نجح (علامة صح خضراء).
3. انزل لتحت لخانة **Artifacts** → دوس على `live-photo-debug-apk`. هيتنزل ملف zip.
4. فك الـzip. لو تطبيق الملفات رفض، نزّل ZArchiver وفك بيه. جوه هتلاقي `app-debug.apk`.
5. دوس على الـAPK. أول مرة هيطلعلك رسالة إن الجهاز مش بيسمح بالتركيب من المصدر ده → **Settings** → فعّل **Allow from this source** للتطبيق اللي بتفتح منه (المتصفح أو مدير الملفات) → ارجع ودوس **Install**.
6. لو Play Protect طلعت تحذير "unsupported app" أو "unknown developer"، دوس **More details** → **Install anyway**. ده طبيعي لأي APK مش من الـPlay Store.
7. أول ما تفتح التطبيق، هيطلب صلاحية الكاميرا (والميكروفون لو بتسجل صوت). اقبل.

نصيحة عملية: أول build جرّبه وانت مش مستعجل، وشوف الـlog لو فشل. صفحة الـrun فيها كل سطر من Gradle، والخطأ الحقيقي بيبقى في آخر ٣٠ سطر تقريبًا.

---

## 8. إيه اللي ممكن يبوظ

### 8.1 الـdebug signing
كل build على GitHub بيستخدم debug keystore متولّد جديد على الـrunner. معناها إن كل نسخة جديدة ليها توقيع مختلف، وأندرويد مش بيسمح بتحديث تطبيق بتوقيع مختلف. **لازم تشيل النسخة القديمة قبل ما تركب الجديدة** (`Settings → Apps → Live Photo → Uninstall`)، وإلا هتطلعلك "App not installed". حل ده نهائيًا في v2: release keystore محفوظ في GitHub Secrets.

### 8.2 اختلاف إصدارات أندرويد
- أقل من أندرويد 10 (API 29): مش هيشتغل، لأن الكود معتمد على `RELATIVE_PATH` و `IS_PENDING` في `MediaStore`.
- أندرويد 11+ بيشتغل عادي، ومش محتاج أي permission للتخزين.
- بعض شركات التصنيع (خصوصًا Xiaomi/HyperOS) عندها مدير ملفات بيعمل فولدرات غريبة، لكن `MediaStore` بتتخطى ده لأنه بيكتب في الـdatabase مباشرة.
- `getScaledFrameAtTime` محتاج API 27+، وإحنا على 29 فمفيش مشكلة.

### 8.3 جاليري بيتجاهل الـMotion
ده أشهر فشل، وأسبابه بالترتيب:
1. **الاسم مش منتهي بـ`MP`** → بعض القارئات بتتجاهل الفيديو.
2. **`Item:Length` غلط** أو محسوب قبل حقن الـXMP → الفيديو مش في المكان اللي القارئ بيدور فيه.
3. **الـXMP مش في APP1** أو الـheader `http://ns.adobe.com/xap/1.0/\0` ناقص → القارئ مش شايف الـXMP أصلاً.
4. **`Camera:MotionPhoto` مش `1`** → الملف بيتقرا صورة عادية.
5. **الفيديو مش MP4 سليم** أو مقصوص → القارئ بيلاقي بيانات مش مفهومة وبيتجاهل.

اختبار سريع للتشخيص: انسخ الملف على الكمبيوتر وشغّل

```
tail -c +$(( $(stat -c%s file.jpg) - 9876543 + 1 )) file.jpg > out.mp4
```

لو الـ`out.mp4` اتشغل في VLC، يبقى الفيديو سليم والمشكلة في الـXMP. لو مش اتشغل، المشكلة في اللزق أو في الـMP4 نفسه. (الرقم `9876543` بدّله بطول الفيديو اللي انت حسبته.)

### 8.4 الجاليري الافتراضي vs Google Photos
Google Photos هي أضمن حاجة بتقرا Motion Photo. Samsung Gallery بتقراها كذلك على أجهزة سامسونج. جاليريهات تانية (خصوصًا الصينية) ممكن تشوف صورة ساكنة وتتجاهل الفيديو تمامًا، ومفيش حل ليها من ناحية التطبيق. عشان كده الاختبار الحقيقي: افتح الملف في Google Photos.

### 8.5 جودة الكاميرا
لو الجهاز رفض يربط `ImageCapture` مع `VideoCapture` (أجهزة `LEGACY`)، التطبيق بيرجع لخطة ب: الصورة الثابتة بتتاخد من فريم الفيديو، يعني 1080p (~2 ميجابكسل) مش جودة الصورة الكاملة. النتيجة مقبولة على الشاشة لكن مش حادة لو زوّمت. التطبيق لازم يوضح للمستخدم إنه في الوضع ده — سطر صغير تحت زرار التصوير كفاية.

### 8.6 إزاي تعرف إنه اشتغل فعلاً
ثلاث علامات، بالترتيب:
1. **جوه التطبيق:** بعد الحفظ، التطبيق بيقرا الملف تاني من `MediaStore` ويتأكد إن `looksLikeMp4` رجعت `true` عند الـoffset الصح. لو رجعت `false`، بيقولك "فشل" بدل ما يحفظ ملف نص شغال.
2. **في الجاليري:** افتح الصورة في Google Photos → دوس على الصورة (أو مطوّل) → لو الفيديو اشتغل، خلاص.
3. **على الكمبيوتر:** `ffprobe file.jpg` هيقرا الفيديو من جوه الـJPEG ويطلعلك معلوماته. ده أقوى تأكيد إن الملف سليم من ناحية الفورمات.

### 8.7 حاجات صغيرة بس بتوجع
- **الـXMP أكبر من 64 كيلو** → الـAPP1 segment ليه حد أقصى 65533 بايت. الـXMP بتاعنا حوالي 1 كيلو، فمفيش خطر، بس لو ضفت بيانات EXIF كتير جوه الـXMP انتبه.
- **الدوران (rotation):** لو التطبيق portrait بس، خلّي `targetRotation` للـuse cases على `ROTATION_0` عشان الفيديو والصورة يطلعوا بنفس الاتجاه.
- **مساحة التخزين:** الفيديو المؤقت في `cacheDir` لازم يتمسح بعد الحفظ، وإلا كل تصوير بياخد ١٠–٢٠ ميجا.
- **الذاكرة:** `getFrameAtTime` بالحجم الكامل على فيديو 1080p بيرجع bitmap بحجم كبير. اعملها في `Dispatchers.IO` وامسح الـbitmap بعد الضغط.

---

## 9. خطة v2

بالترتيب حسب القيمة:

1. **Release signing.** keystore واحد محفوظ base64 في GitHub Secret، والـworkflow يفكّه ويوقّع بيه. ده بيحل مشكلة "لازم تشيل القديم قبل الجديد" نهائيًا، وبيخلي التحديثات عادية.
2. **الصورة بجودة كاملة على كل الأجهزة.** لو الجهاز رفض ربط `ImageCapture` مع `VideoCapture`، جرّب تسجل الفيديو بجودة أقل شوية عشان الـsession تقبل التلاتة، أو استخدم `CameraEffect`/`StreamSharing`. الهدف إن الصورة الثابتة تبقى ١٢ ميجابكسل مش ٢.
3. **التحكم في الفيديو.** مدة الكليب (١.٥ / ٣ / ٥ ثواني)، صوت on/off، والكاميرا الأمامية.
4. **Ultra HDR / Gain Map.** لو هتضيف HDR، الفورمات بيفرض ترتيب معين: عنصر `Item:Semantic="GainMap"` لازم يبقى قبل عنصر الفيديو في الـ`Container:Directory`. أي ترتيب تاني بيبوّظ الملف.
5. **تحويل فيديوهات موجودة.** نفس المحرك بيشتغل على أي MP4 في الاستوديو: تختار فيديو → تختار الفريم → يطلع Motion Photo. دي أرخص ميزة في التنفيذ وأكثر واحدة هتستخدمها.
6. **مشاركة ومعرض جوه التطبيق.** Share sheet عادي، وشبكة صور بسيطة لآخر اللي اتصور.
7. **تنضيف الواجهة.** أيقونة، دعم RTL كامل، واهتزاز خفيف عند التصوير.

---

## 10. أول خمس خطوات لو هتبدأ النهاردة

1. اعمل ريبو `live-photo` عام على GitHub.
2. ضيف ملفات البناء الأربعة (`settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `app/build.gradle.kts`) والمانيفست وملف الـworkflow.
3. اعمل commit. الـworkflow هيشتغل ويفشل، وده طبيعي — لأن لسه مفيش `MainActivity` ولا layouts. شوف الخطأ في الـlog عشان تتأكد إن الـbuild وصل لمرحلة الـcompile.
4. ضيف `MainActivity` + `activity_main.xml` بأبسط شكل (preview + زرار). لو الـAPK اتبني ونزل واتركب وفتح الكاميرا، يبقى أكبر نص الفريق خلص.
5. بعد كده زوّد `MotionPhotoWriter` لوحده، واختبره على صورة JPEG وفيديو ثابتين من غير كاميرا خالص. لو الملف الناتج اشتغل في Google Photos، يبقى أصعب جزء في المشروع خلص، والباقي واجهة.
