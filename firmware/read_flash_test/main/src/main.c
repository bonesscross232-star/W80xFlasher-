/*
 * W80x Read-Only Full Flash Sequential Read Test + WDMP v1 dump server
 *
 * Part 1 (unchanged): reads the complete internal Flash in fixed-size blocks
 * and calculates one standard IEEE CRC32 over the complete byte stream.
 *
 * Part 2 (new): after the read test, the firmware enters a small command
 * loop on UART0. The command "dump" streams the full flash image using the
 * WDMP v1 binary protocol (framed blocks with per-block CRC32, ACK-based
 * flow control, final END frame with the total size and total CRC32).
 *
 * SAFETY: this program contains no Flash erase or write calls. The dump
 * only reads the flash and writes the bytes to UART0.
 */

#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <ctype.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "wm_types.h"
#include "wm_error.h"
#include "wm_drv_flash.h"
#include "wm_drv_uart.h"

#define LOG_TAG "read_flash_test"
#include "wm_log.h"

#define READ_BLOCK_SIZE       1024U
#define PROGRESS_INTERVAL     (64U * 1024U)

/* ------------------- WDMP v1 protocol (shared with the Android app) ------- */

#define WDMP_HDR_SIZE         24U   /* header bytes before payload           */
#define WDMP_VERSION          0x01
#define WDMP_TYPE_BEGIN       0x01
#define WDMP_TYPE_DATA       0x02
#define WDMP_TYPE_END         0x03
#define WDMP_TYPE_ABORT       0x04
#define WDMP_CTRL_ACK         0x06
#define WDMP_CTRL_NAK         0x15
#define WDMP_CTRL_CAN         0x18
#define WDMP_SEND_RETRIES     3     /* attempts per DATA/END frame (send + wait) */
#define WDMP_CTRL_TIMEOUT_MS  5000U /* max wait for ACK/NAK/CAN (DATA/END)       */
/*
 * BEGIN is retried far more aggressively than DATA/END: the Android side
 * cannot start the transfer until it receives BEGIN, so a lost BEGIN stalls
 * the whole dump. ~110 attempts x (settle + wait) ~= 83 s, which stays
 * inside the app's 90 s BEGIN-wait window.
 *
 * WDMP_BEGIN_TX_SETTLE_MS is a diagnostic: it gives the BEGIN frame time to
 * leave the UART before the ACK polling loop starts.
 */
#define WDMP_BEGIN_RETRIES             110U
#define WDMP_BEGIN_CTRL_TIMEOUT_MS     500U
#define WDMP_BEGIN_TX_SETTLE_MS        250U
#define WDMP_BEGIN_PAYLOAD    8U
#define WDMP_END_PAYLOAD      8U
#define WDMP_UART_NAME        "uart0"
#define WDMP_DUMP_DONE_DELAY_MS 50  /* let the app resume its text reader    */

static uint8_t s_read_buffer[READ_BLOCK_SIZE];
/*
 * One byte beyond the largest frame: a WDMP frame whose total length is a
 * multiple of 32 bytes gets a 0x00 USB short-packet filler appended
 * (see wdmp_wire_length).
 */
static uint8_t s_frame[WDMP_HDR_SIZE + READ_BLOCK_SIZE + 1U];

static wm_device_t *s_uart0;

/* Last WDMP transaction diagnostics; printed only after binary transfer stops. */
static int s_wdmp_last_write_result = -1;
static int s_wdmp_tx_write_result = -1;
static int s_wdmp_last_ctrl = 0;
static uint32_t s_wdmp_attempts = 0U;
static uint8_t s_wdmp_last_type = 0U;
static uint32_t s_wdmp_last_seq = 0U;
static uint32_t s_wdmp_expected_write = 0U;
static uint32_t s_wdmp_rx_count = 0U;
static uint8_t s_wdmp_rx_first[4] = { 0U, 0U, 0U, 0U };
static uint32_t s_wdmp_rx_first_count = 0U;

static uint8_t s_wdmp_rx_last = 0U;

