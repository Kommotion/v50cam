package com.nick.v50cam

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Camera2 ImageReader (YUV_420_888) to JPEG on background threads.
 *
 * Each frame is one JPEG, SOI through EOI, with no EXIF and no rotation.
 * Software mode encodes 4 MCU-aligned horizontal strips in parallel using
 * [YuvImage.compressToJpeg] on a shared NV21 buffer and stitches them into a
 * single standard baseline JPEG with DRI and RST0..RST2 markers, falling back
 * to single-thread encoding if geometry or header validation fails.
 * lookahead (the default) and mpjpeg pack each JPEG into one wire unit before it
 * is offered, so [TcpServer] replaces and writes that whole unit as one frame.
 * raw offers the JPEG bytes unchanged.
 * Frames are marked as key frames so [TcpServer] keeps the newest one.
 */
internal class MjpegEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val quality: Int,
    private val hardwareJpeg: Boolean,
    private val timestampRealtime: Boolean,
    private val mux: String,
    private val hasClient: () -> Boolean,
    private val onFrame: (EncodedFrame) -> Unit,
    private val onError: (Throwable) -> Unit
) : StreamEncoder {
    override val framesProduced = AtomicLong(0)
    override val framesCaptured = AtomicLong(0)

    @Volatile
    override var summary: String = ""
        private set

    private class ExposedByteArrayOutputStream(size: Int) : ByteArrayOutputStream(size) {
        fun buffer(): ByteArray = buf
        fun length(): Int = count
    }

    private enum class ChromaMode { UNKNOWN, NV21_BULK, INTERLEAVE }

    private class Held(val image: Image, val sensorTs: Long, val availAgeNs: Long)

    private val lock = Object()
    private val jpegQuality = quality.coerceIn(1, 100)
    private val jpegOut = ExposedByteArrayOutputStream(256 * 1024)
    private val stripOuts = Array(JpegStitcher.STRIP_COUNT) { ExposedByteArrayOutputStream(96 * 1024) }
    private val stripRects = Array(JpegStitcher.STRIP_COUNT) { Rect() }

    private val poolLock = Any()
    private val wirePool = ArrayDeque<ByteArray>(WIRE_POOL_MAX)

    private var reader: ImageReader? = null
    private var listenerThread: HandlerThread? = null
    private var compressThread: Thread? = null
    private var stripExecutor: ExecutorService? = null
    private var pending: Held? = null
    private var nv21 = ByteArray(0)
    private var hwScratch = ByteArray(0)
    private var uRow = ByteArray(0)
    private var vRow = ByteArray(0)

    private var chromaMode = ChromaMode.UNKNOWN
    private var chromaCheckedCols = 0
    private var chromaCheckedRows = 0
    private var chromaCheckedUStride = 0
    private var chromaCheckedVStride = 0
    private var chromaCheckedUPix = 0
    private var chromaCheckedVPix = 0
    private var loggedChromaMode = false
    private var loggedEncodePath = false

    @Volatile
    private var running = false

    private val failed = AtomicBoolean(false)
    private val statLock = Any()

    private var statWindowStart = 0L
    private var statFrames = 0
    private var statBytes = 0L
    private var statCompressNs = 0L
    private var statConvertNs = 0L
    private var statJpegNs = 0L
    private var statAvailNs = 0L
    private var statAvailFrames = 0
    private var statEncNs = 0L
    private var statEncFrames = 0
    private var statSentNs = 0L
    private var statSentFrames = 0
    private var statWriteNs = 0L
    private var statWriteFrames = 0
    private var slowWindows = 0
    private var loggedSlow = false
    private var loggedPath = false

    override fun start(): Surface {
        val thread = HandlerThread("V50Cam-jpeg", Process.THREAD_PRIORITY_DISPLAY)
        thread.start()
        listenerThread = thread
        val handler = Handler(thread.looper)
        val format = if (hardwareJpeg) ImageFormat.JPEG else ImageFormat.YUV_420_888
        val images = try {
            ImageReader.newInstance(width, height, format, IMAGE_READER_MAX_IMAGES)
        } catch (t: Throwable) {
            thread.quitSafely()
            listenerThread = null
            val kind = if (hardwareJpeg) "JPEG" else "YUV"
            throw IllegalStateException("$kind ImageReader rejected ${width}x$height", t)
        }
        images.setOnImageAvailableListener({ source -> onImage(source) }, handler)
        reader = images
        if (!hardwareJpeg) {
            val workerIds = AtomicInteger(1)
            stripExecutor = Executors.newFixedThreadPool(JpegStitcher.STRIP_COUNT - 1) { runnable ->
                Thread({
                    setUrgentDisplayPriority()
                    runnable.run()
                }, "V50Cam-jpeg-strip-${workerIds.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
        }
        running = true
        statWindowStart = SystemClock.elapsedRealtime()
        val worker = Thread({
            try {
                setUrgentDisplayPriority()
                compressLoop()
            } catch (t: Throwable) {
                if (running) fail(t)
            }
        }, "V50Cam-jpeg-compress")
        worker.isDaemon = true
        compressThread = worker
        worker.start()
        val path = if (hardwareJpeg) "hw-jpeg" else "sw"
        summary = "MJPEG $path q=$jpegQuality ${width}x${height}@$fps"
        Log.i(TAG, "encoder $summary")
        if (hardwareJpeg) Log.i(TAG, "mjpeg yuv path=hw-jpeg ${width}x$height")
        return images.surface
    }

    override fun requestSync() {
        // Every JPEG is a keyframe. There is no IDR to request.
    }

    override fun stop() {
        synchronized(lock) {
            running = false
            lock.notifyAll()
        }
        val images = reader
        reader = null
        try {
            images?.setOnImageAvailableListener(null, null)
        } catch (_: Exception) {
        }
        val worker = compressThread
        compressThread = null
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(1500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) Log.e(TAG, "jpeg thread did not exit")
        }
        val exec = stripExecutor
        stripExecutor = null
        if (exec != null) {
            exec.shutdownNow()
            try {
                exec.awaitTermination(500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(lock) {
            pending?.image?.closeQuiet()
            pending = null
        }
        synchronized(poolLock) {
            wirePool.clear()
        }
        try {
            images?.close()
        } catch (_: Exception) {
        }
        val thread = listenerThread
        listenerThread = null
        thread?.quitSafely()
    }

    private fun onImage(source: ImageReader) {
        if (!running) {
            try {
                source.acquireLatestImage()?.closeQuiet()
            } catch (_: Exception) {
            }
            return
        }
        val image = try {
            source.acquireLatestImage()
        } catch (t: Throwable) {
            if (running) fail(t)
            return
        } ?: return
        // Track camera deliveries independently of encoding so the watchdog
        // does not false-trip when encoding is skipped while no client is connected.
        framesCaptured.incrementAndGet()
        if (!hasClient()) {
            image.closeQuiet()
            return
        }
        val sensorTs = image.timestamp
        val availAgeNs = if (timestampRealtime && sensorTs > 0L) {
            val age = SystemClock.elapsedRealtimeNanos() - sensorTs
            if (age >= 0L) age else -1L
        } else {
            -1L
        }
        val held = Held(image, sensorTs, availAgeNs)
        val drop = synchronized(lock) {
            if (!running) {
                true
            } else {
                val previous = pending
                pending = held
                lock.notifyAll()
                previous?.image?.closeQuiet()
                false
            }
        }
        if (drop) image.closeQuiet()
    }

    private fun takeHeld(): Held? {
        synchronized(lock) {
            while (running && pending == null) {
                try {
                    lock.wait(200)
                } catch (_: InterruptedException) {
                    return null
                }
            }
            if (!running) return null
            val held = pending
            pending = null
            return held
        }
    }

    private fun compressLoop() {
        while (running) {
            val held = takeHeld() ?: continue
            val image = held.image
            try {
                if (!running || !hasClient()) continue
                val frame: EncodedFrame?
                val jpegSize: Int
                val convertNs: Long
                val jpegNs: Long
                if (hardwareJpeg) {
                    val t0 = System.nanoTime()
                    val len = extractJpegToScratch(image)
                    frame = buildWireFrame(hwScratch, len, held.sensorTs)
                    jpegSize = len
                    convertNs = 0L
                    jpegNs = System.nanoTime() - t0
                } else {
                    val t0 = System.nanoTime()
                    val nv = yuv420ToNv21(image)
                    val t1 = System.nanoTime()
                    val result = encodeNv21ToWire(nv, image.width, image.height, held.sensorTs)
                    val t2 = System.nanoTime()
                    frame = result?.first
                    jpegSize = result?.second ?: 0
                    convertNs = t1 - t0
                    jpegNs = t2 - t1
                }
                if (frame == null) continue
                val encAgeNs = if (timestampRealtime && held.sensorTs > 0L) {
                    val age = SystemClock.elapsedRealtimeNanos() - held.sensorTs
                    if (age >= 0L) age else -1L
                } else {
                    -1L
                }
                framesProduced.incrementAndGet()
                try {
                    onFrame(frame)
                } catch (t: Throwable) {
                    frame.release()
                    throw t
                }
                noteEncode(jpegSize, convertNs, jpegNs, held.availAgeNs, encAgeNs)
            } catch (t: Throwable) {
                if (running) {
                    running = false
                    fail(t)
                }
                return
            } finally {
                image.closeQuiet()
            }
        }
    }

    private fun encodeNv21ToWire(
        nv: ByteArray,
        w: Int,
        h: Int,
        sensorTs: Long
    ): Pair<EncodedFrame, Int>? {
        val parallel = encodeNv21Parallel(nv, w, h, sensorTs)
        if (parallel != null) {
            if (!loggedEncodePath) {
                loggedEncodePath = true
                Log.i(TAG, "mjpeg encode path=parallel-4strip ${w}x$h q=$jpegQuality")
            }
            return parallel
        }
        if (!running) return null
        if (!loggedEncodePath) {
            loggedEncodePath = true
            Log.i(TAG, "mjpeg encode path=single-thread ${w}x$h q=$jpegQuality")
        }
        compressNv21Single(nv, w, h)
        val jpegLen = jpegOut.length()
        val frame = buildWireFrame(jpegOut.buffer(), jpegLen, sensorTs) ?: return null
        return frame to jpegLen
    }

    private fun encodeNv21Parallel(
        nv: ByteArray,
        w: Int,
        h: Int,
        sensorTs: Long
    ): Pair<EncodedFrame, Int>? {
        val exec = stripExecutor ?: return null
        val plan = JpegStitcher.computePlan(w, h) ?: return null
        val futures = arrayOfNulls<Future<Boolean>>(JpegStitcher.STRIP_COUNT - 1)
        var submitted = 0
        try {
            for (i in 1 until JpegStitcher.STRIP_COUNT) {
                val stripIdx = i
                val out = stripOuts[stripIdx]
                val rect = stripRects[stripIdx]
                rect.set(0, plan.tops[stripIdx], w, plan.bottoms[stripIdx])
                futures[stripIdx - 1] = exec.submit(Callable {
                    out.reset()
                    val yuv = YuvImage(nv, ImageFormat.NV21, w, h, null)
                    yuv.compressToJpeg(rect, jpegQuality, out)
                })
                submitted++
            }
            val out0 = stripOuts[0]
            out0.reset()
            stripRects[0].set(0, plan.tops[0], w, plan.bottoms[0])
            val yuv0 = YuvImage(nv, ImageFormat.NV21, w, h, null)
            var allOk = yuv0.compressToJpeg(stripRects[0], jpegQuality, out0)
            for (i in 0 until submitted) {
                val f = futures[i] ?: continue
                val ok = f.get()
                if (!ok) allOk = false
            }
            if (!allOk || !running) return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (t: Throwable) {
            // Drain any still-running strip tasks before nv21 can be overwritten.
            for (i in 0 until submitted) {
                try {
                    futures[i]?.get()
                } catch (_: Throwable) {
                }
            }
            if (!running) return null
            Log.w(TAG, "parallel strip encode failed; falling back to single-thread", t)
            return null
        }

        val stripBufs = Array(JpegStitcher.STRIP_COUNT) { stripOuts[it].buffer() }
        val stripLens = IntArray(JpegStitcher.STRIP_COUNT) { stripOuts[it].length() }
        val stitched = JpegStitcher.stitchToWire(
            plan = plan,
            stripBufs = stripBufs,
            stripLens = stripLens,
            mux = mux,
            acquireBuffer = ::acquireWireBuffer
        )
        if (stitched == null) {
            Log.w(TAG, "parallel strip stitch validation failed; falling back to single-thread")
            return null
        }
        val frame = EncodedFrame(
            data = stitched.wireBuf,
            isKey = true,
            startsWithSps = false,
            sensorTimestampNs = sensorTs,
            length = stitched.wireLen,
            onRelease = ::releaseWireBuffer
        )
        return frame to stitched.jpegLen
    }

    /**
     * Packs [jpegBuf] (`0 until jpegLen`) into one pooled wire buffer for [TcpServer].
     * lookahead drops the SOI: the stream already ends in [JPEG_LOOKAHEAD] (FF D8 FF FE),
     * this unit is `00 04 00 00` plus the JPEG after its SOI, then another [JPEG_LOOKAHEAD].
     * Returns null when lookahead sees a buffer that does not start with FF D8.
     */
    private fun buildWireFrame(jpegBuf: ByteArray, jpegLen: Int, sensorTs: Long): EncodedFrame? {
        if (mux == "raw") {
            val out = acquireWireBuffer(jpegLen)
            System.arraycopy(jpegBuf, 0, out, 0, jpegLen)
            return EncodedFrame(
                data = out,
                isKey = true,
                startsWithSps = false,
                sensorTimestampNs = sensorTs,
                length = jpegLen,
                onRelease = ::releaseWireBuffer
            )
        }
        if (mux == "mpjpeg") {
            val header = mpjpegHeader(jpegLen)
            val total = header.size + jpegLen + 2
            val out = acquireWireBuffer(total)
            System.arraycopy(header, 0, out, 0, header.size)
            System.arraycopy(jpegBuf, 0, out, header.size, jpegLen)
            out[total - 2] = '\r'.code.toByte()
            out[total - 1] = '\n'.code.toByte()
            return EncodedFrame(
                data = out,
                isKey = true,
                startsWithSps = false,
                sensorTimestampNs = sensorTs,
                length = total,
                onRelease = ::releaseWireBuffer
            )
        }
        if (jpegLen < 2 || jpegBuf[0] != 0xFF.toByte() || jpegBuf[1] != 0xD8.toByte()) {
            Log.w(TAG, "mjpeg lookahead skip: no SOI ($jpegLen bytes)")
            return null
        }
        val rest = jpegLen - 2
        val total = 4 + rest + JPEG_LOOKAHEAD.size
        val out = acquireWireBuffer(total)
        out[0] = 0x00
        out[1] = 0x04
        out[2] = 0x00
        out[3] = 0x00
        System.arraycopy(jpegBuf, 2, out, 4, rest)
        System.arraycopy(JPEG_LOOKAHEAD, 0, out, 4 + rest, JPEG_LOOKAHEAD.size)
        return EncodedFrame(
            data = out,
            isKey = true,
            startsWithSps = false,
            sensorTimestampNs = sensorTs,
            length = total,
            onRelease = ::releaseWireBuffer
        )
    }

    private fun acquireWireBuffer(minSize: Int): ByteArray {
        synchronized(poolLock) {
            while (wirePool.isNotEmpty()) {
                val candidate = wirePool.pollFirst() ?: break
                if (candidate.size >= minSize) return candidate
            }
        }
        val alloc = maxOf(minSize + WIRE_POOL_HEADROOM, WIRE_POOL_MIN_BYTES)
        return ByteArray(alloc)
    }

    private fun releaseWireBuffer(buf: ByteArray) {
        if (buf.size > WIRE_POOL_MAX_BYTES) return
        synchronized(poolLock) {
            if (running && wirePool.size < WIRE_POOL_MAX) {
                wirePool.addLast(buf)
            }
        }
    }

    /** Send thread reports a finished socket write. [writeDurationNs] is the write itself. */
    fun onFrameWritten(sensorTimestampNs: Long, writeDurationNs: Long) {
        val sentAge = if (timestampRealtime && sensorTimestampNs > 0L) {
            val age = SystemClock.elapsedRealtimeNanos() - sensorTimestampNs
            if (age >= 0L) age else -1L
        } else {
            -1L
        }
        synchronized(statLock) {
            statWriteFrames++
            statWriteNs += writeDurationNs
            if (sentAge >= 0L) {
                statSentFrames++
                statSentNs += sentAge
            }
        }
    }

    private fun noteEncode(size: Int, convertNs: Long, jpegNs: Long, availAgeNs: Long, encAgeNs: Long) {
        val line: String? = synchronized(statLock) {
            val now = SystemClock.elapsedRealtime()
            if (statFrames == 0 && now - statWindowStart >= 2000L) {
                statWindowStart = now
            }
            statFrames++
            statBytes += size.toLong()
            statConvertNs += convertNs
            statJpegNs += jpegNs
            statCompressNs += convertNs + jpegNs
            if (availAgeNs >= 0L) {
                statAvailFrames++
                statAvailNs += availAgeNs
            }
            if (encAgeNs >= 0L) {
                statEncFrames++
                statEncNs += encAgeNs
            }
            val window = now - statWindowStart
            if (window < 1000L) return@synchronized null
            val frames = statFrames
            val seconds = window / 1000.0
            val fpsSent = frames / seconds
            val avgKb = if (frames > 0) (statBytes.toDouble() / frames) / 1024.0 else 0.0
            val compressMs = ms(statCompressNs, frames)
            val convertMs = ms(statConvertNs, frames)
            val jpegMs = ms(statJpegNs, frames)
            val availMs = ms(statAvailNs, statAvailFrames)
            val encMs = ms(statEncNs, statEncFrames)
            val sentMs = ms(statSentNs, statSentFrames)
            val writeMs = ms(statWriteNs, statWriteFrames)
            statFrames = 0
            statBytes = 0L
            statCompressNs = 0L
            statConvertNs = 0L
            statJpegNs = 0L
            statAvailNs = 0L
            statAvailFrames = 0
            statEncNs = 0L
            statEncFrames = 0
            statSentNs = 0L
            statSentFrames = 0
            statWriteNs = 0L
            statWriteFrames = 0
            statWindowStart = now
            if (hardwareJpeg) noteHwFps(fpsSent)
            formatStats(fpsSent, avgKb, compressMs, convertMs, jpegMs, availMs, encMs, sentMs, writeMs)
        }
        if (line != null) Log.i(TAG, line)
    }

    private fun ms(ns: Long, n: Int): Double {
        return if (n > 0) (ns.toDouble() / n) / 1_000_000.0 else -1.0
    }

    private fun formatStats(
        fpsSent: Double,
        avgKb: Double,
        compressMs: Double,
        convertMs: Double,
        jpegMs: Double,
        availMs: Double,
        encMs: Double,
        sentMs: Double,
        writeMs: Double
    ): String {
        val base = "mjpeg fps=%.1f avg=%.1fKB compress=%.1fms convert=%.1fms jpeg=%.1fms"
        return if (timestampRealtime) {
            String.format(
                java.util.Locale.US,
                "$base avail=%.1fms enc=%.1fms sent=%.1fms write=%.1fms",
                fpsSent, avgKb, compressMs, convertMs, jpegMs, availMs, encMs, sentMs, writeMs
            )
        } else {
            String.format(
                java.util.Locale.US,
                "$base write=%.1fms",
                fpsSent, avgKb, compressMs, convertMs, jpegMs, writeMs
            )
        }
    }

    private fun noteHwFps(fpsSent: Double) {
        if (fpsSent < fps * 0.5) slowWindows++ else slowWindows = 0
        if (!loggedSlow && slowWindows >= 2) {
            loggedSlow = true
            Log.w(
                TAG,
                String.format(
                    java.util.Locale.US,
                    "jpeg hw fps dropped: %.1f vs target %d (repeating JPEG may be stalling)",
                    fpsSent,
                    fps
                )
            )
        }
    }

    private fun compressNv21Single(nv: ByteArray, w: Int, h: Int) {
        jpegOut.reset()
        val yuv = YuvImage(nv, ImageFormat.NV21, w, h, null)
        val ok = yuv.compressToJpeg(Rect(0, 0, w, h), jpegQuality, jpegOut)
        if (!ok) throw IllegalStateException("compressToJpeg failed")
    }

    /** Copies camera JPEG bytes into [hwScratch], returning the length trimmed to EOI. */
    private fun extractJpegToScratch(image: Image): Int {
        val buf = image.planes[0].buffer.duplicate()
        val n = buf.remaining()
        if (n <= 0) throw IllegalStateException("empty jpeg")
        if (hwScratch.size < n) hwScratch = ByteArray(n)
        buf.get(hwScratch, 0, n)
        var i = n - 2
        while (i >= 1) {
            if (hwScratch[i] == 0xFF.toByte() && hwScratch[i + 1] == 0xD9.toByte()) {
                return i + 2
            }
            i--
        }
        return n
    }

    /** NV21, no rotation. Handles rowStride and pixelStride, including contiguous NV21 bulk copies. */
    private fun yuv420ToNv21(image: Image): ByteArray {
        val w = image.width
        val h = image.height
        val needed = w * h * 3 / 2
        if (nv21.size != needed) nv21 = ByteArray(needed)
        val y = image.planes[0]
        val u = image.planes[1]
        val v = image.planes[2]
        copyLuma(y, nv21, w, h)
        copyChroma(u, v, nv21, w * h, w / 2, h / 2)
        if (!loggedPath) {
            loggedPath = true
            Log.i(
                TAG,
                "mjpeg yuv path=bulk yStride=${y.rowStride}/${y.pixelStride} " +
                    "uStride=${u.rowStride}/${u.pixelStride} vStride=${v.rowStride}/${v.pixelStride}"
            )
        }
        return nv21
    }

    private fun copyLuma(plane: Image.Plane, out: ByteArray, width: Int, height: Int) {
        val buf = plane.buffer.duplicate()
        val start = buf.position()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride == 1 && rowStride == width) {
            buf.get(out, 0, width * height)
            return
        }
        if (pixelStride == 1) {
            var dst = 0
            for (row in 0 until height) {
                buf.position(start + row * rowStride)
                buf.get(out, dst, width)
                dst += width
            }
            return
        }
        for (row in 0 until height) {
            val rowStart = start + row * rowStride
            for (col in 0 until width) {
                out[row * width + col] = buf.get(rowStart + col * pixelStride)
            }
        }
    }

    /**
     * Copies chroma into NV21. Uses bulk row copies when the camera buffer is
     * verified to already be contiguous NV21 (pixelStride 2, V starting 1 byte
     * before U with vBuf[2k+1] == uBuf[2k] across non-flat samples); otherwise
     * falls back to the row-by-row interleave loop.
     */
    private fun copyChroma(
        u: Image.Plane,
        v: Image.Plane,
        out: ByteArray,
        outPos: Int,
        cols: Int,
        rows: Int
    ) {
        if (cols <= 0 || rows <= 0) return
        val uBuf = u.buffer.duplicate()
        val vBuf = v.buffer.duplicate()
        val uBase = uBuf.position()
        val vBase = vBuf.position()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()
        val uPix = u.pixelStride.coerceAtLeast(1)
        val vPix = v.pixelStride.coerceAtLeast(1)
        val uStride = u.rowStride
        val vStride = v.rowStride

        if (cols != chromaCheckedCols ||
            rows != chromaCheckedRows ||
            uStride != chromaCheckedUStride ||
            vStride != chromaCheckedVStride ||
            uPix != chromaCheckedUPix ||
            vPix != chromaCheckedVPix
        ) {
            chromaCheckedCols = cols
            chromaCheckedRows = rows
            chromaCheckedUStride = uStride
            chromaCheckedVStride = vStride
            chromaCheckedUPix = uPix
            chromaCheckedVPix = vPix
            chromaMode = ChromaMode.UNKNOWN
            loggedChromaMode = false
        }

        val rowBytes = cols * 2
        val lastRowVEnd = vBase + (rows - 1) * vStride + (rowBytes - 1)
        val lastRowUIdx = uBase + (rows - 1) * uStride + (cols - 1) * 2
        val nv21Eligible = uPix == 2 &&
            vPix == 2 &&
            uStride == vStride &&
            vStride >= rowBytes &&
            cols >= 2 &&
            lastRowVEnd <= vLimit &&
            lastRowUIdx < uLimit

        if (chromaMode == ChromaMode.UNKNOWN) {
            chromaMode = if (!nv21Eligible) {
                ChromaMode.INTERLEAVE
            } else {
                verifyContiguousNv21(uBuf, uBase, uStride, vBuf, vBase, vStride, vLimit, cols, rows)
            }
            if (chromaMode != ChromaMode.UNKNOWN && !loggedChromaMode) {
                loggedChromaMode = true
                val label = if (chromaMode == ChromaMode.NV21_BULK) "nv21-bulk" else "interleave"
                Log.i(TAG, "mjpeg chroma path=$label ${cols}x$rows stride=$vStride")
            }
        }

        if (chromaMode == ChromaMode.NV21_BULK && nv21Eligible) {
            copyChromaBulkNv21(uBuf, uBase, uStride, vBuf, vBase, vStride, vLimit, out, outPos, cols, rows)
            return
        }

        val uNeed = (cols - 1) * uPix + 1
        val vNeed = (cols - 1) * vPix + 1
        if (uRow.size < uNeed) uRow = ByteArray(uNeed)
        if (vRow.size < vNeed) vRow = ByteArray(vNeed)
        var dst = outPos
        for (row in 0 until rows) {
            val uSrc = uBase + row * uStride
            val vSrc = vBase + row * vStride
            val uRead = (uLimit - uSrc).coerceAtLeast(0).coerceAtMost(uNeed)
            val vRead = (vLimit - vSrc).coerceAtLeast(0).coerceAtMost(vNeed)
            if (uRead > 0) {
                uBuf.position(uSrc)
                uBuf.get(uRow, 0, uRead)
            }
            if (vRead > 0) {
                vBuf.position(vSrc)
                vBuf.get(vRow, 0, vRead)
            }
            var col = 0
            while (col < cols) {
                val ui = col * uPix
                val vi = col * vPix
                out[dst++] = if (vi < vRead) vRow[vi] else 0
                out[dst++] = if (ui < uRead) uRow[ui] else 0
                col++
            }
        }
    }

    /**
     * Confirms V plane starts 1 byte before U plane in memory by verifying both
     * `vBuf[2k+1] == uBuf[2k]` and `uBuf[2k+1] == vBuf[2k+2]` across many
     * non-flat samples. Returns [ChromaMode.UNKNOWN] if the frame is too flat
     * to be sure, so the next frame is checked.
     */
    private fun verifyContiguousNv21(
        uBuf: ByteBuffer,
        uBase: Int,
        uStride: Int,
        vBuf: ByteBuffer,
        vBase: Int,
        vStride: Int,
        vLimit: Int,
        cols: Int,
        rows: Int
    ): ChromaMode {
        val rowStep = (rows / 32).coerceAtLeast(1)
        val colStep = ((cols - 1) / 32).coerceAtLeast(1)
        val rowBytes = cols * 2
        var firstSet = false
        var firstU: Byte = 0
        var firstV: Byte = 0
        var prevU: Byte = 0
        var prevV: Byte = 0
        var nonFlatMatches = 0

        var r = 0
        while (r < rows) {
            val uRowPos = uBase + r * uStride
            val vRowPos = vBase + r * vStride
            var k = 0
            while (k < cols - 1) {
                val vIdx = vRowPos + k * 2
                val uIdx = uRowPos + k * 2
                val vVal = vBuf.get(vIdx)
                val vOdd = vBuf.get(vIdx + 1)
                val uVal = uBuf.get(uIdx)
                val uOdd = uBuf.get(uIdx + 1)
                val vNext = vBuf.get(vIdx + 2)
                if (vOdd != uVal || uOdd != vNext) {
                    return ChromaMode.INTERLEAVE
                }
                if (!firstSet) {
                    firstSet = true
                    firstU = uVal
                    firstV = vVal
                } else if (uVal != vVal || uVal != firstU || vVal != firstV || uVal != prevU || vVal != prevV) {
                    nonFlatMatches++
                }
                prevU = uVal
                prevV = vVal
                k += colStep
            }
            if (vRowPos + rowBytes <= vLimit) {
                if (vBuf.get(vRowPos + rowBytes - 1) != uBuf.get(uRowPos + (cols - 1) * 2)) {
                    return ChromaMode.INTERLEAVE
                }
            }
            r += rowStep
        }
        return if (nonFlatMatches >= MIN_NV21_NON_FLAT_SAMPLES) {
            ChromaMode.NV21_BULK
        } else {
            ChromaMode.UNKNOWN
        }
    }

    private fun copyChromaBulkNv21(
        uBuf: ByteBuffer,
        uBase: Int,
        uStride: Int,
        vBuf: ByteBuffer,
        vBase: Int,
        vStride: Int,
        vLimit: Int,
        out: ByteArray,
        outPos: Int,
        cols: Int,
        rows: Int
    ) {
        val rowBytes = cols * 2
        if (vStride == rowBytes) {
            val total = rows * rowBytes
            val avail = (vLimit - vBase).coerceAtMost(total)
            vBuf.position(vBase)
            if (avail == total) {
                vBuf.get(out, outPos, total)
            } else {
                vBuf.get(out, outPos, total - 1)
                out[outPos + total - 1] = uBuf.get(uBase + (rows - 1) * uStride + (cols - 1) * 2)
            }
            return
        }
        var dst = outPos
        for (row in 0 until rows) {
            val vSrc = vBase + row * vStride
            vBuf.position(vSrc)
            if (vSrc + rowBytes <= vLimit) {
                vBuf.get(out, dst, rowBytes)
            } else {
                vBuf.get(out, dst, rowBytes - 1)
                out[dst + rowBytes - 1] = uBuf.get(uBase + row * uStride + (cols - 1) * 2)
            }
            dst += rowBytes
        }
    }

    private fun setUrgentDisplayPriority() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Throwable) {
        }
    }

    private fun fail(t: Throwable) {
        if (!failed.compareAndSet(false, true)) return
        Log.e(TAG, "mjpeg encode failed", t)
        try {
            onError(t)
        } catch (_: Throwable) {
        }
    }

    private fun Image.closeQuiet() {
        try {
            close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val IMAGE_READER_MAX_IMAGES = 5
        private const val WIRE_POOL_MAX = 4
        private const val WIRE_POOL_MIN_BYTES = 256 * 1024
        private const val WIRE_POOL_HEADROOM = 32 * 1024
        private const val WIRE_POOL_MAX_BYTES = 4 * 1024 * 1024
        private const val MIN_NV21_NON_FLAT_SAMPLES = 256

        internal fun mpjpegHeader(jpegLen: Int): ByteArray {
            return (
                "--v50cam\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: $jpegLen\r\n" +
                    "\r\n"
                ).toByteArray(Charsets.US_ASCII)
        }
    }
}

/**
 * Pure-JVM baseline JPEG strip planner and stitcher.
 *
 * Splits a 4:2:0 frame into 4 horizontal strips whose heights (except the last)
 * are multiples of the 16-row MCU height, validates every strip's parsed markers
 * and table compatibility, patches SOF0 height to full height, inserts DRI
 * before SOS, separates strip entropy streams with RST0..RST2, and writes
 * directly into the target wire framing (lookahead, mpjpeg, or raw).
 */
internal object JpegStitcher {
    const val STRIP_COUNT = 4
    const val MCU_SIZE = 16

    class StripPlan(
        val width: Int,
        val height: Int,
        val tops: IntArray,
        val bottoms: IntArray,
        val restartInterval: Int
    )

    class ParsedStrip(
        val sof0HeightOffset: Int,
        val sosMarkerPos: Int,
        val entropyStart: Int,
        val entropyEnd: Int
    )

    class StitchResult(
        val wireBuf: ByteArray,
        val wireLen: Int,
        val jpegLen: Int
    )

    fun computePlan(width: Int, height: Int): StripPlan? {
        if (width < MCU_SIZE || height < MCU_SIZE * STRIP_COUNT) return null
        if ((width and 1) != 0 || (height and 1) != 0) return null
        val mcuCols = (width + MCU_SIZE - 1) / MCU_SIZE
        val totalMcuRows = (height + MCU_SIZE - 1) / MCU_SIZE
        val stripMcuRows = (totalMcuRows + STRIP_COUNT - 1) / STRIP_COUNT
        if (stripMcuRows <= 0) return null
        val stripH = stripMcuRows * MCU_SIZE
        val lastTop = (STRIP_COUNT - 1) * stripH
        val lastH = height - lastTop
        if (lastH <= 0) return null
        val lastMcuRows = (lastH + MCU_SIZE - 1) / MCU_SIZE
        if (lastMcuRows > stripMcuRows) return null
        val restartInterval = mcuCols * stripMcuRows
        if (restartInterval !in 1..0xFFFF) return null
        val tops = IntArray(STRIP_COUNT) { i -> i * stripH }
        val bottoms = IntArray(STRIP_COUNT) { i ->
            if (i < STRIP_COUNT - 1) (i + 1) * stripH else height
        }
        return StripPlan(width, height, tops, bottoms, restartInterval)
    }

    fun parseStrip(buf: ByteArray, len: Int, expectedW: Int, expectedH: Int): ParsedStrip? {
        if (len < 4 || buf[0] != 0xFF.toByte() || buf[1] != 0xD8.toByte()) return null
        var pos = 2
        var sof0HeightOffset = -1
        var sof0Nf = -1
        var sosMarkerPos = -1
        var entropyStart = -1

        while (pos < len) {
            if (buf[pos] != 0xFF.toByte()) return null
            val segStart = pos
            while (pos < len && buf[pos] == 0xFF.toByte()) pos++
            if (pos >= len) return null
            val marker = buf[pos].toInt() and 0xFF
            pos++
            if (marker == 0x00 || marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7) {
                return null
            }
            if (marker == 0x01) continue // TEM
            if (pos + 2 > len) return null
            val segLen = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > len) return null

            when (marker) {
                0xC0 -> { // SOF0 (Baseline DCT)
                    if (sof0HeightOffset >= 0 || segLen < 8) return null
                    val precision = buf[pos + 2].toInt() and 0xFF
                    if (precision != 8) return null
                    val h = ((buf[pos + 3].toInt() and 0xFF) shl 8) or (buf[pos + 4].toInt() and 0xFF)
                    val w = ((buf[pos + 5].toInt() and 0xFF) shl 8) or (buf[pos + 6].toInt() and 0xFF)
                    val nf = buf[pos + 7].toInt() and 0xFF
                    if (w != expectedW || h != expectedH || nf <= 0 || segLen != 8 + 3 * nf) return null
                    var maxH = 0
                    var maxV = 0
                    for (c in 0 until nf) {
                        val hv = buf[pos + 8 + c * 3 + 1].toInt() and 0xFF
                        val hi = hv ushr 4
                        val vi = hv and 0x0F
                        if (hi == 0 || vi == 0) return null
                        if (hi > maxH) maxH = hi
                        if (vi > maxV) maxV = vi
                    }
                    if (maxH * 8 != MCU_SIZE || maxV * 8 != MCU_SIZE) return null
                    sof0HeightOffset = pos + 3
                    sof0Nf = nf
                }
                0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF -> {
                    // Non-baseline SOF marker: cannot stitch as baseline.
                    return null
                }
                0xDD -> { // DRI
                    if (segLen != 4) return null
                    val ri = ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
                    if (ri != 0) return null
                }
                0xDA -> { // SOS
                    if (sof0HeightOffset < 0 || segLen < 6) return null
                    val ns = buf[pos + 2].toInt() and 0xFF
                    if (ns != sof0Nf || segLen != 6 + 2 * ns) return null
                    sosMarkerPos = segStart
                    entropyStart = pos + segLen
                    break
                }
            }
            pos += segLen
        }

        if (sof0HeightOffset < 0 || sosMarkerPos < 0 || entropyStart < 0 || entropyStart >= len) {
            return null
        }
        if (len - 2 < entropyStart || buf[len - 2] != 0xFF.toByte() || buf[len - 1] != 0xD9.toByte()) {
            return null
        }
        var entropyEnd = len - 2
        while (entropyEnd > entropyStart && buf[entropyEnd - 1] == 0xFF.toByte()) {
            entropyEnd--
        }
        return ParsedStrip(sof0HeightOffset, sosMarkerPos, entropyStart, entropyEnd)
    }

    fun headersCompatible(
        buf0: ByteArray,
        p0: ParsedStrip,
        bufI: ByteArray,
        pI: ParsedStrip
    ): Boolean {
        if (pI.entropyStart != p0.entropyStart ||
            pI.sof0HeightOffset != p0.sof0HeightOffset ||
            pI.sosMarkerPos != p0.sosMarkerPos
        ) {
            return false
        }
        val skipA = p0.sof0HeightOffset
        val skipB = skipA + 1
        var i = 0
        val end = p0.entropyStart
        while (i < end) {
            if (i != skipA && i != skipB && buf0[i] != bufI[i]) return false
            i++
        }
        return true
    }

    fun stitchToWire(
        plan: StripPlan,
        stripBufs: Array<ByteArray>,
        stripLens: IntArray,
        mux: String,
        acquireBuffer: (Int) -> ByteArray
    ): StitchResult? {
        if (stripBufs.size != STRIP_COUNT || stripLens.size != STRIP_COUNT) return null
        val parsed = arrayOfNulls<ParsedStrip>(STRIP_COUNT)
        for (i in 0 until STRIP_COUNT) {
            val expectedH = plan.bottoms[i] - plan.tops[i]
            val p = parseStrip(stripBufs[i], stripLens[i], plan.width, expectedH) ?: return null
            parsed[i] = p
        }
        val p0 = parsed[0] ?: return null
        val buf0 = stripBufs[0]
        for (i in 1 until STRIP_COUNT) {
            val pI = parsed[i] ?: return null
            if (!headersCompatible(buf0, p0, stripBufs[i], pI)) return null
        }

        val headerBeforeSos = p0.sosMarkerPos
        val sosHeaderLen = p0.entropyStart - p0.sosMarkerPos
        var entropyTotal = 0
        for (i in 0 until STRIP_COUNT) {
            val p = parsed[i] ?: return null
            entropyTotal += p.entropyEnd - p.entropyStart
        }
        val driLen = 6
        val rstTotal = (STRIP_COUNT - 1) * 2
        val eoiLen = 2
        val jpegLen = headerBeforeSos + driLen + sosHeaderLen + entropyTotal + rstTotal + eoiLen

        val out: ByteArray
        val wireLen: Int
        var pos: Int
        val patchedHeightOffset: Int

        when (mux) {
            "raw" -> {
                wireLen = jpegLen
                out = acquireBuffer(wireLen)
                System.arraycopy(buf0, 0, out, 0, headerBeforeSos)
                patchedHeightOffset = p0.sof0HeightOffset
                pos = headerBeforeSos
            }
            "mpjpeg" -> {
                val mpHeader = MjpegEncoder.mpjpegHeader(jpegLen)
                wireLen = mpHeader.size + jpegLen + 2
                out = acquireBuffer(wireLen)
                System.arraycopy(mpHeader, 0, out, 0, mpHeader.size)
                System.arraycopy(buf0, 0, out, mpHeader.size, headerBeforeSos)
                patchedHeightOffset = mpHeader.size + p0.sof0HeightOffset
                pos = mpHeader.size + headerBeforeSos
            }
            else -> {
                // lookahead: 00 04 00 00 + JPEG after SOI + FF D8 FF FE
                if (headerBeforeSos < 2) return null
                wireLen = 4 + (jpegLen - 2) + JPEG_LOOKAHEAD.size
                out = acquireBuffer(wireLen)
                out[0] = 0x00
                out[1] = 0x04
                out[2] = 0x00
                out[3] = 0x00
                val copyLen = headerBeforeSos - 2
                System.arraycopy(buf0, 2, out, 4, copyLen)
                patchedHeightOffset = 4 + (p0.sof0HeightOffset - 2)
                pos = 4 + copyLen
            }
        }

        // Patch SOF0 height to full frame height.
        out[patchedHeightOffset] = ((plan.height ushr 8) and 0xFF).toByte()
        out[patchedHeightOffset + 1] = (plan.height and 0xFF).toByte()

        // Insert DRI marker immediately before SOS.
        out[pos++] = 0xFF.toByte()
        out[pos++] = 0xDD.toByte()
        out[pos++] = 0x00.toByte()
        out[pos++] = 0x04.toByte()
        out[pos++] = ((plan.restartInterval ushr 8) and 0xFF).toByte()
        out[pos++] = (plan.restartInterval and 0xFF).toByte()

        // Copy SOS header from strip 0.
        System.arraycopy(buf0, p0.sosMarkerPos, out, pos, sosHeaderLen)
        pos += sosHeaderLen

        // Append entropy-coded segments separated by RST0..RST2.
        for (i in 0 until STRIP_COUNT) {
            if (i > 0) {
                out[pos++] = 0xFF.toByte()
                out[pos++] = (0xD0 + ((i - 1) and 7)).toByte()
            }
            val p = parsed[i] ?: return null
            val eLen = p.entropyEnd - p.entropyStart
            System.arraycopy(stripBufs[i], p.entropyStart, out, pos, eLen)
            pos += eLen
        }

        // EOI
        out[pos++] = 0xFF.toByte()
        out[pos++] = 0xD9.toByte()

        // Mux trailer
        if (mux == "mpjpeg") {
            out[pos++] = '\r'.code.toByte()
            out[pos++] = '\n'.code.toByte()
        } else if (mux != "raw") {
            System.arraycopy(JPEG_LOOKAHEAD, 0, out, pos, JPEG_LOOKAHEAD.size)
            pos += JPEG_LOOKAHEAD.size
        }

        if (pos != wireLen) return null
        return StitchResult(out, wireLen, jpegLen)
    }
}
