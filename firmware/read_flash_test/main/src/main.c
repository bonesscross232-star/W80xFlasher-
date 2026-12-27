/*
 * W80x Read-Only Flash Probe
 *
 * Reads the first 256 bytes through WinnerMicro's internal Flash driver
 * and prints them as hexadecimal log lines.
 *
 * SAFETY: this program contains no Flash erase or write calls.
 */

#include <stdint.h>
#include <stdio.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "wm_types.h"
#include "wm_error.h"
#include "wm_drv_flash.h"

#define LOG_TAG "read_flash_test"
#include "wm_log.h"

#define PROBE_LENGTH 256U
#define BYTES_PER_LINE 16U

static uint8_t s_read_buffer[PROBE_LENGTH];

static void print_hex_dump(const uint8_t *data, uint32_t length)
{
    char line[(BYTES_PER_LINE * 3U) + 1U];

    for (uint32_t offset = 0; offset < length; offset += BYTES_PER_LINE) {
        uint32_t count = length - offset;
        if (count > BYTES_PER_LINE) {
            count = BYTES_PER_LINE;
        }

        uint32_t pos = 0;
        for (uint32_t i = 0; i < count; ++i) {
            pos += (uint32_t)snprintf(&line[pos], sizeof(line) - pos,
                                      "%02X ", data[offset + i]);
        }
        line[pos] = '\0';
        wm_log_info("%04X: %s", (unsigned int)offset, line);
    }
}

int main(void)
{
    wm_device_t *flash = NULL;
    wm_drv_flash_info_t info = { 0 };
    int ret;

    wm_log_info("W80x read-only Flash probe started");
    wm_log_info("This test will READ only. It will not erase or write Flash.");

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

    wm_log_info("Flash size: %u bytes", (unsigned int)info.flash_size);
    wm_log_info("Sector size: %u bytes; page size: %u bytes",
                (unsigned int)info.sector_size, (unsigned int)info.page_size);
    wm_log_info("Vendor ID: 0x%02X", (unsigned int)info.vendor_id);

    if (info.flash_size < PROBE_LENGTH) {
        wm_log_error("Flash is smaller than the requested probe range");
        goto finished;
    }

    ret = wm_drv_flash_read(flash, 0U, s_read_buffer, PROBE_LENGTH);
    if (ret != WM_ERR_SUCCESS) {
        wm_log_error("Flash read failed: %d", ret);
        goto finished;
    }

    wm_log_info("Read succeeded: offset=0x00000000 length=%u",
                (unsigned int)PROBE_LENGTH);
    print_hex_dump(s_read_buffer, PROBE_LENGTH);
    wm_log_info("READ_ONLY_PROBE_OK");

finished:
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(1000));
    }

    return 0;
}