/* TX_DONE callback byte counter. Updated only from the UART ISR callback. */
static volatile uint32_t s_wdmp_tx_done_bytes = 0U;
static int s_wdmp_tx_callback_registered = 0;

static void wdmp_uart_event_callback(wm_device_t *dev,
                                     wm_drv_uart_evt_t *event,
                                     void *user_data)
{
    (void)dev;
    (void)user_data;
    if (event != NULL && event->type == WM_DRV_UART_TX_DONE) {
        s_wdmp_tx_done_bytes += event->len;
    }
}

/*
 * WDMP diagnostic trace. Events are buffered in RAM and printed only after
 * the binary exchange has stopped, so text can never corrupt UART0 frames.
 * The buffer is a ring: when it overflows, the most recent events are kept
 * and the number of dropped events is reported.
 */
#define WDMP_TRACE_CAP 96U
enum {
    WDMP_TRACE_COMMAND = 1U,
    WDMP_TRACE_ATTEMPT = 2U,
    WDMP_TRACE_FRAME_TX = 3U,
    WDMP_TRACE_WAIT_CTRL = 4U,
    WDMP_TRACE_RX_BYTE = 5U,
    WDMP_TRACE_CTRL_RESULT = 6U,
    WDMP_TRACE_TX_CALLBACK = 7U,
    WDMP_TRACE_TX_GUARD = 8U,
    WDMP_TRACE_SETTLE = 9U
};
typedef struct {
    uint32_t tick;
    uint8_t event;
    uint8_t type;
    uint16_t reserved;
    uint32_t seq;
    int32_t value;
    uint32_t extra;
} wdmp_trace_entry_t;
static wdmp_trace_entry_t s_wdmp_trace[WDMP_TRACE_CAP];
static uint32_t s_wdmp_trace_count = 0U;
static uint32_t s_wdmp_trace_dropped = 0U;

static void wdmp_trace_reset(void)
{
    s_wdmp_trace_count = 0U;
    s_wdmp_trace_dropped = 0U;
}

static void wdmp_trace(uint8_t event, uint8_t type, uint32_t seq,
                       int32_t value, uint32_t extra)
{
    uint32_t index;

    if (s_wdmp_trace_count < WDMP_TRACE_CAP) {
        index = s_wdmp_trace_count;
    } else {
        /* Ring: overwrite the oldest entry, count it as dropped. */
        index = s_wdmp_trace_count % WDMP_TRACE_CAP;
        s_wdmp_trace_dropped++;
    }
    s_wdmp_trace_count++;

    wdmp_trace_entry_t *e = &s_wdmp_trace[index];
    e->tick = (uint32_t)(xTaskGetTickCount() * portTICK_PERIOD_MS);
    e->event = event;
    e->type = type;
    e->reserved = 0U;
    e->seq = seq;
    e->value = value;
    e->extra = extra;
}

