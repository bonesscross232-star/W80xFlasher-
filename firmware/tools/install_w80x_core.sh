#!/usr/bin/env bash
# Установка окружения для сборки прошивки W80x: ядро w80x_arduino + тулчейн
# csky + wm_tool + хук сборки .fls.
#
# Официальный установщик через package index на Linux не работает: в архиве
# csky несколько корневых каталогов, а само ядро рассчитано на
# регистронезависимые файловые системы Windows/macOS ({build.arch} = XT804
# против каталогов xt804). Поэтому платформу и тулчейн ставим вручную:
#   1. платформа (release w80x_arduino-0.0.2)  -> ARDUINO_USER_DIR/hardware/w80x_duino/XT804
#   2. gcc csky 2021.04.23                     -> ARDUINO_DATA_DIR/packages/w80x_duino/tools/csky/2021.04.23
#   3. фиксы регистрозависимости (symlink'и)
#   4. wm_tool (компилируется из исходника wm-sdk-w806) + W806_secboot.bin -> <платформа>/tools
#   5. хук <платформа>/tools/build — собирает .fls по recipe.objcopy.fls.pattern
#
# Переменные окружения:
#   ARDUINO_DATA_DIR  данные arduino-cli (по умолчанию ~/.arduino15)
#   ARDUINO_USER_DIR  sketchbook (по умолчанию ~/Arduino)
#   WORK_DIR          каталог загрузок (по умолчанию <скрипт>/.cache)
#   ARDUINO_CLI       готовый бинарник arduino-cli (иначе скачивается v0.35.3)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ARDUINO_DATA_DIR="${ARDUINO_DATA_DIR:-$HOME/.arduino15}"
ARDUINO_USER_DIR="${ARDUINO_USER_DIR:-$HOME/Arduino}"
WORK_DIR="${WORK_DIR:-$HERE/.cache}"

CORE_URL="https://github.com/Hi-LinkDuino/w80x_arduino/releases/download/v0.0.2/w80x_arduino-0.0.2.zip"
CSKY_URL="https://github.com/Hi-LinkDuino/w80x_arduino/releases/download/v0.0.1/csky-elfabiv2-tools-x86_64-minilibc-20210423.tar.gz"
WMSDK_REPO="https://github.com/IOsetting/wm-sdk-w806.git"

PLATFORM_DIR="$ARDUINO_USER_DIR/hardware/w80x_duino/XT804"

echo "==> Каталоги: data=$ARDUINO_DATA_DIR user=$ARDUINO_USER_DIR cache=$WORK_DIR"
mkdir -p "$WORK_DIR" "$ARDUINO_DATA_DIR/packages/w80x_duino/tools" "$PLATFORM_DIR"

echo "==> arduino-cli"
ARDUINO_CLI="${ARDUINO_CLI:-$WORK_DIR/arduino-cli}"
if [ ! -x "$ARDUINO_CLI" ]; then
  wget -q -O "$WORK_DIR/arduino-cli.tar.gz" \
    "https://github.com/arduino/arduino-cli/releases/download/v0.35.3/arduino-cli_0.35.3_Linux_64bit.tar.gz"
  tar -xzf "$WORK_DIR/arduino-cli.tar.gz" -C "$WORK_DIR" arduino-cli
fi

echo "==> Ядро w80x_arduino 0.0.2 (release) -> $PLATFORM_DIR"
if [ ! -f "$PLATFORM_DIR/boards.txt" ]; then
  wget -q -O "$WORK_DIR/w80x_arduino-0.0.2.zip" "$CORE_URL"
  rm -rf "$WORK_DIR/core" && mkdir -p "$WORK_DIR/core"
  unzip -q "$WORK_DIR/w80x_arduino-0.0.2.zip" -d "$WORK_DIR/core"
  cp -a "$WORK_DIR/core/nulllab_w80x_arduino-0.0.2/." "$PLATFORM_DIR/"
fi

echo "==> Фиксы регистрозависимости Linux"
# {build.arch} в platform.txt = XT804, а каталоги ядра названы в нижнем регистре
ln -sfn xt804    "$PLATFORM_DIR/cores/w806/include/arch/XT804"
ln -sfn xt804    "$PLATFORM_DIR/cores/w806/lib/arch/XT804"
ln -sfn Arduino.h "$PLATFORM_DIR/cores/w806/arduino.h"

echo "==> Тулчейн csky -> $ARDUINO_DATA_DIR/packages/w80x_duino/tools/csky/2021.04.23"
CSKY_DIR="$ARDUINO_DATA_DIR/packages/w80x_duino/tools/csky/2021.04.23"
if [ ! -x "$CSKY_DIR/bin/csky-elfabiv2-gcc" ]; then
  wget -q -O "$WORK_DIR/csky-toolchain.tar.gz" "$CSKY_URL"
  mkdir -p "$CSKY_DIR"
  tar -xzf "$WORK_DIR/csky-toolchain.tar.gz" -C "$CSKY_DIR"
fi
"$CSKY_DIR/bin/csky-elfabiv2-gcc" --version | head -1

echo "==> wm_tool (сборка из исходника) и W806_secboot.bin -> $PLATFORM_DIR/tools"
if [ ! -x "$PLATFORM_DIR/tools/wm_tool" ]; then
  if [ ! -f "$WORK_DIR/wm-sdk-w806/tools/W806/wm_tool.c" ]; then
    git clone --depth 1 --filter=blob:none --sparse "$WMSDK_REPO" "$WORK_DIR/wm-sdk-w806"
    git -C "$WORK_DIR/wm-sdk-w806" sparse-checkout set tools/W806
  fi
  mkdir -p "$PLATFORM_DIR/tools"
  gcc "$WORK_DIR/wm-sdk-w806/tools/W806/wm_tool.c" -lpthread -o "$PLATFORM_DIR/tools/wm_tool"
  cp "$WORK_DIR/wm-sdk-w806/tools/W806/W806_secboot.bin" "$PLATFORM_DIR/tools/"
fi

echo "==> Хук сборки .fls -> $PLATFORM_DIR/tools/build"
cat > "$PLATFORM_DIR/tools/build" <<'HOOK'
#!/bin/bash
# Вызывается arduino-cli по recipe.objcopy.fls.pattern: build <wm_tool> <build>\<sketch> <secboot.bin>
# Аргументы приходят в «виндовом» виде (обратные слэши), wm_tool.exe под Linux заменяем своим.
set -e
here="$(cd "$(dirname "$0")" && pwd)"
wm="$1"; [ -x "$here/wm_tool" ] && wm="$here/wm_tool"
name="${2//\\//}"; secbin="${3//\\//}"
dir="$(dirname "$name")"; base="$(basename "$name")"
# run image: заголовок 0x8010000, запуск 0x8010400, обновление 0x8010000
"$wm" -b "$dir/$base.bin" -o "$dir/$base" -it 1 -fc 0 -ra 8010400 -ih 8010000 -ua 8010000 -nh 0 -un 0
# secboot: заголовок 0x8002000, запуск 0x8002400
"$wm" -b "$secbin" -o "$dir/_secboot_tmp" -it 0 -fc 0 -ra 8002400 -ih 8002000 -ua 8010000 -nh 8010000 -un 0
cat "$dir/_secboot_tmp.img" "$dir/$base.img" > "$dir/$base.fls"
rm -f "$dir/_secboot_tmp.img"
echo "fls: $dir/$base.fls"
HOOK
chmod +x "$PLATFORM_DIR/tools/build"

echo "==> Проверка окружения"
"$ARDUINO_CLI" core list
echo "install_w80x_core: готово"
