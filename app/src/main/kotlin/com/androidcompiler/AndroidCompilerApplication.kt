package com.androidcompiler

import android.app.Application
import com.androidcompiler.applog.AppLog
import com.androidcompiler.core.common.util.ErrorLog
import com.androidcompiler.fleet.FleetReporter
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class AndroidCompilerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // The log on this phone; its switch (Crash and error log) also governs the reports to FleetGuardian.
        AppLog.install(this, AppLog.STRICT)
        ErrorLog.sink = { tag, message, throwable -> AppLog.error(tag, message, throwable) }
        // Crash / freeze / error reports for FleetGuardian (dev hub contract section 6).
        FleetReporter.install(
            this,
            FleetReporter.Options(enabled = { AppLog.isOn(this) }, onHandled = AppLog::handled),
        )
    }
}
