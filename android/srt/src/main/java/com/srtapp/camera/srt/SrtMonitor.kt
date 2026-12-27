package com.srtapp.camera.srt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Fuente SRT a recibir: nombre visible y dirección srt://host:puerto. */
data class SrtSource(val name: String, val fullName: String, val url: String)

/** Medidas del flujo recibido, actualizadas dos veces por segundo. */
data class StreamStats(
    val fps: Float = 0f,
    val mbps: Float = 0f,
    val levelLeft: Float = 0f,
    val levelRight: Float = 0f,
    val audioRate: Int = 0,
    val audioChannels: Int = 0,
    val audioPackets: Int = 0,
    val audioProblem: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val rttMs: Int = 0,
    val lossPermille: Int = 0
)

/** Bitmap del tamaño pedido, reutilizando el anterior cuando ya sirve. */
private fun reusableBitmap(
    current: Bitmap?,
    width: Int,
    height: Int,
    store: (Bitmap) -> Unit
): Bitmap = if (current != null && current.width == width && current.height == height) {
    current
} else {
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also(store)
}

/**
 * Recibe un flujo SRT: demultiplexa MPEG-TS en el puente nativo y decodifica
 * H.264 y AAC con MediaCodec. Entrega cuadros RGBA como Bitmap y PCM flotante.
 */
class SrtReceiverController {

    @Volatile
    private var handle: Long = 0L
    private var job: Job? = null

    /** Cada apertura tiene su número: una apertura vieja no pisa a la nueva. */
    @Volatile
    private var generation: Long = 0L

    private val lock = Any()
    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackChannels = 0

    private val audioQueue = ArrayBlockingQueue<AudioBlock>(16)

    @Volatile
    private var audioWriter: Thread? = null

    @Volatile
    private var audioProblem = ""

    @Volatile
    private var levelLeft = 0f

    @Volatile
    private var levelRight = 0f

    private class AudioBlock(
        val pcm: FloatArray,
        val samples: Int,
        val channels: Int,
        val rate: Int
    )

    val isRunning: Boolean
        get() = handle != 0L

    var onRgbaFrame: ((rgba: ByteArray, width: Int, height: Int) -> Unit)? = null

    fun start(
        scope: CoroutineScope,
        source: SrtSource,
        audioEnabled: () -> Boolean,
        lowBandwidth: Boolean = false,
        maxHeight: () -> Int = { 0 },
        onFrame: ((Bitmap) -> Unit)? = null,
        onAudio: ((pcm: FloatArray, samples: Int, channels: Int, sampleRate: Int) -> Unit)? = null,
        onStats: (StreamStats) -> Unit = {}
    ) {
        releasePrevious()
        val myGeneration = ++generation

        val buffer = ByteArray(4 * 1024 * 1024)
        val video = SrtVideoDecoder(maxHeight, onFrame) { rgba, width, height ->
            onRgbaFrame?.invoke(rgba, width, height)
        }
        val audio = SrtAudioDecoder { pcm, samples, channels, rate ->
            updateLevels(pcm, samples, channels)
            onAudio?.invoke(pcm, samples, channels, rate)
            if (audioEnabled()) {
                val block = AudioBlock(pcm.copyOf(samples * channels), samples, channels, rate)
                if (!audioQueue.offer(block)) audioProblem = "la salida de audio no da abasto"
            }
        }
        startAudioWriter()
        // El proxy de SRT no existe como petición al emisor: se baja la
        // resolución que se decodifica y se pinta en el teléfono.
        if (lowBandwidth) video.setProxy(true)

        job = scope.launch(Dispatchers.IO) {
            // srt_connect puede tardar y en modo listener srt_accept espera al
            // emisor: la apertura va acá para no congelar la interfaz.
            val socket = SrtNative.recvCreate(source.url)
            if (socket == 0L) {
                video.close()
                audio.close()
                return@launch
            }
            if (myGeneration != generation) {
                SrtNative.recvDestroy(socket)
                video.close()
                audio.close()
                return@launch
            }
            synchronized(lock) { handle = socket }
            val error = SrtNative.recvError(socket)
            if (error.isNotEmpty()) Log.w("SrtReceiver", "SRT: $error")
            try {
            var frames = 0
            var audioRate = 0
            var audioChannels = 0
            var audioPackets = 0
            var rtt = 0
            var loss = 0
            var kbps = 0
            var windowStart = SystemClock.elapsedRealtime()
            while (isActive) {
                val poll = SrtNative.recvRead(socket, buffer, 60) ?: break
                when (poll[0]) {
                    1 -> {
                        frames++
                        video.submit(buffer, poll[1], poll[2] * 1000L)
                        video.drain()
                    }

                    2 -> {
                        audioPackets++
                        val config = Adts.parse(buffer, poll[1])
                        if (config != null) {
                            audioRate = config.sampleRate
                            audioChannels = config.channels
                            audio.submit(buffer, poll[1], config, poll[2] * 1000L)
                            audio.drain()
                        }
                    }
                }
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - windowStart
                if (elapsed >= 500) {
                    val seconds = elapsed / 1000f
                    val stats = SrtNative.recvStats(socket)
                    if (stats != null) {
                        rtt = stats[1]
                        loss = stats[2]
                        kbps = stats[3]
                    }
                    Log.i("SrtReceiver", "fps=${frames / seconds} kb/s=$kbps rtt=$rtt loss=$loss")
                    onStats(
                        StreamStats(
                            fps = frames / seconds,
                            mbps = kbps / 1000f,
                            levelLeft = levelLeft,
                            levelRight = levelRight,
                            audioRate = audioRate,
                            audioChannels = audioChannels,
                            audioPackets = audioPackets,
                            audioProblem = audioProblem,
                            width = video.width,
                            height = video.height,
                            rttMs = rtt,
                            lossPermille = loss
                        )
                    )
                    audioPackets = 0
                    levelLeft *= 0.6f
                    levelRight *= 0.6f
                    frames = 0
                    windowStart = now
                }
            }
            } catch (_: Throwable) {
            } finally {
                video.close()
                audio.close()
            }
        }
    }

