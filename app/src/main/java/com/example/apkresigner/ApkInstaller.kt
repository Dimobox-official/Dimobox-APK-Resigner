package com.example.apkresigner

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import java.io.File

/**
 * Ставит APK через PackageInstaller (сессионная установка).
 * Система сама покажет пользователю подтверждение установки.
 */
object ApkInstaller {

    const val ACTION_INSTALL_STATUS = "com.example.apkresigner.INSTALL_STATUS"

    fun install(context: Context, apk: File, log: (String) -> Unit) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        )

        val sessionId = installer.createSession(params)
        log("Создана сессия установки #$sessionId")

        installer.openSession(sessionId).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("package", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }

            val intent = Intent(ACTION_INSTALL_STATUS).apply {
                setPackage(context.packageName)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)

            session.commit(pending.intentSender)
            log("Сессия закоммичена — ждём подтверждения системы…")
        }
    }
}
