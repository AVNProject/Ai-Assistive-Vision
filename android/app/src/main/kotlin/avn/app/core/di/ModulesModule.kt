package avn.app.core.di

import android.content.Context
import android.util.Log
import androidx.room.Room
import avn.app.BuildConfig
import avn.app.camera.CameraXFrameSource
import avn.app.camera.FakeFrameSource
import avn.app.camera.FrameSource
import avn.app.core.AppPriorityEngine
import avn.app.core.consent.ConsentGuard
import avn.app.core.consent.ConsentManager
import avn.app.core.logging.JsonLinesLogger
import avn.app.core.state.AppStateStore
import avn.app.data.AlertLogDao
import avn.app.data.AlertLogger
import avn.app.data.AvnDatabase
import avn.app.data.KnownPeopleDao
import avn.app.data.MIGRATION_1_2
import avn.app.data.RoomAlertLogger
import avn.app.data.SettingsDao
import avn.app.data.api.ApiClient
import avn.app.data.api.BackendClient
import avn.app.data.api.BackendConfig
import avn.app.data.api.ConsentGate
import avn.app.navigation.BackendNavigation
import avn.app.navigation.FakeHapticCues
import avn.app.navigation.FakeLocationSource
import avn.app.navigation.FakeNavigation
import avn.app.navigation.FusedGpsProvider
import avn.app.navigation.HapticCues
import avn.app.navigation.LocationSource
import avn.app.navigation.NavIntentHandler
import avn.app.navigation.Navigation
import avn.app.navigation.VibratorHapticCues
import avn.app.perf.PerfLogger
import avn.app.screen.ApiScreenSummaryClient
import avn.app.screen.FakeNotificationSource
import avn.app.screen.FakeScreenActions
import avn.app.screen.FakeScreenAi
import avn.app.screen.FakeScreenCapture
import avn.app.screen.FakeScreenReader
import avn.app.screen.FakeScreenSummaryClient
import avn.app.screen.NotificationSource
import avn.app.screen.ScreenActions
import avn.app.screen.ScreenAi
import avn.app.screen.ScreenCapture
import avn.app.screen.ScreenReader
import avn.app.screen.ScreenSummaryClient
import avn.app.sos.FakeSmsSender
import avn.app.sos.FakeSos
import avn.app.sos.FakeSosLocationFixer
import avn.app.sos.FusedLocationProvider
import avn.app.sos.SmsSender
import avn.app.sos.Sos
import avn.app.sos.SosLocationFixer
import avn.app.vision.AccelerometerMotionEstimator
import avn.app.vision.CompositeDetector
import avn.app.vision.Detector
import avn.app.vision.DetectorConfig
import avn.app.vision.EventBuilder
import avn.app.vision.FaceEmbedder
import avn.app.vision.FakeDetector
import avn.app.vision.FakeEventBuilder
import avn.app.vision.FakeFaceEmbedder
import avn.app.vision.FakeMotionEstimator
import avn.app.vision.FakeOcrEngine
import avn.app.vision.FakeTracker
import avn.app.vision.IouTracker
import avn.app.vision.MlKitOcrEngine
import avn.app.vision.MlKitTextRecognizer
import avn.app.vision.MotionEstimator
import avn.app.vision.OcrEngine
import avn.app.vision.PostprocessingDetector
import avn.app.vision.TrackEventBuilder
import avn.app.vision.Tracker
import avn.app.vision.YoloV8OnnxDetector
import avn.app.voice.ActionDispatcher
import avn.app.voice.ActionRouter
import avn.app.voice.EmergencyKeywordDetector
import avn.app.voice.FakeActionRouter
import avn.app.voice.FakeEmergencyKeywordDetector
import avn.app.voice.FakeIntentRouter
import avn.app.voice.FakeSpeaker
import avn.app.voice.FakeSttEngine
import avn.app.voice.FakeWakeWord
import avn.app.voice.IntentRouter
import avn.app.voice.RuleIntentRouter
import avn.app.voice.StepOwner
import avn.app.voice.SttEngine
import avn.app.voice.StubHandlers
import avn.app.voice.VoiceLocalCommands
import avn.app.voice.WakeWord
import avn.app.voice.asVoiceLog
import avn.engine.EngineInput
import avn.engine.SpeechOutput
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The one place each seam is bound. Camera, detector, and tracker use real implementations in
 * the normal debug build; set `-Pavn.realSeams=` to force their fakes for isolated tests.
 * Which seams are real comes from one injected [RealSeams] value ([SeamsModule]), so a Hilt test can
 * replace it (for example with every seam fake) without touching any caller.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ModulesModule {
    @Binds
    abstract fun engineInput(real: AppPriorityEngine): EngineInput

    /** Storage, not a seam: always the Room store (WS03-05). Tests use FakeAlertLogger directly. */
    @Binds
    abstract fun alertLogger(real: RoomAlertLogger): AlertLogger

    @Binds
    abstract fun speechOutput(fake: FakeSpeaker): SpeechOutput

    @Binds
    abstract fun wakeWord(fake: FakeWakeWord): WakeWord

    @Binds
    abstract fun emergencyKeywordDetector(fake: FakeEmergencyKeywordDetector): EmergencyKeywordDetector

    @Binds
    abstract fun sttEngine(fake: FakeSttEngine): SttEngine

    @Binds
    abstract fun screenReader(fake: FakeScreenReader): ScreenReader

    @Binds
    abstract fun screenActions(fake: FakeScreenActions): ScreenActions

    @Binds
    abstract fun screenCapture(fake: FakeScreenCapture): ScreenCapture

    @Binds
    abstract fun screenAi(fake: FakeScreenAi): ScreenAi

    @Binds
    abstract fun notificationSource(fake: FakeNotificationSource): NotificationSource

    @Binds
    abstract fun sos(fake: FakeSos): Sos

    companion object {
        @Provides
        @Singleton
        fun frameSource(seams: RealSeams, fake: FakeFrameSource, real: CameraXFrameSource): FrameSource =
            if ("camera" in seams) real else fake

        @Provides
        @Singleton
        fun detector(
            seams: RealSeams,
            @ApplicationContext context: Context,
            log: JsonLinesLogger,
            perf: PerfLogger,
            fake: FakeDetector
        ): Detector = if ("detector" in seams) {
            // Two separate checkpoints, two disjoint class sets -- see CompositeDetector and
            // DetectorConfig.DEFAULT/POTHOLE_DEFAULT's doc comments for why.
            // WS05-07: spec-label filter, per-class thresholds and NMS on the combined output.
            PostprocessingDetector(
                CompositeDetector(
                    listOf(
                        YoloV8OnnxDetector(context, log, DetectorConfig.load("/config/detector.json"), perf),
                        YoloV8OnnxDetector(
                            context,
                            log,
                            DetectorConfig.load("/config/detector_pothole.json", DetectorConfig.POTHOLE_DEFAULT),
                            perf
                        )
                    )
                )
            )
        } else {
            fake
        }

        @Provides
        @Singleton
        fun tracker(seams: RealSeams, perf: PerfLogger, motion: MotionEstimator, fake: FakeTracker): Tracker =
            if ("tracker" in seams) {
                IouTracker(isUserMoving = motion::isWalking, perf = perf)
            } else {
                fake
            }

        /** Same seam as [tracker]: WS-06 ships [Track] production and [Event] building together. */
        @Provides
        @Singleton
        fun eventBuilder(seams: RealSeams, fake: FakeEventBuilder): EventBuilder = if ("tracker" in seams) {
            TrackEventBuilder()
        } else {
            fake
        }

        @Provides
        @Singleton
        fun locationSource(seams: RealSeams, fake: FakeLocationSource, real: FusedGpsProvider): LocationSource =
            if ("location" in seams) real else fake

        @Provides
        @Singleton
        fun navigation(seams: RealSeams, fake: FakeNavigation, real: BackendNavigation): Navigation =
            if ("navigation" in seams) real else fake

        @Provides
        @Singleton
        fun hapticCues(seams: RealSeams, fake: FakeHapticCues, real: VibratorHapticCues): HapticCues =
            if ("haptics" in seams) real else fake

        /**
         * WS20-10. "intent" in REAL_SEAMS = the rules of WS14-01 on what the user said, so "take me to ..." reaches
         * navigation. A sentence no rule knows is answered with "I didn't understand that" until the cloud client
         * (AVN-225) is passed in here.
         */
        @Provides
        @Singleton
        fun intentRouter(
            seams: RealSeams,
            fake: FakeIntentRouter,
            navigation: Navigation,
            sos: Sos,
            engine: EngineInput,
            store: AppStateStore,
            log: JsonLinesLogger
        ): IntentRouter = if ("intent" in seams) {
            RuleIntentRouter(
                VoiceLocalCommands(navigation, sos, engine, log.asVoiceLog()),
                isOnline = { !store.state.value.offline }
            )
        } else {
            fake
        }

        /**
         * WS14-06. "action_router" in REAL_SEAMS = [ActionDispatcher]: navigation runs for real
         * ([NavIntentHandler]); every other owner is a [StubHandlers] stub that says it is not
         * connected yet, until its module plugs in its own handler. Off by default.
         */
        @Provides
        @Singleton
        fun actionRouter(
            seams: RealSeams,
            fake: FakeActionRouter,
            engine: EngineInput,
            navigation: Navigation,
            log: JsonLinesLogger
        ): ActionRouter = if ("action_router" in seams) {
            val stubs = StubHandlers()
            val owners = StepOwner.entries.map { owner ->
                val handler = when (owner) {
                    StepOwner.NAVIGATE -> NavIntentHandler(navigation, engine, log.asVoiceLog())
                    else -> stubs.handlerFor(owner)
                }
                owner.steps to handler
            }
            ActionDispatcher.of(engine, log.asVoiceLog(), *owners.toTypedArray())
        } else {
            fake
        }

        @Provides
        @Singleton
        fun motionEstimator(
            seams: RealSeams,
            fake: FakeMotionEstimator,
            real: AccelerometerMotionEstimator
        ): MotionEstimator = if ("motion" in seams) real else fake

        /** WS07-03. Real engine = ML Kit bundled Latin model, on-device and offline. */
        @Provides
        @Singleton
        fun ocrEngine(seams: RealSeams, fake: FakeOcrEngine, log: JsonLinesLogger, perf: PerfLogger): OcrEngine =
            if ("ocr" in seams) {
                MlKitOcrEngine(MlKitTextRecognizer(), log, perf)
            } else {
                fake
            }

        /**
         * WS08-02. Fake by default. There is no real embedder yet (MobileFaceNet waits for a licensed
         * weight file, docs/face-model-spike.md), so "faces" in REAL_SEAMS falls back to the fake and
         * logs it instead of failing the whole graph (rule 5).
         */
        @Provides
        @Singleton
        fun faceEmbedder(seams: RealSeams, fake: FakeFaceEmbedder, log: JsonLinesLogger): FaceEmbedder {
            if ("faces" in seams) log.log("faces", "real_embedder_unavailable")
            return fake
        }

        /**
         * WS21-01. Fake by default. The real `SmsManager` sender is WS21-06; until it exists "sms" in
         * REAL_SEAMS falls back to the fake and logs it, like [faceEmbedder].
         */
        @Provides
        @Singleton
        fun smsSender(seams: RealSeams, fake: FakeSmsSender, log: JsonLinesLogger): SmsSender {
            if ("sms" in seams) log.log("sms", "real_sender_unavailable")
            return fake
        }

        /** WS21-01/05. Same "location" seam as [locationSource]: the real fixer reads the bound [LocationSource]. */
        @Provides
        @Singleton
        fun sosLocationFixer(
            seams: RealSeams,
            fake: FakeSosLocationFixer,
            real: FusedLocationProvider
        ): SosLocationFixer = if ("location" in seams) real else fake

        /** WS18-02. Real client talks to `/screen/summarize` (mock backend first); fake echoes the tree text. */
        @Provides
        @Singleton
        fun screenSummaryClient(
            seams: RealSeams,
            fake: FakeScreenSummaryClient,
            real: ApiScreenSummaryClient
        ): ScreenSummaryClient = if ("screen_summary" in seams) real else fake
    }
}

