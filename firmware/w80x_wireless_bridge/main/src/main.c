/*
 * w80x_wireless_bridge — беспроводной мост W80x (Wi-Fi, протокол WWB v1).
 *
 * Поднимает SoftAP (W80x-Bridge / 192.168.4.1) и TCP-сервер на порту 3333.
 * До команды HELLO канал прозрачен (баннер + мини-CLI info/ping);
 * после HELLO — режим протокола WWB:
 *
 *   HELLO  — параметры моста (OTA-окно, max_write);
 *   WRITE  — последовательная запись образа приложения в раздел app_ota
 *            через wm_ota_ops (как examples/ota/ota_ops из wm_iot_sdk);
 *   END    — wm_ota_ops_end (проверка заголовка и CRC образа);
 *   REBOOT — wm_ota_ops_reboot (secboot применяет образ);
 *   CONSOLE— мини-CLI, ответ оборачивается в кадр CONSOLE.
 *
 * Спецификация протокола: docs/wwb-protocol.md репозитория приложения
 * W80x Flasher. Полное стирание и запись загрузчика/таблицы разделов
 * по беспроводному каналу не поддерживаются (см. §5 спецификации).
 */

#include <string.h>
#include <stdio.h>
#include <stdint.h>

#include "wmsdk_config.h"
#include "wm_types.h"
#include "wm_error.h"

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#include "lwip/sockets.h"
#include "lwip/netdb.h"
#include "lwip/ip_addr.h"

#include "wm_event.h"
#include "wm_wifi.h"
#include "wm_nm_api.h"

#include "wm_ota_ops.h"

#define LOG_TAG "wwb"
#include "wm_log.h"

/* ------------------------------- настройки AP ------------------------------ */

#ifndef WWB_AP_SSID
#define WWB_AP_SSID  "W80x-Bridge"
#endif
#ifndef WWB_AP_PASS
#define WWB_AP_PASS  "w80xbridge"
#endif
#define WWB_AP_CHANNEL      1
#define WWB_AP_MAX_STA      1
#define WWB_TCP_PORT        3333
#define WWB_AP_IP_TEXT      "192.168.4.1"

#define WWB_BANNER \
    "W80x Wireless Bridge v1.0.0 ready\r\n" \
    "Protocol: WWB v1 (docs/wwb-protocol.md). Console: info, ping.\r\n"

/* ------------------------------- протокол WWB ----------------------------- */

#define WWB_MAGIC_0         0xA5
#define WWB_MAGIC_1         0x5A
#define WWB_VERSION         0x01

#define WWB_CMD_HELLO       0x01
#define WWB_CMD_CONSOLE     0x02
#define WWB_CMD_WRITE       0x03
#define WWB_CMD_END         0x04
#define WWB_CMD_REBOOT      0x05
#define WWB_CMD_ERASE       0x06 /* зарезервировано v2 */
#define WWB_CMD_READ        0x07 /* зарезервировано v2 */

#define WWB_RSP_CONSOLE     0x02
#define WWB_RSP_ACK         0x8F
#define WWB_RSP_NAK         0x8E

#define WWB_ERR_ARGS        0x01
#define WWB_ERR_FLASH       0x02
#define WWB_ERR_TOO_LARGE   0x03
#define WWB_ERR_UNSUPPORTED 0x04
#define WWB_ERR_STATE       0x05

#define WWB_OVERHEAD        6
#define WWB_MAX_PAYLOAD     1024
#define WWB_MAX_FRAME       (WWB_OVERHEAD + WWB_MAX_PAYLOAD)

#define WWB_CLI_MAX         96

/* CRC16-CCITT/FALSE: poly 0x1021, init 0xFFFF, без отражений (спецификация). */
static uint16_t wwb_crc16(const uint8_t *data, uint32_t len)
{
    uint16_t crc = 0xFFFFU;

    for (uint32_t i = 0U; i < len; ++i) {
        crc ^= (uint16_t)((uint16_t)data[i] << 8);
        for (uint32_t bit = 0U; bit < 8U; ++bit) {
            crc = (uint16_t)((crc & 0x8000U)
                                 ? ((crc << 1) ^ 0x1021U)
                                 : (crc << 1));
        }
    }
    return crc;
}

