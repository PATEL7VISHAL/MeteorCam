package com.meteorcam.app

import android.app.Application
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.camera.capture.CaptureHost

class MeteorCamApp : Application(), CaptureHost {
    override lateinit var captureCoordinator: CaptureCoordinator

    override fun onCreate() {
        super.onCreate()
        captureCoordinator = CaptureCoordinator(this)
        captureCoordinator.start()
    }
}
