/*
 * W80x USB-UART link stress test, protocol LNK1 v0.1.
 *
 * This diagnostic image is deliberately independent of read_flash_test and
 * w80x_blinky. It does not access internal Flash.
 *
 * UART0 is initialized by SDK startup for console logging. We reuse that
 * device; calling wm_drv_uart_init("uart0", ...) again would fail.
 */
#include <stdint.h>
#include <stddef.h>
#include <string.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "wm_types.h"
#include "wm_error.h"
#include "wm_dt.h"
#include "wm_drv_uart.h"

#define LOG_TAG "uart_link_test"
#include "wm_log.h"

#define LNK_HEADER_SIZE       24U
#define LNK_VERSION           1U
#define LNK_MAX_PAYLOAD       2048U
#define LNK_MAX_FRAME         (LNK_HEADER_SIZE + LNK_MAX_PAYLOAD)
#define LNK_UART_NAME         "uart0"
#define LNK_ACK_TIMEOUT_MS    500U
#define LNK_RX_POLL_MS        2U

#define LNK_TYPE_HELLO        0x01U
#define LNK_TYPE_START        0x02U
#define LNK_TYPE_STARTED      0x03U
#define LNK_TYPE_DATA         0x04U
#define LNK_TYPE_ACK          0x05U
#define LNK_TYPE_NAK          0x06U
#define LNK_TYPE_STATUS       0x07U
#define LNK_TYPE_STOP         0x08U
#define LNK_TYPE_RESULT       0x09U
#define LNK_TYPE_ERROR        0x0AU

#define LNK_ERR_BAD_PROFILE   1U
#define LNK_ERR_BAD_CONTROL   2U
#define LNK_ERR_TX_FAILED     3U
#define LNK_ERR_ACK_EXHAUSTED 4U

#define PROFILE_DURATION_MS   10000U
#define PROFILE_PAYLOAD_SIZE  16U
#define PROFILE_INTERVAL_MS   20U
#define PROFILE_MAX_RETRIES   3U

typedef struct {
    uint32_t generated_frames;
    uint32_t uart_write_calls;
    uint32_t uart_write_bytes_returned;
    uint32_t acked_frames;
    uint32_t retries;
    uint32_t ack_timeouts;
    uint32_t nak_received;
    uint32_t protocol_errors;
} lnk_counters_t;

static wm_device_t *s_uart;
static volatile uint32_t s_tx_done_bytes;

static uint16_t get_u16(const uint8_t *p)
{
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t get_u32(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static void put_u16(uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)v;
    p[1] = (uint8_t)(v >> 8);
}

static void put_u32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)v;
    p[1] = (uint8_t)(v >> 8);
    p[2] = (uint8_t)(v >> 16);
    p[3] = (uint8_t)(v >> 24);
}

static uint16_t crc16_ccitt_false(const uint8_t *data, size_t len)
{
    uint16_t crc = 0xFFFFU;
    size_t i;
    for (i = 0; i < len; ++i) {
        uint8_t bit;
        crc ^= (uint16_t)data[i] << 8;
        for (bit = 0; bit < 8U; ++bit) {
            crc = (crc & 0x8000U) ? (uint16_t)((crc << 1) ^ 0x1021U)
                                  : (uint16_t)(crc << 1);
        }
    }
    return crc;
}

static uint32_t crc32_ieee(const uint8_t *data, size_t len)
{
    uint32_t crc = 0xFFFFFFFFUL;
    size_t i;
    for (i = 0; i < len; ++i) {
        uint8_t bit;
        crc ^= data[i];
        for (bit = 0; bit < 8U; ++bit) {
            crc = (crc & 1U) ? ((crc >> 1) ^ 0xEDB88320UL) : (crc >> 1);
        }
    }
    return crc ^ 0xFFFFFFFFUL;
}

static void uart_event_callback(wm_device_t *dev, wm_drv_uart_evt_t *event,
                                void *user_data)
{
    (void)dev;
    (void)user_data;
    if (event != NULL && event->type == WM_DRV_UART_TX_DONE) {
        s_tx_done_bytes += event->len;
    }
}

static int send_frame(uint8_t type, uint32_t test_id, uint32_t sequence,
                      const uint8_t *payload, uint16_t payload_len,
                      lnk_counters_t *counters)
{
    static uint8_t frame[LNK_MAX_FRAME];
    int written;

    if (payload_len > LNK_MAX_PAYLOAD || (payload_len > 0U && payload == NULL)) {
        return -1;
    }

    memset(frame, 0, LNK_HEADER_SIZE);
    frame[0] = 'L'; frame[1] = 'N'; frame[2] = 'K'; frame[3] = '1';
    frame[4] = LNK_VERSION;
    frame[5] = type;
    put_u16(&frame[6], 0U);
    put_u32(&frame[8], test_id);
    put_u32(&frame[12], sequence);
    put_u16(&frame[16], payload_len);
    put_u16(&frame[18], crc16_ccitt_false(frame, 18U));
    put_u32(&frame[20], payload_len ? crc32_ieee(payload, payload_len) : 0U);
    if (payload_len) {
        memcpy(&frame[LNK_HEADER_SIZE], payload, payload_len);
    }

    if (counters) counters->uart_write_calls++;
    written = wm_drv_uart_write(s_uart, frame, LNK_HEADER_SIZE + payload_len);
    if (written > 0 && counters) counters->uart_write_bytes_returned += (uint32_t)written;
    return (written == (int)(LNK_HEADER_SIZE + payload_len)) ? written : -1;
}

