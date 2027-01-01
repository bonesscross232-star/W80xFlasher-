/*
 * W80x Blinky — мигалка «бегущие огни» на официальном WM IoT SDK (v2.4-rc).
 *
 * Замена Arduino-мигалки W80xDemo при переходе проекта W80xFlasher на
 * загрузчик последней версии SDK (Secboot Va.2, SDK v2.4-rc / cf963cd):
 * тот же визуальный эффект на тех же светодиодах китов, но образ собран
 * новым SDK и раскладкой нового загрузчика (app @0x0800F000, XIP-запуск
 * 0x0800F400, таблица разделов обязательна).
 *
 * Светодиоды (совпадают с W80xDemo.ino):
 *   HLK-W801-KIT v1.1: LED1..LED7 = PB5, PB25, PB26, PB18, PB17, PB16, PB11;
 *   HLK-W806-KIT:      LED1..LED3 = PB0, PB1, PB2.
 * Пины, которых нет на конкретном ките, переключаются вхолостую — это
 * безопасно; поэтому одна программа подходит обеим платам (образы чипов
 * различаются только адресацией/размером по сборке soc w800/w806).
 *
 * UART0 (115200) несёт обычный системный лог SDK — строки «W80x blinky…»
 * видны во вкладке «Монитор» приложения W80x Flasher.
 */

/*
 * Сборка для кита W801 выполняется под soc w801s (тот же кристалл XT804,
 * 2 МБ флеш, но полный набор пинов порта B в конфиге SOC) — у soc w800
 * в enum'е отсутствуют PB12+PB26, а светодиоды кита W801 сидят на
 * PB16–PB26. Ключевую раскладку w801s-сборка задаёт ту же (app @0xF000,
 * таблица разделов байт-в-байт совпадает с w800).
 */

#include <stdint.h>

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "wm_types.h"
#include "wm_error.h"
#include "wm_drv_gpio.h"
#include "wm_dt.h"

#define LOG_TAG "blinky"
#include "wm_log.h"

/* Все светодиоды обоих китов: сначала W806 (PB0..PB2), затем W801 (7 шт.) */
static const wm_gpio_num_t s_leds[] = {
    WM_GPIO_NUM_16, /* PB0  — W806 LED1 */
    WM_GPIO_NUM_17, /* PB1  — W806 LED2 */
    WM_GPIO_NUM_18, /* PB2  — W806 LED3 */
    WM_GPIO_NUM_21, /* PB5  — W801 LED1 */
    WM_GPIO_NUM_41, /* PB25 — W801 LED2 */
    WM_GPIO_NUM_42, /* PB26 — W801 LED3 */
    WM_GPIO_NUM_34, /* PB18 — W801 LED4 */
    WM_GPIO_NUM_33, /* PB17 — W801 LED5 */
    WM_GPIO_NUM_32, /* PB16 — W801 LED6 */
    WM_GPIO_NUM_27, /* PB11 — W801 LED7 */
};

#define LED_COUNT   (sizeof(s_leds) / sizeof(s_leds[0]))
#define STEP_MS     100U   /* длительность одного «шага» бегущего огня */

static int led_prepare(wm_gpio_num_t pin)
{
    /* FUN5 — функция «обычный GPIO» для пинов порта B. */
    int err = wm_drv_gpio_iomux_func_sel(pin, WM_GPIO_IOMUX_FUN5);
    if (err != WM_ERR_SUCCESS) {
        return err;
    }
    err = wm_drv_gpio_set_dir(pin, WM_GPIO_DIR_OUTPUT);
    if (err != WM_ERR_SUCCESS) {
        return err;
    }
    return wm_drv_gpio_data_reset(pin); /* погасить */
}

int main(void)
{
    wm_device_t *gpio;

    wm_log_info("W80x blinky: running lights (WM IoT SDK " CONFIG_BUILD_VERSION ")");

    /*
     * GPIO инициализируется ещё до main(): wm_start() -> wm_soc_basic_init()
     * уже вызвал wm_drv_gpio_init("gpio") (wm_soc_init.c SDK). Повторный вызов
     * в main() обёртка вернёт NULL: ops->init отвечает WM_ERR_ALREADY_INITED,
     * а обёртка трактует любой код, кроме WM_ERR_SUCCESS, как отказ — на плате
     * это выглядело как «[E] blinky: gpio init failed» при полностью рабочем
     * GPIO. Поэтому берём устройство через device tree и проверяем состояние —
     * как пример SDK examples/peripheral/tft_lcd: если ещё не инициализировано,
     * инициализируем сами; иначе просто используем готовое.
     */
    gpio = wm_dt_get_device_by_name("gpio");
    if (gpio == NULL || gpio->state != WM_DEV_ST_INITED) {
        gpio = wm_drv_gpio_init("gpio");
    }
    if (gpio == NULL || gpio->state != WM_DEV_ST_INITED) {
        wm_log_error("gpio init failed");
        goto idle;
    }

    int err;

    for (uint32_t i = 0U; i < LED_COUNT; ++i) {
        err = led_prepare(s_leds[i]);
        if (err != WM_ERR_SUCCESS) {
            wm_log_error("led %u cfg failed: %d", (unsigned int)i, err);
            goto idle;
        }
    }

    wm_log_info("%u leds ready, step %u ms", (unsigned int)LED_COUNT,
                (unsigned int)STEP_MS);

    for (;;) {
        /* «Бегущий огонь»: по очереди зажечь и погасить каждый светодиод. */
        for (uint32_t i = 0U; i < LED_COUNT; ++i) {
            (void)wm_drv_gpio_data_set(s_leds[i]);
            vTaskDelay(pdMS_TO_TICKS(STEP_MS));
            (void)wm_drv_gpio_data_reset(s_leds[i]);
        }
    }

idle:
    while (1) {
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
    return 0;
}
