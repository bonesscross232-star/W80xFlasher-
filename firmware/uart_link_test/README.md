# W80x UART Link Test firmware

Separate read-only diagnostic firmware for the USB-UART path. It does not call
any internal Flash read, erase, or write API.

## First supported profile

- UART0, 115200 baud, 8N1 (SDK default)
- W801 -> Android DATA payloads of 16 bytes
- 20 ms inter-frame delay
- 10 second run
- ACK for every DATA frame
- up to 3 DATA transmissions per sequence

The Android app sends a 12-byte START payload matching the conservative profile
in `docs/diagnostics/uart-link-stress-test.md`. This firmware rejects other
profiles for now.

## UART ownership

SDK startup initializes UART0 for console output. This application retrieves
the initialized device with `wm_dt_get_device_by_name("uart0")`; it must not
call `wm_drv_uart_init()` a second time. Boot text is emitted before the binary
HELLO frame. No human-readable log is emitted during an active binary session.

## Deterministic payload

For each byte index `i` in a DATA payload:

```
byte = (test_id + sequence * 31 + i * 17 + (sequence >> 8)) & 0xff
```

Shared vector (test_id=0x12345678, sequence=1, payload length=16):

```
97 A8 B9 CA DB EC FD 0E 1F 30 41 52 63 74 85 96
```

All frame integers are little-endian. Header CRC is CRC16-CCITT/FALSE
(init=0xffff, poly=0x1021, xorout=0). Payload CRC is CRC32/IEEE
(init=0xffffffff, reflected poly=0xedb88320, xorout=0xffffffff); empty payload
CRC is zero.

## Current milestone

This is the board-side protocol implementation only. Android parser, service,
screen-off operation, TXT reports, bidirectional payload testing, and W806
support are separate milestones and are not claimed as implemented.

## Build and flashing

The `Build Firmware` GitHub Actions workflow builds this project automatically
for the `feature/uart-link-stress-test` branch using target `w801s` (the W801
board profile). The resulting artifact is named
`uart_link_test-W801-<run number>` and contains the generated `.fls` plus
build metadata. Do not use the older `read_flash_test` image for this test.

This image is not yet hardware-validated. First test only on a W801 board at
115200 baud; do not start a Flash read/erase/write operation during the test.
