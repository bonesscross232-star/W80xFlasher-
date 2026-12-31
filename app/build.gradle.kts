import java.util.Base64
import java.util.zip.CRC32

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/*
 * Встроенные образы (этап «Первичное программирование» и демо-мигалка) —
 * артефакты официального WM IoT SDK v2.4-rc (winnermicro/wm_iot_sdk, коммит
 * cf963cd): загрузчик Secboot Va.2, таблицы разделов и приложение-мигалка
 * w80x_blinky. Исходники мигалки — каталог firmware/w80x_blinky.
 *
 * Образы генерируются скриптом firmware/tools/build_blinky.sh (в CI — перед
 * сборкой APK; локально — при наличии окружения WM IoT SDK) и передаются сюда
 * как base64-текст (*.b64). Здесь они декодируются и ПОЛНОСТЬЮ проверяются:
 * магия 9FFFFFA0, тип образа, адреса, CRC32 payload и CRC32 заголовка
 * (алгоритм из tools/wm/bin2img.py SDK: crc32(data) ^ 0xFFFFFFFF, поля
 * little-endian). Файл, не прошедший проверку, останавливает сборку —
 * в APK не попадёт битый образ.
 *
 * Локальная debug-сборка БЕЗ окружения WM IoT SDK: файлов *.b64 нет — задача
 * пропускается с предупреждением, APK собирается, но без встроенных образов
 * (кнопки «Загрузить демо» и «Первичное программирование» предупредят сами).
 * Требовать образы обязательно (как в CI) — свойство
 * -PfirmwareAssetsRequired=true.
 */

val firmwareAssets = layout.buildDirectory.dir("generated/firmwareAssets")

val bootloaderB64 = rootProject.file("firmware/prebuilt/first_boot/bootloader_Secboot_Va.2.img.b64")
val partitionTableB64s = mapOf(
    "W801" to rootProject.file("firmware/prebuilt/first_boot/partition_table_W801.img.b64"),
    "W806" to rootProject.file("firmware/prebuilt/first_boot/partition_table_W806.img.b64")
)
val demoFirmwareB64s = mapOf(
    "W801" to rootProject.file("firmware/prebuilt/w80x_blinky_W801.fls.b64"),
    "W806" to rootProject.file("firmware/prebuilt/w80x_blinky_W806.fls.b64")
)

val allFirmwareB64 = listOf(bootloaderB64) + partitionTableB64s.values + demoFirmwareB64s.values
val firmwareAssetsAvailable = allFirmwareB64.all { it.isFile }
val firmwareAssetsRequired = providers.gradleProperty("firmwareAssetsRequired")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(providers.environmentVariable("FIRMWARE_ASSETS_REQUIRED").map { it.equals("true", ignoreCase = true) }.orElse(false))
    .get()