/* ------------------------------- состояние сессии -------------------------- */

typedef enum {
    WWB_MODE_CONSOLE = 0,   /* прозрачный режим до HELLO */
    WWB_MODE_PROTO   = 1   /* режим протокола после HELLO */
} wwb_mode_t;

/* Приёмник кадров: собирает кадр из потока, попутно отдавая байты консоли. */
typedef struct {
    uint8_t frame[WWB_MAX_FRAME];
    uint32_t frame_len;      /* сколько уже собрано */
    uint32_t frame_need;     /* сколько нужно всего (после заголовка известно) */
    uint8_t cmd;
} wwb_rx_t;

static struct {
    wwb_mode_t mode;
    wwb_rx_t rx;
    int sock;                 /* активный клиент, -1 — нет */

    /* OTA-сессия */
    wm_ota_ops_ctx_t ota;
    uint8_t ota_active;       /* begin прошёл, end ещё не прош */
    uint8_t ota_bytes_seen;  /* пришёл хотя бы один WRITE */
} s_wwb;

/* ------------------------------- кадры: отправка --------------------------- */

static int wwb_send_all(int sock, const uint8_t *data, uint32_t len)
{
    uint32_t off = 0U;

    while (off < len) {
        int sent = send(sock, data + off, len - off, 0);
        if (sent <= 0) {
            return -1;
        }
        off += (uint32_t)sent;
    }
    return 0;
}

static int wwb_send_frame(int sock, uint8_t cmd, const uint8_t *payload,
                          uint16_t payload_len)
{
    uint8_t frame[WWB_OVERHEAD + WWB_MAX_PAYLOAD];

    if (payload_len > WWB_MAX_PAYLOAD) {
        return -1;
    }

    frame[0] = WWB_MAGIC_0;
    frame[1] = WWB_MAGIC_1;
    frame[2] = cmd;
    frame[3] = (uint8_t)(payload_len & 0xFFU);
    frame[4] = (uint8_t)((payload_len >> 8) & 0xFFU);
    if (payload_len > 0U) {
        memcpy(&frame[5], payload, payload_len);
    }
    uint16_t crc = wwb_crc16(frame, 5U + payload_len);
    frame[5U + payload_len] = (uint8_t)((crc >> 8) & 0xFFU);
    frame[5U + payload_len + 1U] = (uint8_t)(crc & 0xFFU);

    return wwb_send_all(sock, frame, WWB_OVERHEAD + payload_len);
}

static int wwb_send_ack(int sock, uint8_t cmd)
{
    uint8_t payload[1] = { cmd };
    return wwb_send_frame(sock, WWB_RSP_ACK, payload, 1U);
}

static int wwb_send_nak(int sock, uint8_t cmd, uint8_t error)
{
    uint8_t payload[2] = { cmd, error };
    return wwb_send_frame(sock, WWB_RSP_NAK, payload, 2U);
}

static int wwb_send_console(int sock, const char *text)
{
    uint32_t len = (uint32_t)strlen(text);

    while (len > 0U) {
        uint16_t chunk = (len > WWB_MAX_PAYLOAD) ? (uint16_t)WWB_MAX_PAYLOAD
                                                 : (uint16_t)len;
        if (wwb_send_frame(sock, WWB_RSP_CONSOLE,
                           (const uint8_t *)text, chunk) != 0) {
            return -1;
        }
        text += chunk;
        len -= chunk;
    }
    return 0;
}

/* ------------------------------- мини-CLI консоли -------------------------- */

