package dev.w801.flasher.net

/**
 * Нейтральное состояние соединения для любого транспорта (USB, Wi-Fi, BLE).
 * Единая модель для SerialConnection (USB), [WifiConnection] и [BleConnection]:
 * AppViewModel отображает состояния всех транспортов в [ConnState] для UI.
 */
sealed class ConnState {
    object Disconnected : ConnState()

    /**
     * target — человекочитаемый адрес: «CH340 (1A86:7523)»,
     * «192.168.4.1:3333», «W80x-Bridge (C4:5A:…)».
     */
    data class Connecting(val target: String) : ConnState()

    /** detail — «@ 115200» для USB, «TCP»/«BLE» для беспроводных. */
    data class Connected(val target: String, val detail: String = "") : ConnState()
}

/**
 * Общий контракт беспроводного транспорта: дуплексный байтовый канал
 * с постоянным фоновым чтением (модель SerialConnection).
 *
 * Пока [setByteSink] не задан, входящие байты уходят в listener монитора;
 * когда задан — эксклюзивно в sink (на время прошивки портом владеет
 * движок WWB, как FlashEngine владеет USB-портом через pauseReader()).
 */
interface WirelessTransport {

    /**
     * Максимум полезных байт одного кадра WWB WRITE для этого транспорта
     * (для BLE кадр обязан помещаться в MTU-3, для TCP — 1024).
     */
    val maxWritePayload: Int

    /**
     * Отправить байты. Большой блок BLE-транспорт сам разбивает на пакеты
     * размером MTU-3; порядок сохраняется, поэтому кадры WWB прозрачно
     * проходят через очередь характеристик.
     */
    fun write(data: ByteArray, timeoutMs: Int = 2000)

    /** Эксклюзивный перехват входящих байтов (null — вернуть монитору). */
    fun setByteSink(sink: ((ByteArray) -> Unit)?)

    /** Живо ли соединение прямо сейчас. */
    fun isConnected(): Boolean
}
