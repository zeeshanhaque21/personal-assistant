package app.amarnote

import android.content.Context
import app.amarnote.core.AmarCore
import app.amarnote.domain.AmarServices

object ServicesProvider {
    fun create(context: Context): AmarServices = AmarCore.create(context)
}
