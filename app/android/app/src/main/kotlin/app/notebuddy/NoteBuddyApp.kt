package app.notebuddy

import android.app.Application
import android.util.Log
import app.notebuddy.domain.NoteBuddyServices

class NoteBuddyApp : Application() {
    private var cached: NoteBuddyServices? = null

    /**
     * Demo flavor: fakes. Live flavor: the :core engine. See ServicesProvider in each flavor source set.
     * Creation failures (for example the engine not being ready) come back as a failed Result so the
     * UI can show a clear error screen instead of crashing; call again to retry.
     */
    fun services(): Result<NoteBuddyServices> {
        cached?.let { return Result.success(it) }
        return runCatching { ServicesProvider.create(this) }
            .onSuccess { cached = it }
            .onFailure { Log.e("NoteBuddyApp", "Could not start services", it) }
    }
}
