package app.notebuddy

import android.content.Context
import app.notebuddy.demo.DemoServices
import app.notebuddy.domain.NoteBuddyServices

object ServicesProvider {
    fun create(context: Context): NoteBuddyServices = DemoServices(context.applicationContext)

    /** Demo flavor has no engine backfill; a no-op so the connectivity callback compiles in both flavors. */
    fun onNetworkAvailable(context: Context) = Unit
}
