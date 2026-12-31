# W80x Blinky — мигалка на WM IoT SDK

«Бегущие огни» по светодиодам китов HLK-W801-KIT и HLK-W806-KIT,
собранные официальным **WM IoT SDK** (v2.4-rc, коммит `cf963cd`) вместо
Arduino-ядра. Заменила Arduino-мигалку W80xDemo при переходе проекта
W80xFlasher на загрузчик последней версии SDK (**Secboot Va.2**):
та же визуальная демонстрация на тех же светодиодах, но образ собран
новым SDK и раскладкой нового загрузчика (app @0x0800F000, XIP-запуск
0x0800F400, обязательная таблица разделов @0xE000).

Готовые артефакты собираются из этих исходников автоматически: workflow
`.github/workflows/build-apk.yml` перед сборкой APK запускает
`firmware/tools/build_blinky.sh` (окружение WM IoT SDK), а задача Gradle
`generateFirmwareAssets` декодирует `firmware/prebuilt/*.b64`, полностью
проверяет образы (магия/типы/адреса/CRC32, секции FLS байт-в-байт) и
укладывает их в ассеты APK.

## Светодиоды

Совпадают с прежней W80xDemo.ino (Arduino-мигалкой):

- HLK-W801-KIT v1.1: LED1..LED7 = PB5, PB25, PB26, PB18, PB17, PB16, PB11;
- HLK-W806-KIT: LED1..LED3 = PB0, PB1, PB2.

Пины, отсутствующие на конкретном ките, переключаются вхолостую — это
безопасно. Шаг бегущего огня — 100 мс. UART0 (115200) несёт обычный
системный лог SDK (строки «W80x blinky…») — виден во вкладке «Монитор»
приложения W80x Flasher.

## Сборка (окружение wm_iot_sdk)

Требуется окружение WM IoT SDK: SDK v2.4-rc (коммит `cf963cd`), csky-тулчейн
2021.04.23, CMake 3.25.1, Ninja, Python с зависимостями SDK — версии и
порядок установки описаны в workflow `.github/workflows/build-firmware.yml`
(шаги «Получить официальный WM IoT SDK» … «Установить C-SKY toolchain»).

```bash
cd firmware/w80x_blinky
python3 $WM_IOT_SDK_PATH/tools/wm/wm.py set-soc w800   # W801 (2 МБ); w806 — 1 МБ
python3 $WM_IOT_SDK_PATH/tools/wm/wm.py build
```

Артефакты в `build/`: `w80x_blinky.fls` (bootloader + app + таблица
разделов), `w80x_blinky.img` (приложение), `bootloader/bootloader.img`
(Secboot Va.2), `partition_table/partition_table.img`.

Скрипт `firmware/tools/build_blinky.sh` собирает оба чипа подряд
(W801 — под soc w801s: тот же кристалл XT804/2 МБ, но полный набор пинов
порта B — светодиоды кита сидят на PB16–PB26), раскладывает артефакты
по каталогам и обновляет `firmware/prebuilt/*.b64`
(`base64 -w 76 <файл> > файл.b64`) для задачи Gradle. Сборка Gradle
проверяет образы по магии/адресам/CRC32 и байт-в-байт сверяет секции
FLS с отдельными образами.

Замечание: `.fls` содержит метку времени сборки, поэтому MD5 плавает;
`.bin` воспроизводится байт-в-байт.