static void wwb_cli_answer(int sock, const char *line)
{
    if (strcmp(line, "ping") == 0) {
        if (s_wwb.mode == WWB_MODE_PROTO) {
            (void)wwb_send_console(sock, "pong\r\n");
        } else {
            (void)wwb_send_all(sock, (const uint8_t *)"pong\r\n", 6U);
        }
    } else if (strcmp(line, "info") == 0) {
        char buf[160];
        char version[32] = { 0 };
        (void)wm_ota_ops_get_version(version);
        (void)snprintf(buf, sizeof(buf),
                        "bridge: w80x_wireless_bridge v1.0.0, WWB v%u\r\n"
                        "fw_version: %s\r\n",
                        (unsigned)WWB_VERSION,
                        version[0] ? version : "unknown");
        if (s_wwb.mode == WWB_MODE_PROTO) {
            (void)wwb_send_console(sock, buf);
        } else {
            (void)wwb_send_all(sock, (const uint8_t *)buf, (uint32_t)strlen(buf));
        }
    } else if (line[0] != '\0') {
        const char *hint = "unknown command, available: info, ping\r\n";
        if (s_wwb.mode == WWB_MODE_PROTO) {
            (void)wwb_send_console(sock, hint);
        } else {
            (void)wwb_send_all(sock, (const uint8_t *)hint, (uint32_t)strlen(hint));
        }
    }
}

/** Разобрать payload CONSOLE-кадра построчно и ответить мини-CLI. */
static void wwb_cli_frame(int sock, const uint8_t *payload, uint16_t len)
{
    char line[WWB_CLI_MAX];
    uint32_t line_len = 0U;

    for (uint16_t i = 0U; i < len; ++i) {
        uint8_t b = payload[i];
        if (b == '\r' || b == '\n') {
            if (line_len > 0U) {
                line[line_len] = '\0';
                wwb_cli_answer(sock, line);
                line_len = 0U;
            }
        } else if (b >= 0x20U && b < 0x7FU && line_len + 1U < sizeof(line)) {
            line[line_len++] = (char)b;
        }
    }
    if (line_len > 0U) {
        line[line_len] = '\0';
        wwb_cli_answer(sock, line);
    }
}

/* ------------------------------- обработка кадров WWB ---------------------- */

static void wwb_on_hello(int sock, const uint8_t *payload, uint16_t len)
{
    if (len < 1U || payload[0] != WWB_VERSION) {
        (void)wwb_send_nak(sock, WWB_CMD_HELLO, WWB_ERR_ARGS);
        return;
    }

    wm_ota_ops_ctx_t probe;
    uint32_t ota_size = 0U;

    memset(&probe, 0, sizeof(probe));
    if (wm_ota_ops_get_ota_partition(&probe) == WM_ERR_SUCCESS) {
        ota_size = probe.app_ota_size;
    }

    uint8_t ack[8] = {
        WWB_CMD_HELLO,
        WWB_VERSION,
    };
    ack[2] = (uint8_t)(ota_size & 0xFFU);
    ack[3] = (uint8_t)((ota_size >> 8) & 0xFFU);
    ack[4] = (uint8_t)((ota_size >> 16) & 0xFFU);
    ack[5] = (uint8_t)((ota_size >> 24) & 0xFFU);
    ack[6] = (uint8_t)(WWB_MAX_PAYLOAD & 0xFFU);
    ack[7] = (uint8_t)((WWB_MAX_PAYLOAD >> 8) & 0xFFU);

    s_wwb.mode = WWB_MODE_PROTO;
    (void)wwb_send_frame(sock, WWB_RSP_ACK, ack, 8U);
    wm_log_info("WWB: HELLO ok, ota_size=%u", (unsigned)ota_size);
}

