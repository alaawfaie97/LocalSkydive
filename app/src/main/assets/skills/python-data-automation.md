---
name: python-data-automation
description: متى تستخدم مختبر Python/Linux (run_python + sandbox_export) لمعالجة Excel/CSV/PDF بدل خطوات الواجهة
triggers: excel, اكسل, اكسيل, csv, جدول, دمج, تقسيم, pdf, صور, بيانات, حاسبة, تقرير, python, automate, معالجة
apps: com.localskydive.agent
source: builtin
enabled: true
---

# أتمتة البيانات بـPython (المختبر)

## متى تستخدمه؟
- حسابات/تحويلات على بيانات كبيرة (> 20 صفاً) أو ملفات Excel/CSV.
- دمج/تقسيم PDF، تعديل صور، توليد تقارير متعددة الأقسام.
- أي مهمة «اكتب لي سكربتاً» أو «عدّل هذا الملف برمجياً» — لا تحاول إنجازها بنقرات واجهة.

## الخطوات (عند توفّر أدوات المختبر)
1. أنشئ الملفات داخل `/workspace` عبر `{"action":"run_python","code":"...","timeout_sec":30,"reason":"..."}`.
   - الحزم المتوقعة: openpyxl · xlsxwriter · pypdf · python-docx · pillow · beautifulsoup4 · tabulate.
2. اقرأ stdout/الأخطاء، صحّح ثم أعد التشغيل (لا تعِد نفس الكود الفاشل حرفياً).
3. أخرج الناتج للمستخدم بـ`{"action":"sandbox_export","src_path":"/workspace/report.xlsx","dest_filename":"report.xlsx","reason":"..."}`
   ثم أبلغ المسار العام في `done`.

## إن لم تكن أدوات المختبر متاحة بعد (نسخة Level 1)
- استخدم `write_file` لبناء نص/CSV/HTML بسيط ثم `open_uri` لعرضه.
- لا تخترع أدوات غير موجودة؛ راجع «آخر نتيجة» واختر المتاح.

## قواعد
- لا تضع مفاتيح API أو كلمات مرور في الكود أو في الطرفية.
- لا تخرّب ملفات المصدر: اقرأ ثم اكتب نسخة جديدة باسم مختلف في `/workspace`.
- قابل الأخطاء بـtry/except واطبع رسالة واضحة إذا انتفت حزمة.
