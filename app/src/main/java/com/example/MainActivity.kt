package com.example

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.ui.theme.NesPlayerTheme
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.json.JSONObject

class MainActivity : ComponentActivity() {

  private var webViewContainer: FrameLayout? = null
  private var webView: WebView? = null
  private var filePathCallback: ValueCallback<Array<Uri>>? = null
  private var isFullscreen by mutableStateOf(false)
  private var pendingNativeImport = false

  @Volatile private var pendingRomJson: String? = null

  private val openRomLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
      if (pendingNativeImport) {
        pendingNativeImport = false
        if (uri != null) {
          handleNativeSelectedRomUri(uri)
        }
        return@registerForActivityResult
      }

      val callback = filePathCallback
      filePathCallback = null
      if (uri != null) {
        callback?.onReceiveValue(arrayOf(uri))
      } else {
        callback?.onReceiveValue(null)
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#111111")),
      navigationBarStyle = SystemBarStyle.dark(AndroidColor.parseColor("#111111")),
    )

    setContent {
      NesPlayerTheme {
        BackHandler {
          val wv = webView
          if (wv != null) {
            wv.evaluateJavascript(
              "(function(){ return window.__nesHandleBack ? window.__nesHandleBack() : (window.__nesCloseModals ? window.__nesCloseModals() : false); })()"
            ) { result ->
              if (result != "true") {
                if (isFullscreen) {
                  applyFullscreen(false)
                } else {
                  finish()
                }
              }
            }
          } else {
            finish()
          }
        }

        val containerModifier =
          if (isFullscreen) {
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
          } else {
            Modifier.fillMaxSize()
              .background(MaterialTheme.colorScheme.background)
              .windowInsetsPadding(WindowInsets.safeDrawing)
          }

        Box(modifier = containerModifier) {
          AndroidView(
            modifier = Modifier.fillMaxSize().testTag("nes_emulator_webview"),
            factory = { context ->
              FrameLayout(context).apply {
                layoutParams =
                  ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                  )
                setBackgroundColor(AndroidColor.parseColor("#111111"))
                webViewContainer = this
                attachFreshWebView(this)
              }
            },
          )
        }
      }
    }
  }

  private fun attachFreshWebView(container: FrameLayout) {
    val existing = webView
    if (existing != null) {
      container.removeView(existing)
      try {
        existing.destroy()
      } catch (_: Exception) {}
      webView = null
    }
    val fresh = createConfiguredWebView(container.context)
    webView = fresh
    container.addView(fresh)
  }

  private fun queryDisplayName(uri: Uri): String {
    try {
      contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        cursor ->
        if (cursor.moveToFirst()) {
          val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (idx >= 0) {
            val name = cursor.getString(idx)
            if (!name.isNullOrBlank()) return name
          }
        }
      }
    } catch (_: Exception) {}
    return uri.lastPathSegment?.substringAfterLast('/') ?: "juego.nes"
  }

  private fun handleNativeSelectedRomUri(uri: Uri) {
    Thread {
        val resultJson =
          try {
            val displayName = queryDisplayName(uri)
            val rawBytes =
              contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("No se pudo leer el archivo seleccionado.")

            val isZip =
              displayName.endsWith(".zip", ignoreCase = true) ||
                (rawBytes.size >= 4 &&
                  rawBytes[0] == 0x50.toByte() &&
                  rawBytes[1] == 0x4B.toByte() &&
                  ((rawBytes[2] == 0x03.toByte() && rawBytes[3] == 0x04.toByte()) ||
                    (rawBytes[2] == 0x05.toByte() && rawBytes[3] == 0x06.toByte())))

            if (isZip) {
              extractFirstNesFromZipBytes(rawBytes)
            } else {
              JSONObject()
                .put("fileName", displayName)
                .put("base64", Base64.encodeToString(rawBytes, Base64.NO_WRAP))
                .toString()
            }
          } catch (e: Exception) {
            JSONObject()
              .put("error", "Error al leer el archivo: ${e.message ?: "desconocido"}")
              .toString()
          }

        pendingRomJson = resultJson
        runOnUiThread {
          webView?.evaluateJavascript(
            "if(window.__onNativeRomReady){window.__onNativeRomReady();}",
            null,
          )
        }
      }
      .start()
  }

  private fun hasInesHeader(data: ByteArray): Boolean {
    return data.size >= 16 &&
      data[0] == 0x4E.toByte() &&
      data[1] == 0x45.toByte() &&
      data[2] == 0x53.toByte() &&
      data[3] == 0x1A.toByte()
  }

  private fun extractFirstNesFromZipBytes(zipBytes: ByteArray): String {
    // Fast path: in-memory ZipInputStream (zero disk I/O)
    try {
      ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
        var entry = zis.nextEntry
        val buffer = ByteArray(16384)
        var fallbackCandidate: Pair<String, ByteArray>? = null
        while (entry != null) {
          if (!entry.isDirectory) {
            val entryName = entry.name.substringAfterLast('/')
            val isNesName = entryName.endsWith(".nes", ignoreCase = true)
            if (isNesName || fallbackCandidate == null) {
              val out = ByteArrayOutputStream(262144)
              var read: Int
              while (zis.read(buffer).also { read = it } != -1) {
                out.write(buffer, 0, read)
              }
              val data = out.toByteArray()
              if (isNesName) {
                val fileName = entryName.ifEmpty { "juego.nes" }
                return JSONObject()
                  .put("fileName", fileName)
                  .put("base64", Base64.encodeToString(data, Base64.NO_WRAP))
                  .toString()
              }
              if (hasInesHeader(data)) {
                fallbackCandidate = "${entryName.ifEmpty { "juego" }}.nes" to data
              }
            }
          }
          zis.closeEntry()
          entry = zis.nextEntry
        }
        if (fallbackCandidate != null) {
          return JSONObject()
            .put("fileName", fallbackCandidate.first)
            .put("base64", Base64.encodeToString(fallbackCandidate.second, Base64.NO_WRAP))
            .toString()
        }
      }
    } catch (_: Exception) {
      // Fallback to Central-Directory ZipFile for ZIP archives with non-UTF8 names or unusual headers
    }

    var tempFile: File? = null
    try {
      tempFile = File.createTempFile("nes_import_", ".zip", cacheDir)
      FileOutputStream(tempFile).use { it.write(zipBytes) }

      val zip =
        try {
          ZipFile(tempFile)
        } catch (_: Exception) {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ZipFile(tempFile, Charsets.ISO_8859_1)
          } else {
            throw IllegalStateException("ZIP inválido")
          }
        }
      zip.use { zf ->
        val entries = zf.entries().toList().filter { !it.isDirectory }
        val nesEntry = entries.firstOrNull { it.name.endsWith(".nes", ignoreCase = true) }
        if (nesEntry != null) {
          val bytes = zf.getInputStream(nesEntry).use { it.readBytes() }
          val fileName = nesEntry.name.substringAfterLast('/').ifEmpty { "juego.nes" }
          return JSONObject()
            .put("fileName", fileName)
            .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .toString()
        }

        for (entry in entries) {
          val bytes = zf.getInputStream(entry).use { it.readBytes() }
          if (hasInesHeader(bytes)) {
            val base = entry.name.substringAfterLast('/').ifEmpty { "juego" }
            val fileName = if (base.endsWith(".nes", ignoreCase = true)) base else "$base.nes"
            return JSONObject()
              .put("fileName", fileName)
              .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
              .toString()
          }
        }
      }
    } catch (inner: Exception) {
      return JSONObject()
        .put("error", "No se pudo descomprimir el .zip: ${inner.message ?: "archivo dañado"}")
        .toString()
    } finally {
      tempFile?.delete()
    }

    return JSONObject().put("error", "El archivo .zip no contiene ningún archivo .nes.").toString()
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createConfiguredWebView(context: android.content.Context): WebView {
    return WebView(context).apply {
      layoutParams =
        ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT,
        )
      setBackgroundColor(AndroidColor.parseColor("#111111"))
      setLayerType(View.LAYER_TYPE_HARDWARE, null)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
      }
      isVerticalScrollBarEnabled = false
      isHorizontalScrollBarEnabled = false
      overScrollMode = View.OVER_SCROLL_NEVER
      isFocusable = true
      isFocusableInTouchMode = true

      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        allowFileAccess = true
        allowContentAccess = true
        mediaPlaybackRequiresUserGesture = false
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportZoom(false)
        builtInZoomControls = false
        displayZoomControls = false
        cacheMode = WebSettings.LOAD_DEFAULT
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
      }

      addJavascriptInterface(NesAndroidBridge(), "AndroidBridge")

      webViewClient =
        object : WebViewClient() {
          override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
          ): WebResourceResponse? {
            val uri = request?.url ?: return null
            if (uri.host == "appassets.androidplatform.net") {
              val assetPath = uri.path?.removePrefix("/") ?: "nes_player_pro.html"
              return try {
                val inputStream = context.assets.open(assetPath)
                val mimeType =
                  when {
                    assetPath.endsWith(".html") -> "text/html"
                    assetPath.endsWith(".js") -> "application/javascript"
                    assetPath.endsWith(".css") -> "text/css"
                    else -> "application/octet-stream"
                  }
                WebResourceResponse(mimeType, "UTF-8", inputStream)
              } catch (_: Exception) {
                null
              }
            }
            return null
          }

          override fun onRenderProcessGone(
            view: WebView?,
            detail: RenderProcessGoneDetail?,
          ): Boolean {
            val container = webViewContainer ?: return false
            runOnUiThread {
              attachFreshWebView(container)
              Toast.makeText(
                  this@MainActivity,
                  "Se recuperó el visor del emulador tras un reinicio de memoria.",
                  Toast.LENGTH_SHORT,
                )
                .show()
            }
            return true
          }
        }

      webChromeClient =
        object : WebChromeClient() {
          override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?,
          ): Boolean {
            this@MainActivity.filePathCallback?.onReceiveValue(null)
            this@MainActivity.filePathCallback = filePathCallback
            pendingNativeImport = false
            return try {
              openRomLauncher.launch(arrayOf("*/*"))
              true
            } catch (_: Exception) {
              this@MainActivity.filePathCallback = null
              false
            }
          }

          override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            return super.onConsoleMessage(consoleMessage)
          }
        }

      loadUrl("https://appassets.androidplatform.net/nes_player_pro.html")
      requestFocus()
    }
  }

  private fun applyFullscreen(enabled: Boolean) {
    isFullscreen = enabled
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    if (enabled) {
      controller.systemBarsBehavior =
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
      controller.hide(WindowInsetsCompat.Type.systemBars())
    } else {
      controller.show(WindowInsetsCompat.Type.systemBars())
    }
  }

  inner class NesAndroidBridge {
    @JavascriptInterface
    fun pickRomFile() {
      runOnUiThread {
        pendingNativeImport = true
        try {
          openRomLauncher.launch(arrayOf("*/*"))
        } catch (_: Exception) {
          pendingNativeImport = false
          Toast.makeText(
              this@MainActivity,
              "No se pudo abrir el selector de archivos",
              Toast.LENGTH_SHORT,
            )
            .show()
        }
      }
    }

    @JavascriptInterface
    fun consumePendingRom(): String {
      val data = pendingRomJson ?: ""
      pendingRomJson = null
      return data
    }

    @JavascriptInterface
    fun setLandscapeMode(enabled: Boolean) {
      setOrientationMode(if (enabled) "landscape" else "auto")
    }

    @JavascriptInterface
    fun setOrientationMode(mode: String) {
      runOnUiThread {
        requestedOrientation =
          when (mode) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
          }
      }
    }

    @JavascriptInterface
    fun setFullscreen(enabled: Boolean) {
      runOnUiThread { applyFullscreen(enabled) }
    }

    @JavascriptInterface
    fun savePngScreenshot(dataUrl: String, fileName: String) {
      try {
        val base64Part = dataUrl.substringAfter("base64,", "")
        if (base64Part.isEmpty()) return
        val bytes = Base64.decode(base64Part, Base64.DEFAULT)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          val values =
            ContentValues().apply {
              put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
              put(MediaStore.Images.Media.MIME_TYPE, "image/png")
              put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/NES Player Pro",
              )
            }
          val uri =
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
          if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out -> out.write(bytes) }
          }
        } else {
          val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir
          val outFile = File(dir, fileName)
          FileOutputStream(outFile).use { out -> out.write(bytes) }
        }
      } catch (e: Exception) {
        runOnUiThread {
          Toast.makeText(
              this@MainActivity,
              "Error al guardar captura: ${e.message}",
              Toast.LENGTH_SHORT,
            )
            .show()
        }
      }
    }

    @JavascriptInterface
    fun unzipFirstNes(base64Zip: String): String {
      return try {
        val zipBytes = Base64.decode(base64Zip, Base64.DEFAULT)
        extractFirstNesFromZipBytes(zipBytes)
      } catch (e: Exception) {
        JSONObject()
          .put("error", "No se pudo descomprimir el .zip: ${e.message ?: "error desconocido"}")
          .toString()
      }
    }
  }

  override fun onPause() {
    webView?.evaluateJavascript("if(window.__onAppPause){window.__onAppPause();}", null)
    super.onPause()
    webView?.onPause()
  }

  override fun onResume() {
    super.onResume()
    webView?.onResume()
    webView?.requestFocus()
    webView?.evaluateJavascript("if(window.__onAppResume){window.__onAppResume();}", null)
    if (pendingRomJson != null) {
      webView?.evaluateJavascript(
        "if(window.__onNativeRomReady){window.__onNativeRomReady();}",
        null,
      )
    }
  }

  override fun onDestroy() {
    webView?.let { wv ->
      (wv.parent as? ViewGroup)?.removeView(wv)
      wv.destroy()
    }
    webView = null
    webViewContainer = null
    super.onDestroy()
  }
}