static void wdmp_trace_dump(void)
{
    uint32_t kept = (s_wdmp_trace_count < WDMP_TRACE_CAP)
                        ? s_wdmp_trace_count
                        : WDMP_TRACE_CAP;
    uint32_t first_slot = (s_wdmp_trace_count < WDMP_TRACE_CAP)
                              ? 0U
                              : (s_wdmp_trace_count % WDMP_TRACE_CAP);

    wm_log_info("WDMP_TRACE_BEGIN entries=%u dropped=%u",
                (unsigned int)kept,
                (unsigned int)s_wdmp_trace_dropped);
    for (uint32_t k = 0U; k < kept; ++k) {
        uint32_t slot = (first_slot + k) % WDMP_TRACE_CAP;
        uint32_t number = s_wdmp_trace_count - kept + k;
        const wdmp_trace_entry_t *e = &s_wdmp_trace[slot];
        switch (e->event) {
        case WDMP_TRACE_COMMAND:
            wm_log_info("WDMP_TRACE[%u] t=%u COMMAND accepted",
                        (unsigned int)number, (unsigned int)e->tick);
            break;
        case WDMP_TRACE_ATTEMPT:
            wm_log_info("WDMP_TRACE[%u] t=%u ATTEMPT type=0x%02X seq=%u attempt=%d",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (int)e->value);
            break;
        case WDMP_TRACE_FRAME_TX:
            wm_log_info("WDMP_TRACE[%u] t=%u UART_TX type=0x%02X seq=%u write=%d expected=%u",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (int)e->value, (unsigned int)e->extra);
            break;
        case WDMP_TRACE_WAIT_CTRL:
            wm_log_info("WDMP_TRACE[%u] t=%u WAIT_CTRL type=0x%02X seq=%u timeout_ms=%u",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (unsigned int)e->extra);
            break;
        case WDMP_TRACE_RX_BYTE:
            wm_log_info("WDMP_TRACE[%u] t=%u UART_RX type=0x%02X seq=%u byte=0x%02X rx_count=%u",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (unsigned int)e->value, (unsigned int)e->extra);
            break;
        case WDMP_TRACE_CTRL_RESULT:
            wm_log_info("WDMP_TRACE[%u] t=%u CTRL_RESULT type=0x%02X seq=%u ctrl=0x%02X",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (unsigned int)e->value);
            break;
        case WDMP_TRACE_TX_CALLBACK:
            wm_log_info("WDMP_TRACE[%u] t=%u TX_CALLBACK type=0x%02X seq=%u done_bytes=%u expected=%u",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (unsigned int)e->value, (unsigned int)e->extra);
            break;
        case WDMP_TRACE_TX_GUARD:
            wm_log_info("WDMP_TRACE[%u] t=%u TX_GUARD type=0x%02X seq=%u delay_ms=%u",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (unsigned int)e->extra);
            break;
        case WDMP_TRACE_SETTLE:
            wm_log_info("WDMP_TRACE[%u] t=%u TX_SETTLE type=0x%02X seq=%u delay_ms=%u",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->type, (unsigned int)e->seq,
                        (unsigned int)e->extra);
            break;
        default:
            wm_log_info("WDMP_TRACE[%u] t=%u UNKNOWN event=%u",
                        (unsigned int)number, (unsigned int)e->tick,
                        (unsigned int)e->event);
            break;
        }
    }
    wm_log_info("WDMP_TRACE_END");
}

static uint32_t crc32_update(uint32_t crc, const uint8_t *data,
                             uint32_t length)
{
    for (uint32_t i = 0; i < length; ++i) {
        crc ^= data[i];
        for (uint32_t bit = 0; bit < 8U; ++bit) {
            crc = (crc >> 1) ^ ((crc & 1U) ? 0xEDB88320U : 0U);
        }
    }

    return crc;
}

/* CRC16-CCITT/FALSE: poly 0x1021, init 0xFFFF, no reflection, no xorout. */
static uint16_t crc16_ccitt(const uint8_t *data, uint32_t length)
{
    uint16_t crc = 0xFFFFU;

    for (uint32_t i = 0; i < length; ++i) {
        crc ^= (uint16_t)((uint16_t)data[i] << 8);
        for (uint32_t bit = 0; bit < 8U; ++bit) {
            crc = (uint16_t)((crc & 0x8000U)
                                 ? ((crc << 1) ^ 0x1021U)
                                 : (crc << 1));
        }
    }

    return crc;
}

static void put_le16(uint8_t *dst, uint16_t value)
{
    dst[0] = (uint8_t)(value & 0xFFU);
    dst[1] = (uint8_t)((value >> 8) & 0xFFU);
}

static void put_le32(uint8_t *dst, uint32_t value)
{
    dst[0] = (uint8_t)(value & 0xFFU);
    dst[1] = (uint8_t)((value >> 8) & 0xFFU);
    dst[2] = (uint8_t)((value >> 16) & 0xFFU);
    dst[3] = (uint8_t)((value >> 24) & 0xFFU);
}