/* Read one byte before deadline. The UART API returns zero on an empty timeout. */
static int read_byte_until(uint8_t *out, TickType_t deadline)
{
    while ((int32_t)(deadline - xTaskGetTickCount()) > 0) {
        int n = wm_drv_uart_read(s_uart, out, 1U, LNK_RX_POLL_MS);
        if (n == 1) return 1;
        if (n < 0) return -1;
    }
    return 0;
}

/* Stream parser: ignores console/noise until LNK1, then reads a complete frame. */
static int receive_frame(uint8_t *type, uint32_t *test_id, uint32_t *sequence,
                         uint8_t *payload, uint16_t *payload_len,
                         uint32_t timeout_ms)
{
    uint8_t header[LNK_HEADER_SIZE];
    uint8_t b;
    uint32_t matched = 0U;
    TickType_t deadline = xTaskGetTickCount() + pdMS_TO_TICKS(timeout_ms);
    uint16_t len;
    uint32_t i;

    while ((int32_t)(deadline - xTaskGetTickCount()) > 0) {
        int r = read_byte_until(&b, deadline);
        if (r <= 0) return r;
        if (matched == 0U) matched = (b == 'L') ? 1U : 0U;
        else if (matched == 1U) matched = (b == 'N') ? 2U : ((b == 'L') ? 1U : 0U);
        else if (matched == 2U) matched = (b == 'K') ? 3U : ((b == 'L') ? 1U : 0U);
        else if (matched == 3U) matched = (b == '1') ? 4U : ((b == 'L') ? 1U : 0U);
        if (matched == 4U) break;
    }
    if (matched != 4U) return 0;

    header[0] = 'L'; header[1] = 'N'; header[2] = 'K'; header[3] = '1';
    for (i = 4U; i < LNK_HEADER_SIZE; ++i) {
        if (read_byte_until(&header[i], deadline) != 1) return -1;
    }

    if (header[4] != LNK_VERSION ||
        get_u16(&header[18]) != crc16_ccitt_false(header, 18U)) {
        return -1;
    }
    len = get_u16(&header[16]);
    if (len > LNK_MAX_PAYLOAD) return -1;
    for (i = 0U; i < len; ++i) {
        if (read_byte_until(&payload[i], deadline) != 1) return -1;
    }
    if (get_u32(&header[20]) != (len ? crc32_ieee(payload, len) : 0U)) {
        return -1;
    }

    *type = header[5];
    *test_id = get_u32(&header[8]);
    *sequence = get_u32(&header[12]);
    *payload_len = len;
    return 1;
}

static void send_error(uint32_t test_id, uint32_t sequence, uint32_t code,
                       lnk_counters_t *counters)
{
    uint8_t payload[8];
    put_u32(&payload[0], code);
    put_u32(&payload[4], sequence);
    (void)send_frame(LNK_TYPE_ERROR, test_id, sequence, payload, sizeof(payload), counters);
}

static void send_counters(uint8_t type, uint32_t test_id, lnk_counters_t *c)
{
    uint8_t p[36];
    put_u32(&p[0], c->generated_frames);
    put_u32(&p[4], c->uart_write_calls);
    put_u32(&p[8], c->uart_write_bytes_returned);
    put_u32(&p[12], s_tx_done_bytes);
    put_u32(&p[16], c->acked_frames);
    put_u32(&p[20], c->retries);
    put_u32(&p[24], c->ack_timeouts);
    put_u32(&p[28], c->nak_received);
    put_u32(&p[32], c->protocol_errors);
    (void)send_frame(type, test_id, 0U, p, sizeof(p), NULL);
}

static uint8_t pattern_byte(uint32_t test_id, uint32_t sequence, uint32_t index)
{
    return (uint8_t)(test_id + sequence * 31U + index * 17U + (sequence >> 8));
}