    private fun updateLevels(data: FloatArray, samples: Int, channels: Int) {
        if (samples <= 0 || channels <= 0) return
        var left = 0f
        var right = 0f
        for (index in 0 until samples) {
            val l = data[index * channels]
            left += l * l
            if (channels > 1) {
                right += data[index * channels + 1] * data[index * channels + 1]
            } else {
                right += l * l
            }
        }
        levelLeft = maxOf(kotlin.math.sqrt(left / samples), levelLeft)
        levelRight = maxOf(kotlin.math.sqrt(right / samples), levelRight)
    }

    private fun startAudioWriter() {
        if (audioWriter != null) return
        val thread = Thread {
            while (!Thread.currentThread().isInterrupted) {
                val block = runCatching { audioQueue.poll(200, TimeUnit.MILLISECONDS) }
                    .getOrNull() ?: continue
                audioProblem = writeAudio(block.pcm, block.samples, block.channels, block.rate)
            }
        }
        thread.name = "srt-recv-audio"
        thread.isDaemon = true
        audioWriter = thread
        thread.start()
    }

    private fun stopAudioWriter() {
        audioWriter?.interrupt()
        audioWriter = null
        audioQueue.clear()
    }

    private fun writeAudio(data: FloatArray, samples: Int, channels: Int, rate: Int): String {
        if (samples <= 0 || channels <= 0 || rate <= 0) return ""
        if (track == null || trackRate != rate || trackChannels != channels) {
            track?.release()
            val channelMask =
                if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minimum = AudioTrack.getMinBufferSize(
                rate,
                channelMask,
                AudioFormat.ENCODING_PCM_FLOAT
            )
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(rate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minimum, rate * channels * 4 / 5))
                .build()
            trackRate = rate
            trackChannels = channels
            track?.play()
        }
        val result = runCatching {
            track?.write(data, 0, samples * channels, AudioTrack.WRITE_BLOCKING)
        }
        return when {
            result.isFailure -> "error de salida: ${result.exceptionOrNull()?.message}"
            (result.getOrNull() ?: 0) < 0 -> "la salida de audio rechazó el bloque"
            else -> ""
        }
    }

    fun stop() {
        generation++
        cancelCurrent()
    }

    private fun releasePrevious() {
        generation++
        cancelCurrent()
    }

    private fun cancelCurrent() {
        val running = synchronized(lock) {
            val current = job
            job = null
            current
        }
        val socket = synchronized(lock) {
            val current = handle
            handle = 0L
            current
        }
        running?.cancel()
        releaseAudio()
        destroyWhenIdle(running, socket)
    }

    private fun destroyWhenIdle(running: Job?, socket: Long) {
        if (socket == 0L) return
        Thread {
            runCatching {
                val pending = running ?: return@Thread
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(1_500L) { pending.join() }
                }
            }
            SrtNative.recvDestroy(socket)
        }.apply {
            isDaemon = true
            name = "srt-recv-close"
        }.start()
    }

    private fun releaseAudio() {
        stopAudioWriter()
        track?.let {
            try {
                it.pause()
                it.flush()
            } catch (_: Exception) {
            }
            it.release()
        }
        track = null
        trackRate = 0
        trackChannels = 0
        levelLeft = 0f
        levelRight = 0f
    }
}

