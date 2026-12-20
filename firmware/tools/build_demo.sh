#!/usr/bin/env bash
# Сборка демо-прошивки W80xDemo из исходников:
#   скетч -> arduino-cli (csky) -> .fls (secboot + приложение, хук платформы)
#   -> дополнение 0xFF до размера флеша платы
#      W801 (HLK-W801-KIT, 2 МБ) и W806 (HLK-W806-KIT, 1 МБ)
#   -> gzip + base64 для хранения в репозитории (firmware/prebuilt/*.fls.gz.b64)
#
# Требуется установленное окружение: firmware/tools/install_w80x_core.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
FW_DIR="$HERE/../W80xDemo"
OUT_DIR="$HERE/../prebuilt"
WORK_DIR="${WORK_DIR:-$HERE/.cache}"
ARDUINO_DATA_DIR="${ARDUINO_DATA_DIR:-$HOME/.arduino15}"
ARDUINO_USER_DIR="${ARDUINO_USER_DIR:-$HOME/Arduino}"
ARDUINO_CLI="${ARDUINO_CLI:-$WORK_DIR/arduino-cli}"
PLATFORM_TOOLS="$ARDUINO_USER_DIR/hardware/w80x_duino/XT804/tools"
BUILD="$FW_DIR/build_w80x"

FQBN="w80x_duino:XT804:w80x:cpu_frq=240MHZ,cpu_variant=w806,upload_speed=baud115200,erase=no"

echo "==> Компиляция W80xDemo"
rm -rf "$BUILD"
"$ARDUINO_CLI" compile --fqbn "$FQBN" --build-path "$BUILD" \
  --build-property "build.tools.path=$PLATFORM_TOOLS" "$FW_DIR"

CORE_FLS="$BUILD/W80xDemo.ino.fls"
ls -la "$CORE_FLS"

echo "==> Проверка magics образов (0xA0FFFF9F)"
python3 - "$CORE_FLS" <<'PY'
import struct, sys
with open(sys.argv[1], "rb") as f:
    data = f.read()
sec_len = 31644  # размер secboot-части (W806_secboot.img)
sec_magic = struct.unpack("<I", data[0:4])[0]
app_magic = struct.unpack("<I", data[sec_len:sec_len + 4])[0]
print(f"core fls = {len(data)} байт; secboot@0 = {hex(sec_magic)}, app@0x{sec_len:x} = {hex(app_magic)}")
assert sec_magic == 0xA0FFFF9F and app_magic == 0xA0FFFF9F, "magics образов не совпали"
PY

echo "==> Дополнение 0xFF до 2 МБ (W801) / 1 МБ (W806) + gzip/base64"
mkdir -p "$OUT_DIR"
python3 - "$CORE_FLS" "$OUT_DIR" <<'PY'
import sys, os
with open(sys.argv[1], "rb") as f:
    core = f.read()
outdir = sys.argv[2]
for name, total in (("W80xDemo-W801.fls", 2 * 1024 * 1024), ("W80xDemo-W806.fls", 1024 * 1024)):
    assert len(core) <= total, f"{name}: core {len(core)} больше {total}"
    with open(os.path.join(outdir, name), "wb") as f:
        f.write(core)
        f.write(b"\xFF" * (total - len(core)))
    print(f"{name}: {total} байт (занято {len(core)})")
PY

for b in W80xDemo-W801 W80xDemo-W806; do
  gzip -9 -c "$OUT_DIR/$b.fls" > "$OUT_DIR/$b.fls.gz"
  base64 -w 76 "$OUT_DIR/$b.fls.gz" > "$OUT_DIR/$b.fls.gz.b64"
done
ls -la "$OUT_DIR"
echo "build_demo: готово"
