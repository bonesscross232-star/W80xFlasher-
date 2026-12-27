/*
 * W80x Read-Only Full Flash Sequential Read Test
 *
 * Reads the complete internal Flash in fixed-size blocks and calculates
 * one standard IEEE CRC32 over the complete byte stream.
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

#define READ_BLOCK_SIZE       4096U
#define PROGRESS_INTERVAL     (64U * 1024U)

static uint8_t s_read_buffer[READ_BLOCK_SIZE];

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
            wm_log_info("READ_PROGRESS: %u/%u bytes (%.1f%%), prefix CRC32=0x%08X",
                        (unsigned int)offset,
                        (unsigned int)info.flash_size,
                        (100.0f * (float)offset) / (float)info.flash_size,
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

finished:
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(1000));
    }

    return 0;
}