val generateFirmwareAssets by tasks.registering {
    inputs.files(bootloaderB64, partitionTableB64s.values, demoFirmwareB64s.values)
    outputs.dir(firmwareAssets)

    doLast {
        if (!firmwareAssetsAvailable) {
            val missing = allFirmwareB64.filter { !it.isFile }.joinToString(", ") { it.path }
            if (firmwareAssetsRequired) {
                throw GradleException(
                    "Отсутствуют встроенные образы ($missing) — сначала соберите их: " +
                        "firmware/tools/build_blinky.sh (окружение WM IoT SDK, см. firmware/w80x_blinky/README.md) " +
                        "или CI workflow build-apk.yml"
                )
            }
            logger.warn(
                "ВНИМАНИЕ: встроенные образы отсутствуют ($missing) — APK собирается БЕЗ них. " +
                    "Кнопки «Загрузить демо-прошивку» и «Первичное программирование» работать не будут. " +
                    "Соберите образы (firmware/tools/build_blinky.sh) или возьмите APK из CI. " +
                    "Для строгой проверки используйте -PfirmwareAssetsRequired=true."
            )
            // пустой каталог ассетов — чтобы APK собрался без образов
            firmwareAssets.get().asFile.resolve("demo").mkdirs()
            firmwareAssets.get().asFile.resolve("first_boot").mkdirs()
            return@doLast
        }
        fun decodeB64(file: java.io.File): ByteArray {
            if (!file.isFile) {
                throw GradleException(
                    "Не найден $file — сначала соберите образы: firmware/tools/build_blinky.sh " +
                        "(окружение WM IoT SDK, см. firmware/w80x_blinky/README.md) или CI workflow build-apk.yml"
                )
            }
            val text = file.readText().replace(Regex("\\s"), "")
            val bytes = try {
                Base64.getDecoder().decode(text)
            } catch (e: IllegalArgumentException) {
                throw GradleException("${file.name}: повреждён base64-текст (${e.message})")
            }
            check(bytes.isNotEmpty()) { "${file.name}: пустой образ" }
            return bytes
        }

        fun crc32(data: ByteArray, from: Int = 0, to: Int = data.size): Long {
            val c = CRC32()
            c.update(data, from, to - from)
            return c.value
        }

        fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8))
        fun u32(b: ByteArray, o: Int): Long {
            var v = 0L
            for (k in 0..3) v = (v shl 8) or (b[o + 3 - k].toLong() and 0xFF)
            return v
        }

        /** Полная проверка одного образа W80x (64-байтовый заголовок + payload). */
        fun validateImage(bytes: ByteArray, label: String, expectType: Int, expectFlash: Long) {
            check(bytes.size >= 64 && bytes.copyOfRange(0, 4).contentEquals(
                byteArrayOf(0x9F.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xA0.toByte())
            )) { "$label: неверная магия (ожидалась 9FFFFFA0)" }
            val type = u16(bytes, 4)
            val len = u32(bytes, 0x0c)
            val flash = u32(bytes, 0x10)
            check(type == expectType) { "$label: тип образа $type, ожидался $expectType" }
            check(flash == expectFlash) { "$label: адрес Flash ${"0x%08X".format(flash)}, ожидался ${"0x%08X".format(expectFlash)}" }
            check(64 + len == bytes.size.toLong()) {
                "$label: размер ${bytes.size} не равен 64 + len ($len)"
            }
            val payloadCrc = u32(bytes, 0x18)
            val calcPayloadCrc = crc32(bytes, 64) xor 0xFFFFFFFFL
            check(payloadCrc == calcPayloadCrc) {
                "$label: CRC32 payload ${"0x%08X".format(payloadCrc)} != ${"0x%08X".format(calcPayloadCrc)}"
            }
            val hdrCrc = u32(bytes, 0x3c)
            val calcHdrCrc = crc32(bytes, 0, 0x3c) xor 0xFFFFFFFFL
            check(hdrCrc == calcHdrCrc) {
                "$label: CRC32 заголовка ${"0x%08X".format(hdrCrc)} != ${"0x%08X".format(calcHdrCrc)}"
            }
        }

        val out = firmwareAssets.get().asFile
        val demoDir = out.resolve("demo").apply { mkdirs() }
        val firstBootDir = out.resolve("first_boot").apply { mkdirs() }

        // 1) загрузчик Secboot Va.2: тип 0, Flash 0x08002000, next-image 0x0800F000
        val bootloader = decodeB64(bootloaderB64)
        validateImage(bootloader, "bootloader_Secboot_Va.2.img", expectType = 0, expectFlash = 0x08002000L)
        val nextImage = u32(bootloader, 0x38)
        check(nextImage == 0x0800F000L) {
            "bootloader: next-image ${"0x%08X".format(nextImage)}, ожидался 0x0800F000 (раздел app)"
        }

        // 2) таблицы разделов: тип 2, фиксированное смещение SDK (адрес в заголовке
        //    фиктивный — 0x20026000, «of no practical use», см. partition.table.cmake)
        val partitionTables = mutableMapOf<String, ByteArray>()
        for ((chip, file) in partitionTableB64s) {
            val pt = decodeB64(file)
            validateImage(pt, "partition_table_$chip.img", expectType = 2, expectFlash = 0x20026000L)
            partitionTables[chip] = pt
        }

        // 3) демо-мигалки .fls: три секции — загрузчик, приложение, таблица разделов;
        //    каждая секция обязана совпадать с отдельным образом байт-в-байт
        for ((chip, file) in demoFirmwareB64s) {
            val fls = decodeB64(file)
            val expectedFlashLimit = if (chip == "W806") 1L * 1024 * 1024 else 2L * 1024 * 1024
            check(fls.size.toLong() in 40_000..expectedFlashLimit) {
                "w80x_blinky_$chip.fls: размер ${fls.size} вне допустимого диапазона"
            }
            var off = 0L
            val expectedTypes = listOf(0, 1, 2)
            val sections = mutableListOf<ByteArray>()
            for (i in 0 until 3) {
                check(off + 64 <= fls.size) { "w80x_blinky_$chip.fls: нет секции ${i + 1}" }
                val hdr = fls.copyOfRange(off.toInt(), off.toInt() + 64)
                check(hdr.copyOfRange(0, 4).contentEquals(
                    byteArrayOf(0x9F.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xA0.toByte())
                )) { "w80x_blinky_$chip.fls: секция ${i + 1} без магии 9FFFFFA0" }
                val type = u16(hdr, 4)
                check(type == expectedTypes[i]) {
                    "w80x_blinky_$chip.fls: секция ${i + 1} типа $type, ожидался ${expectedTypes[i]}"
                }
                val len = u32(hdr, 0x0c)
                val section = fls.copyOfRange(off.toInt(), (off + 64 + len).toInt())
                validateImage(section, "w80x_blinky_$chip.fls секция ${i + 1}", type, u32(hdr, 0x10))
                sections.add(section)
                off += 64 + len
            }
            check(off == fls.size.toLong()) {
                "w80x_blinky_$chip.fls: после 3 секций осталось ${fls.size - off} байт"
            }
            check(sections[0].contentEquals(bootloader)) {
                "w80x_blinky_$chip.fls: секция загрузчика != bootloader_Secboot_Va.2.img"
            }
            check(sections[2].contentEquals(partitionTables[chip])) {
                "w80x_blinky_$chip.fls: секция таблицы разделов != partition_table_$chip.img"
            }
            check(u32(sections[1], 0x10) == 0x0800F000L) {
                "w80x_blinky_$chip.fls: приложение не на 0x0800F000"
            }
        }

        // 4) раскладка в ассеты APK (assets/demo, assets/first_boot)
        bootloader.inputStream().use { input ->
            firstBootDir.resolve("bootloader_Secboot_Va.2.img").outputStream().use { input.copyTo(it) }
        }
        for ((chip, pt) in partitionTables) {
            pt.inputStream().use { input ->
                firstBootDir.resolve("partition_table_$chip.img").outputStream().use { input.copyTo(it) }
            }
        }
        for ((chip, file) in demoFirmwareB64s) {
            decodeB64(file).inputStream().use { input ->
                demoDir.resolve("w80x_blinky_$chip.fls").outputStream().use { input.copyTo(it) }
            }
        }

        logger.lifecycle(
            "Проверены и подготовлены образы SDK (Secboot Va.2 · WM IoT SDK v2.4-rc, cf963cd): " +
                "bootloader ${bootloader.size} Б, таблицы разделов ${partitionTables.values.map { it.size }}, " +
                "мигалки ${demoFirmwareB64s.keys}"
        )
    }
}

val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
val releaseKeystorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull
val hasReleaseSigning = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "dev.w801.flasher"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.w801.flasher"
        minSdk = 24
        targetSdk = 34
        versionCode = 5
        versionName = "1.1.1"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
    }

    sourceSets.getByName("main").assets.srcDir(firmwareAssets)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.4")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // USB-serial (CH340/CH34x, CP210x, FTDI, PL2303, CDC) — JitPack
    implementation("com.github.mik3y:usb-serial-for-android:3.12.0")
}

tasks.named("preBuild").configure {
    dependsOn(generateFirmwareAssets)
}