/*
 * Length of the actual UART transmission for a WDMP frame, including the
 * USB short-packet filler when needed.
 *
 * The CH34x USB-UART bridge on the W801/W806 kits uploads UART data to the
 * USB host in packets of up to 32 bytes (its bulk endpoint size). A
 * transmission whose length is an exact multiple of 32 bytes is uploaded as
 * full packets only, without a final short packet; the pending synchronous
 * bulk read on the Android side then never completes (a USB bulk transfer
 * finishes on a short packet or on reaching the requested length) and the
 * already received bytes are discarded when the read times out. Frames
 * hitting the 32-byte boundary (BEGIN and END are exactly 32 bytes)
 * therefore never reached the app, while shorter frames (ABORT, 24 bytes)
 * were always delivered. Appending one 0x00 byte after any such frame
 * guarantees a short final packet and immediate delivery. The filler is
 * outside the WDMP frame; the app's noise scanner skips it.
 */
static uint32_t wdmp_wire_length(uint16_t payload_len)
{
    uint32_t length = (uint32_t)WDMP_HDR_SIZE + payload_len;

    if ((length % 32U) == 0U) {
        length += 1U;
    }

    return length;
}

/*
 * Send one WDMP frame (header + payload) to UART0.
 * @return 0 on success, -1 on driver error.
 */
static int wdmp_send_frame(uint8_t type, uint32_t seq, uint32_t addr,
                          const uint8_t *payload, uint16_t payload_len)
{
    uint8_t *h = s_frame;

    h[0] = 'W';
    h[1] = 'D';
    h[2] = 'M';
    h[3] = 'P';
    h[4] = WDMP_VERSION;
    h[5] = type;
    put_le16(&h[6], 0U);             /* flags */
    put_le32(&h[8], seq);
    put_le32(&h[12], addr);
    put_le16(&h[16], payload_len);
    put_le16(&h[18], crc16_ccitt(h, 18U));
    put_le32(&h[20], crc32_update(0xFFFFFFFFU, payload, payload_len) ^
                                0xFFFFFFFFU);

    if (payload_len > 0U && payload != NULL) {
        memcpy(&h[WDMP_HDR_SIZE], payload, payload_len);
    }

    uint32_t frame_length = (uint32_t)WDMP_HDR_SIZE + payload_len;
    uint32_t wire_length = wdmp_wire_length(payload_len);
    if (wire_length > frame_length) {
        s_frame[frame_length] = 0x00U;  /* USB short-packet filler */
    }

    uint32_t tx_done_before = s_wdmp_tx_done_bytes;
    int written = wm_drv_uart_write(s_uart0, s_frame, wire_length);
    s_wdmp_tx_write_result = written;
    wdmp_trace(WDMP_TRACE_FRAME_TX, type, seq, written, wire_length);

    /*
     * The SDK TX_DONE event means bytes were handed to the hardware FIFO,
     * not that the final stop bit has left the pin. For BEGIN/ABORT only,
     * record the callback byte count and wait a conservative 8N1 wire-time
     * guard after the callback. This is diagnostic only; it is not presented
     * as electrical proof of the TX waveform.
     */
    if (written == (int)wire_length &&
        (type == WDMP_TYPE_BEGIN || type == WDMP_TYPE_ABORT) &&
        s_wdmp_tx_callback_registered) {
        TickType_t started = xTaskGetTickCount();
        uint32_t done_bytes;
        do {
            done_bytes = (uint32_t)(s_wdmp_tx_done_bytes - tx_done_before);
            if (done_bytes >= wire_length) {
                break;
            }
            vTaskDelay(pdMS_TO_TICKS(1U));
        } while ((xTaskGetTickCount() - started) * portTICK_PERIOD_MS < 500U);

        done_bytes = (uint32_t)(s_wdmp_tx_done_bytes - tx_done_before);
        wdmp_trace(WDMP_TRACE_TX_CALLBACK, type, seq,
                   (int32_t)done_bytes, wire_length);

        if (done_bytes >= wire_length) {
            uint32_t baudrate = 115200U;
            (void)wm_drv_uart_get_baudrate(s_uart0, &baudrate);
            if (baudrate == 0U) {
                baudrate = 115200U;
            }
            uint32_t guard_ms =
                ((wire_length * 10U * 1000U) + baudrate - 1U) / baudrate + 2U;
            wdmp_trace(WDMP_TRACE_TX_GUARD, type, seq, 0, guard_ms);
            vTaskDelay(pdMS_TO_TICKS(guard_ms));
        }
    }

    return (written == (int)wire_length) ? 0 : -1;
}

