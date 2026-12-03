# Smart File Search AI (Android / Kotlin)

تطبيق أندرويد أصلي (Kotlin) يفهرس ملفاتك محلياً ويبحث فيها (BM25 + TF-IDF + بحث تقريبي + RRF).
بدون إنترنت وبدون API وبدون إرسال بيانات. الإجابات في «اسأل ملفاتك» استخراجية فقط.

- الملفات المدعومة: نصوص/أكواد، HTML، DOCX، XLSX، PPTX، PDF (بطبقة نصية).
- غير مدعوم: OCR للصور وPDF الممسوح، .doc/.xls القديمة.
- يختار المستخدم المجلد عبر منتقي ملفات أندرويد (لا يحتاج صلاحية «كل الملفات»).
- البناء: `gradle assembleDebug` أو GitHub Actions (انظر .github/workflows/android.yml).
