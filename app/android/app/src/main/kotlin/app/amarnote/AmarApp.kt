package app.amarnote

import android.app.Application
import app.amarnote.domain.AmarServices

class AmarApp : Application() {
    /** Demo flavor: fakes. Live flavor: the :core engine. See ServicesProvider in each flavor source set. */
    val services: AmarServices by lazy { ServicesProvider.create(this) }
}