static void wwb_on_write(int sock, const uint8_t *payload, uint16_t len)
{
    if (len == 0U) {
        (void)wwb_send_nak(sock, WWB_CMD_WRITE, WWB_ERR_ARGS);
        return;
    }

    if (!s_wwb.ota_active) {
        memset(&s_wwb.ota, 0, sizeof(s_wwb.ota));
        if (wm_ota_ops_get_ota_partition(&s_wwb.ota) != WM_ERR_SUCCESS) {
            (void)wwb_send_nak(sock, WWB_CMD_WRITE, WWB_ERR_STATE);
            return;
        }
        /* стирание по ходу записи (OTA_WITH_SEQUENTIAL_WRITES):
         * каждый ACK проходит за секунды, а не за время полного стирания */
        if (wm_ota_ops_begin(&s_wwb.ota, OTA_WITH_SEQUENTIAL_WRITES)
                != WM_ERR_SUCCESS) {
            (void)wwb_send_nak(sock, WWB_CMD_WRITE, WWB_ERR_FLASH);
            return;
        }
        s_wwb.ota_active = 1U;
        s_wwb.ota_bytes_seen = 0U;
        wm_log_info("WWB: OTA begin, window %u bytes",
                    (unsigned)s_wwb.ota.app_ota_size);
    }

    if (wm_ota_ops_write(&s_wwb.ota, payload, len) != WM_ERR_SUCCESS) {
        (void)wwb_send_nak(sock, WWB_CMD_WRITE, WWB_ERR_FLASH);
        (void)wm_ota_ops_abort(&s_wwb.ota);
        s_wwb.ota_active = 0U;
        return;
    }

    s_wwb.ota_bytes_seen = 1U;
    (void)wwb_send_ack(sock, WWB_CMD_WRITE);
}

static void wwb_on_end(int sock)
{
    if (!s_wwb.ota_active || !s_wwb.ota_bytes_seen) {
        (void)wwb_send_nak(sock, WWB_CMD_END, WWB_ERR_STATE);
        return;
    }

    int ret = wm_ota_ops_end(&s_wwb.ota);
    s_wwb.ota_active = 0U;
    if (ret != WM_ERR_SUCCESS) {
        wm_log_error("WWB: OTA end failed: %d", ret);
        (void)wwb_send_nak(sock, WWB_CMD_END, WWB_ERR_FLASH);
        return;
    }
    wm_log_info("WWB: OTA end ok, image verified");
    (void)wwb_send_ack(sock, WWB_CMD_END);
}

static void wwb_on_reboot(int sock)
{
    (void)wwb_send_ack(sock, WWB_CMD_REBOOT);
    wm_log_info("WWB: rebooting to apply the image");
    /* дать ACK уйти в эфир до перезагрузки */
    vTaskDelay(pdMS_TO_TICKS(200U));
    (void)wm_ota_ops_reboot();
}

static void wwb_handle_frame(int sock, const uint8_t *payload, uint16_t len)
{
    switch (s_wwb.rx.cmd) {
        case WWB_CMD_HELLO:
            wwb_on_hello(sock, payload, len);
            break;
        case WWB_CMD_WRITE:
            wwb_on_write(sock, payload, len);
            break;
        case WWB_CMD_END:
            wwb_on_end(sock);
            break;
        case WWB_CMD_REBOOT:
            wwb_on_reboot(sock);
            break;
        case WWB_CMD_CONSOLE:
            /* текст от клиента: мини-CLI построчно */
            wwb_cli_frame(sock, payload, len);
            break;
        case WWB_CMD_ERASE:
        case WWB_CMD_READ:
        default:
            (void)wwb_send_nak(sock, s_wwb.rx.cmd, WWB_ERR_UNSUPPORTED);
            break;
    }
}

/* ------------------------------- приём потока ------------------------------ */

/*
 * Скармливает очередную порцию байтов из сокета. Возвращает 0, пока
 * соединение живо; -1 — ошибка записи (разрыв).
 * Побочные байты (консоль в прозрачном режиме) уходят в line-буфер CLI.
 */
