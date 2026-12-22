package avn.app.camera

/** Main-thread only. Service ownership survives UI pauses and rotations. */
internal class CameraOwners<T : Any> {
    private var service: T? = null
    private var activity: T? = null

    fun add(owner: T, isActivity: Boolean) {
        if (isActivity) activity = owner else service = owner
    }

    fun remove(owner: T) {
        if (service === owner) service = null
        if (activity === owner) activity = null
    }

    fun active(thermalPause: Boolean): T? = if (thermalPause) null else service ?: activity
}
