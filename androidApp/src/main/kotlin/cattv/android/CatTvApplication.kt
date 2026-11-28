package cattv.android

import android.app.Application
import cattv.util.AppLog
import cattv.util.CrashFileLogger

class CatTvApplication : Application() {
  override fun onCreate() {
    super.onCreate()
    AppLog.init(this)
    CrashFileLogger.install(this)
  }
}

