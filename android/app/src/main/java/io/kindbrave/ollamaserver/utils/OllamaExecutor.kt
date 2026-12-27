package io.kindbrave.ollamaserver.utils

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import io.kindbrave.ollamaserver.module.OllamaConfigModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Socket
import java.util.zip.GZIPInputStream
import kotlin.io.walkTopDown

/**
 * Manages the bundled Ollama engine.
 *
 * Engine layout in assets (per ABI):
 *  - OLLAMA <= v0.24: single file "<abi>/ollama" (+ version.txt)
 *  - OLLAMA >= v0.30: payload archive "<abi>/ollama-payload.tar.gz"
 *    (tar.gz containing bin/ollama + lib/ollama/ so-Dateien + llama-server).
 *    The gzip frame is decoded with java.util.zip; the inner tar is
 *    extracted with a small built-in tar reader (no extra deps).
 *
 * Extracted runtime layout under filesDir/bin/<abi>/:
 *    bin/ollama          (Go server, CGO cross-compiled, PIE)
 *    lib/ollama/...      (llama-server + ggml shared libs)
 * The Go server finds llama-server via ../lib/ollama relative to its own
 * executable (see ollama llm/llama_binary.go) and injects LD_LIBRARY_PATH
 * for the llama-server subprocess itself.
 */
class OllamaExecutor(private val context: Context) {

    companion object {
        private const val BINARY_NAME = "ollama"
        private const val PREFS_NAME = "ollama_prefs"
        private const val PREF_BINARY_VERSION = "binary_version"
        private const val PREF_PAYLOAD_MARKER = "payload_marker"
        private const val PREF_APP_VERSION_CODE = "app_version_code"

        private const val OLLAMA_PORT = 11434
        private const val HOST = "127.0.0.1"

        fun ollamaRunning(): Boolean {
            return try {
                Socket(HOST, OLLAMA_PORT).use { true }
            } catch (e: Exception) {
                false
            }
        }
    }

    // 带状态检查的初始化方法
    fun setupEnvironment(): Boolean {
        return if (isInitializationDone()) {
            true // 已初始化直接返回成功
        } else {
            performInitialization() // 执行实际初始化
        }
    }

    private fun currentAbi(): String = Build.SUPPORTED_ABIS.firstOrNull() ?: throw IOException("Unsupported ABI")

    private fun abiDirName(): String {
        return when (currentAbi()) {
            "arm64-v8a", "armeabi-v7a", "x86_64", "x86" -> currentAbi()
            else -> throw IOException("Unsupported ABI: ${'$'}{currentAbi()}")
        }
    }

    /** Asset name of the engine payload archive (tar.gz for OLLAMA >= v0.30). */
    private fun engineAssetName(): String {
        return when (currentAbi()) {
            "arm64-v8a" -> "ollama-payload.tar.gz"
            "armeabi-v7a" -> "ollama-payload.tar.gz"
            "x86_64" -> "ollama-payload.tar.gz"
            "x86" -> "ollama-payload.tar.gz"
            else -> throw IOException("Unsupported ABI")
        }
    }

    /**
     * Resolves the payload asset path inside the APK.
     *
     * aapt2 automatically *gunzips* assets ending in .gz during packaging, so
     * "<abi>/ollama-payload.tar.gz" from the repo ships as "<abi>/ollama-payload.tar".
     * Both names are accepted; extractEngineArchive() sniffs gzip vs. plain tar.
     */
    private fun resolveEngineAssetPath(): String {
        val abi = abiDirName()
        val gz = "$abi/${engineAssetName()}"
        if (assetExists(gz)) return gz
        val raw = "$abi/ollama-payload.tar"
        if (assetExists(raw)) return raw
        throw IOException("Missing engine payload asset for $abi")
    }

