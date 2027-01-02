# CH34x UART Link Stress Test — protocol v0.1

Status: Android LNK1 codec/parser and a UI-independent conservative test engine are implemented on `feature/uart-link-stress-test`; the Release APK and W801/W806 firmware build in CI. The engine now records detailed parser CRC diagnostics, preserves the first parser error observed in each USB read, and reserves report space for the final summary and bounded RAW HEX capture. A first `UartLinkTestService` implementation is now present: it declares the Android 14 `connectedDevice` foreground-service type, owns a `PARTIAL_WAKE_LOCK`, holds a client reference to the shared USB connection manager, exposes a notification Stop action, and persists progress/final report in private preferences. It is not yet wired to a user-facing UI start/restore flow, and has not been tested on hardware; therefore screen-off/background operation is NOT yet accepted. Hardware protocol validation is still pending.

## Goal

Measure the USB-UART path independently from Flash access and WDMP. The W801 generates deterministic data in RAM; Android receives and validates it, then acknowledges each block. This first phase exercises both directions: bulk data W801 -> Android and acknowledgements Android -> W801.

The test firmware is separate from `read_flash_test`. It must not read, erase, or write internal Flash. It must not print text to UART0 while binary test traffic is active.

## First conservative profile

| Parameter | Initial value |
|---|---:|
| UART | 115200 baud, 8N1 |
| Payload per DATA frame | 16 bytes |
| Inter-frame delay | 20 ms |
| Duration | 10 seconds |
| ACK policy | ACK every DATA frame |
| Retry | Up to 3 DATA transmissions; same sequence on retry |
| Test direction | W801 -> Android, with Android -> W801 ACKs |

This is a deliberately light starting point, not a guarantee of success. After it passes, repeat the same profile for 5 minutes before increasing one variable.

## Wire format

All multi-byte integers are little-endian. UART is a byte stream: parsers must accept partial headers, partial payloads, and multiple frames in one read. USB packet/read boundaries have no protocol meaning.

Every frame has a 24-byte header followed by `payload_len` bytes:

| Offset | Size | Field |
|---:|---:|---|
| 0 | 4 | Magic: ASCII `LNK1` |
| 4 | 1 | Protocol version: 1 |
| 5 | 1 | Message type |
| 6 | 2 | Flags, initially zero |
| 8 | 4 | Test ID |
| 12 | 4 | Sequence number |
| 16 | 2 | Payload length |
| 18 | 2 | Header CRC16-CCITT/FALSE over bytes 0..17 |
| 20 | 4 | Payload CRC32/IEEE; CRC of empty payload is zero |
| 24 | N | Payload |

Message types:

| Value | Name | Direction | Meaning |
|---:|---|---|---|
| 0x01 | HELLO | Board -> Android | Announces protocol and ready state |
| 0x02 | START | Android -> Board | Requests a test with explicit parameters |
| 0x03 | STARTED | Board -> Android | Confirms accepted parameters and test ID |
| 0x04 | DATA | Board -> Android | Deterministic test payload |
| 0x05 | ACK | Android -> Board | Confirms a valid DATA sequence |
| 0x06 | NAK | Android -> Board | Rejects a DATA sequence; asks for retransmission |
| 0x07 | STATUS | Android -> Board / Board -> Android | Requests or returns diagnostic counters |
| 0x08 | STOP | Android -> Board | Requests a clean stop |
| 0x09 | RESULT | Board -> Android | Final board-side counters |
| 0x0A | ERROR | Either direction | Protocol/configuration error |

### START payload (12 bytes)

- `u32 duration_ms`
- `u16 payload_size`
- `u16 interval_ms`
- `u16 max_retries`
- `u16 reserved`

The first Android implementation must offer only the conservative profile above; arbitrary values are not exposed until bounds are validated on both sides.

### DATA payload

The payload is deterministic for the tuple (test_id, sequence, byte_index): `byte = (test_id + sequence * 31 + byte_index * 17 + (sequence >> 8)) & 0xFF`. Shared vector: `test_id=0x12345678`, `sequence=1`, `length=16` must produce `97 A8 B9 CA DB EC FD 0E 1F 30 41 52 63 74 85 96`. This lets Android validate the content independently, not merely trust the CRC sent by the board.

### ACK / NAK payload (4 bytes)

- `u32 acknowledged_sequence`

The header sequence must match the acknowledged sequence. ACK is sent only after the Android parser has validated the complete DATA frame, its header CRC, payload CRC, test ID, sequence, and deterministic payload. NAK requests retransmission of that sequence.

### STATUS / RESULT payload (fixed-width counters)

- `u32 generated_frames`
- `u32 uart_write_calls`
- `u32 uart_write_bytes_returned`
- `u32 tx_done_bytes` (when the SDK callback is available)
- `u32 acked_frames`
- `u32 retries`
- `u32 ack_timeouts`
- `u32 nak_received`
- `u32 protocol_errors`

The implementation must version this payload length explicitly and reject unknown lengths rather than silently misparse them.

## Current implementation boundary

- Implemented: LNK1 frame encoder, incremental byte-stream parser, header/payload CRC validation with expected/actual CRC details, deterministic payload validation, conservative START/ACK/NAK exchange, RESULT counter decoding, timestamped event logging, and bounded RAW HEX capture around the first failure. The report reserves space for final counters and RAW HEX so a full event log cannot silently discard the failure evidence.
- Not implemented yet: Android Foreground Service, notification Stop action, partial WakeLock ownership, persisted partial reports, Activity/ViewModel controls, screen-off/background acceptance, Android -> board bulk-data phase, full duplex, and adaptive profile progression.
- The current engine pauses the monitor reader and owns the shared operation slot while it runs. It is a first integration scaffold, not yet a user-accessible or background-safe feature.

