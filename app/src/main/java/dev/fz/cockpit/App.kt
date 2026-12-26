package dev.fz.cockpit

import android.app.Application
import dev.fz.cockpit.core.Prefs
import dev.fz.cockpit.core.Store
import dev.fz.cockpit.data.Demo
import dev.fz.cockpit.data.SqlStore
import dev.fz.cockpit.link.Wake
import kotlinx.coroutines.MainScope

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        deleteSharedPreferences("cloud") // the Yamaha sign-in of version 1.1
        Store.rides = SqlStore(this)
        Demo.start(MainScope())
        Wake.keepWatch(this)
    }
}
