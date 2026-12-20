/*
 * W80xDemo — встроенная тестовая прошивка приложения W80x Flasher.
 *
 * «Бегущие огни» по всем светодиодам кита + плавное «дыхание» на пинах
 * с аппаратным ШИМ + печать printf() в UART0 115200 (видно во вкладке «Монитор»
 * приложения W80x Flasher; в ядре w80x_arduino printf выведен на UART0).
 *
 * Один образ подходит обеим платам — чип один и тот же (XT804):
 *  - HLK-W801-KIT v1.1: LED1..LED7 = PB5, PB25, PB26, PB18, PB17, PB16, PB11;
 *  - HLK-W806-KIT:      LED1..LED3 = PB0, PB1, PB2 (все три — на ШИМ-каналах).
 * Пины, которых нет на конкретном ките, переключаются вхолостую — это безопасно,
 * поэтому файл для W801 и W806 отличается только дополнением образа до размера
 * флеша платы (0xFF).
 *
 * Сборка: ядро w80x_arduino (Hi-LinkDuino), плата w80x_duino, вариант w806,
 * 240 МГц. Кнопка «Загрузить тестовую прошивку» в приложении заливает
 * готовый образ из assets/demo/.
 */

#include <Arduino.h>

/* Все светодиоды обоих китов: сначала W806 (PB0..PB2), затем W801 (7 шт.) */
const uint8_t leds[] = {
    PB0,   // W806 LED1, ШИМ PWM0
    PB1,   // W806 LED2, ШИМ PWM1
    PB2,   // W806 LED3, ШИМ PWM2
    PB5,   // W801 LED1, GPIO
    PB25,  // W801 LED2, ШИМ PWM3
    PB26,  // W801 LED3, GPIO (возможен PWM4)
    PB18,  // W801 LED4, GPIO
    PB17,  // W801 LED5, GPIO
    PB16,  // W801 LED6, ШИМ PWM4
    PB11   // W801 LED7, GPIO
};

/* Пины с аппаратным ШИМ — на них делаем плавное «дыхание» */
const uint8_t pwmLeds[] = { PB0, PB1, PB2, PB25, PB16 };

void setup() {
    for (uint8_t p : leds) {
        pinMode(p, OUTPUT);
        digitalWrite(p, LOW);
    }
    printf("\r\nW80xDemo: running lights, 115200\r\n");
}

void loop() {
    static unsigned long cycle = 0;
    cycle++;

    /* «бегущий огонь» по очереди */
    for (uint8_t p : leds) {
        digitalWrite(p, HIGH);
        delay(100);
        digitalWrite(p, LOW);
    }

    /* «дыхание» на ШИМ-пинах */
    for (int d = 0; d <= 255; d += 5) {
        for (uint8_t p : pwmLeds) analogWrite(p, d);
        delay(15);
    }
    for (int d = 255; d >= 0; d -= 5) {
        for (uint8_t p : pwmLeds) analogWrite(p, d);
        delay(15);
    }

    /* погасить ШИМ-пины и вернуть их в обычный GPIO-выход */
    for (uint8_t p : pwmLeds) {
        analogWrite(p, 0);
        pinMode(p, OUTPUT);
        digitalWrite(p, LOW);
    }

    printf("demo: leds ok, cycle %lu\r\n", (unsigned long)cycle);
    delay(200);
}
