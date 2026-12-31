package avn.app.voice

/**
 * Why a [SttEngine.listen] call returned null. Shared by the fake and the Android recognizer.
 * SILENCE = nothing heard before the timeout; NO_MATCH = speech heard but not recognized (WS12-06 says them apart).
 * UNAVAILABLE = no recognizer, or the offline language pack is missing.
 */
enum class SttFailure { NONE, SILENCE, NO_MATCH, BUSY, NO_PERMISSION, UNAVAILABLE, NETWORK, AUDIO, OTHER }