/*
 * Wait for a control byte (ACK/NAK/CAN) from the receiver.
 * Noise bytes are ignored.
 * @return the control byte, 0 on timeout.
 */
static int wdmp_wait_ctrl(uint32_t timeout_ms)
{
    uint8_t ch = 0U;
    TickType_t started = xTaskGetTickCount();
    wdmp_trace(WDMP_TRACE_WAIT_CTRL, s_wdmp_last_type, s_wdmp_last_seq,
               0, timeout_ms);

    for (;;) {
        int len = wm_drv_uart_read(s_uart0, &ch, 1U, 100U);

        if (len == 1) {
            if (s_wdmp_rx_count < UINT32_MAX) {
                s_wdmp_rx_count++;
            }
            if (s_wdmp_rx_first_count < sizeof(s_wdmp_rx_first)) {
                s_wdmp_rx_first[s_wdmp_rx_first_count++] = ch;
            }
            s_wdmp_rx_last = ch;
            wdmp_trace(WDMP_TRACE_RX_BYTE, s_wdmp_last_type,
                       s_wdmp_last_seq, (int32_t)ch, s_wdmp_rx_count);

            if (ch == WDMP_CTRL_ACK || ch == WDMP_CTRL_NAK ||
                ch == WDMP_CTRL_CAN) {
                wdmp_trace(WDMP_TRACE_CTRL_RESULT, s_wdmp_last_type,
                           s_wdmp_last_seq, (int32_t)ch, 0U);
                return (int)ch;
            }
        }

        if ((xTaskGetTickCount() - started) * portTICK_PERIOD_MS >=
            (TickType_t)timeout_ms) {
            wdmp_trace(WDMP_TRACE_CTRL_RESULT, s_wdmp_last_type,
                       s_wdmp_last_seq, 0, timeout_ms);
            return 0; /* timeout */
        }
        /* noise byte or no data: keep waiting */
    }
}

/*
 * Send one frame and wait for its acknowledgement.
 * IMPORTANT: Do not print text to UART0 anywhere in this function.
 * The Android receiver is reading a binary WDMP frame while we wait for ACK;
 * even a log line between TX and ACK corrupts the frame in the receive stream.
 *
 * @param max_attempts   send+wait attempts before giving up.
 * @param ctrl_timeout_ms max wait for a control byte after each attempt.
 * @param tx_settle_ms   optional pause between the transmission and the
 *                       first control-byte read (diagnostic for BEGIN).
 * @return 0 = ACKed, -1 = driver error, -2 = receiver sent CAN,
 *         -3 = no ACK after max_attempts attempts (ABORT sent).
 */
static int wdmp_send_frame_retry(uint8_t type, uint32_t seq, uint32_t addr,
                                 const uint8_t *payload, uint16_t payload_len,
                                 uint32_t max_attempts, uint32_t ctrl_timeout_ms,
                                 uint32_t tx_settle_ms)
{
    s_wdmp_last_type = type;
    s_wdmp_last_seq = seq;
    s_wdmp_attempts = 0U;
    s_wdmp_last_ctrl = 0;
    s_wdmp_last_write_result = -1;
    s_wdmp_rx_count = 0U;
    s_wdmp_rx_first_count = 0U;
    s_wdmp_rx_last = 0U;
    memset(s_wdmp_rx_first, 0, sizeof(s_wdmp_rx_first));

    for (uint32_t attempt = 0U; attempt < max_attempts; ++attempt) {
        s_wdmp_attempts = attempt + 1U;
        wdmp_trace(WDMP_TRACE_ATTEMPT, type, seq,
                   (int32_t)s_wdmp_attempts, 0U);
        int tx_status = wdmp_send_frame(type, seq, addr, payload, payload_len);
        s_wdmp_last_write_result = s_wdmp_tx_write_result;
        s_wdmp_expected_write = wdmp_wire_length(payload_len);
        if (tx_status != 0) {
            return -1;
        }

        /*
         * Diagnostic settle: let the frame leave the UART before the ACK
         * polling loop starts. Only BEGIN uses a non-zero delay.
         */
        if (tx_settle_ms > 0U) {
            wdmp_trace(WDMP_TRACE_SETTLE, type, seq, 0, tx_settle_ms);
            vTaskDelay(pdMS_TO_TICKS(tx_settle_ms));
        }

        int ctl = wdmp_wait_ctrl(ctrl_timeout_ms);
        s_wdmp_last_ctrl = ctl;

        if (ctl == WDMP_CTRL_ACK) {
            return 0;
        }
        if (ctl == WDMP_CTRL_CAN) {
            return -2;
        }
        /* NAK or timeout: resend the same frame without UART text output. */
    }

    /* Best-effort ABORT; keep UART0 binary-only until the transfer returns. */
    (void)wdmp_send_frame(WDMP_TYPE_ABORT, seq, addr, NULL, 0U);
    return -3;
}

