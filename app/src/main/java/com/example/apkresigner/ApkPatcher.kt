package com.example.apkresigner

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Готовит старый APK к установке на новый Android:
 *  1. Манифест: targetSdkVersion >= minTarget, снятие maxSdkVersion
 *     (если target нет — поднимается minSdkVersion).
 *  2. ABI: если в APK только lib/armeabi, а телефон знает armeabi-v7a —
 *     библиотеки копируются в lib/armeabi-v7a (ARMv5-код работает на ARMv7).
 *     Если архитектура в принципе несовместима — честно пишет об этом в лог.
 */
object ApkPatcher {

    private const val ATTR_MIN_SDK = 0x0101020c
    private const val ATTR_TARGET_SDK = 0x01010270
    private const val ATTR_MAX_SDK = 0x01010271
    private const val ATTR_DEBUGGABLE = 0x0101000f
    private const val TYPE_INT_BOOLEAN = 0x12

    private const val CHUNK_RES_MAP = 0x0180
    private const val CHUNK_START_ELEMENT = 0x0102
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_HEX = 0x11

    private val LIB_RE = Regex("^lib/([^/]+)/[^/]+\\.so$")
    private val ABI_32 = setOf("armeabi", "armeabi-v7a", "x86", "mips")

    // ELF
    private const val PT_LOAD = 1
    private const val PT_DYNAMIC = 2
    private const val PF_X = 1
    private const val PF_W = 2
    private const val DT_NULL = 0
    private const val DT_DEBUG = 21
    private const val DT_TEXTREL = 22
    private const val DT_FLAGS = 30
    private const val DF_TEXTREL = 0x4

    /** [incompatible] = true: нативный код APK не запустится на этом телефоне, ставить бессмысленно. */
    data class Result(val changed: Boolean, val note: String, val incompatible: Boolean = false)

    fun patchApk(
        input: File,
        output: File,
        minTarget: Int,
        deviceAbis: List<String>,
        log: (String) -> Unit
    ): Result {
        ZipFile(input).use { zip ->
            val manifestEntry = zip.getEntry("AndroidManifest.xml")
                ?: return Result(false, "AndroidManifest.xml не найден")
            val manifestBytes = zip.getInputStream(manifestEntry).use { it.readBytes() }

            val manifestChanged = try {
                patchManifestBytes(manifestBytes, minTarget, log)
            } catch (t: Throwable) {
                log("Манифест: пропуск (${t.javaClass.simpleName}: ${t.message})")
                false
            }

            val abiMap = planAbi(zip, deviceAbis, log)
                ?: return Result(false, "Архитектура APK несовместима с телефоном", incompatible = true)

            if (!manifestChanged && abiMap.isEmpty()) {
                return Result(false, "Правки APK не требуются")
            }

            // Поднятый target >= 23 запрещает text relocations в 32-бит .so — их надо снять
            val fixTextRel = manifestChanged && minTarget >= 23
            val textRelFixed = HashSet<String>()

            val cd = RawZip.readCentralDirectory(input)
                ?: return Result(false, "Нестандартный ZIP (zip64) — патч пропущен")

            if (output.exists()) output.delete()
            val written = HashSet<String>()
            RawZip.Writer(input, output).use { w ->
                // сначала все исходные записи: неизменённые копируются как есть, без пережатия
                for (e in cd) {
                    if (e.name.endsWith("/") || isOldSignature(e.name) || e.name in written) continue
                    when {
                        e.name == "AndroidManifest.xml" -> w.addData(e, e.name, manifestBytes)
                        fixTextRel && LIB_RE.matches(e.name) -> {
                            val data = zip.getInputStream(zip.getEntry(e.name)).use { it.readBytes() }
                            if (fixTextRelocations(data)) {
                                textRelFixed += e.name.substringAfterLast('/')
                                w.addData(e, e.name, data)
                            } else w.addRaw(e, e.name)
                        }
                        else -> w.addRaw(e, e.name)
                    }
                    written += e.name
                }
                // затем копии библиотек под нужный ABI
                if (abiMap.isNotEmpty()) {
                    var copied = 0
                    for (e in cd) {
                        val m = LIB_RE.find(e.name) ?: continue
                        val dstAbi = abiMap[m.groupValues[1]] ?: continue
                        val newName = "lib/$dstAbi/" + e.name.substringAfterLast('/')
                        if (newName in written) continue
                        if (fixTextRel) {
                            val data = zip.getInputStream(zip.getEntry(e.name)).use { it.readBytes() }
                            if (fixTextRelocations(data)) textRelFixed += newName.substringAfterLast('/')
                            w.addData(e, newName, data)
                        } else {
                            w.addRaw(e, newName)
                        }
                        written += newName
                        copied++
                    }
                    log("Скопировано библиотек: $copied")
                }
            }
            if (textRelFixed.isNotEmpty()) {
                log("Сняты text relocations: ${textRelFixed.sorted().joinToString()}")
            }
            return Result(true, "APK пропатчен")
        }
    }

