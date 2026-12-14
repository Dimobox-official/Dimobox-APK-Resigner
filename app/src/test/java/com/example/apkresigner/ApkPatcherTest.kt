package com.example.apkresigner

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Прогоняет ApkPatcher по всем APK из папки test-apks/ в корне проекта
 * (если её нет — по APK в корне проекта, кроме сборок самого Resigner).
 * Два профиля телефона: обычный (есть 32-бит) и «только 64-бит».
 * Результат кладётся в app/build/patched/<профиль>/.
 * Каждый результат перечитывается ZipInputStream (он сверяет CRC каждой записи).
 */
class ApkPatcherTest {

    private val profiles = mapOf(
        "phone32" to listOf("arm64-v8a", "armeabi-v7a", "armeabi"),
        "phone64only" to listOf("arm64-v8a"),
    )

    @Test
    fun patchSampleApks() {
        val root = File(System.getProperty("user.dir")).resolve("..").canonicalFile
        val inDir = root.resolve("test-apks").takeIf { it.isDirectory } ?: root
        val apks = inDir.listFiles { f -> f.extension == "apk" && !f.name.startsWith("Dimobox-APK-Resigner") }
            ?.sorted().orEmpty()
        assumeTrue("нет тестовых APK", apks.isNotEmpty())

        for ((profile, phoneAbis) in profiles) {
            val outDir = File(System.getProperty("user.dir"), "build/patched/$profile").apply { mkdirs() }
            println("######## профиль $profile: ${phoneAbis.joinToString()}")
            apks.forEach { apk ->
                println("===== ${apk.name}")
                val out = File(outDir, apk.nameWithoutExtension + "-patched.apk")
                val t0 = System.nanoTime()
                val r = ApkPatcher.patchApk(apk, out, 24, phoneAbis) { println("  $it") }
                val ms = (System.nanoTime() - t0) / 1_000_000
                println("  => ${r.note} (changed=${r.changed}, incompatible=${r.incompatible}, $ms мс)")
                if (r.changed) {
                    var n = 0
                    var arm64 = 0
                    ZipInputStream(out.inputStream().buffered()).use { z ->
                        while (true) {
                            val e = z.nextEntry ?: break
                            z.readBytes(); n++
                            if (e.name.startsWith("lib/arm64-v8a/")) arm64++
                        }
                    }
                    println("  zip ok: $n записей, CRC сошлись, lib/arm64-v8a: $arm64")
                    assertTrue(n > 0)
                    val hasLibs = java.util.zip.ZipFile(apk).use { z ->
                        z.entries().asSequence().any { it.name.startsWith("lib/") && it.name.endsWith(".so") }
                    }
                    if (profile == "phone64only" && hasLibs) assertTrue("нет lib/arm64-v8a", arm64 > 0)
                }
            }
        }
    }
}