/*
 * Stream the whole flash image with the WDMP v1 protocol.
 * @return 0 on success, negative error code otherwise.
 */
static int wdmp_do_dump(wm_device_t *flash, const wm_drv_flash_info_t *info)
{
    uint32_t total = info->flash_size;
    uint32_t block_size =
        (total < READ_BLOCK_SIZE) ? total : READ_BLOCK_SIZE;
    uint32_t offset = 0U;
    uint32_t seq = 0U;             /* BEGIN is frame 0 */
    uint32_t crc = 0xFFFFFFFFU;
    int ret;

    uint8_t begin_payload[WDMP_BEGIN_PAYLOAD];
    put_le32(&begin_payload[0], total);
    put_le16(&begin_payload[4], (uint16_t)block_size);
    put_le16(&begin_payload[6], 0U);

    ret = wdmp_send_frame_retry(WDMP_TYPE_BEGIN, seq, 0U,
                                begin_payload, (uint16_t)WDMP_BEGIN_PAYLOAD,
                                WDMP_BEGIN_RETRIES, WDMP_BEGIN_CTRL_TIMEOUT_MS,
                                WDMP_BEGIN_TX_SETTLE_MS);
    if (ret != 0) {
        return (ret == -2) ? -2 : -3;
    }

    /*
     * After BEGIN is ACKed the Android receiver (especially PortReader on
     * Android 12) may still be finishing openOutput()/logging before it
     * starts scanning for the first DATA magic. A short settle gives the
     * host time to keep continuous bulk-IN requests active before we blast
     * a multi-kilobyte DATA frame into the CH34x FIFO.
     */
    vTaskDelay(pdMS_TO_TICKS(40U));

    while (offset < total) {
        uint32_t remaining = total - offset;
        uint32_t chunk = (remaining > block_size) ? block_size : remaining;

        ret = wm_drv_flash_read(flash, offset, s_read_buffer, chunk);
        if (ret != WM_ERR_SUCCESS) {
            (void)wdmp_send_frame_retry(WDMP_TYPE_ABORT, seq, offset, NULL, 0U,
                                        WDMP_SEND_RETRIES, WDMP_CTRL_TIMEOUT_MS, 0U);
            return -4;
        }

        crc = crc32_update(crc, s_read_buffer, chunk);
        seq++;

        ret = wdmp_send_frame_retry(WDMP_TYPE_DATA, seq, offset,
                                    s_read_buffer, (uint16_t)chunk,
                                    WDMP_SEND_RETRIES, WDMP_CTRL_TIMEOUT_MS, 0U);
        if (ret != 0) {
            return (ret == -2) ? -2 : -3;
        }

        offset += chunk;
    }

    uint8_t end_payload[WDMP_END_PAYLOAD];
    put_le32(&end_payload[0], total);
    put_le32(&end_payload[4], crc ^ 0xFFFFFFFFU);
    seq++;

    ret = wdmp_send_frame_retry(WDMP_TYPE_END, seq, total,
                                end_payload, (uint16_t)WDMP_END_PAYLOAD,
                                WDMP_SEND_RETRIES, WDMP_CTRL_TIMEOUT_MS, 0U);
    if (ret != 0) {
        return (ret == -2) ? -2 : -3;
    }

    /* let the app resume its text monitor before logging */
    vTaskDelay(pdMS_TO_TICKS(WDMP_DUMP_DONE_DELAY_MS));
    wm_log_info("WDMP dump complete: %u bytes, total CRC32 0x%08X",
                (unsigned int)total,
                (unsigned int)(crc ^ 0xFFFFFFFFU));
    return 0;
}

