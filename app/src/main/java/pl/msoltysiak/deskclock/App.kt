package pl.msoltysiak.deskclock

import android.app.Application
import android.os.Process
import android.preference.PreferenceManager
import android.util.Log
import kotlin.system.exitProcess

class App : Application() {
    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        Diag.init(this)
        AppTls.install(this)
        try {
            PreferenceManager.setDefaultValues(this, R.xml.preferences, false)
        } catch (e: Exception) {
            Diag.log("Domyślne ustawienia: ${e.message}")
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
            var restart = false
            try {
                Diag.log("AWARIA: " + Log.getStackTraceString(ex).take(900), sync = true)
                val p = Prefs(this)
                if (p.crashRestart) {
                    val now = System.currentTimeMillis()
                    val last = p.sp.getLong("last_crash", 0L)
                    val cnt = if (now - last < 120_000L) p.sp.getInt("crash_count", 0) + 1 else 1
                    p.sp.edit().putLong("last_crash", now).putInt("crash_count", cnt).commit()
                    if (cnt <= 3) {
                        Restarter.scheduleStart(this, 2500)
                        restart = true
                    } else {
                        Diag.log("Zbyt wiele awarii z rzędu – bez automatycznego restartu", sync = true)
                    }
                }
            } catch (t: Throwable) { /* nic */ }
            if (restart) {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            } else {
                previous?.uncaughtException(thread, ex)
            }
        }
    }
}
