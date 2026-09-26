package app.amarnote

import android.content.Context
import app.amarnote.demo.DemoServices
import app.amarnote.domain.AmarServices

object ServicesProvider {
    fun create(context: Context): AmarServices = DemoServices(context.applicationContext)
}