/* ------------------------- UART0 command loop ---------------------------- */

#define CMD_LINE_MAX 16

static int command_is_dump(const char *line, uint32_t length)
{
    /* Do not inspect bytes beyond the received command length. */
    return length == 4U &&
           tolower((unsigned char)line[0]) == 'd' &&
           tolower((unsigned char)line[1]) == 'u' &&
           tolower((unsigned char)line[2]) == 'm' &&
           tolower((unsigned char)line[3]) == 'p';
}

/*
 * Read lines from UART0. "dump" starts the WDMP dump; unknown commands
 * are answered with a short hint. Runs forever.
 */
static void command_loop(wm_device_t *flash, const wm_drv_flash_info_t *info)
{
    char line[CMD_LINE_MAX];
    uint32_t pos = 0U;
    int line_overflow = 0;

    wm_log_info("Ready. Send 'dump' to stream the full flash dump (WDMP v1)");

    for (;;) {
        uint8_t ch = 0U;
        int len = wm_drv_uart_read(s_uart0, &ch, 1U, 100U);

        if (len != 1) {
            continue; /* no data within 100 ms */
        }

        if (ch == '\r' || ch == '\n') {
            if (pos > 0U || line_overflow) {
                line[pos] = '\0';

                if (!line_overflow && command_is_dump(line, pos)) {
                    wdmp_trace_reset();
                    wdmp_trace(WDMP_TRACE_COMMAND, 0U, 0U, 0, 0U);
                    int ret = wdmp_do_dump(flash, info);
                    /* All trace output is delayed until binary UART traffic has stopped. */
                    wdmp_trace_dump();
                    if (ret == -2) {
                        wm_log_info("WDMP canceled by receiver: type=0x%02X seq=%u attempts=%u write=%d/%u last_ctrl=0x%02X",
                                    (unsigned int)s_wdmp_last_type,
                                    (unsigned int)s_wdmp_last_seq,
                                    (unsigned int)s_wdmp_attempts,
                                    s_wdmp_last_write_result,
                                    (unsigned int)s_wdmp_expected_write,
                                    (unsigned int)s_wdmp_last_ctrl);
                    } else if (ret != 0) {
                        wm_log_error("WDMP failed: code=%d type=0x%02X seq=%u attempts=%u write=%d/%u last_ctrl=0x%02X rx=%u first=%02X%02X%02X%02X last=%02X",
                                     ret,
                                     (unsigned int)s_wdmp_last_type,
                                     (unsigned int)s_wdmp_last_seq,
                                     (unsigned int)s_wdmp_attempts,
                                     s_wdmp_last_write_result,
                                     (unsigned int)s_wdmp_expected_write,
                                     (unsigned int)s_wdmp_last_ctrl,
                                     (unsigned int)s_wdmp_rx_count,
                                     (unsigned int)s_wdmp_rx_first[0],
                                     (unsigned int)s_wdmp_rx_first[1],
                                     (unsigned int)s_wdmp_rx_first[2],
                                     (unsigned int)s_wdmp_rx_first[3],
                                     (unsigned int)s_wdmp_rx_last);
                    }
                } else {
                    wm_log_info("Unknown or too long command. Available: dump");
                }
                pos = 0U;
                line_overflow = 0;
            }
        } else if (isprint((int)ch)) {
            if (pos < CMD_LINE_MAX - 1U) {
                line[pos++] = (char)ch;
            } else {
                line_overflow = 1;
            }
        } else {
            /* ignore other control bytes */
        }
    }
}

