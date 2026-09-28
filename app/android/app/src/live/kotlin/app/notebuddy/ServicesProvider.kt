package app.notebuddy

import android.content.Context
import app.notebuddy.core.NoteBuddyCore
import app.notebuddy.domain.NoteBuddyServices

object ServicesProvider {
    fun create(context: Context): NoteBuddyServices = NoteBuddyCore.create(context)
}
