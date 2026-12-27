# W80x Read-Only Full Flash Sequential Read Test

A minimal WinnerMicro SDK application that reads the complete internal Flash
of a W80x board in fixed-size blocks and calculates a CRC32 over all bytes.

## Safety

This is a **read-only test**. The source calls the Flash read API only; it
contains no Flash erase, write, or write-with-erase calls.

Flashing this test application replaces the currently installed application
image, so keep a known-good firmware image available for recovery. The probe
does not intentionally modify existing Flash data, but normal firmware
installation still writes the application image.

## What it tests

1. Initializes the SDK device named `iflash`.
2. Queries Flash capacity and geometry.
3. Reads from offset zero to the reported end of Flash, without skipping
   ranges, in blocks of up to 4096 bytes.
4. Handles the final block even when the capacity is not a multiple of 4096.
5. Updates one standard IEEE CRC32 across the complete sequence of bytes.
6. Prints progress and a CRC32 for each completed prefix at 64 KiB intervals.
7. Prints the total number of bytes read, final CRC32, and
   `FULL_FLASH_READ_OK` only after the entire range succeeds.

The address passed to `wm_drv_flash_read` is a byte offset from the beginning
of the Flash device, not a CPU memory-mapped address.

This test verifies full-range reading inside the SDK application. It does not
yet transmit raw Flash contents over UART and is **not yet the ROM-to-RAM read
stub** required for the future Android backup workflow.

## Build

Use a compatible WinnerMicro `wm_iot_sdk` checkout and its documented
toolchain. Set `WM_IOT_SDK_PATH` to the SDK root, then configure/build this
directory using the SDK's normal project build procedure.

The exact chip target and toolchain must match the SDK revision and the
physical W801/W806 board. Do not assume a W800 build artifact is automatically
safe to flash onto W801 or W806.

## Expected log

The output should contain:

- `W80x full Flash sequential read test started`
- Flash capacity and geometry
- `READ_PROGRESS` lines at approximately 64 KiB intervals
- `TOTAL_BYTES_READ` equal to the reported Flash capacity
- `FULL_FLASH_CRC32`
- `FULL_FLASH_READ_OK`

A read error prints `READ_FAILED` with the failing offset and stops the scan.
No erase or write operation is performed by this test program.
