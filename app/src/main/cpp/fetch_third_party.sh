#!/usr/bin/env bash
# =============================================================================
# LocalSkydive-S25Ultra — Thinking Brain v3 · Level 3 (5.1)
# جلب مصادر الطبقة الأصلية الثالثة إلى app/src/main/cpp/third_party/ (لم تُشحن داخل المستودع).
#
# الاستخدام (من git-bash على Windows أو أي bash):
#     bash app/src/main/cpp/fetch_third_party.sh
#
# ملاحظة أمان/قانونية: proot بترخيص GPL-2.0 · talloc LGPL-3.0 · libandroid-shmem BSD-3-Clause.
# نصوص التراخيص موجودة في app/src/main/assets/licenses/. احتفظ برقم commit كل مستودع في
# third_party/COMMITS.txt لأي إصدار عام.
# =============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TP="$HERE/third_party"
mkdir -p "$TP"

# يمكن تثبيت مراجع محددة بعد أول جلب (مستحسن للإصدارات العامة):
PROOT_REF="${PROOT_REF:-master}"
TALLOC_VERSION="${TALLOC_VERSION:-2.4.2}"
SHMEM_REF="${SHMEM_REF:-master}"

echo "==> [1/3] termux/proot ($PROOT_REF) — GPL-2.0"
if [ ! -d "$TP/proot/.git" ]; then
  git clone --depth 1 --branch "$PROOT_REF" https://github.com/termux/proot.git "$TP/proot"
fi

echo "==> [2/3] talloc $TALLOC_VERSION — LGPL-3.0"
if [ ! -d "$TP/talloc" ]; then
  mkdir -p "$TP/talloc"
  curl -fL --retry 3 -o "$TP/talloc-$TALLOC_VERSION.tar.gz" \
    "https://download.samba.org/pub/talloc/talloc-$TALLOC_VERSION.tar.gz"
  tar -xzf "$TP/talloc-$TALLOC_VERSION.tar.gz" -C "$TP/talloc" --strip-components=1
fi

echo "==> [3/3] termux/libandroid-shmem ($SHMEM_REF) — BSD-3-Clause"
if [ ! -d "$TP/libandroid-shmem/.git" ]; then
  git clone --depth 1 --branch "$SHMEM_REF" https://github.com/termux/libandroid-shmem.git "$TP/libandroid-shmem"
fi

{
  echo "fetched_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "proot_ref=$PROOT_REF"
  [ -d "$TP/proot/.git" ] && echo "proot_commit=$(git -C "$TP/proot" rev-parse HEAD)"
  echo "talloc_version=$TALLOC_VERSION"
  [ -d "$TP/libandroid-shmem/.git" ] && echo "shmem_commit=$(git -C "$TP/libandroid-shmem" rev-parse HEAD)"
} > "$TP/COMMITS.txt"
cat "$TP/COMMITS.txt"
echo "OK — third_party جاهز. الآن شغّل build_proot_android.sh بعد تثبيت NDK."
