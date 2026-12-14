package com.hotel.zayavki

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var alarmDialog: AlertDialog? = null

    private fun currentVersionCode(): Int {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= 28) {
                pInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun currentVersionName(): String {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            pInfo.versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }

    inner class Bridge {
        @JavascriptInterface fun saveLogin(url: String, key: String, email: String, pw: String) {
            Prefs.saveLogin(this@MainActivity, url, key, email, pw)
            runOnUiThread { startWatch() }
        }
        @JavascriptInterface fun clearLogin() {
            Prefs.clearLogin(this@MainActivity)
            stopService(Intent(this@MainActivity, WatchService::class.java))
        }
        @JavascriptInterface fun hasLogin(): Boolean = Prefs.login(this@MainActivity) != null
        @JavascriptInterface fun openWatchSettings() {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, "watch_min"))
            }
        }
        @JavascriptInterface fun getShowWatch(): Boolean = Prefs.bool(this@MainActivity, "show_watch", true)
        @JavascriptInterface fun setShowWatch(v: Boolean) {
            Prefs.putBool(this@MainActivity, "show_watch", v)
            if (Prefs.login(this@MainActivity) != null) runOnUiThread {
                startService(Intent(this@MainActivity, WatchService::class.java).setAction(ACTION_REFRESH))
            }
        }
        @JavascriptInterface fun getAppVersionCode(): Int = currentVersionCode()
        @JavascriptInterface fun stopAlarmFromWeb() {
            runOnUiThread { stopAlarmSound() }
        }
        @JavascriptInterface fun saveApkToDownloads(base64Apk: String, fileName: String) {
            runOnUiThread {
                try {
                    val bytes = Base64.decode(base64Apk, Base64.DEFAULT)
                    val safeName = if (fileName.endsWith(".apk")) fileName else "$fileName.apk"
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                        if (Build.VERSION.SDK_INT >= 29) {
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        if (Build.VERSION.SDK_INT >= 29) {
                            values.clear()
                            values.put(MediaStore.Downloads.IS_PENDING, 0)
                            contentResolver.update(uri, values, null, null)
                        }
                        Toast.makeText(this@MainActivity, "APK сохранён в Загрузки: $safeName", Toast.LENGTH_LONG).show()
                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(installIntent)
                    } else {
                        Toast.makeText(this@MainActivity, "Не удалось создать файл в Загрузках", Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Ошибка сохранения APK", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun startWatch() = ContextCompat.startForegroundService(this, Intent(this, WatchService::class.java))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        val vName = currentVersionName()
        val vCode = currentVersionCode()
        web.settings.userAgentString = "${web.settings.userAgentString} HotelApp/$vName ($vCode)"
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                if (r.url.host == Uri.parse(Config.APP_URL).host) return false
                startActivity(Intent(Intent.ACTION_VIEW, r.url)); return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }

                return try {
                    startActivityForResult(Intent.createChooser(intent, "Выберите файл"), FILE_CHOOSER_CODE)
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    callback?.onReceiveValue(null)
                    false
                }
            }
        }
        web.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            try {
                val fileName = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype)
                val req = android.app.DownloadManager.Request(Uri.parse(url)).apply {
                    addRequestHeader("User-Agent", userAgent)
                    setMimeType(mimetype)
                    setTitle(fileName)
                    setDescription("Скачивание обновления")
                    setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                getSystemService(android.app.DownloadManager::class.java).enqueue(req)
                Toast.makeText(this, "Загрузка запущена: $fileName", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
        web.addJavascriptInterface(Bridge(), "AndroidBridge")
        web.loadUrl(Config.APP_URL)
        if (Prefs.login(this) != null) startWatch()
        askPermissions()
    }

    override fun onResume() {
        super.onResume()
        checkAlarmAlertDialog()
    }

    private fun checkAlarmAlertDialog() {
        val isRinging = try {
            Prefs.bool(this, "alarm_ringing", false)
        } catch (_: Exception) {
            false
        }
        if (!isRinging) {
            alarmDialog?.dismiss()
            alarmDialog = null
            return
        }
        if (alarmDialog?.isShowing == true) return

        val ticketInfo = try {
            Prefs.str(this, "alarm_ticket_info") ?: ""
        } catch (_: Exception) {
            ""
        }
        val message = if (ticketInfo.isNotBlank()) {
            "Есть непринятая заявка:\n$ticketInfo"
        } else {
            "Есть активная заявка, которую никто не взял в работу."
        }

        alarmDialog = AlertDialog.Builder(this)
            .setTitle("⏰ Будильник заявок")
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton("Отключить будильник") { dialog, _ ->
                stopAlarmSound()
                dialog.dismiss()
                alarmDialog = null
            }
            .show()
    }

    private fun stopAlarmSound() {
        try {
            Prefs.putBool(this, "alarm_ringing", false)
            Prefs.putStr(this, "alarm_ticket_info", "")
        } catch (_: Exception) {
        }
        try {
            startService(Intent(this, WatchService::class.java).setAction(ACTION_STOP_ALARM))
        } catch (_: Exception) {
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_CHOOSER_CODE) return

        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return

        if (resultCode != RESULT_OK || data == null) {
            cb.onReceiveValue(null)
            return
        }

        val clip = data.clipData
        val uris: Array<Uri>? = when {
            clip != null && clip.itemCount > 0 -> Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
            data.data != null -> arrayOf(data.data!!)
            else -> null
        }
        cb.onReceiveValue(uris)
    }

    // Сначала уведомления, затем работа в фоне. Каждый шаг спрашиваем один раз.
    private fun askPermissions() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1); return
        }
        val pm = getSystemService(PowerManager::class.java)
        if (!Prefs.asked(this, "bat") && !pm.isIgnoringBatteryOptimizations(packageName)) {
            Prefs.setAsked(this, "bat")
            AlertDialog.Builder(this)
                .setTitle("Работа в фоне")
                .setMessage("Чтобы уведомления и будильник приходили при выключенном экране, приложению нужно разрешить работать без ограничений по батарее.\n\nНа следующем экране выберите «Разрешить» (или «Без ограничений» в настройках батареи).")
                .setPositiveButton("Открыть настройки") { _, _ ->
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Позже", null)
                .show()
        }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r); askPermissions()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else super.onBackPressed() }

    companion object {
        private const val FILE_CHOOSER_CODE = 2048
    }
}