    private fun isOldSignature(name: String): Boolean =
        name.startsWith("META-INF/") && (
                name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") ||
                        name.endsWith(".EC") || name == "META-INF/MANIFEST.MF")

    /**
     * Возвращает карту "ABI в APK" -> "ABI, в который скопировать". Пустая — копировать нечего.
     * null — библиотек под архитектуру телефона нет и сделать их нельзя.
     */
    private fun planAbi(zip: ZipFile, deviceAbis: List<String>, log: (String) -> Unit): Map<String, String>? {
        val apkAbis = sortedSetOf<String>()
        val en = zip.entries()
        while (en.hasMoreElements()) {
            LIB_RE.find(en.nextElement().name)?.let { apkAbis += it.groupValues[1] }
        }
        if (apkAbis.isEmpty()) {
            log("Нативных библиотек нет — ABI не важен")
            return emptyMap()
        }
        log("ABI в APK: ${apkAbis.joinToString()}")
        log("ABI телефона: ${deviceAbis.joinToString()}")

        if (apkAbis.any { it in deviceAbis }) {
            log("ABI совместимы")
            return emptyMap()
        }
        if ("armeabi" in apkAbis && "armeabi-v7a" in deviceAbis) {
            log("Копирую lib/armeabi → lib/armeabi-v7a (ARMv5-код работает на ARMv7)")
            return mapOf("armeabi" to "armeabi-v7a")
        }

        val phoneHas32 = deviceAbis.any { it in ABI_32 }
        if (apkAbis.all { it in ABI_32 } && !phoneHas32) {
            // Эксперимент: кладём 32-бит ARM .so в папку arm64-v8a, чтобы установщик пропустил APK.
            // Сам код остаётся 32-битным: если приложение грузит эти библиотеки,
            // при запуске будет UnsatisfiedLinkError ("is 32-bit instead of 64-bit").
            val src = listOf("armeabi-v7a", "armeabi").firstOrNull { it in apkAbis }
            if (src != null && "arm64-v8a" in deviceAbis) {
                log("⚠ Телефон поддерживает только 64-бит, а в приложении только 32-бит библиотеки.")
                log("⚠ ЭКСПЕРИМЕНТ: копирую lib/$src → lib/arm64-v8a. Установка пройдёт, но код " +
                        "останется 32-битным — если приложение грузит эти библиотеки, оно упадёт при запуске.")
                return mapOf(src to "arm64-v8a")
            }
            log("⚠ Телефон поддерживает только 64-бит, а в приложении только 32-бит библиотеки. " +
                    "Такой код на этом телефоне не запустится — переподписью или патчем это не исправить.")
        } else {
            log("⚠ В APK нет библиотек под архитектуру телефона. Без пересборки из исходников не исправить.")
        }
        return null
    }