static int wwb_feed(int sock, const uint8_t *data, uint32_t len,
                    char *cli_line, uint32_t *cli_len)
{
    for (uint32_t i = 0U; i < len; ++i) {
        uint8_t b = data[i];

        /* вне кадра ждём магию; в консольном режиме прочее — текст CLI */
        if (s_wwb.rx.frame_len == 0U) {
            if (b != WWB_MAGIC_0) {
                if (s_wwb.mode == WWB_MODE_CONSOLE) {
                    if (b == '\r' || b == '\n') {
                        if (*cli_len > 0U) {
                            cli_line[*cli_len] = '\0';
                            wwb_cli_answer(sock, cli_line);
                            *cli_len = 0U;
                        }
                    } else if (b >= 0x20U && b < 0x7FU && *cli_len + 1U < WWB_CLI_MAX) {
                        cli_line[(*cli_len)++] = (char)b;
                    }
                }
                /* в режиме протокола мусор между кадрами молча отбрасываем */
                continue;
            }
            s_wwb.rx.frame[s_wwb.rx.frame_len++] = b;
            continue;
        }

        /* собираем кадр */
        s_wwb.rx.frame[s_wwb.rx.frame_len++] = b;

        if (s_wwb.rx.frame_len == 2U && s_wwb.rx.frame[1] != WWB_MAGIC_1) {
            /* ложная магия: начать поиск заново; в консоли — не терять текст */
            s_wwb.rx.frame_len = 0U;
            if (s_wwb.mode == WWB_MODE_CONSOLE) {
                if (b >= 0x20U && b < 0x7FU && *cli_len + 1U < WWB_CLI_MAX) {
                    cli_line[(*cli_len)++] = (char)b;
                }
            }
            continue;
        }

        if (s_wwb.rx.frame_len == 5U) {
            uint16_t payload_len =
                (uint16_t)(s_wwb.rx.frame[3] | ((uint16_t)s_wwb.rx.frame[4] << 8));
            if (payload_len > WWB_MAX_PAYLOAD) {
                s_wwb.rx.frame_len = 0U;
                continue;
            }
            s_wwb.rx.frame_need = WWB_OVERHEAD + payload_len;
        }

        if (s_wwb.rx.frame_len >= 5U &&
            s_wwb.rx.frame_need > 0U &&
            s_wwb.rx.frame_len == s_wwb.rx.frame_need) {
            uint16_t payload_len =
                (uint16_t)(s_wwb.rx.frame[3] | ((uint16_t)s_wwb.rx.frame[4] << 8));
            uint16_t wire_crc =
                (uint16_t)((uint16_t)s_wwb.rx.frame[5U + payload_len] << 8 |
                           (uint16_t)s_wwb.rx.frame[5U + payload_len + 1U]);
            uint16_t calc_crc = wwb_crc16(s_wwb.rx.frame, 5U + payload_len);
            s_wwb.rx.cmd = s_wwb.rx.frame[2];
            s_wwb.rx.frame_len = 0U;
            s_wwb.rx.frame_need = 0U;
            if (calc_crc != wire_crc) {
                wm_log_warn("WWB: frame CRC mismatch, dropped");
                continue;
            }
            wwb_handle_frame(sock, &s_wwb.rx.frame[5], payload_len);
        }
    }
    return 0;
}

/* ------------------------------- клиентское соединение --------------------- */

static void wwb_serve_client(int sock)
{
    uint8_t buf[WWB_MAX_FRAME];
    char cli_line[WWB_CLI_MAX];
    uint32_t cli_len = 0U;
    int keep_alive = 1;

    setsockopt(sock, SOL_SOCKET, SO_KEEPALIVE, &keep_alive, sizeof(keep_alive));

    memset(&s_wwb, 0, sizeof(s_wwb));
    s_wwb.mode = WWB_MODE_CONSOLE;
    s_wwb.sock = sock;

    (void)wwb_send_all(sock, (const uint8_t *)WWB_BANNER,
                       (uint32_t)strlen(WWB_BANNER));
    wm_log_info("WWB: client connected, console mode");

    for (;;) {
        int n = recv(sock, buf, sizeof(buf), 0);
        if (n <= 0) {
            break;
        }
        if (wwb_feed(sock, buf, (uint32_t)n, cli_line, &cli_len) != 0) {
            break;
        }
    }

    if (s_wwb.ota_active) {
        wm_log_warn("WWB: connection lost during OTA, aborting session");
        (void)wm_ota_ops_abort(&s_wwb.ota);
        s_wwb.ota_active = 0U;
    }
    close(sock);
    s_wwb.sock = -1;
    wm_log_info("WWB: client disconnected");
}

