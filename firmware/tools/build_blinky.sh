#!/usr/bin/env bash
# Сборка мигалки w80x_blinky (WM IoT SDK v2.4-rc, Secboot Va.2) для чипов
# W801 (soc w801s) и W806 (soc w806) и раскладка артефактов в prebuilt/by-chip/.
#
# Требуется окружение WM IoT SDK (см. firmware/w80x_blinky/README.md):
# переменная WM_IOT_SDK_PATH и установленный csky-тулчейн.
set -euo pipefail

: "${WM_IOT_SDK_PATH:?Установите переменную WM_IOT_SDK_PATH (каталог wm_iot_sdk)}"
[ -f "$WM_IOT_SDK_PATH/tools/wm/wm.py" ] || { echo "Неверный SDK: нет tools/wm/wm.py"; exit 1; }

HERE="$(cd "$(dirname "$0")" && pwd)"
FW_DIR="$HERE/../w80x_blinky"
OUT_DIR="${OUT_DIR:-$HERE/../prebuilt/by-chip}"

build_chip() {
  local SOC="$1" CHIP="$2"
  local OUT="$OUT_DIR/$CHIP"
  echo "=== $SOC -> $CHIP ==="
  mkdir -p "$OUT"
  rm -rf "$FW_DIR/build"
  cd "$FW_DIR"
  python3 "$WM_IOT_SDK_PATH/tools/wm/wm.py" set-soc "$SOC"
  python3 "$WM_IOT_SDK_PATH/tools/wm/wm.py" build
  cd - >/dev/null

  cp "$FW_DIR/build/w80x_blinky.img"  "$OUT/w80x_blinky_${CHIP}.img"
  cp "$FW_DIR/build/w80x_blinky.bin"  "$OUT/w80x_blinky_${CHIP}.bin"
  cp "$FW_DIR/build/w80x_blinky.fls"  "$OUT/w80x_blinky_${CHIP}.fls"
  cp "$FW_DIR/build/partition_table/partition_table.img" "$OUT/partition_table_${CHIP}.img"
  echo "  артефакты $CHIP: img/bin/fls + partition_table"
}

# W801 собирается под soc w801s: тот же XT804/2 МБ, но полный набор пинов PB
# (светодиоды кита W801 на PB16–PB26; в soc w800 эти пины отсутствуют в enum).
build_chip w801s W801
cp "$FW_DIR/build/bootloader/bootloader.img" "$OUT_DIR/bootloader_Secboot_Va.2.img"
echo "  bootloader.img -> $OUT_DIR/bootloader_Secboot_Va.2.img"

build_chip w806 W806

echo "=== Обновление prebuilt (base64) ==="
mkdir -p "$HERE/../prebuilt/first_boot"
base64 -w 76 "$OUT_DIR/bootloader_Secboot_Va.2.img"     > "$HERE/../prebuilt/first_boot/bootloader_Secboot_Va.2.img.b64"
base64 -w 76 "$OUT_DIR/W801/partition_table_W801.img"   > "$HERE/../prebuilt/first_boot/partition_table_W801.img.b64"
base64 -w 76 "$OUT_DIR/W806/partition_table_W806.img"   > "$HERE/../prebuilt/first_boot/partition_table_W806.img.b64"
base64 -w 76 "$OUT_DIR/W801/w80x_blinky_W801.fls"       > "$HERE/../prebuilt/w80x_blinky_W801.fls.b64"
base64 -w 76 "$OUT_DIR/W806/w80x_blinky_W806.fls"       > "$HERE/../prebuilt/w80x_blinky_W806.fls.b64"

echo "=== Итог ==="
ls -la "$OUT_DIR" "$OUT_DIR"/W801 "$OUT_DIR"/W806
ls -la "$HERE/../prebuilt" "$HERE/../prebuilt/first_boot"
echo "Готово. Base64-ассеты firmware/prebuilt/*.b64 готовы к задаче Gradle"
echo "generateFirmwareAssets (локальная сборка APK) или к коммиту (по желанию)."