    /** Правит числовые атрибуты uses-sdk прямо в массиве. Длина не меняется. */
    private fun patchManifestBytes(bytes: ByteArray, minTarget: Int, log: (String) -> Unit): Boolean {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if ((buf.getShort(0).toInt() and 0xFFFF) != 0x0003) {
            log("Манифест не в бинарном формате AXML")
            return false
        }

        var resourceMap = IntArray(0)
        forEachChunk(buf, bytes.size) { off, type, size ->
            if (type == CHUNK_RES_MAP) {
                val headerSize = buf.getShort(off + 2).toInt() and 0xFFFF
                val count = (size - headerSize) / 4
                resourceMap = IntArray(count) { buf.getInt(off + headerSize + it * 4) }
            }
        }
        if (resourceMap.isEmpty()) {
            log("Манифест: нет resource map")
            return false
        }

        var target = -1
        var minSdk = -1
        var minSdkOffset = -1
        var changed = false

        forEachChunk(buf, bytes.size) { off, type, _ ->
            if (type != CHUNK_START_ELEMENT) return@forEachChunk
            val attrStart = buf.getShort(off + 24).toInt() and 0xFFFF
            val attrSize = buf.getShort(off + 26).toInt() and 0xFFFF
            val attrCount = buf.getShort(off + 28).toInt() and 0xFFFF
            val attrsBase = off + 16 + attrStart
            for (k in 0 until attrCount) {
                val base = attrsBase + k * attrSize
                val nameIdx = buf.getInt(base + 4)
                val resId = resourceMap.getOrElse(nameIdx) { 0 }
                val dataType = buf.get(base + 15).toInt() and 0xFF
                val dataOff = base + 16
                // debuggable=true + пропатченные .so → окно «W+E load segments» при каждом запуске
                if (resId == ATTR_DEBUGGABLE && dataType == TYPE_INT_BOOLEAN && minTarget >= 23) {
                    if (buf.getInt(dataOff) != 0) {
                        buf.putInt(dataOff, 0); changed = true
                        log("debuggable снят")
                    }
                    continue
                }
                if (dataType != TYPE_INT_DEC && dataType != TYPE_INT_HEX) continue
                val value = buf.getInt(dataOff)
                when (resId) {
                    ATTR_TARGET_SDK -> {
                        target = value
                        if (value < minTarget) {
                            buf.putInt(dataOff, minTarget); changed = true
                            log("targetSdkVersion: $value → $minTarget")
                        }
                    }
                    ATTR_MIN_SDK -> { minSdk = value; minSdkOffset = dataOff }
                    ATTR_MAX_SDK -> {
                        buf.putInt(dataOff, 100000); changed = true
                        log("maxSdkVersion снят ($value → без ограничения)")
                    }
                }
            }
        }

        // нет targetSdkVersion — эффективный target равен minSdkVersion
        if (target == -1 && minSdkOffset != -1 && minSdk < minTarget) {
            buf.putInt(minSdkOffset, minTarget); changed = true
            log("minSdkVersion (target не задан): $minSdk → $minTarget")
        }
        if (!changed) log("Манифест: правки не нужны (target=$target)")
        return changed
    }

    /**
     * 32-битные .so со «text relocations» Android грузит только для targetSdk < 23.
     * Убираем флаг DT_TEXTREL / DF_TEXTREL и делаем исполняемые сегменты ещё и записываемыми:
     * линкер применит релокации прямо в код (W+E сегменты разрешены для targetSdk < 26).
     * Правка на месте, размер не меняется. Возвращает true, если файл изменён.
     */
    internal fun fixTextRelocations(bytes: ByteArray): Boolean {
        if (bytes.size < 52) return false
        if (bytes[0] != 0x7F.toByte() || bytes[1] != 'E'.code.toByte() ||
            bytes[2] != 'L'.code.toByte() || bytes[3] != 'F'.code.toByte()) return false
        if (bytes[4].toInt() != 1 || bytes[5].toInt() != 1) return false   // только ELF32 little-endian

        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = b.getInt(28)
        val phentsize = b.getShort(42).toInt() and 0xFFFF
        val phnum = b.getShort(44).toInt() and 0xFFFF
        if (phoff <= 0 || phentsize < 32 || phoff.toLong() + phnum.toLong() * phentsize > bytes.size) return false

        var textRel = false
        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            if (b.getInt(ph) != PT_DYNAMIC) continue
            val dynOff = b.getInt(ph + 4)
            val dynEnd = minOf(dynOff.toLong() + b.getInt(ph + 16).toLong(), bytes.size.toLong()).toInt()
            var d = dynOff
            while (d + 8 <= dynEnd) {
                val tag = b.getInt(d)
                if (tag == DT_NULL) break
                if (tag == DT_TEXTREL) {
                    b.putInt(d, DT_DEBUG); b.putInt(d + 4, 0); textRel = true
                } else if (tag == DT_FLAGS) {
                    val v = b.getInt(d + 4)
                    if (v and DF_TEXTREL != 0) { b.putInt(d + 4, v and DF_TEXTREL.inv()); textRel = true }
                }
                d += 8
            }
        }
        if (!textRel) return false

        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            if (b.getInt(ph) != PT_LOAD) continue
            val flags = b.getInt(ph + 24)
            if (flags and PF_X != 0 && flags and PF_W == 0) b.putInt(ph + 24, flags or PF_W)
        }
        return true
    }

    private inline fun forEachChunk(buf: ByteBuffer, total: Int, block: (off: Int, type: Int, size: Int) -> Unit) {
        var off = 8
        while (off + 8 <= total) {
            val type = buf.getShort(off).toInt() and 0xFFFF
            val size = buf.getInt(off + 4)
            if (size <= 0 || off + size > total) break
            block(off, type, size)
            off += size
        }
    }
}