/** Decodifica H.264 y entrega el cuadro como Bitmap, con reducción opcional. */
private class SrtVideoDecoder(
    private val maxHeight: () -> Int,
    private val onFrame: ((Bitmap) -> Unit)?,
    private val onRgba: ((ByteArray, Int, Int) -> Unit)? = null
) {

    private var codec: MediaCodec? = null
    private var reader: ImageReader? = null
    private var surfaceThread: HandlerThread? = null
    private var csd: ByteArray? = null
    private var proxy = false
    private var source: Bitmap? = null
    private var scaledA: Bitmap? = null
    private var scaledB: Bitmap? = null
    private var useScaledB = false
    private val scalePaint = Paint().apply { isFilterBitmap = true }
    private val sourceRect = Rect()
    private val targetRect = Rect()
    private var rgba = ByteArray(0)
    private var rgbaOut = ByteArray(0)
    private var samples = 0
    private var imageLogged = 0

    /** Serializa el cierre del lector con la pintura del último cuadro. */
    private val surfaceLock = Any()

    var width = 0
        private set
    var height = 0
        private set

    fun setProxy(value: Boolean) {
        proxy = value
    }

    fun submit(buffer: ByteArray, length: Int, ptsUs: Long) {
        if (samples < 8) {
            samples++
            val hex = (0 until minOf(24, length)).joinToString(" ") {
                "%02x".format(buffer[it].toInt() and 0xFF)
            }
            Log.i("SrtVideoDecoder", "frame len=$length csd=${this.csd != null} head=$hex")
        }
        if (this.codec == null) {
            csd = H264.parameterSets(buffer, length)
            val size = H264.resolution(buffer, length) ?: return
            if (csd == null) return
            if (!configure(size.first, size.second)) return
        }
        val codec = this.codec ?: return
        runCatching {
            val index = codec.dequeueInputBuffer(4_000)
            if (index < 0) return
            val input = codec.getInputBuffer(index) ?: return
            input.clear()
            input.put(buffer, 0, length)
            codec.queueInputBuffer(index, 0, length, ptsUs, 0)
        }
    }

    private fun configure(width: Int, height: Int): Boolean {
        return runCatching {
            close()
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            csd?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
            val thread = HandlerThread("srt-decoder-surface").apply { start() }
            surfaceThread = thread
            val imageReader = ImageReader.newInstance(
                width, height, android.graphics.ImageFormat.YUV_420_888, 3
            )
            imageReader.setOnImageAvailableListener({ source ->
                synchronized(surfaceLock) {
                    val image = runCatching { source.acquireLatestImage() }.getOrNull()
                        ?: return@setOnImageAvailableListener
                    try {
                        paint(image)
                    } catch (t: Throwable) {
                        // Un cuadro que llega mientras el decodificador se cierra
                        // deja el búfer inaccesible: se descarta y sigue el flujo.
                        Log.w("SrtVideoDecoder", "Cuadro descartado: ${t.message}")
                    } finally {
                        runCatching { image.close() }
                    }
                }
            }, Handler(thread.looper))
            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            created.configure(format, imageReader.surface, null, 0)
            created.start()
            codec = created
            reader = imageReader
            this.width = width
            this.height = height
            true
        }.getOrDefault(false)
    }

    fun drain() {
        val codec = this.codec ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index < 0) break
            // Decodificando a superficie hay que pintar siempre: info.size llega
            // en 0 y, si se libera sin pintar, la superficie nunca se actualiza
            // y el visor muestra basura verde.
            codec.releaseOutputBuffer(index, true)
        }
    }

    private fun paint(image: android.media.Image) {
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        if (imageLogged < 5) {
            imageLogged++
            Log.i(
                "SrtVideoDecoder",
                "imagen ${w}x$h Y(row=${yPlane.rowStride},px=${yPlane.pixelStride}," +
                    "pos=${yBuf.position()},cap=${yBuf.capacity()}) " +
                    "U(row=${uPlane.rowStride},px=${uPlane.pixelStride},pos=${uBuf.position()}," +
                    "cap=${uBuf.capacity()},same=${uBuf === vBuf}) " +
                    "V(row=${vPlane.rowStride},px=${vPlane.pixelStride},pos=${vBuf.position()}," +
                    "cap=${vBuf.capacity()})"
            )
        }
        if (imageLogged == 5) {
            dumpGrid("Y", yBuf, yBuf.position(), yPlane.rowStride, yPlane.pixelStride, w, h)
            dumpGrid("U", uBuf, uBuf.position(), uPlane.rowStride, uPlane.pixelStride, w / 2, h / 2)
            dumpGrid("V", vBuf, vBuf.position(), vPlane.rowStride, vPlane.pixelStride, w / 2, h / 2)
        }
        val needed = w * h * 4
        if (rgba.size < needed) rgba = ByteArray(needed)
        val target = rgba
        // ByteBuffer.get(indice) usa el índice absoluto: hay que sumar la posición
        // del plano. En semi-planar el plano V empieza en el byte 1 del búfer.
        val yBase = yBuf.position()
        val uBase = uBuf.position()
        val vBase = vBuf.position()
        for (y in 0 until h) {
            val yRow = yBase + y * yPlane.rowStride
            val uvRowU = uBase + (y / 2) * uPlane.rowStride
            val uvRowV = vBase + (y / 2) * vPlane.rowStride
            var at = y * w * 4
            for (x in 0 until w) {
                val luma = yBuf.get(yRow + x * yPlane.pixelStride).toInt() and 0xFF
                val u = (uBuf.get(uvRowU + (x / 2) * uPlane.pixelStride).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvRowV + (x / 2) * vPlane.pixelStride).toInt() and 0xFF) - 128
                val c = if (luma < 16) 0 else luma - 16
                val r = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255)
                // ARGB_8888 guarda los bytes como B, G, R, A.
                target[at] = b.toByte()
                target[at + 1] = g.toByte()
                target[at + 2] = r.toByte()
                target[at + 3] = 0xFF.toByte()
                at += 4
            }
        }
        onRgba?.let { callback ->
            if (rgbaOut.size < needed) rgbaOut = ByteArray(needed)
            val out = rgbaOut
            var index = 0
            while (index < needed) {
                out[index] = target[index + 2]
                out[index + 1] = target[index + 1]
                out[index + 2] = target[index]
                out[index + 3] = target[index + 3]
                index += 4
            }
            callback(out, w, h)
        }
        val sink = onFrame ?: return
        val full = reusableBitmap(source, w, h) { source = it }
        full.copyPixelsFromBuffer(ByteBuffer.wrap(target, 0, needed))
        val limit = maxHeight()
        val outHeight = if (proxy && limit in 1 until h) limit else h
        val outWidth = if (outHeight == h) {
            w
        } else {
            ((w.toLong() * outHeight / h).toInt() and -2).coerceAtLeast(2)
        }
        val output = if (outWidth == w && outHeight == h) {
            full
        } else {
            val slotB = useScaledB
            useScaledB = !useScaledB
            val spare = if (slotB) scaledB else scaledA
            val bitmap = reusableBitmap(spare, outWidth, outHeight) {
                if (slotB) scaledB = it else scaledA = it
            }
            sourceRect.set(0, 0, w, h)
            targetRect.set(0, 0, outWidth, outHeight)
            Canvas(bitmap).drawBitmap(full, sourceRect, targetRect, scalePaint)
            bitmap
        }
        sink(output)
    }

    /** Volcado temporal: miniatura 60x34 del plano en hexadecimal, vía logcat. */
    private fun dumpGrid(
        tag: String,
        buffer: ByteBuffer,
        base: Int,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int
    ) {
        val rows = 34
        val cols = 60
        val stepY = (height / rows).coerceAtLeast(1)
        val stepX = (width / cols).coerceAtLeast(1)
        val text = StringBuilder("grid $tag")
        for (row in 0 until rows) {
            text.setLength(0)
            text.append("grid $tag $row ")
            for (col in 0 until cols) {
                val y = (row * stepY).coerceAtMost(height - 1)
                val x = (col * stepX).coerceAtMost(width - 1)
                val value = buffer.get(base + y * rowStride + x * pixelStride).toInt() and 0xFF
                text.append("%02x".format(value))
            }
            Log.i("SrtVideoDecoder", text.toString())
        }
    }

    fun close() {
        val oldCodec = codec
        codec = null
        oldCodec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        val oldReader = reader
        reader = null
        oldReader?.let {
            runCatching { it.setOnImageAvailableListener(null, null) }
            // Espera a que termine el cuadro en curso antes de soltar el lector.
            synchronized(surfaceLock) { runCatching { it.close() } }
        }
        surfaceThread?.quitSafely()
        surfaceThread = null
        synchronized(surfaceLock) {
            source = null
            scaledA = null
            scaledB = null
        }
        width = 0
        height = 0
    }
}

