# CH34x UART Link Stress Test — protocol v0.1

Status: design baseline for the first implementation. This document does not claim that the firmware or Android test runner is already implemented.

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

The payload is deterministic for the tuple (test_id, sequence, byte_index). The exact generator is specified in the implementation alongside a shared test vector. This lets Android validate the content independently, not merely trust the CRC sent by the board.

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
2. Repeat the identical profile for 5 minutes.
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