    private fun assetExists(path: String): Boolean {
        return try {
            context.assets.open(path).close()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun readBinaryVersionFromAssets(): String {
        val abi = abiDirName()
        // Payload archives are produced by CI; the version file sits next to them.
        val assetPath = "$abi/version.txt"
        if (!assetExists(assetPath)) {
            throw IOException("Missing asset: $assetPath")
        }
        return context.assets.open(assetPath).bufferedReader().use { it.readLine().trim() }
    }

    /** Version code of the installed app; a new APK always re-extracts the payload. */
    private fun appVersionCode(): Long {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (e: Exception) {
            0L
        }
    }

    private fun prefs() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun isInitializationDone(): Boolean {
        return try {
            val savedVersion = prefs().getString(PREF_BINARY_VERSION, "") ?: ""
            val currentVersion = readBinaryVersionFromAssets()
            val markerOk = prefs().getBoolean(PREF_PAYLOAD_MARKER, false)
            val sameAppVersion = prefs().getLong(PREF_APP_VERSION_CODE, -1L) == appVersionCode()
            val binOk = File(getBinaryDir(), "bin/$BINARY_NAME").exists() &&
                    getLibDir().isDirectory
            savedVersion == currentVersion && markerOk && sameAppVersion && binOk
        } catch (e: Exception) {
            false
        }
    }

    private fun performInitialization(): Boolean {
        return try {
            val currentVersion = readBinaryVersionFromAssets()
            val savedVersion = prefs().getString(PREF_BINARY_VERSION, "") ?: ""

            if (compareVersions(currentVersion, savedVersion) > 0 ||
                prefs().getLong(PREF_APP_VERSION_CODE, -1L) != appVersionCode()
            ) {
                // Fresh install or engine upgrade: wipe the old tree first so no
                // stale .so files from a previous engine survive.
                getBinaryDir().deleteRecursively()
                getBinaryDir().mkdirs()

                val assetPath = resolveEngineAssetPath()

                context.assets.open(assetPath).use { input ->
                    extractEngineArchive(input)
                }

                // Executable permissions for everything we just wrote.
                File(getBinaryDir(), "bin/$BINARY_NAME").setExecutable(true)
                getLibDir().walkTopDown().filter { it.isFile }.forEach { it.setExecutable(true, false) }

                prefs().edit {
                    putString(PREF_BINARY_VERSION, currentVersion)
                    putBoolean(PREF_PAYLOAD_MARKER, true)
                    putLong(PREF_APP_VERSION_CODE, appVersionCode())
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            LogUtils.getInstance(context).log("engine init failed: $e")
            false
        }
    }

    /**
     * Extracts the engine payload archive.
     *
     * Two formats are supported (chosen by magic bytes, no filename trust):
     *  - gzip frame (0x1F 0x8B): decompress via GZIPInputStream, then untar.
     *  - plain tar (ustar magic at offset 257): untar directly.
     */
    private fun extractEngineArchive(input: java.io.InputStream) {
        val mark = BufferedInputStream(input, 1 shl 16)
        mark.mark(8)
        val magic = ByteArray(2)
        val read = mark.read(magic)
        if (read < 2) throw IOException("Empty engine archive")
        mark.reset()

        if (magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()) {
            // gzip frame -> decompress to a tar stream, then extract.
            GZIPInputStream(mark).use { gz -> untar(gz) }
        } else {
            untar(mark)
        }
    }

    /** Minimal tar extractor: regular files and directories only. */
    private fun untar(tar: java.io.InputStream) {
        val header = ByteArray(512)
        val base = getBinaryDir()
        while (readFully(tar, header)) {
            val name = decodeTarString(header, 0, 100)
            if (name.isEmpty()) break // end-of-archive marker block
            val size = decodeTarString(header, 124, 12).trim().toLongOrNull(8) ?: 0L
            val typeFlag = header[156].toInt().toChar()
            val prefix = decodeTarString(header, 345, 155)
            val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
            val padded = ((size + 511) / 512) * 512
            var consumed = 0L

            when (typeFlag) {
                '0', '\u0000' -> { // regular file
                    val outFile = File(base, fullName).also { it.parentFile?.mkdirs() }
                    FileOutputStream(outFile).use { out ->
                        consumed = copyExactly(tar, out, size)
                    }
                }
                '5' -> { // directory
                    File(base, fullName).mkdirs()
                }
                else -> { /* skip metadata/links: their data is skipped below */ }
            }

            val skip = padded - consumed
            if (skip > 0 && !skipFully(tar, skip)) return
        }
    }

    /** Copies exactly [size] bytes (or until EOF). Returns bytes copied. */
    private fun copyExactly(input: java.io.InputStream, out: java.io.OutputStream, size: Long): Long {
        val buf = ByteArray(1 shl 16)
        var remaining = size
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return size - remaining
    }

    private fun skipFully(input: java.io.InputStream, count: Long): Boolean {
        var remaining = count
        val buf = ByteArray(1 shl 13)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (n <= 0) return false
            remaining -= n
        }
        return true
    }

    private fun readFully(stream: java.io.InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = stream.read(buf, off, buf.size - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    private fun decodeTarString(block: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && block[end] != 0.toByte()) end++
        return String(block, offset, end - offset, Charsets.US_ASCII)
    }

    private fun compareVersions(current: String, saved: String): Int {
        if (saved.isEmpty()) return 1 // 首次安装

        val currentParts = current.split('.').map { it.toInt() }
        val savedParts = saved.split('.').map { it.toInt() }

        for (i in 0 until maxOf(currentParts.size, savedParts.size)) {
            val curr = currentParts.getOrElse(i) { 0 }
            val save = savedParts.getOrElse(i) { 0 }
            when {
                curr > save -> return 1
                curr < save -> return -1
            }
        }
        return 0
    }

    // 获取二进制文件目录（隔离不同架构）
    private fun getBinaryDir(): File {
        return File(context.filesDir, "bin/${abiDirName()}").apply {
            mkdirs()
        }
    }

    /** Directory holding the engine's shared libraries (lib/ollama). */
    private fun getLibDir(): File = File(getBinaryDir(), "lib/ollama")

    private fun getHomeDir() = context.filesDir

    fun startOllamaService(): Process? {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lanListening = prefs.getBoolean(OllamaConfigModule.LAN_LISTENING, false)

            LogUtils.getInstance(context).clearLogFile()

            val binaryPath = File(getBinaryDir(), "bin/$BINARY_NAME").absolutePath
            val homeDir = getHomeDir().absolutePath

            val processBuilder = ProcessBuilder(binaryPath, "serve")
                .directory(context.filesDir)
                .redirectErrorStream(true) // 合并 stderr 到 stdout

            val env = processBuilder.environment()
            // OLLAMA >= v0.30: the Go server spawns llama-server itself and
            // sets LD_LIBRARY_PATH for that child process (it resolves
            // ../lib/ollama relative to its own executable). We only need to
            // make sure our own dlopen of the Go binary's deps works; bionic
            // resolves the NDK system libs automatically.
            // The Go binary links against libc++_shared.so, which lives in the APK's
            // native library directory (not next to the extracted binary).
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            env["LD_LIBRARY_PATH"] = "$nativeLibDir:${env["LD_LIBRARY_PATH"] ?: ""}"
            env["HOME"] = homeDir
            env["OLLAMA_DEBUG"] = "1"
            if (lanListening) env["OLLAMA_HOST"] = "0.0.0.0"
            else env["OLLAMA_HOST"] = "127.0.0.1"

            // Context length: smaller = less KV cache memory
            val contextLength = prefs.getInt(OllamaConfigModule.CONTEXT_LENGTH, 2048)
            env["OLLAMA_CONTEXT_LENGTH"] = contextLength.toString()

            processBuilder.start().also { process ->
                Thread { consumeProcessOutput(process) }.start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            LogUtils.getInstance(context).log("startOllamaService failed: $e")
            null
        }
    }

    private fun consumeProcessOutput(process: Process) {
        CoroutineScope(Dispatchers.IO).launch {
            process.inputStream.bufferedReader().use { reader ->
                while (process.isAlive) {
                    try {
                        reader.readLine()?.let { line ->
                            LogUtils.getInstance(context).log(line)
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        }
    }

    fun stopOllamaService(process: Process?) {
        process?.destroy()
    }
}