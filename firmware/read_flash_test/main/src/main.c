/*
 * W80x Read-Only Flash Range Test
 *
 * Verifies reads at several offsets, including an unaligned range crossing
 * page boundaries and the final bytes of the Flash device.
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

#define ARBITRARY_OFFSET 0x00010003U
#define ARBITRARY_LENGTH 256U
#define TAIL_LENGTH      256U
#define PREVIEW_LENGTH   32U
#define READ_BUFFER_SIZE 1024U

static uint8_t s_read_buffer[READ_BUFFER_SIZE];

static uint32_t crc32_ieee(const uint8_t *data, uint32_t length)
{
    uint32_t crc = 0xFFFFFFFFU;

    for (uint32_t i = 0; i < length; ++i) {
        crc ^= data[i];
        for (uint32_t bit = 0; bit < 8U; ++bit) {
            crc = (crc >> 1) ^ ((crc & 1U) ? 0xEDB88320U : 0U);
        }
    }

    return crc ^ 0xFFFFFFFFU;
}

static void print_preview(const uint8_t *data, uint32_t length)
{
    char line[(PREVIEW_LENGTH * 3U) + 1U];
    uint32_t count = (length < PREVIEW_LENGTH) ? length : PREVIEW_LENGTH;
    uint32_t pos = 0;

    for (uint32_t i = 0; i < count; ++i) {
        pos += (uint32_t)snprintf(&line[pos], sizeof(line) - pos,
                                  "%02X ", data[i]);
    }

    line[pos] = '\0';
    wm_log_info("First %u bytes: %s", (unsigned int)count, line);
}

static int read_and_report(wm_device_t *flash, uint32_t flash_size,
                           uint32_t offset, uint32_t length, const char *label)
{
    int ret;

    if (length == 0U || length > sizeof(s_read_buffer) ||
        offset > flash_size || length > (flash_size - offset)) {
        wm_log_error("%s: invalid range offset=0x%08X length=%u",
                     label, (unsigned int)offset, (unsigned int)length);
        return WM_ERR_INVALID_PARAM;
    }

    wm_log_info("%s: reading offset=0x%08X length=%u",
                label, (unsigned int)offset, (unsigned int)length);

    ret = wm_drv_flash_read(flash, offset, s_read_buffer, length);
    if (ret != WM_ERR_SUCCESS) {
        wm_log_error("%s: read failed: %d", label, ret);
        return ret;
    }

    wm_log_info("%s: CRC32=0x%08X", label,
                (unsigned int)crc32_ieee(s_read_buffer, length));
    print_preview(s_read_buffer, length);
    wm_log_info("%s: READ_OK", label);

    return WM_ERR_SUCCESS;
}

int main(void)
{
    wm_device_t *flash = NULL;
    wm_drv_flash_info_t info = { 0 };
    uint32_t cross_offset;
    uint32_t cross_length;
    int ret;

    wm_log_info("W80x read-only Flash range test started");
    wm_log_info("READ ONLY: no Flash erase or write operations are used");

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

    if (info.page_size <= 16U) {
        wm_log_error("Unexpected Flash page size");
        goto finished;
    }

    cross_offset = (uint32_t)info.page_size - 16U;
    cross_length = ((uint32_t)info.page_size * 2U) + 32U;

    if (cross_length > sizeof(s_read_buffer)) {
        wm_log_error("Page size is too large for the test buffer");
        goto finished;
    }

    ret = read_and_report(flash, info.flash_size, cross_offset,
                          cross_length, "PAGE_CROSSING");
    if (ret != WM_ERR_SUCCESS) {
        goto finished;
    }

    ret = read_and_report(flash, info.flash_size, ARBITRARY_OFFSET,
                          ARBITRARY_LENGTH, "ARBITRARY_OFFSET");
    if (ret != WM_ERR_SUCCESS) {
        goto finished;
    }

    ret = read_and_report(flash, info.flash_size,
                          info.flash_size - TAIL_LENGTH,
                          TAIL_LENGTH, "FLASH_TAIL");
    if (ret != WM_ERR_SUCCESS) {
        goto finished;
    }

    wm_log_info("READ_ONLY_RANGE_TEST_OK");
    wm_log_info("READ_ONLY_PROBE_OK");

finished:
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(1000));
    }

    return 0;
}
