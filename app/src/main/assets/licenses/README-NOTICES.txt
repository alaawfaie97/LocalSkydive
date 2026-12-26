# Third-party licenses bundled with the Level 3 sandbox (Thinking Brain v3 §5.1)

الملفات في هذا المجلد نُسخ حرفية (verbatim) لنصوص التراخيص المطلوبة قانونياً لأي أداة أصلية
تُشحن مع التطبيق. كل الأدوات التالية تُشغَّل **كعملية منفصلة خارج نطاق Kotlin** عبر execve
(فصل العملية Out-of-process) ولا يرتبط بها كود التطبيق ربطاً ثابتاً.

| الأداة | المصدر | الترخيص | الملف |
| :--- | :--- | :--- | :--- |
| PRoot (`libproot_bin.so`, `libproot_loader.so`) | https://github.com/termux/proot (فرع termux · 5.1.107.x) | GPL-2.0 | `proot-GPL-2.0.txt` |
| talloc 2.4.x (`libtalloc.so` أو ربط ثابت داخل proot) | https://talloc.samba.org/ | LGPL-3.0 | `talloc-LGPL-3.0.txt` |
| libandroid-shmem (`libandroid-shmem.so`) | https://github.com/termux/libandroid-shmem | BSD-3-Clause | `libandroid-shmem-BSD-3-Clause.txt` |

ملاحظة الالتزام بـ GPL-2.0 لـ proot:
- `libproot_bin.so` / `libproot_loader.so` ثنائيات غير معدَّلة من مصدر PRoot المتاح علناً (نفس
  الكود المصدري مبنيّاً لمحاذاة 16KB)، وتُشغَّل كعملية مستقلة تماماً عن كود التطبيق.
- النص الكامل للترخيص مضمَّن في هذا المجلد، ومصادر PRoot تُجلب بـ `app/src/main/cpp/fetch_third_party.sh`.
- إعادة التوزيع تتطلب إتاحة المصدر المقابل: احتفظ بنسخة `third_party/proot` مع رقم الالتزام
  (commit) المستخدم في البناء منشوراً/مرفقاً مع أي إصدار عام من التطبيق.
