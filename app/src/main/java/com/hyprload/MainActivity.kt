package com.hyprload

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.widget.*
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

class MainActivity : Activity() {
    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var startButton: Button
    private val ui = android.os.Handler(mainLooper)
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 36, 28, 24)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(TextView(this).apply { text = "HyprLoad"; textSize = 28f })
        urlInput = EditText(this).apply {
            hint = "Paste direct download URL"
            textSize = 14f
            minLines = 2
            maxLines = 4
        }
        startButton = Button(this).apply {
            text = "Download"
            setOnClickListener { beginDownload() }
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        status = TextView(this).apply { text = "Ready"; textSize = 14f; setPadding(0, 18, 0, 0) }
        root.addView(urlInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 28 })
        root.addView(startButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12 })
        root.addView(progress, LinearLayout.LayoutParams(-1, 12).apply { topMargin = 18 })
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
    }

    private fun beginDownload() {
        if (running) return
        val address = urlInput.text.toString().trim()
        if (!address.startsWith("https://") && !address.startsWith("http://")) {
            status.text = "Enter a valid HTTP/HTTPS URL"
            return
        }
        if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 71)
            return
        }
        running = true
        startButton.isEnabled = false
        progress.progress = 0
        status.text = "Checking server..."
        executor.execute {
            try {
                val outputDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!outputDir.exists() && !outputDir.mkdirs()) error("Cannot create Downloads folder")
                val info = probe(address)
                val fallbackName = URL(address).path.substringAfterLast('/').ifBlank { "download.bin" }
                val name = safeName(info.second.ifBlank { fallbackName })
                val output = File(outputDir, name)
                val part = File(outputDir, "$name.hyprload-part")
                if (output.exists()) output.delete()
                val total = info.first
                val ranged = info.third && total > 0
                val workers = if (ranged) minOf(30, max(1, ((total + 4_194_303L) / 4_194_304L).toInt())) else 1
                ui.post { status.text = "Downloading: $name\n$workers connection(s)" }
                if (ranged) downloadRanges(address, part, total, workers) else downloadSingle(address, part)
                if (!part.renameTo(output)) {
                    part.copyTo(output, overwrite = true)
                    part.delete()
                }
                ui.post {
                    progress.progress = 1000
                    status.text = "Complete\n" + output.absolutePath
                    startButton.isEnabled = true
                }
            } catch (t: Throwable) {
                ui.post {
                    status.text = "Failed: " + (t.message ?: t.javaClass.simpleName)
                    startButton.isEnabled = true
                }
            } finally {
                running = false
            }
        }
    }

    private fun probe(address: String): Triple<Long, String, Boolean> {
        val c = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=0-0")
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
        }
        try {
            val code = c.responseCode
            val range = c.getHeaderField("Content-Range")
            val length = Regex("/(\\d+)$").find(range.orEmpty())?.groupValues?.get(1)?.toLongOrNull() ?: -1L
            val supports = code == 206 && length > 0
            val disposition = c.getHeaderField("Content-Disposition").orEmpty()
            val encodedName = Regex("filename\\*?=(?:UTF-8''|\")?([^\";]+)", RegexOption.IGNORE_CASE)
                .find(disposition)?.groupValues?.get(1)
            val contentName = encodedName?.let { URLDecoder.decode(it.trim().trim('"'), "UTF-8") }.orEmpty()
            return Triple(if (supports) length else c.getHeaderFieldLong("Content-Length", -1L), contentName, supports)
        } finally {
            c.disconnect()
        }
    }

    private fun downloadRanges(address: String, file: File, total: Long, count: Int) {
        RandomAccessFile(file, "rw").use { it.setLength(total) }
        val completed = AtomicLong(0)
        val failure = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(count)
        val chunk = (total + count - 1) / count
        val tasks = (0 until count).map { index ->
            pool.submit {
                val start = index * chunk
                val end = minOf(total - 1, start + chunk - 1)
                if (start > end) return@submit
                var attempt = 0
                while (attempt < 4) {
                    try {
                        val conn = (URL(address).openConnection() as HttpURLConnection).apply {
                            setRequestProperty("Range", "bytes=$start-$end")
                            connectTimeout = 20000
                            readTimeout = 60000
                        }
                        try {
                            if (conn.responseCode != 206) error("Server stopped honoring Range requests")
                            val expected = end - start + 1
                            var received = 0L
                            RandomAccessFile(file, "rw").use { raf ->
                                raf.seek(start)
                                conn.inputStream.use { input ->
                                    val buffer = ByteArray(256 * 1024)
                                    while (true) {
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        raf.write(buffer, 0, n)
                                        received += n
                                        val now = completed.addAndGet(n.toLong())
                                        ui.post { progress.progress = ((now * 1000) / total).toInt().coerceIn(0, 1000) }
                                    }
                                }
                            }
                            if (received != expected) error("Incomplete range: $received/$expected bytes")
                            return@submit
                        } finally {
                            conn.disconnect()
                        }
                    } catch (t: Throwable) {
                        attempt++
                        if (attempt >= 4) {
                            failure.compareAndSet(null, t)
                            return@submit
                        }
                    }
                }
            }
        }
        tasks.forEach { it.get() }
        pool.shutdown()
        failure.get()?.let { throw it }
    }

    private fun downloadSingle(address: String, file: File) {
        val conn = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 60000
        }
        try {
            val total = conn.getHeaderFieldLong("Content-Length", -1L)
            file.outputStream().use { output ->
                conn.inputStream.use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        if (total > 0) ui.post { progress.progress = ((done * 1000) / total).toInt().coerceIn(0, 1000) }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun safeName(value: String): String {
        val cleaned = value.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.')
        return cleaned.take(180).ifBlank { "download.bin" }
    }
}
