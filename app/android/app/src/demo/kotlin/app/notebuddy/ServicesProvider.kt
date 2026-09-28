package app.notebuddy

import android.content.Context
import app.notebuddy.demo.DemoServices
import app.notebuddy.domain.NoteBuddyServices

object ServicesProvider {
    fun create(context: Context): NoteBuddyServices = DemoServices(context.applicationContext)
}