static int run_test(uint32_t test_id, const uint8_t *start, lnk_counters_t *c)
{
    uint32_t duration_ms = get_u32(&start[0]);
    uint16_t payload_size = get_u16(&start[4]);
    uint16_t interval_ms = get_u16(&start[6]);
    uint16_t max_retries = get_u16(&start[8]);
    uint8_t started[12];
    uint8_t data[LNK_MAX_PAYLOAD];
    uint8_t rx_payload[LNK_MAX_PAYLOAD];
    uint8_t rx_type;
    uint16_t rx_len;
    uint32_t rx_test_id, rx_seq, seq = 0U, i, attempt;
    TickType_t began;

    if (duration_ms != PROFILE_DURATION_MS ||
        payload_size != PROFILE_PAYLOAD_SIZE ||
        interval_ms != PROFILE_INTERVAL_MS ||
        max_retries != PROFILE_MAX_RETRIES ||
        get_u16(&start[10]) != 0U || test_id == 0U) {
        send_error(test_id, 0U, LNK_ERR_BAD_PROFILE, c);
        return -1;
    }

    memcpy(started, start, sizeof(started));
    if (send_frame(LNK_TYPE_STARTED, test_id, 0U, started, sizeof(started), c) < 0) {
        return -1;
    }

    began = xTaskGetTickCount();
    while ((uint32_t)((xTaskGetTickCount() - began) * portTICK_PERIOD_MS) < duration_ms) {
        int accepted = 0;
        ++seq;
        ++c->generated_frames;
        for (i = 0U; i < payload_size; ++i) data[i] = pattern_byte(test_id, seq, i);

        for (attempt = 0U; attempt < max_retries; ++attempt) {
            if (attempt > 0U) c->retries++;
            if (send_frame(LNK_TYPE_DATA, test_id, seq, data, payload_size, c) < 0) {
                send_error(test_id, seq, LNK_ERR_TX_FAILED, c);
                return -1;
            }

            for (;;) {
                int r = receive_frame(&rx_type, &rx_test_id, &rx_seq,
                                      rx_payload, &rx_len, LNK_ACK_TIMEOUT_MS);
                if (r == 0) {
                    c->ack_timeouts++;
                    break;
                }
                if (r < 0) {
                    c->protocol_errors++;
                    continue;
                }
                if (rx_test_id != test_id) {
                    c->protocol_errors++;
                    continue;
                }
                if (rx_type == LNK_TYPE_STOP) {
                    return 1;
                }
                if (rx_type == LNK_TYPE_STATUS) {
                    send_counters(LNK_TYPE_STATUS, test_id, c);
                    continue;
                }
                if ((rx_type == LNK_TYPE_ACK || rx_type == LNK_TYPE_NAK) &&
                    rx_len == 4U && get_u32(rx_payload) == seq && rx_seq == seq) {
                    if (rx_type == LNK_TYPE_ACK) {
                        ++c->acked_frames;
                        accepted = 1;
                    } else {
                        ++c->nak_received;
                    }
                    break;
                }
                ++c->protocol_errors;
            }
            if (accepted) break;
        }

        if (!accepted) {
            send_error(test_id, seq, LNK_ERR_ACK_EXHAUSTED, c);
            return -1;
        }
        vTaskDelay(pdMS_TO_TICKS(interval_ms));
    }
    return 0;
}

int main(void)
{
    uint8_t type, payload[LNK_MAX_PAYLOAD];
    uint16_t payload_len;
    uint32_t test_id, sequence;
    wm_device_t *uart;

    wm_log_info("UART link test firmware ready; waiting for Android LNK1");

    uart = wm_dt_get_device_by_name(LNK_UART_NAME);
    if (uart == NULL || uart->state != WM_DEV_ST_INITED) {
        wm_log_error("UART0 is not initialized by SDK startup");
        for (;;) vTaskDelay(pdMS_TO_TICKS(1000));
    }
    s_uart = uart;
    (void)wm_drv_uart_register_callback(s_uart, uart_event_callback, NULL);

    /* Initial HELLO follows boot console text; Android parser must resync on LNK1. */
    (void)send_frame(LNK_TYPE_HELLO, 0U, 0U, NULL, 0U, NULL);

    for (;;) {
        int r = receive_frame(&type, &test_id, &sequence,
                              payload, &payload_len, 1000U);
        if (r <= 0) continue;

        if (type == LNK_TYPE_START && payload_len == 12U) {
            lnk_counters_t counters;
            int result;
            memset(&counters, 0, sizeof(counters));
            s_tx_done_bytes = 0U;
            result = run_test(test_id, payload, &counters);
            send_counters(LNK_TYPE_RESULT, test_id, &counters);
            if (result == 1) {
                /* A clean STOP is still reported as a partial result. */
            }
        } else if (type == LNK_TYPE_STATUS && payload_len == 0U) {
            lnk_counters_t empty;
            memset(&empty, 0, sizeof(empty));
            send_counters(LNK_TYPE_STATUS, test_id, &empty);
        } else if (type != LNK_TYPE_STOP) {
            send_error(test_id, sequence, LNK_ERR_BAD_CONTROL, NULL);
        }
    }
    return 0;
}
