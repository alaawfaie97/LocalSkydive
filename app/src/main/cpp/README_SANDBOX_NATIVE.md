# الطبقة الأصلية لساندبوكس PRoot — تعليمات البناء (Checkpoint C · 5.1)

هذا المجلد يحتوي **الكود الأصلي الكامل** لطبقة تشغيل العمليات (`pocket_spawn.c` + `CMakeLists.txt`)
ووصفات جلب/بناء الأدوات الثالثة (PRoot · talloc · libandroid-shmem).

## حالة جهاز البناء الحالي (مُتحقَّق منها فعلياً)

آخر فحص لـ `%LOCALAPPDATA%\Android\Sdk` أظهر **عدم وجود NDK ولا CMake**:

```
Sdk/
  build-tools/ (34.0.0 · 35.0.0 · 36.0.0)
  cmdline-tools/latest
  licenses
  platforms/ (android-34 · android-35 · android-37.0 · android-37.2)
  platform-tools
  ← لا يوجد ndk/ ولا cmake/
```

لذلك **لا يمكن** بناء `libpocketspawn.so` / `libproot_bin.so` / `libproot_loader.so` /
`libandroid-shmem.so` على هذا الجهاز الآن. لم نضع أي ثنائيات وهمية: `jniLibs/arm64-v8a/`
بقي كما هو (الـ17 `.so` الحالية فقط).

### الحزم المطلوبة بالضبط (sdkmanager)

```powershell
$sdkm = "$env:LOCALAPPDATA\Android\Sdk\cmdline-tools\latest\bin\sdkmanager.bat"
& $sdkm "ndk;27.0.12077973" "cmake;3.22.1"
# (NDK r27c هو أول NDK يدعم 16KB page size بشكل كامل لبناء arm64-v8a)
```

## خطوات البناء بعد تثبيت الحزمتين

```bash
# 1) مصادر الأدوات الثالثة (proot GPL-2.0 · talloc LGPL-3.0 · libandroid-shmem BSD-3-Clause)
bash app/src/main/cpp/fetch_third_party.sh

# 2) بناء PRoot بمحاذاة 16KB وإخراجه كـ libproot_bin.so [+ libproot_loader.so] في jniLibs
export ANDROID_NDK="$LOCALAPPDATA/Android/Sdk/ndk/27.0.12077973"
bash app/src/main/cpp/build_proot_android.sh

# 3) بناء libpocketspawn.so (+ libandroid-shmem.so + talloc) عبر CMake
gradle :app:externalNativeBuildDebug -PsandboxNativeBuild=true
#    (تُنسخ libpocketspawn.so إلى app/build/intermediates/... ثم تُحزم تلقائياً)
#    ملاحظة: بناء الـAPK الكامل يتطلب أيضاً خطوة 2 لأن libproot_*.so تُحزم من jniLibs.

# 4) بوابة 16KB
python scripts/check_16kb_alignment.py LocalSkydive-S25Ultra.apk   # failed=0
```

## لماذا `-PsandboxNativeBuild=true`؟

`app/build.gradle.kts` يضيف `externalNativeBuild { cmake { path = "src/main/cpp/CMakeLists.txt"; version = "3.22.1" } }`
**بشرط الخاصية** `-PsandboxNativeBuild=true` فقط. السبب: عند غياب NDK/CMake يفشل AGP فوراً
بـ "NDK not configured" ويكسر `:app:testDebugUnitTest --offline` (بوابة الاختبار الإلزامية).
بمجرد تثبيت الحزمتين يكفي تمرير الخاصية (أو إزالة الشرط نهائياً).

## ملاحظات تشغيل على Galaxy S25 Ultra (Snapdragon 8 Elite · Android 16/17)

1. **`PROOT_NO_SECCOMP=1`** يُمرَّر دائماً في بيئة PRoot من `ProotSandboxRunner` (بعض
   نواة Snapdragon 8 Elite / Android 17 تُرجع EPERM على `seccomp` داخل ptrace — بدون هذا
   المتغير يفشل `proot` بصمت أو ينهار). هذا مطابق لما وثّقته termux/proot للأجهزة الحديثة.
2. **`PROOT_TMP_DIR=/tmp`** (مُربوط بـ `cacheDir/sandbox_tmp`) — لأن `/tmp` الحقيقي على أندرويد
   غير قابل للكتابة من التطبيق.
3. **`--link2symlink`** مطلوب لأن أندرويد يمنع `link()` للعمليات غير الجذرية؛ PDK/PRoot
   يحوّل الروابط الصلبة إلى soft links.
4. **`-0`** (fakeroot داخل PRoot فقط) لتسمح `apk`/`pip` بالتثبيت داخل الـrootfs من دون Root حقيقي.
5. **لا نُشرّك `libproot_bin.so` مع كود Kotlin الثابت**: يُشغَّل بـ `execve` كعملية منفصلة
   (فصل GPL-2.0 كما نصّ القسم 1.3 من الخطة).
6. **المُنفَّذات تُستخرج من `nativeLibraryDir`** (بفضل `useLegacyPackaging=true` +
   `extractNativeLibs=true`) وهي الطريقة الوحيدة للتنفيذ من داخل مدير التطبيقات.
7. **المحاذاة 16KB**: `CMakeLists.txt` يستخدم `add_link_options(-Wl,-z,max-page-size=16384
   -Wl,-z,common-page-size=16384)` (قبل كل `add_library`)، و`build_proot_android.sh` يمرّر
   نفس العلم لـ LDFLAGS الخاص بـ make.

## ما هو مكتوب بالكامل في المستودع الآن؟

- `pocket_spawn.c`: JNI كامل — `fork` /* `setsid` */ `prctl(PR_SET_PDEATHSIG)` /* أنبوبان
  stdout+stderr */ `execve` /* `waitpid` بانتظار مهلة */ `kill(-pgid, sig)` /* `read`/`close`.
- `CMakeLists.txt`: أهداف `pocketspawn` + (شرطية) `android-shmem` + `talloc` + `proot_android`
  + `check_16kb`، مع بوابة 16KB إلزامية.
- `fetch_third_party.sh` · `build_proot_android.sh`: وصفات جلب وبناء قابلة للتشغيل.
- `assets/licenses/`: `proot-GPL-2.0.txt` · `talloc-LGPL-3.0.txt` ·
  `libandroid-shmem-BSD-3-Clause.txt` + `README-NOTICES.txt`.

## ما لم يُختبر (بصراحة)

- لم يُشغَّل `cmake`/`ninja`/`clang` على هذا الجهاز (غير مثبّتة) ⇒ `pocket_spawn.c` لم يُصرَّف
  هنا؛ راجعه المراجع كـ C قبل أول بناء NDK.
- PRoot نفسه لم يُبنَ ولم يُشغَّل على الجوال (لا adb في هذه البطاقة).
- التشغيل الفعلي على الجوال (`python3 --version` داخل PRoot) يحتاج خطوات 1–3 أعلاه + تثبيت
  rootfs من `SandboxStudioActivity`.
