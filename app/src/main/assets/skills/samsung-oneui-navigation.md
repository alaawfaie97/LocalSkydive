---
name: samsung-oneui-navigation
description: التعامل مع حوارات اختيار التطبيق وOne UI (Device Care/RAM/Storage) والفرق بين Back وNavigate Up
triggers: اعدادات, إعدادات, ذاكرة, تخزين, بطارية, سناب, واتساب, فتح, share, chooser, settings, device care, storage, ram, back
apps: com.android.settings, com.sec.android.app.myfiles, android
source: builtin
enabled: true
---

# التنقّل في One UI وSamsung

## حوار «Complete action using» (اختيار التطبيق)
- بعد `open_uri` أو `open_uri` لملف/رابط تظهر قائمة تطبيقات: اضغط التطبيق المطلوب ثم **«Just once / مرة واحدة فقط»** — لا تضغط «Always / دائماً» إلا إذا طلب المستخدم.
- إن كان التطبيق المطلوب غير ظاهر: `find_element` بالاسم، فإن لم يوجد فحرّك القائمة أو اضغط «More / المزيد».

## الإعدادات المباشرة (بدل النقر اليدوي)
- «الذاكرة/RAM/Storage» ⇒ `{"action":"open_settings","section":"memory","reason":"..."}` أو `"storage"` أو `"battery"` أو `"device_care"` — تفتح الصفحة مباشرة.
- لقطات الإعدادات لا تُحفظ: استخدم `tap_element` بالفهرس [i] ثم `scroll` للأقسام.

## Back مقابل Navigate Up
- `back` يرجع **حسب مكدّس التنقّل**: من صفحة فرعية في الإعدادات قد يخرج للتطبيق السابق. إذا ظهر «Navigate up / زر الصعود» في الشريط استخدم `tap_element` له بدل `back`.
- لا تضغط `back` من شاشات جذر سناب/واتساب/لاشر — قد يخرج التطبيق. استخدم مؤشر التبويب العلوي.
- بعد أي `open_app`/`open_settings`: انتظر ظهور الشاشة الجديدة (خطوة `scroll` أو قراءة) قبل الحكم بالفشل.

## تراكبات One UI
- لوحة الصوت/الإشعارات/Quick Settings تُغلق بـ`back` أو `press_key key="home"`.
- «Edge panel»/«Freeform» لا تُلامسها إلا إذا رأيتها في الشجرة.
- أزرار التنقّل النظامية أسفل الشاشة (y > 930): لا تنقر قربها؛ مرّر بدلها.
