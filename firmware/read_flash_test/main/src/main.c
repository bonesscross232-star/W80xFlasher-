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
#include "wm_drv_gpio.h"

#define LOG_TAG "read_flash_test"
#include "wm_log.h"

#define READ_BLOCK_SIZE       4096U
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
#define WDMP_SEND_RETRIES     3     /* attempts per frame (send + wait)     */
#define WDMP_CTRL_TIMEOUT_MS  5000U /* max wait for ACK/NAK/CAN             */
#define WDMP_BEGIN_PAYLOAD    8U
#define WDMP_END_PAYLOAD      8U
#define WDMP_UART_NAME        "uart0"
#define WDMP_DUMP_DONE_DELAY_MS 50  /* let the app resume its text reader    */

static uint8_t s_read_buffer[READ_BLOCK_SIZE];
static uint8_t s_frame[WDMP_HDR_SIZE + READ_BLOCK_SIZE];

static wm_device_t *s_uart0;

/* W801 kit LED1 is connected to PB5 (GPIO 21), active high. */
#define STATUS_LED_PIN WM_GPIO_NUM_21

enum {
    LED_MODE_IDLE = 0,
    LED_MODE_FLASH_READ,
    LED_MODE_WDMP_TX,
    LED_MODE_WDMP_WAIT,
    LED_MODE_ERROR
};

static volatile uint8_t s_led_mode = LED_MODE_IDLE;
static uint8_t s_wdmp_last_type;
static uint32_t s_wdmp_last_seq;
static uint32_t s_wdmp_last_attempt;
static int s_wdmp_last_control;
static int s_wdmp_tx_failed;

static void status_led_task(void *arg)
{
    (void)arg;

    for (;;) {
        uint32_t period_ms;
        uint32_t phase_ms;
        uint32_t now_ms = (uint32_t)(xTaskGetTickCount() * portTICK_PERIOD_MS);
        uint8_t mode = s_led_mode;
        int led_on = 0;

        switch (mode) {
        case LED_MODE_FLASH_READ:
            period_ms = 200U;
            phase_ms = now_ms % period_ms;
            led_on = (phase_ms < 80U);
            break;
        case LED_MODE_WDMP_TX:
            period_ms = 400U;
            phase_ms = now_ms % period_ms;
            led_on = (phase_ms < 60U);
            break;
        case LED_MODE_WDMP_WAIT:
            period_ms = 600U;
            phase_ms = now_ms % period_ms;
            led_on = (phase_ms < 90U ||
                      (phase_ms >= 180U && phase_ms < 270U));
            break;
        case LED_MODE_ERROR:
            period_ms = 800U;
            phase_ms = now_ms % period_ms;
            led_on = (phase_ms < 60U ||
                      (phase_ms >= 120U && phase_ms < 180U) ||
                      (phase_ms >= 240U && phase_ms < 300U));
            break;
        case LED_MODE_IDLE:
        default:
            period_ms = 1000U;
            phase_ms = now_ms % period_ms;
            led_on = (phase_ms < 60U);
            break;
        }

        if (led_on) {
            (void)wm_drv_gpio_data_set(STATUS_LED_PIN);
        } else {
            (void)wm_drv_gpio_data_reset(STATUS_LED_PIN);
        }

        vTaskDelay(pdMS_TO_TICKS(20U));
    }
}

static int status_led_init(void)
{
    if (wm_drv_gpio_init("gpio") == NULL) {
        return -1;
    }

    if (wm_drv_gpio_iomux_func_sel(STATUS_LED_PIN, WM_GPIO_IOMUX_FUN5) != WM_ERR_SUCCESS ||
        wm_drv_gpio_set_dir(STATUS_LED_PIN, WM_GPIO_DIR_OUTPUT) != WM_ERR_SUCCESS ||
        wm_drv_gpio_data_reset(STATUS_LED_PIN) != WM_ERR_SUCCESS) {
        return -1;
    }

    if (xTaskCreate(status_led_task, "status_led", 512, NULL,
                    tskIDLE_PRIORITY + 1, NULL) != pdPASS) {
        (void)wm_drv_gpio_data_reset(STATUS_LED_PIN);
        return -1;
    }

    return 0;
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

    int written = wm_drv_uart_write(s_uart0, s_frame,
                                   (uint32_t)WDMP_HDR_SIZE + payload_len);
    return (written == (int)(WDMP_HDR_SIZE + payload_len)) ? 0 : -1;
}

/*
 * Wait for a control byte (ACK/NAK/CAN) from the receiver.
 * Noise bytes are ignored.
 * @return the control byte, 0 on timeout.
 */
static int wdmp_wait_ctrl(void)
{
    uint8_t ch = 0U;
    TickType_t started = xTaskGetTickCount();

    for (;;) {
        int len = wm_drv_uart_read(s_uart0, &ch, 1U, 100U);

        if (len == 1 &&
            (ch == WDMP_CTRL_ACK || ch == WDMP_CTRL_NAK ||
             ch == WDMP_CTRL_CAN)) {
            return (int)ch;
        }

        if ((xTaskGetTickCount() - started) * portTICK_PERIOD_MS >=
            (TickType_t)WDMP_CTRL_TIMEOUT_MS) {
            return 0; /* timeout */
        }
        /* noise byte or no data: keep waiting */
    }
}

