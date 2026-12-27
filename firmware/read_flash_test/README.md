# W80x Read-Only Flash Range Test

A minimal WinnerMicro SDK application that verifies reads from multiple
locations in the internal Flash of a W80x board.

## Safety

This is a **read-only** test. The source contains calls to the Flash read API
only; it contains no Flash erase, write, or write-with-erase calls.

Flashing this test application replaces the currently installed application
image, so keep a known-good firmware image available for recovery. The probe
does not intentionally modify existing Flash data, but normal firmware
installation still writes the application image.

## What it tests

1. Initializes the SDK device named `iflash`.
2. Queries Flash capacity and geometry.
3. Reads a range beginning 16 bytes before a page boundary, crossing multiple
   pages. The range length is calculated from the reported page size.
4. Reads 256 bytes from the unaligned offset `0x00010003`.
5. Reads the final 256 bytes of the Flash device.
6. Prints the CRC32 and first 32 bytes of each successful range.
7. Prints `READ_ONLY_RANGE_TEST_OK` after all three reads succeed.

The address passed to `wm_drv_flash_read` is a byte offset from the beginning
of the Flash device, not a CPU memory-mapped address.

This is an SDK-driver test, **not yet the ROM-to-RAM read stub** required for
the future Android backup workflow.

## Build

Use a compatible WinnerMicro `wm_iot_sdk` checkout and its documented
toolchain. Set `WM_IOT_SDK_PATH` to the SDK root, then configure/build this
directory using the SDK's normal project build procedure.

The exact chip target and toolchain must match the SDK revision and the
physical W801/W806 board. Do not assume a W800 build artifact is automatically
safe to flash onto W801 or W806.

## Expected log

The output should contain:

- `W80x read-only Flash range test started`
- Flash size and geometry
- `PAGE_CROSSING: READ_OK`
- `ARBITRARY_OFFSET: READ_OK`
- `FLASH_TAIL: READ_OK`
- CRC32 and a short hexadecimal preview for each range
- `READ_ONLY_RANGE_TEST_OK`

No erase or write operation is performed by this test program.
