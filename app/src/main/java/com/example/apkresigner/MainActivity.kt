package com.example.apkresigner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.apkresigner.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var pickedApk: Uri? = null
    @Volatile private var lastInstalledPackage: String? = null

    /** Минимальный targetSdk, который требует эта версия Android (0 — поднимать не нужно). */
    private val requiredTargetSdk: Int
        get() = when {
            Build.VERSION.SDK_INT >= 35 -> 24   // Android 15+
            Build.VERSION.SDK_INT >= 34 -> 23   // Android 14
            else -> 0
        }

    private fun openPermissionSettings(pkg: String) {
        log("Открываю настройки $pkg.")
        log("👉 Выдай разрешения (Телефон, Файлы/Память, Местоположение): " +
                "старые приложения сами их не запрашивают и без них могут вылетать.")
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) { }
    }

    private val pickApk = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) selectApk(uri, persist = true)
    }

    private fun selectApk(uri: Uri, persist: Boolean) {
        if (persist) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) { /* не всегда возможно, не критично */ }
        }
        pickedApk = uri
        val name = displayName(uri)
        binding.tvFile.text = name
        binding.btnRun.isEnabled = true
        log("Выбран APK: $name")
    }

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) return c.getString(0) }
        } catch (_: Exception) { }
        return uri.lastPathSegment ?: uri.toString()
    }

    /** APK пришёл из «Открыть с помощью» или «Поделиться» — выбираем и сразу запускаем. */
    private fun handleIncomingIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        if (uri == null) return
        intent?.action = null   // чтобы при повороте экрана не запускалось повторно
        log("Открыто через «Установить через Dimobox»")
        selectApk(uri, persist = false)
        runResignAndInstall()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (val status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE
            )) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = IntentCompat_getParcelable(intent)
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(confirm)
                    } else {
                        log("Нет confirm-intent от системы.")
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    log("✅ Установка успешна!")
                    val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
                        ?: lastInstalledPackage
                    if (pkg != null) openPermissionSettings(pkg)
                }
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    log("❌ Ошибка установки (status=$status): $msg")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun IntentCompat_getParcelable(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        else
            intent.getParcelableExtra(Intent.EXTRA_INTENT)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvLog.text = ""
        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) { "?" }
        log("${getString(R.string.app_name)} v$ver")

        binding.btnPick.setOnClickListener {
            // */* + расширение, т.к. APK часто имеет тип application/vnd.android.package-archive
            pickApk.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
        }

        binding.btnRun.setOnClickListener { runResignAndInstall() }

        binding.linkTelegram.setOnClickListener { openUrl(getString(R.string.url_telegram)) }
        binding.linkYoutube.setOnClickListener { openUrl(getString(R.string.url_youtube)) }
        binding.linkBoosty.setOnClickListener { openUrl(getString(R.string.url_boosty)) }

        if (savedInstanceState == null) handleIncomingIntent(intent)
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            Toast.makeText(this, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ApkInstaller.ACTION_INSTALL_STATUS)
        ContextCompat.registerReceiver(
            this, installReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(installReceiver) } catch (_: IllegalArgumentException) {}
    }

    private fun runResignAndInstall() {
        val uri = pickedApk ?: run {
            Toast.makeText(this, "Сначала выберите APK", Toast.LENGTH_SHORT).show()
            return
        }

        if (!packageManager.canRequestPackageInstalls()) {
            log("Нет разрешения на установку. Открываю настройки…")
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        binding.btnRun.isEnabled = false
        binding.btnPick.isEnabled = false

        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val inFile = File(cacheDir, "input.apk")
                    val patchedFile = File(cacheDir, "patched.apk")
                    val outFile = File(cacheDir, "resigned.apk")

                    val tAll = System.nanoTime()
                    var t = tAll
                    fun took(): String {
                        val now = System.nanoTime()
                        return "%.1f с".format((now - t) / 1e9).also { t = now }
                    }

                    logIo("Копирую APK во временный файл…")
                    contentResolver.openInputStream(uri)!!.use { input ->
                        inFile.outputStream().use { input.copyTo(it, 1 shl 16) }
                    }
                    logIo("Размер: ${inFile.length() / 1024} КБ (копирование ${took()})")

                    val minTarget = requiredTargetSdk
                    logIo("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
                            if (minTarget > 0) "нужен targetSdk ≥ $minTarget" else "targetSdk не трогаем")
                    logIo("Анализ и патч APK (манифест, ABI, библиотеки)…")
                    val toSign = try {
                        val r = ApkPatcher.patchApk(
                            inFile, patchedFile, minTarget, Build.SUPPORTED_ABIS.toList(), ::logIo
                        )
                        logIo("${r.note} (патч ${took()})")
                        when {
                            r.incompatible -> null
                            r.changed -> patchedFile
                            else -> inFile
                        }
                    } catch (e: Throwable) {
                        logIo("Патч пропущен: ${e.javaClass.simpleName}: ${e.message}")
                        inFile
                    }
                    if (toSign == null) {
                        logIo("❌ Установка отменена: Android всё равно отклонит такой APK " +
                                "(INSTALL_FAILED_NO_MATCHING_ABIS). Нужна версия приложения " +
                                "с библиотеками под ${Build.SUPPORTED_ABIS.joinToString()}.")
                        return@withContext
                    }

                    SigningManager(this@MainActivity).resign(toSign, outFile, ::logIo)
                    logIo("Подпись: ${took()} · всего до установки: " +
                            "%.1f с".format((System.nanoTime() - tAll) / 1e9))
                    lastInstalledPackage =
                        packageManager.getPackageArchiveInfo(outFile.path, 0)?.packageName
                    ApkInstaller.install(this@MainActivity, outFile, ::logIo)
                }
            } catch (t: Throwable) {
                log("❌ Исключение: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                binding.btnRun.isEnabled = true
                binding.btnPick.isEnabled = true
            }
        }
    }

    private fun logIo(msg: String) = log(msg)

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvLog.append(msg + "\n")
            binding.scroll.post { binding.scroll.fullScroll(android.view.View.FOCUS_DOWN) }
        }
    }
}
