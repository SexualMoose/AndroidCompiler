package com.androidcompiler

import android.app.Application
import com.androidcompiler.applog.AppLog
import com.androidcompiler.core.common.util.ErrorLog
import com.androidcompiler.fleet.FleetReporter
import dagger.hilt.android.HiltAndroidApp
import com.androidcompiler.feature.compiler.service.CompilationService
import com.androidcompiler.toolchain.jobs.BuildJobManager
import com.androidcompiler.toolchain.registry.ToolchainRegistry
import javax.inject.Inject

@HiltAndroidApp
class AndroidCompilerApplication : Application() {
    @Inject lateinit var buildJobs: BuildJobManager
    @Inject lateinit var toolchainRegistry: ToolchainRegistry

    override fun onCreate() {
        super.onCreate()
        // Builds show a notification and hold the app in the foreground while they run.
        buildJobs.host = CompilationService.Host(this)
        // One-time cleanup of downloads the removed single-file compile path made.
        Thread({ runCatching { toolchainRegistry.removeLegacyFiles() } }, "legacy-cleanup").start()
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