/*
 * Send one frame and wait for its acknowledgement.
 * @return 0 = ACKed, -1 = driver error, -2 = receiver sent CAN,
 *         -3 = no ACK after WDMP_SEND_RETRIES attempts (ABORT sent).
 */
static const char *wdmp_ctrl_name(int ctl)
{
    switch (ctl) {
    case WDMP_CTRL_ACK:
        return "ACK";
    case WDMP_CTRL_NAK:
        return "NAK";
    case WDMP_CTRL_CAN:
        return "CAN";
    default:
        return "TIMEOUT";
    }
}

static int wdmp_send_frame_retry(uint8_t type, uint32_t seq, uint32_t addr,
                                 const uint8_t *payload, uint16_t payload_len)
{
    for (uint32_t attempt = 0U; attempt < WDMP_SEND_RETRIES; ++attempt) {
        s_wdmp_last_type = type;
        s_wdmp_last_seq = seq;
        s_wdmp_last_attempt = attempt + 1U;
        s_led_mode = LED_MODE_WDMP_TX;

        if (wdmp_send_frame(type, seq, addr, payload, payload_len) != 0) {
            s_wdmp_tx_failed = 1;
            s_led_mode = LED_MODE_ERROR;
            return -1;
        }

        /* Keep UART0 binary-only until the transfer has ended. */
        s_led_mode = LED_MODE_WDMP_WAIT;
        int ctl = wdmp_wait_ctrl();
        s_wdmp_last_control = ctl;

        if (ctl == WDMP_CTRL_ACK) {
            return 0;
        }
        if (ctl == WDMP_CTRL_CAN) {
            return -2;
        }
        /* NAK or timeout: resend the same frame */
    }

    s_led_mode = LED_MODE_ERROR;

    /* Save diagnostics in RAM; do not inject text into the binary UART stream. */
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
                                begin_payload, (uint16_t)WDMP_BEGIN_PAYLOAD);
    if (ret != 0) {
        s_led_mode = LED_MODE_ERROR;
        return (ret == -2) ? -2 : -3;
    }

    while (offset < total) {
        uint32_t remaining = total - offset;
        uint32_t chunk = (remaining > block_size) ? block_size : remaining;

        s_led_mode = LED_MODE_FLASH_READ;
        ret = wm_drv_flash_read(flash, offset, s_read_buffer, chunk);
        if (ret != WM_ERR_SUCCESS) {
            s_led_mode = LED_MODE_ERROR;
            (void)wdmp_send_frame_retry(WDMP_TYPE_ABORT, seq, offset, NULL, 0U);
            return -4;
        }

        crc = crc32_update(crc, s_read_buffer, chunk);
        seq++;

        ret = wdmp_send_frame_retry(WDMP_TYPE_DATA, seq, offset,
                                    s_read_buffer, (uint16_t)chunk);
        if (ret != 0) {
            s_led_mode = LED_MODE_ERROR;
            return (ret == -2) ? -2 : -3;
        }

        offset += chunk;
    }

    uint8_t end_payload[WDMP_END_PAYLOAD];
    put_le32(&end_payload[0], total);
    put_le32(&end_payload[4], crc ^ 0xFFFFFFFFU);
    seq++;

    ret = wdmp_send_frame_retry(WDMP_TYPE_END, seq, total,
                                end_payload, (uint16_t)WDMP_END_PAYLOAD);
    if (ret != 0) {
        s_led_mode = LED_MODE_ERROR;
        return (ret == -2) ? -2 : -3;
    }

    /* Let the app resume its text monitor before logging. */
    s_led_mode = LED_MODE_IDLE;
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
                    s_wdmp_last_type = 0U;
                    s_wdmp_last_seq = 0U;
                    s_wdmp_last_attempt = 0U;
                    s_wdmp_last_control = 0;
                    s_wdmp_tx_failed = 0;

                    int ret = wdmp_do_dump(flash, info);
                    if (ret == -2) {
                        s_led_mode = LED_MODE_ERROR;
                        wm_log_info("Dump canceled by receiver");
                    } else if (ret != 0) {
                        s_led_mode = LED_MODE_ERROR;
                        wm_log_info("Dump failed (code %d)", ret);
                    }

                    if (ret != 0) {
                        wm_log_info("WDMP diag: frame=0x%02X seq=%u attempt=%u ctrl=%s (0x%02X) tx_error=%d",
                                    (unsigned int)s_wdmp_last_type,
                                    (unsigned int)s_wdmp_last_seq,
                                    (unsigned int)s_wdmp_last_attempt,
                                    wdmp_ctrl_name(s_wdmp_last_control),
                                    (unsigned int)s_wdmp_last_control,
                                    s_wdmp_tx_failed);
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
    }

    if (status_led_init() == 0) {
        wm_log_info("Status LED ready: W801 PB5 / GPIO21");
    } else {
        wm_log_warn("Status LED unavailable; continuing without visual status");
    }

    s_led_mode = LED_MODE_FLASH_READ;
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
    s_led_mode = LED_MODE_IDLE;

    if (s_uart0 != NULL) {
        command_loop(flash, &info);
    }

finished:
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(1000));
    }

    return 0;
}
