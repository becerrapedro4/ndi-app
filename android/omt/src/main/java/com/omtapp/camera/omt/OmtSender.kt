package com.omtapp.camera.omt

/** Fuente OMT de salida (video + audio) anunciada en la red local. */
class OmtSender(val name: String) {

    private val handle: Long = OmtNative.sendCreate(name)

    @Volatile
    private var closed = false

    val isValid: Boolean
        get() = handle != 0L

    init {
        // El anuncio necesita el puerto que abrió el listener nativo.
        if (handle != 0L) OmtNative.advertise(handle, name)
    }

    fun sendVideo(rgba: ByteArray, width: Int, height: Int, fps: Int) {
        if (closed || handle == 0L || width <= 0 || height <= 0) return
        OmtNative.sendVideo(handle, rgba, width, height, fps, 1)
    }

    fun sendAudio(pcm: FloatArray, samples: Int, channels: Int, sampleRate: Int) {
        if (closed || handle == 0L || samples <= 0) return
        OmtNative.sendAudio(handle, pcm, samples, channels, sampleRate)
    }

    fun connections(): Int {
        if (closed || handle == 0L) return 0
        return OmtNative.sendConnections(handle)
    }

    fun close() {
        if (closed) return
        closed = true
        if (handle != 0L) {
            OmtNative.stopAdvertise(handle)
            OmtNative.sendDestroy(handle)
        }
    }
}