/* ------------------------------- TCP-сервер ------------------------------- */

static void tcp_server_task(void *arg)
{
    struct sockaddr_in dest_addr;

    dest_addr.sin_addr.s_addr = htonl(INADDR_ANY);
    dest_addr.sin_family = AF_INET;
    dest_addr.sin_port = htons(WWB_TCP_PORT);

    int listen_sock = socket(AF_INET, SOCK_STREAM, IPPROTO_IP);
    if (listen_sock < 0) {
        wm_log_error("WWB: socket failed: errno %d", errno);
        vTaskDelete(NULL);
        return;
    }
    int opt = 1;
    (void)setsockopt(listen_sock, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));

    if (bind(listen_sock, (struct sockaddr *)&dest_addr, sizeof(dest_addr)) != 0) {
        wm_log_error("WWB: bind failed: errno %d", errno);
        close(listen_sock);
        vTaskDelete(NULL);
        return;
    }
    if (listen(listen_sock, 1) != 0) {
        wm_log_error("WWB: listen failed: errno %d", errno);
        close(listen_sock);
        vTaskDelete(NULL);
        return;
    }
    wm_log_info("WWB: TCP server on port %d", WWB_TCP_PORT);

    for (;;) {
        struct sockaddr_storage source_addr;
        socklen_t addr_len = sizeof(source_addr);
        int sock = accept(listen_sock, (struct sockaddr *)&source_addr, &addr_len);
        if (sock < 0) {
            wm_log_error("WWB: accept failed: errno %d", errno);
            break;
        }
        /* один клиент за раз — TCP-сервер приложения тоже односессионный */
        wwb_serve_client(sock);
    }

    close(listen_sock);
    vTaskDelete(NULL);
    (void)arg;
}

/* ------------------------------- Wi-Fi SoftAP ----------------------------- */

static wm_nm_state_e s_ap_state = WM_NM_EXIT;

static void wm_nm_event_handle(wm_event_group_t group, int event, void *data, void *priv)
{
    (void)group;
    (void)data;
    (void)priv;
    if (event == WM_NM_WIFI_AP_READY) {
        s_ap_state = WM_NM_WIFI_AP_READY;
    } else if (event == WM_NM_EXIT) {
        s_ap_state = WM_NM_EXIT;
    }
}

static void wifi_start_softap(void)
{
    wm_nm_wifi_softap_cfg_t cfg = { WWB_AP_SSID, WWB_AP_PASS };

    wm_event_add_callback(WM_NM_EV, WM_EVENT_ANY_TYPE, wm_nm_event_handle, NULL);

    if (wm_nm_start_wifi_softap(&cfg) != WM_ERR_SUCCESS) {
        wm_log_error("WWB: SoftAP start failed");
        return;
    }
    while (s_ap_state != WM_NM_WIFI_AP_READY) {
        vTaskDelay(pdMS_TO_TICKS(100U));
    }
    wm_log_info("WWB: SoftAP ready: SSID %s, phone should connect to %s:%d",
                WWB_AP_SSID, WWB_AP_IP_TEXT, WWB_TCP_PORT);
}

/* ------------------------------- main -------------------------------------- */

int main(void)
{
    wm_log_info("W80x Wireless Bridge v1.0.0 (WWB v%u)",
                (unsigned)WWB_VERSION);

    wifi_start_softap();

    if (xTaskCreate(tcp_server_task, "wwb_tcp", 4096, NULL,
                    configMAX_PRIORITIES - 10, NULL) != pdTRUE) {
        wm_log_error("WWB: tcp task creation failed");
    }
    return 0;
}
