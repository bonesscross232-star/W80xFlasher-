# USB RX Capture — диагностика CH34x / Android bulk-IN

Status: `UsbRxCapture.kt` and the `AppViewModel.startRawCapture()` API are present on `diag/usb-rx-capture`. A dedicated UI action is not connected yet. No successful hardware capture is claimed.

## Goal

Увидеть, что реально приходит от bulk-IN, без парсера WDMP: размеры чанков, паузы между ними, общая скорость и полнота потока. Использует тот же путь чтения, что и `DumpEngine`:

- `AsyncSerialReader` (Android 13+, очередь UsbRequest в ядре);
- иначе `PortReader(threaded = true)`.

Пока захват идёт, монитор порта приостановлен. Каждый USB-чанк пишется в OutputStream и учитывается в статистике. По окончании (таймаут тишины 3 с, отмена или ошибка) в sink выводится отчёт.

## What is in the branch

Class `UsbRxCapture` (`app/.../serial/UsbRxCapture.kt`):

- same reader path as dump;
- writes all bytes to the chosen file;
- logs the first ~80 chunks (size + HEX);
- final report: reader type, total bytes/chunks, avg rate, max/avg inter-chunk gap, size histogram;
- by default sends `dump\r` after start (`read_flash_test`);
- stops after 3 s of silence (or cancel / 15 s without first byte).

## ViewModel API (UI action not wired yet)

The ViewModel exposes `startRawCapture(uri, sendDumpTrigger = true)`, `cancelCapture()` and `dismissCaptureResult()`. Pass a SAF URI to `startRawCapture`; observe `captureProgress` and `captureRunning`.



UI integration remains separate: add `CreateDocument("application/octet-stream")`, call `model.startRawCapture(uri)`, and display `captureProgress`/`captureRunning`.

## How to read the report

| Observation | Meaning |
|---|---|
| First bytes `57 44 4D 50` | BEGIN arrived (WDMP magic) |
| total bytes ≈ 2 MiB (W801) | Full stream — problem likely in parser/ACK |
| total bytes ≪ expected, max gap ≫ 50 ms | Loss on USB/reader path |
| histogram: many 32/64-byte chunks | Typical CH34x max-packet; normal |
| reader = PortReader(threaded) | Android < 13 or no bulk-IN endpoint |
| reader = AsyncSerialReader | Best path (UsbRequest queue) |

Compare the `.bin` with a reference or enable a synthetic pattern in firmware later.

## Next steps

1. Wire a button under firmware mode «Чтение» (currently a stub).
2. Optional: synthetic pattern in `read_flash_test` for obvious holes.
3. After a stable raw capture, return to full WDMP DATA.

See also: [ROADMAP.md](../../ROADMAP.md) §5, [CHANGELOG.md](../../CHANGELOG.md) Unreleased, [uart-link-stress-test.md](uart-link-stress-test.md).