@Module
@InstallIn(SingletonComponent::class)
object DataModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): AvnDatabase =
        Room.databaseBuilder(context, AvnDatabase::class.java, "avn.db").addMigrations(MIGRATION_1_2).build()

    @Provides
    fun settingsDao(db: AvnDatabase): SettingsDao = db.settings()

    @Provides
    fun alertLogDao(db: AvnDatabase): AlertLogDao = db.alertLog()

    @Provides
    fun knownPeopleDao(db: AvnDatabase): KnownPeopleDao = db.knownPeople()

    @Provides
    @Singleton
    fun consentManager(@ApplicationContext context: Context): ConsentManager =
        ConsentManager(context.getSharedPreferences("consent", Context.MODE_PRIVATE))

    /** Background work that must outlive a single caller, e.g. navigation's live location tracking. */
    @Provides
    @Singleton
    fun applicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides
    @Singleton
    fun apiClient(consent: ConsentManager): ApiClient = BackendClient(
        config = BackendConfig(BuildConfig.BACKEND_URL, BuildConfig.API_KEY),
        consent = ConsentGate(consent::isGranted),
        log = { line -> Log.d("avn.api", line) }
    )

    @Provides
    @Singleton
    fun consentGuard(consent: ConsentManager): ConsentGuard = ConsentGuard(consent)
}

/** Reads `-Pavn.realSeams` once (app/build.gradle.kts -> BuildConfig.REAL_SEAMS). Tests replace this module. */
@Module
@InstallIn(SingletonComponent::class)
object SeamsModule {
    @Provides
    fun realSeams(): RealSeams = RealSeams.parse(BuildConfig.REAL_SEAMS)
}