/** Encabezado ADTS: formato de audio y longitud de la cabecera. */
internal data class AdtsConfig(
    val sampleRate: Int,
    val channels: Int,
    val headerLength: Int,
    val objectType: Int,
    val sampleRateIndex: Int
)

internal object Adts {

    private val rates = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
        16000, 12000, 11025, 8000, 7350
    )

    fun parse(buffer: ByteArray, length: Int): AdtsConfig? {
        if (length < 7) return null
        if (buffer[0].toInt() and 0xFF != 0xFF) return null
        if (buffer[1].toInt() and 0xF0 != 0xF0) return null
        val objectType = ((buffer[2].toInt() and 0xFF) shr 6) + 1
        val index = ((buffer[2].toInt() and 0xFF) shr 2) and 0x0F
        if (index >= rates.size) return null
        val channels = (((buffer[2].toInt() and 0x01) shl 2) or
            ((buffer[3].toInt() and 0xFF) shr 6))
        val protectionAbsent = buffer[1].toInt() and 0x01
        return AdtsConfig(
            sampleRate = rates[index],
            channels = channels.coerceAtLeast(1),
            headerLength = if (protectionAbsent != 0) 7 else 9,
            objectType = objectType,
            sampleRateIndex = index
        )
    }
}

/** Decodifica AAC y entrega PCM flotante. */
private class SrtAudioDecoder(
    private val onPcm: (FloatArray, Int, Int, Int) -> Unit
) {

    private var codec: MediaCodec? = null
    private var sampleRate = 0
    private var channels = 0
    private var configKey = ""

    fun submit(buffer: ByteArray, length: Int, config: AdtsConfig, ptsUs: Long) {
        val key = "${config.objectType}/${config.sampleRateIndex}/${config.channels}"
        var codec = this.codec
        if (codec == null || configKey != key) {
            codec?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            codec = configure(config) ?: return
            this.codec = codec
            configKey = key
            sampleRate = config.sampleRate
            channels = config.channels
        }
        val index = codec.dequeueInputBuffer(4_000)
        if (index < 0) return
        val input = codec.getInputBuffer(index) ?: return
        input.clear()
        val payload = length - config.headerLength
        if (payload <= 0) {
            codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
            return
        }
        input.put(buffer, config.headerLength, payload)
        codec.queueInputBuffer(index, 0, payload, ptsUs, 0)
    }

    private fun configure(config: AdtsConfig): MediaCodec? = runCatching {
        val asc = ((config.objectType shl 11) or
            (config.sampleRateIndex shl 7) or
            (config.channels shl 3)).toShort()
        val csd = byteArrayOf((asc.toInt() shr 8).toByte(), asc.toByte())
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            config.sampleRate,
            config.channels
        )
        format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        created.configure(format, null, null, 0)
        created.start()
        created
    }.getOrNull()

    fun drain() {
        val codec = this.codec ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index < 0) break
            val buffer = codec.getOutputBuffer(index)
            if (buffer != null && info.size > 0) {
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val shorts = ShortArray(info.size / 2)
                buffer.asShortBuffer().get(shorts)
                val pcm = FloatArray(shorts.size) { shorts[it] / 32768f }
                val blockChannels = channels.coerceAtLeast(1)
                onPcm(pcm, shorts.size / blockChannels, blockChannels, sampleRate)
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    fun close() {
        codec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        codec = null
    }
}

