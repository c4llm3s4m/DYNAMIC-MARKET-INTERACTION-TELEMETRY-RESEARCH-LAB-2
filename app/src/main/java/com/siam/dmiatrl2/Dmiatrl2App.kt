package com.siam.dmiatrl2

import android.app.Application
import android.content.Context
import com.siam.dmiatrl2.core.harvester.LocalScannerRuntime

/**
 * Application entry point owning the singleton [LocalScannerRuntime] so opt-in
 * background scans continue inside `ScannerForegroundService` across Activity recreation.
 */
class Dmiatrl2App : Application() {
    val scannerRuntime: LocalScannerRuntime by lazy { LocalScannerRuntime(this) }

    companion object {
        fun from(context: Context): Dmiatrl2App =
            context.applicationContext as Dmiatrl2App
    }
}
