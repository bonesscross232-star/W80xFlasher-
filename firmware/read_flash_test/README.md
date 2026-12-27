# W80x Read-Only Flash Test

A minimal WinnerMicro SDK application intended to verify that the SDK Flash
driver can read the Flash device on a W80x board.

## Safety

This is a **read-only** probe. The source contains no calls to Flash erase,
write, or write-with-erase APIs. It reads only the first 256 bytes and prints
them as hexadecimal log lines.

Flashing this test application replaces the currently installed application
image, so keep a known-good firmware image available for recovery. The probe
does not intentionally modify existing Flash data, but normal firmware
installation still writes the application image.

## What it tests

1. Initializes the SDK device named `iflash`.
2. Queries Flash capacity and geometry.
3. Reads 256 bytes starting at Flash offset `0x00000000`.
4. Prints the bytes in the system log.
5. Prints `READ_ONLY_PROBE_OK` when the read succeeds.

This is an SDK-driver test, **not yet the ROM-to-RAM read stub** required for
the future Android backup workflow. It validates the Flash read API first.

## Build

Use a compatible WinnerMicro `wm_iot_sdk` checkout and its documented
toolchain. Set `WM_IOT_SDK_PATH` to the SDK root, then configure/build this
directory using the SDK's normal project build procedure.

The exact chip target and toolchain must match the SDK revision and the
physical W801/W806 board. Do not assume a W800 build artifact is automatically
safe to flash onto W801 or W806.

## Expected log

The output should contain:

- `W80x read-only Flash probe started`
- Flash size and geometry
- 16 lines of hexadecimal data
- `READ_ONLY_PROBE_OK`

No erase or write operation is performed by this test program.
