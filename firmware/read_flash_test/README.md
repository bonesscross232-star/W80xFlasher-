# W80x Read-Only Full Flash Sequential Read Test + WDMP Dump

A minimal WinnerMicro SDK application that:

1. reads the complete internal Flash of a W80x board in fixed-size blocks
   and calculates one standard IEEE CRC32 over the complete byte stream
   (boot-time self-test);
2. after the self-test, listens on UART0 for the `dump` command and streams
   the full flash image using the **WDMP v1** binary protocol.

## Safety

This is a **read-only test**. The source calls the Flash read API and the
UART read/write APIs only; it contains no Flash erase, write, or
write-with-erase calls.

Flashing this test application replaces the currently installed application
image, so keep a known-good firmware image available for recovery. The dump
does not intentionally modify existing Flash data.

## Boot-time self-test

1. Reuses the UART0 device already initialized by SDK system startup for console logging (it must not be initialized a second time).
2. Initializes the SDK device named `iflash`.
3. Queries Flash capacity and geometry.
4. Reads from offset zero to the reported end of Flash, without skipping
   ranges, using 1024-byte blocks in the current diagnostic build.
5. Updates one standard IEEE CRC32 across the complete sequence of bytes.
6. Prints progress and a prefix CRC32 at 64 KiB intervals.
7. Prints the total number of bytes read, the final CRC32, and
   `FULL_FLASH_READ_OK` only after the entire range succeeds.

## WDMP v1 dump protocol

After the self-test the firmware prints:

```
I/read_flash_test  Ready. Send 'dump' to stream the full flash dump (WDMP v1)
```

Sending the line `dump` (CR/LF terminated) starts the transfer. All numbers
in the protocol are **little-endian**.

### Frame layout (24-byte header + payload)

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | magic `W`,`D`,`M`,`P` (0x57 0x44 0x4D 0x50) |
| 4 | 1 | version = 1 |
| 5 | 1 | type: 0x01 BEGIN, 0x02 DATA, 0x03 END, 0x04 ABORT |
| 6 | 2 | flags = 0 (reserved, e.g. for resume) |
| 8 | 4 | seq — monotonic frame number; BEGIN is 0, DATA starts at 1 |
| 12 | 4 | addr — absolute flash byte offset of the payload start |
| 16 | 2 | payload_len |
| 18 | 2 | hdr_crc16 — CRC16-CCITT/FALSE over header bytes 0..17 |
| 20 | 4 | payload_crc32 — IEEE CRC32 of the payload |
| 24 | … | payload |

Payloads:

- BEGIN: 8 bytes — `u32 total_size`, `u16 block_size`, `u16 reserved`;
- DATA: raw flash bytes (`payload_len` ≤ `block_size` ≤ 4096), `addr` is the
  absolute flash offset;
- END: 8 bytes — `u32 total_size`, `u32 total_crc32` (IEEE CRC32 over the
  whole image);
- ABORT: no payload — sender gives up.

### Flow control

The receiver (Android app) acknowledges every frame with a single byte:

- `0x06` ACK — frame accepted, send the next one;
- `0x15` NAK — frame rejected (CRC mismatch); resend the same frame;
- `0x18` CAN — abort the transfer.

The firmware sends a frame, then waits for a control byte. Noise bytes are
ignored. On NAK or timeout it resends the same frame, then sends an ABORT
frame and stops.

- DATA/END frames: at most 3 attempts, up to 5 s per attempt.
- BEGIN is special: the receiver cannot start the transfer until it gets
  BEGIN, so the firmware keeps retransmitting it for about 83 s (a short
  settle delay after each transmission, then up to 500 ms for the ACK)
  before it sends ABORT. The receiver acknowledges the first BEGIN it
  receives; duplicate BEGIN frames that arrive after the handshake are
  ignored without a second ACK (a second ACK would otherwise be mistaken
  for the acknowledgement of the first DATA frame).

Because every DATA frame carries its absolute flash `addr` and its own CRC32,
the protocol detects gaps, duplicates and corruption; the absolute addressing
also allows a future "resume from address X" extension without changing the
frame format.

The dump itself never calls erase or write on the flash.

### USB bridging note (CH34x adapters, short-packet requirement)

The W801/W806 kits carry a CH34x USB-UART bridge whose bulk endpoints have a
maximum packet size of 32 bytes. The bridge uploads UART data to the USB
host in packets of up to 32 bytes, and **a transmission whose length is an
exact multiple of 32 bytes is uploaded as full packets only, without a
final short packet**. A pending synchronous bulk read on the Android side
completes only on a short packet (or on reaching the requested length), and
the bytes already received are discarded when the read times out. A burst
of exactly N x 32 bytes is therefore silently lost.

