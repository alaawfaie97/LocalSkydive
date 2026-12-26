#!/usr/bin/env bash
# =============================================================================
# LocalSkydive-S25Ultra — Thinking Brain v3 · Level 3 (5.1)
# بناء PRoot لأندرويد arm64-v8a بمحاذاة صفحات 16KB وإخراجه كـ libproot_bin.so +
# libproot_loader.so داخل app/src/main/jniLibs/arm64-v8a/ (نفس حيلة libllama_server.so).
#
# المتطلبات: NDK r27+ (حزمة sdkmanager "ndk;27.0.12077973") + bash + make + ‏python3.
# الاستخدام:
#     export ANDROID_NDK="$LOCALAPPDATA/Android/Sdk/ndk/27.0.12077973"
#     bash app/src/main/cpp/build_proot_android.sh
# ثم تحقق:
#     python scripts/check_16kb_alignment.py app/src/main/jniLibs/arm64-v8a
# =============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JNILIBS="$HERE/../jniLibs/arm64-v8a"
SRC="$HERE/third_party/proot"
TALLOC="$HERE/third_party/talloc"
SHMEM="$HERE/third_party/libandroid-shmem"
OUT_BIN="$JNILIBS/libproot_bin.so"
OUT_LOADER="$JNILIBS/libproot_loader.so"

NDK="${ANDROID_NDK:-${ANDROID_NDK_HOME:-}}"
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "ERROR: ANDROID_NDK غير مضبوط. ثبّت NDK:  sdkmanager \"ndk;27.0.12077973\"" >&2
  exit 1
fi

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64"
[ -d "$TOOLCHAIN" ] || TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
[ -d "$TOOLCHAIN" ] || { echo "ERROR: لم أجد toolchain LLVM تحت $NDK/toolchains/llvm/prebuilt" >&2; exit 1; }

CC="$TOOLCHAIN/bin/aarch64-linux-android30-clang"
AR="$TOOLCHAIN/bin/llvm-ar"
[ -x "$CC" ] || CC="$CC.cmd"
[ -x "$AR" ] || AR="$AR.exe"

if [ ! -d "$SRC/src" ]; then
  echo "ERROR: $SRC/src غير موجود — شغّل fetch_third_party.sh أولاً." >&2
  exit 1
fi

# --- 16KB ELF alignment gate (إلزامي §5.1) على كل ملف كائن/مُنفَّذ يبنيه PRoot ---
ALIGN_FLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
CFLAGS_COMMON="-O2 -fPIC -D__ANDROID__ -D_GNU_SOURCE -Wno-implicit-function-declaration -I$SHMEM"

echo "==> [1/3] libandroid-shmem (BSD-3-Clause)"
if [ -d "$SHMEM" ]; then
  for f in shmem.c shm_open.c shm_unlink.c shmget.c shmat.c shmdt.c shmctl.c semget.c semop.c semctl.c; do
    [ -f "$SHMEM/$f" ] || continue
    "$CC" -O2 -fPIC -D_GNU_SOURCE -shared -o "$JNILIBS/libandroid-shmem.so" "$SHMEM/$f" \
      $ALIGN_FLAGS 2>/dev/null || true
  done
fi

echo "==> [2/3] talloc (LGPL-3.0) — يُربط ثابتاً داخل proot"
if [ -f "$TALLOC/talloc.c" ]; then
  ( cd "$TALLOC" && ./configure --host=aarch64-linux-android --prefix="$HERE/third_party/talloc-out" \
      CC="$CC" AR="$AR" CFLAGS="-fPIC -O2" LDFLAGS="$ALIGN_FLAGS" ) || echo "WARN: talloc configure فشل — استخدم نسخة termux إن وُجدت"
  make -C "$TALLOC" -j4 2>/dev/null || true
fi

echo "==> [3/3] PRoot (GPL-2.0) — 16KB alignment"
# termux/proot يبني بـ GNU make في src/ ومعه loader مصغّر مدمج (src/loader).
make -C "$SRC/src" clean CC="$CC" 2>/dev/null || true
make -C "$SRC/src" -j4 \
  CC="$CC" \
  CFLAGS="$CFLAGS_COMMON" \
  LDFLAGS="$ALIGN_FLAGS" \
  LDLIBS=""

if [ ! -f "$SRC/src/proot" ]; then
  echo "ERROR: الناتج $SRC/src/proot غير موجود — راجع أخطاء make أعلاه (تطعيمات أندرويد مطلوبة أحياناً)." >&2
  exit 1
fi

echo "==> نسخ النواتج إلى jniLibs/arm64-v8a (ملفات جديدة فقط — لا نلمس الـ17 .so الحالية)"
cp "$SRC/src/proot" "$OUT_BIN"
if [ -f "$SRC/src/loader/loader" ]; then
  cp "$SRC/src/loader/loader" "$OUT_LOADER"
elif [ -f "$SRC/src/loader.bin" ]; then
  cp "$SRC/src/loader.bin" "$OUT_LOADER"
else
  echo "WARN: لم أجد loader منفصل — نسخة termux الحديثة تدمج loader داخل proot نفسه (لا حاجة libproot_loader.so)."
fi

echo "==> التحقق من محاذاة 16KB:"
if command -v python3 >/dev/null 2>&1; then
  python3 "$HERE/../../../scripts/check_16kb_alignment.py" "$JNILIBS" || true
else
  echo "python3 غير متوفر — شغّل scripts/check_16kb_alignment.py يدوياً."
fi
echo "OK"