/** Utilidades mínimas de H.264: resolución del SPS y SPS/PPS para el decoder. */
internal object H264 {

    fun parameterSets(data: ByteArray, length: Int): ByteArray? {
        val sps = nal(data, length, 7) ?: return null
        val pps = nal(data, length, 8) ?: return null
        return byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
    }

    fun resolution(data: ByteArray, length: Int): Pair<Int, Int>? {
        val sps = nal(data, length, 7) ?: return null
        return parseSps(sps)
    }

    private fun nal(data: ByteArray, length: Int, type: Int): ByteArray? {
        var i = 0
        while (i + 4 < length) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                data[i + 2].toInt() == 1
            ) {
                val nalType = data[i + 3].toInt() and 0x1F
                if (nalType == type) {
                    var end = i + 4
                    while (end + 3 < length) {
                        if (data[end].toInt() == 0 && data[end + 1].toInt() == 0 &&
                            data[end + 2].toInt() == 1
                        ) {
                            break
                        }
                        end++
                    }
                    if (end + 3 >= length) end = length
                    return data.copyOfRange(i + 4, end)
                }
                i += 3
            } else {
                i++
            }
        }
        return null
    }

    private class Bits(val data: ByteArray) {
        private var position = 0

        fun u(bitCount: Int): Int {
            var value = 0
            repeat(bitCount) {
                val byteIndex = position / 8
                if (byteIndex >= data.size) return value
                val bit = (data[byteIndex].toInt() shr (7 - (position % 8))) and 0x01
                value = (value shl 1) or bit
                position++
            }
            return value
        }

        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0 && zeros < 32) zeros++
            if (zeros == 0) return 0
            return (1 shl zeros) - 1 + u(zeros)
        }

        fun se(): Int {
            val value = ue()
            return if (value % 2 == 0) -(value / 2) else (value + 1) / 2
        }
    }

    private fun parseSps(nal: ByteArray): Pair<Int, Int>? {
        // Quita los bytes de prevención de emulación (00 00 03).
        val rbsp = ArrayList<Byte>(nal.size)
        var zeros = 0
        for (byte in nal) {
            val value = byte.toInt() and 0xFF
            if (zeros >= 2 && value == 3) {
                zeros = 0
                continue
            }
            rbsp.add(byte)
            zeros = if (value == 0) zeros + 1 else 0
        }
        val bits = Bits(rbsp.toByteArray())
        return runCatching {
            val profile = bits.u(8)
            bits.u(8)
            bits.u(8)
            bits.ue()
            var chroma = 1
            if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                chroma = bits.ue()
                if (chroma == 3) bits.u(1)
                bits.ue()
                bits.ue()
                bits.u(1)
                if (bits.u(1) == 1) {
                    val count = if (chroma != 3) 8 else 12
                    repeat(count) {
                        if (bits.u(1) == 1) skipScalingList(bits, if (it < 6) 16 else 64)
                    }
                }
            }
            bits.ue()
            val pocType = bits.ue()
            if (pocType == 0) {
                bits.ue()
            } else if (pocType == 1) {
                bits.u(1)
                bits.se()
                bits.se()
                val cycle = bits.ue()
                repeat(cycle) { bits.se() }
            }
            bits.ue()
            bits.u(1)
            val widthMbs = bits.ue() + 1
            val heightMap = bits.ue() + 1
            val frameMbsOnly = bits.u(1)
            if (frameMbsOnly == 0) bits.u(1)
            bits.u(1)
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (bits.u(1) == 1) {
                cropLeft = bits.ue()
                cropRight = bits.ue()
                cropTop = bits.ue()
                cropBottom = bits.ue()
            }
            val cropUnitX = if (chroma == 0) 1 else 2
            val cropUnitY = (if (chroma == 0) 1 else 2) * (2 - frameMbsOnly)
            val width = widthMbs * 16 - (cropLeft + cropRight) * cropUnitX
            val height = (2 - frameMbsOnly) * heightMap * 16 -
                (cropTop + cropBottom) * cropUnitY
            width to height
        }.getOrNull()
    }

    private fun skipScalingList(bits: Bits, size: Int) {
        var last = 8
        var next = 8
        for (i in 0 until size) {
            if (next != 0) {
                next = (last + bits.se() + 256) % 256
            }
            last = if (next == 0) last else next
        }
    }
}
