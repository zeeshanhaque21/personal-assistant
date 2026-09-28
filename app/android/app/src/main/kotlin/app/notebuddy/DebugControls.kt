package app.notebuddy

/** Optional hooks a fake backend can expose so debug deep links can stage states for QA screenshots. */
interface DebugControls {
    /** "empty": no notes; "full": the scripted demo set; "unpaired": forget the device. */
    fun stage(scenario: String)
}