/* ------------------------------- main ------------------------------------- */

int main(void)
{
    wm_device_t *flash = NULL;
    wm_drv_flash_info_t info = { 0 };
    uint32_t offset = 0U;
    uint32_t crc = 0xFFFFFFFFU;
    uint32_t next_progress = PROGRESS_INTERVAL;
    int ret;

    wm_log_info("W80x full Flash sequential read test started");
    wm_log_info("READ ONLY: no Flash erase or write operations are used");
    wm_log_info("Read block size: %u bytes", (unsigned int)READ_BLOCK_SIZE);

    /* The SDK system startup already initializes CONFIG_LOG_PRINT_UART_DEVICE
     * (UART0 in this project) for wm_log output. wm_drv_uart_init() explicitly
     * rejects repeated initialization, so obtain and reuse the initialized
     * device instead of trying to initialize UART0 a second time. */
    s_uart0 = wm_dt_get_device_by_name(WDMP_UART_NAME);
    if (s_uart0 == NULL || s_uart0->state != WM_DEV_ST_INITED) {
        s_uart0 = NULL;
        wm_log_error("UART0 is unavailable or not initialized by the SDK");
    } else {
        wm_log_info("UART0 ready: reusing SDK console device");
        int cb_ret = wm_drv_uart_register_callback(s_uart0,
                                                   wdmp_uart_event_callback,
                                                   NULL);
        s_wdmp_tx_callback_registered = (cb_ret == WM_ERR_SUCCESS);
        wm_log_info("UART0 TX callback registration: %d",
                    cb_ret);
    }

    flash = wm_drv_flash_init("iflash");
    if (flash == NULL) {
        wm_log_error("Flash driver initialization failed");
        goto finished;
    }

    ret = wm_drv_flash_get_device_info(flash, &info);
    if (ret != WM_ERR_SUCCESS) {
        wm_log_error("Flash info query failed: %d", ret);
        goto finished;
    }

    if (info.flash_size == 0U) {
        wm_log_error("Flash reports zero capacity");
        goto finished;
    }

    wm_log_info("Flash capacity: %u bytes", (unsigned int)info.flash_size);
    wm_log_info("Sector size: %u bytes; page size: %u bytes",
                (unsigned int)info.sector_size, (unsigned int)info.page_size);
    wm_log_info("Starting sequential read from offset 0x00000000");

    while (offset < info.flash_size) {
        uint32_t remaining = info.flash_size - offset;
        uint32_t chunk_length = (remaining > READ_BLOCK_SIZE)
                                    ? READ_BLOCK_SIZE
                                    : remaining;

        ret = wm_drv_flash_read(flash, offset, s_read_buffer, chunk_length);
        if (ret != WM_ERR_SUCCESS) {
            wm_log_error("READ_FAILED offset=0x%08X length=%u error=%d",
                         (unsigned int)offset,
                         (unsigned int)chunk_length, ret);
            goto finished;
        }

        crc = crc32_update(crc, s_read_buffer, chunk_length);
        offset += chunk_length;

        if (offset >= next_progress || offset == info.flash_size) {
            wm_log_info("READ_PROGRESS: %u/%u bytes (%u%%), prefix CRC32=0x%08X",
                        (unsigned int)offset,
                        (unsigned int)info.flash_size,
                        (unsigned int)((offset * 100U) / info.flash_size),
                        (unsigned int)(crc ^ 0xFFFFFFFFU));

            while (next_progress <= offset &&
                   next_progress <= (UINT32_MAX - PROGRESS_INTERVAL)) {
                next_progress += PROGRESS_INTERVAL;
            }
        }
    }

    wm_log_info("TOTAL_BYTES_READ: %u", (unsigned int)offset);
    wm_log_info("FULL_FLASH_CRC32: 0x%08X",
                (unsigned int)(crc ^ 0xFFFFFFFFU));
    wm_log_info("FULL_FLASH_READ_OK");

    if (s_uart0 != NULL) {
        command_loop(flash, &info);
    }

finished:
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(1000));
    }

    return 0;
}