## Android background execution and screen-off requirement

**A test that has been started must continue while the display is off, the phone is locked, the app is in the background, and the Activity is not visible.** This is a core acceptance requirement, not a later optimization.

### Runtime architecture

- Run the test engine and continuous USB/UART reader in a dedicated Android `Foreground Service`; neither may depend on the Activity, visible screen, selected tab, or UI lifecycle.
- Inspect the project's actual `targetSdk`, compile SDK, and manifest before choosing foreground-service declarations. On Android versions/target SDKs that require it, declare the appropriate `connectedDevice` foreground-service type and its associated permissions. Do not blindly add permissions without checking the project's SDK configuration and current platform requirements.
- Request notification permission where required by the Android version. Show an ongoing notification while the test runs, including current phase, baud rate, progress or elapsed time, and a Stop action.
- Keep authoritative test state in a service-owned engine/repository. The Activity observes that state when visible; rotating the screen or navigating between tabs must not restart or interrupt the test.
- Use a `PARTIAL_WAKE_LOCK` only for the active test so the CPU can continue processing while the display remains off. Acquire it when the run actually starts and release it on success, failure, cancellation, USB detach, or service shutdown. Never use a screen-bright wake lock.
- Keep the USB connection, permission, endpoint/serial reader, and protocol parser owned by the service or a service-owned connection component. Do not close the port merely because the Activity is paused or destroyed.
- The notification Stop action must request a protocol STOP when possible, finalize counters/report, close resources, release the wake lock, and stop the service.

### Recovery and diagnostics

- Persist bounded diagnostic events and counters during the run, not only at normal completion. A process kill or unexpected service death must not silently erase all evidence.
- Save a partial report on USB detach, reader failure, protocol timeout, or service shutdown. Include the last valid sequence, both sides' latest available counters, first error, and bounded RAW HEX around the failure.
- On USB detach, stop the test safely, mark the result as interrupted, preserve the report, release the wake lock, and update the notification/UI. Do not wait indefinitely for a reconnect.
- When the app is opened again, restore the latest known test state/report from persisted data; never pretend that an interrupted run completed successfully.
- Handle notification permission denial and foreground-service start restrictions explicitly. Explain to the user if the test cannot be started in background mode.

### Screen-off acceptance tests

The Android implementation is not complete until all of these are checked on a real phone:

1. Start the 10-second test, turn the screen off, and verify completion and report persistence.
2. Run the 5-minute profile with the screen off and phone locked; verify counters continue changing and the final result is complete.
3. Put the app in the background and switch between other apps without interrupting the run.
4. Reopen the app and verify that live/final state matches the service-owned state.
5. Disconnect USB during a run; verify a partial report is saved and the UI clearly reports interruption.
6. Rotate the device during a run; verify the selected test and reader remain active.
7. Repeat after explicitly checking the phone manufacturer's battery/background restrictions.

A foreground service and partial wake lock prevent ordinary Activity/display lifecycle suspension, but they cannot guarantee that every phone manufacturer keeps a USB host port powered under every battery-management policy. USB detach, service death, and reader stalls must therefore be detected and reported; real-device testing is mandatory.

## Logging and evidence

### Android short result

Show baud, payload size, duration, bytes received, CRC errors, missing/duplicate frames, retries/timeouts, last valid sequence, and measured payload throughput. On failure, identify the first failing sequence and elapsed time.

### Android diagnostic report (TXT)

Save:
- test parameters and app/board identifiers available to the app;
- phase transitions and baud changes;
- first error and subsequent error events;
- expected/received sequence, lengths, and CRC values;
- counters and timestamps;
- a bounded RAW HEX window around the first failure (before/after bytes);
- final result and board STATUS/RESULT counters.

Do not log every successful DATA frame by default. Keep a bounded event log and bounded raw-byte ring so a long test cannot grow memory without limit.

### Board diagnostics

Keep counters in RAM during binary traffic. Never insert human-readable log lines into an active binary stream. Send RESULT as a protocol frame after the test; text diagnostics, if needed, may be printed only after the binary session has ended. The board must report attempted writes separately from TX-DONE and ACKed frames: a successful driver return is not proof of delivery.

## Test progression

1. Run the conservative 10-second profile at 115200 baud.
2. Repeat the identical profile for 5 minutes, including with the Android screen off and app backgrounded.
3. Change only payload size while keeping baud, interval, and duration fixed.
4. Change only interval/baud in separate experiments.
5. Test Android -> board payload direction separately.
6. Run full duplex only after each one-way direction is characterized.

Do not increase baud and payload size in the same experiment. Record the exact phone, Android version, USB-UART bridge, board, and cable for each test.

## Failure interpretation

- Board TX write count increases but TX-DONE does not: investigate firmware UART driver/interrupt completion.
- TX-DONE increases but Android receives no complete DATA: investigate UART pins, bridge, USB host/driver, and Android reader; do not immediately blame CH34x.
- Android receives valid DATA but board does not count ACK: investigate Android -> bridge -> UART RX path and board control parser.
- Android sees bytes but header/payload CRC fails: retain RAW HEX and compare the first failing frame.
- Board and Android disagree on counters: preserve both reports; a single-sided log cannot locate the loss.

## Safety and scope

This diagnostic firmware is separate from `read_flash_test` and `w80x_blinky`. It performs no Flash erase/write and does not change the existing WDMP implementation. The first milestone is a buildable W801 test image and a documented wire protocol; Android integration and W806 support follow as separate verified steps.
