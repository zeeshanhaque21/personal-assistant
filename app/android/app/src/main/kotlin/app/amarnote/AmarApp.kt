package app.amarnote

import android.app.Application
import android.util.Log
import app.amarnote.domain.AmarServices

class AmarApp : Application() {
    private var cached: AmarServices? = null

    /**
     * Demo flavor: fakes. Live flavor: the :core engine. See ServicesProvider in each flavor source set.
     * Creation failures (for example the engine not being ready) come back as a failed Result so the
     * UI can show a clear error screen instead of crashing; call again to retry.
     */
    fun services(): Result<AmarServices> {
        cached?.let { return Result.success(it) }
        return runCatching { ServicesProvider.create(this) }
            .onSuccess { cached = it }
            .onFailure { Log.e("AmarApp", "Could not start services", it) }
    }
}
