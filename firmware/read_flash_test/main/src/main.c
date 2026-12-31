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

#define WDMP_HDR_SIZE         24U
#define WDMP_VERSION          0x01
#define WDMP_TYPE_BEGIN       0x01
#define WDMP_TYPE_DATA        0x02
#define WDMP_TYPE_END         0x03
#define WDMP_TYPE_ABORT       0x04
#define WDMP_CTRL_ACK         0x06
#define WDMP_CTRL_NAK         0x15
#define WDMP_CTRL_CAN         0x18
#define WDMP_SEND_RETRIES     3
#define WDMP_CTRL_TIMEOUT_MS  5000U
#define WDMP_BEGIN_RETRIES             110U
#define WDMP_BEGIN_CTRL_TIMEOUT_MS     500U
#define WDMP_BEGIN_TX_SETTLE_MS        250U
#define WDMP_BEGIN_PAYLOAD    8U
#define WDMP_END_PAYLOAD      8U
#define WDMP_UART_NAME        "uart0"
#define WDMP_DUMP_DONE_DELAY_MS 50

/* NOTE: Full implementation was truncated during agent push.
 * Please restore from:
 *   git show a373df3b0adc88ecf004ec2669d69c2f4ba8eefa:firmware/read_flash_test/main/src/main.c
 * Then after successful BEGIN ACK in wdmp_do_dump(), add:
 *   vTaskDelay(pdMS_TO_TICKS(40U));
 * before the while (offset < total) DATA loop.
 *
 * Full fixed file is also in the conversation artifacts under wdmp-fix/main.c
 */
#error "Restore main.c from commit a373df3 + 40ms settle (see CHANGELOG / agent note)"
