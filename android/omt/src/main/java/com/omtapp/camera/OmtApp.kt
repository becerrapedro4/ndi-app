package com.omtapp.camera

import android.app.Application
import com.omtapp.camera.omt.OmtNative

/** Deja el contexto disponible para el anuncio DNS-SD de las fuentes OMT. */
class OmtApp : Application() {
    override fun onCreate() {
        super.onCreate()
        OmtNative.attach(this)
    }
}
