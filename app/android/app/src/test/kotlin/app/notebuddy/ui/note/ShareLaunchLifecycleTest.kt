package app.notebuddy.ui.note

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ShareLaunchLifecycleTest {
    @Test fun sheetDismissalCannotCancelSuspendedStagingBeforeChooserLaunch() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val ready = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val job = launchPreparedShare(scope, onLaunched = {
            events += "dismiss"
            scope.cancel()
        }) {
            events += "stage"
            ready.await()
            events += "chooser"
            true
        }

        assertEquals(listOf("stage"), events)
        assertTrue(job.isActive)
        ready.complete(Unit)
        job.join()
        assertEquals(listOf("stage", "chooser", "dismiss"), events)
    }

    @Test fun failedPreparationKeepsSheetAvailableForRetry() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        var dismissed = false
        launchPreparedShare(scope, onLaunched = { dismissed = true }) { false }.join()
        assertFalse(dismissed)
        scope.cancel()
    }

    @Test fun dismissingWhileStagingCancelsWithoutOpeningChooser() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val ready = CompletableDeferred<Unit>()
        var opened = false
        val job = launchPreparedShare(scope, onLaunched = {}) {
            ready.await()
            opened = true
            true
        }
        scope.cancel()
        ready.complete(Unit)
        job.join()
        assertFalse(opened)
        assertTrue(job.isCancelled)
    }
}