BEGIN and END frames are exactly 32 bytes (24-byte header + 8-byte payload)
and were lost this way — 110 consecutive BEGIN retransmissions were never
delivered, while the 24-byte ABORT frame (a short packet) always arrived.
The current firmware uses 1024-byte DATA payloads (24 + 1024 = 1048 bytes),
which also end with a 24-byte short packet. The protocol and Android parser
still allow payloads up to 4096 bytes.

To make every frame deliverable, the firmware appends one filler byte
(0x00) after any frame whose total length is a multiple of 32 bytes, so
each transmission ends with a short packet. The filler is **outside** the
WDMP frame; receivers must treat it as noise and skip it. The Android app's
frame scanner already does this.

A related consequence: long text bursts from the firmware (for example the
WDMP diagnostic trace printed after a transfer) consist mostly of full
32-byte packets and are only partially delivered — typically only the final
short packet plus whatever followed it. This is a limitation of the
synchronous bulk-read API, not of the protocol.

## WDMP diagnostics

During a WDMP operation, the Android app logs:
- the exact trigger command bytes sent to the board;
- each USB read returned by the serial driver (byte count and up to the first 48 bytes in HEX);
- each ACK/NAK/CAN control byte before and after the serial write call;
- frame parsing, sequence, address, payload length, and CRC validation.

Every app log line is prefixed with the elapsed time in milliseconds, so the
app log can be aligned with the `t=…` timestamps of the firmware trace.

The firmware buffers handshake events in RAM while binary transfer is active.
It prints the trace only after the binary exchange stops, so diagnostic text
cannot be inserted into a WDMP frame. The trace includes command acceptance,
frame type/sequence, UART write result versus expected length, TX FIFO
completion, the post-transmission settle delay, each received byte,
ACK/NAK/CAN result, and control-byte timeout. The trace buffer is a bounded
ring: when it overflows, the most recent events are kept and the number of
dropped events is reported. Note that the trace text itself crosses the USB
bridge as a long burst and is subject to the partial-delivery limitation
described in the USB bridging note above.

A successful return from the Android USB write call or firmware UART write
call confirms only that the respective driver call completed; it does not
prove that the byte was observed electrically at the other end. The firmware
UART_RX trace is the confirmation that a control byte reached the MCU UART
driver. Electrical confirmation still requires measurement at the UART pins.

## Expected log

The output should contain:

- `W80x full Flash sequential read test started`
- Flash capacity and geometry
- `READ_PROGRESS` lines at approximately 64 KiB intervals
- `TOTAL_BYTES_READ` equal to the reported Flash capacity
- `FULL_FLASH_CRC32`
- `FULL_FLASH_READ_OK`
- `Ready. Send 'dump' to stream the full flash dump (WDMP v1)`
- after a successful dump: `WDMP dump complete: <N> bytes, total CRC32 0x…`

A read error prints `READ_FAILED` with the failing offset and stops the scan.
No erase or write operation is performed by this test program.

## Build

Use a compatible WinnerMicro `wm_iot_sdk` checkout and its documented
toolchain. Set `WM_IOT_SDK_PATH` to the SDK root, then build this directory
using the SDK's normal project build procedure, e.g.:

```bash
python3 $WM_IOT_SDK_PATH/tools/wm/wm.py set-soc w800    # or w801s / w806
python3 $WM_IOT_SDK_PATH/tools/wm/wm.py build
```

The exact chip target and toolchain must match the SDK revision and the
physical W801/W806 board. Do not assume a W800 build artifact is automatically
safe to flash onto W801 or W806.
## Сборка через GitHub Actions

Для отдельной сборки прошивки используется workflow **Build Firmware** (`.github/workflows/build-firmware.yml`). Он не запускает сборку Android APK.

1. Откройте вкладку **Actions** репозитория.
2. Выберите **Build Firmware** и нажмите **Run workflow**.
3. Выберите SoC:
   - `w800` — плата W801;
   - `w806` — плата W806;
   - `w801s` — плата W801S.
4. После успешной сборки скачайте artifact `read_flash_test-...`. Внутри находится `.fls` и `build-info.txt` с размером, SHA-256 и версиями исходников.

Сборка использует официальный WM IoT SDK `v2.4-rc`, C-SKY toolchain и CMake 3.25.1. Workflow только компилирует и проверяет результат: он не подключается к плате и не выполняет прошивку, стирание или запись Flash.

## Reference binary

A manually uploaded W801 build is kept separately from the project sources:

- `prebuilt/W801/w80x_read_flash_test_W801.fls` — reference FLS image for W801.
- This file was built outside the GitHub Actions workflow. It is retained as a reference/test artifact; GitHub Actions produces its own versioned build artifact.
- The binary is stored unchanged. Its presence here does not mean that the WDMP dump handshake has passed hardware validation.
