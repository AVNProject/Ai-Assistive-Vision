package avn.app.voice

import avn.app.navigation.Navigation
import avn.app.sos.Sos
import avn.contracts.EventType
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput

/**
 * Runs the [LocalCommand]s that already have something behind them, and says so for the others: the user asked, so
 * silence would sound like the phone did not hear.
 *
 * "Cancel" also reaches [Sos], because its countdown tells the user to say it.
 */
class VoiceLocalCommands(
    private val navigation: Navigation,
    private val sos: Sos,
    private val engine: EngineInput,
    private val log: VoiceLog = silentVoiceLog
) : LocalCommandHandler {
    override fun handle(command: LocalCommand, arg: String?) {
        // Never the argument: it can be a person's name.
        log("local_command", "handle", mapOf("command" to command.name))
        when (command) {
            LocalCommand.STOP_NAVIGATION -> stopNavigation()
            LocalCommand.CANCEL -> {
                sos.cancel()
                say(OKAY)
            }
            LocalCommand.STOP -> say(OKAY)
            else -> say(ActionDispatcher.UNHANDLED)
        }
    }

    private fun stopNavigation() {
        val active = navigation.state.value.active
        navigation.cancel()
        say(if (active) NAVIGATION_STOPPED else NO_NAVIGATION)
    }

    private fun say(text: String) = engine.submit(
        SpeechCandidate(text = text, source = Source.VOICE, type = EventType.SYSTEM_NOTICE, userRequested = true)
    )

    companion object {
        const val OKAY = "Okay."
        const val NAVIGATION_STOPPED = "Directions stopped."
        const val NO_NAVIGATION = "There are no directions to stop."
    }
}
