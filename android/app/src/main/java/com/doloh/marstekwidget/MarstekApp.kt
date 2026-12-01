package com.doloh.marstekwidget

import android.app.Application
import com.doloh.marstekwidget.diag.CrashLog

/** Process entry for activities, widgets and the worker alike: only installs the crash recorder. */
class MarstekApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
