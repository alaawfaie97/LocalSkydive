---
name: downloads-documents
description: البحث في التنزيلات وقراءة PDF/DOCX/الصور مباشرة عبر الأدوات بدل تصفّح My Files وتقليب الصفحات
triggers: تنزيل, تحميل, pdf, مستند, ملف, صورة, قراءة, فاتورة, downloads, document, file, read, ocr
apps: com.sec.android.app.myfiles
source: builtin
enabled: true
---

# البحث في التنزيلات وقراءة المستندات

## القاعدة الذهبية
لا تفتح تطبيق «ملفاتي/My Files» ولا تقلب الصفحات بالتمرير إلا إذا فشلت الأدوات. الأدوات أسرع وأدق:

## الخطوات
1. اعرف الملف أولاً: `{"action":"list_downloads","query":"كلمة من الاسم","ext":"pdf","reason":"تحديد أحدث ملف"}` (استخدم `ext` فارغاً للكل).
2. اقرأ المستند في خطوة واحدة:
   `{"action":"read_document","file":"اسم أو مقتطف","question":"المطلوب استخراجه","max_pages":10,"reason":"..."}`
   - إن طلب المستخدم «استخرج النص واحفظه»: مرّر `"save_to":"output.txt"` (أو `"auto"`) في نفس النداء — لا تعِد القراءة مرتين.
3. للصور أو شاشات PDF المرسومة: `{"action":"ocr_screen","engine":"auto","mode":"document","reason":"..."}`.
4. لا تعِد `read_document` على نفس الملف بلا `save_to` — أداة الحماية ستمنعك بعد قراءتين.
5. للنتيجة الطويلة: `write_file` ثم `done` بملخص قصير فقط.

## أخطاء شائعة
- تمرير `file:"latest"` ثم إعادة المحاولة على ملفات أخرى بدل تحديد الاسم من `list_downloads`.
- تجاهل `save_to` ثم محاولة نسخ آلاف الأسطر يدوياً في `write_file`.
- فتح My Files لإنشاء ملف — استخدم `write_file` (يحفظ في Downloads/LocalSkydive/).
