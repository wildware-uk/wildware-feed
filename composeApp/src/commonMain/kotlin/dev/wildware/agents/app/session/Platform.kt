package dev.wildware.agents.app.session

import dev.wildware.agents.MemoryOutboxStorage
import dev.wildware.agents.MemoryTextStore
import dev.wildware.agents.OutboxStorage
import dev.wildware.agents.TextStore
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import dev.wildware.agents.app.feed.FilePicker
import dev.wildware.agents.app.feed.MediaHandler
import dev.wildware.agents.app.feed.VoiceInput

/**
 * What the app needs from the device it runs on. Desktop and iPhone each build one; tests build
 * one with a mock server engine and in-memory stores.
 */
class AppPlatform(
    val sessions: SessionStore,
    /** Which comments have been seen, per card. */
    val readMarks: TextStore,
    /** What is waiting to send. Kept on disk so nothing is lost when the app closes offline. */
    val outbox: OutboxStorage,
    /** Builds a network engine. Each signed-in session gets its own. */
    val httpEngine: () -> HttpClientEngine,
    /** What to call this device on the dashboard, offered on the sign-in screen. */
    val deviceName: String,
    /** A folder for the image disk cache, or null for memory only. */
    val imageCacheDir: String?,
    /** Forgets this device's read marks and outbox, on sign out. */
    val clearLocalData: () -> Unit = {},
    /** The owner's own settings (light or dark), kept across sign-outs. */
    val settings: TextStore = MemoryTextStore(),
    /** Picks files to attach, or null where there is no picker yet. */
    val filePicker: FilePicker? = null,
    /** A phone's file browser, for any file, beside [filePicker]'s photo picker. Null where [filePicker] takes any file. */
    val documentPicker: FilePicker? = null,
    /** A phone's camera, for one photo, beside [filePicker]. Null where there is no camera to offer. */
    val cameraPicker: FilePicker? = null,
    /** Records voice notes for the composer's mic, or null where there is no mic. */
    val voiceInput: VoiceInput? = null,
    /** "Review voice notes before sending", where [voiceInput] records them. */
    val voiceReview: dev.wildware.agents.VoiceReviewSetting? = null,
    /** How loud audio clips play on this device. */
    val clipVolume: dev.wildware.agents.ClipVolumeSetting = dev.wildware.agents.ClipVolumeSetting(MemoryTextStore()),
    /** How the mic is worked here: a phone holds to talk, a computer clicks to start and stop. */
    val micStyle: dev.wildware.agents.app.feed.MicStyle = dev.wildware.agents.app.feed.MicStyle.Hold,
    /** The speech models [voiceInput] writes notes down with, on a computer; null where the system does it (phones). */
    val speechModels: dev.wildware.agents.app.feed.SpeechModels? = null,
    /** Fires when another process (the iPhone's share sheet, Siri, alert buttons) changed the outbox. */
    val outboxChanged: Flow<Unit> = emptyFlow(),
    /** Fires when the app comes back to the front after being away, so the live connection is renewed. */
    val foreground: Flow<Unit> = emptyFlow(),
    /** The feed as it last was, so the app opens onto it at once. Removed by [clearLocalData]. */
    val feedCache: TextStore = MemoryTextStore(),
    /** The cards folded away on this device (`CardFolds`). Removed by [clearLocalData]. */
    val cardFolds: TextStore = MemoryTextStore(),
    /** Where a post written on "All projects" goes: the project last posted to there, or last opened. */
    val postTarget: TextStore = MemoryTextStore(),
    /** Hands media to the system. Null uses the platform's own; tests pass a fake. */
    val media: MediaHandler? = null,
    /**
     * Whether the dashboard pushes this device its alerts (an iPhone). Otherwise the app raises
     * its own while it runs, which covers questions and replies only.
     */
    val pushAlerts: Boolean = false,
    /**
     * Whether sign-in may link to the website where hosted teams are made and paid for. False in the
     * iPhone and iPad app: App Store guideline 3.1.1 allows no link to buying outside the App Store.
     * False too in an Android copy from Google Play, whose payments policy is the same (StoreRules).
     */
    val linksToSignUp: Boolean = true,
    /**
     * Whether the app may link to buying the Team plan on the website ([Upsell]). True on desktop,
     * the web and an Android copy from anywhere but Google Play (StoreRules: Play allows selling only
     * through its own billing). In the iPhone and iPad app, only while the App Store storefront is the
     * United States: guidelines 3.1.1 and 3.1.3 allow such a link nowhere else. There Team is still
     * offered, bought through the App Store ([appStore]). It can change while the app runs.
     */
    val buyingLinks: kotlinx.coroutines.flow.StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(true),
    /** When each team last saw the "Get more with Team" popup, on this device ([UpsellMarks]). Kept across sign-outs. */
    val upsellMarks: TextStore = MemoryTextStore(),
    /** The emoji picked lately in the message box, offered first ([dev.wildware.agents.RecentEmoji]). Kept across sign-outs. */
    val recentEmoji: TextStore = MemoryTextStore(),
    /**
     * Buying Team inside the app with Apple's in-app purchase: the iPhone and iPad app only. There,
     * "Upgrade" opens the paywall on every storefront, and [buyingLinks] decides only whether it may
     * also point to the website. Null elsewhere, where "Upgrade" opens the billing site.
     */
    val appStore: AppStorePurchases? = null,
    /** A server this app can run itself ("This computer"), or null where it can't (phones). */
    val localServer: dev.wildware.agents.app.local.LocalServerHost? = null,
    /** "Send crash reports", in a build that sends them (`CrashReporting.start`); null in any other. */
    val crashReports: dev.wildware.agents.app.crash.CrashReportSetting? = null,
    /** The iPhone's Live Activities, for the settings sheet; null where there are none. */
    val liveActivities: LiveActivityStatus? = null,
    /**
     * The dashboard this app was served from (the web app), or null. Sign-in goes straight to its
     * password, and the session rides on a cookie the page can't read rather than a key the app keeps.
     */
    val homeServer: String? = null,
    /**
     * The system notifications the dashboard pushed this device (an iPhone's), for the session to
     * take down once the owner has dealt with them. Null where the app raises its own: those
     * platforms clear them alongside the code that raises them.
     */
    val notices: dev.wildware.agents.app.engine.SystemNotices? = null,
    /** The app's sounds, with the owner's switch for them. Silent where there is no player (tests, previews). */
    val sounds: dev.wildware.agents.app.sound.SoundBoard = dev.wildware.agents.app.sound.SoundBoard(null, MemoryTextStore()),
    /**
     * Whether the system notification the app raises for a notice makes the notice's sound itself
     * (Android's channels do), so the app doesn't play it as well.
     */
    val systemSounds: (dev.wildware.agents.app.desktop.DesktopNotice) -> Boolean = { false },
    /**
     * Every team this device is signed in to, keys and all ([TeamList]): somewhere as private as
     * [sessions]. In memory where nothing is kept (tests, previews).
     */
    val teamList: TextStore = MemoryTextStore(),
    /**
     * Each team's own files ([TeamFiles]) by its key. The empty key is the team the device had before
     * it knew about teams, whose files are the ones above. Null keeps every team's in memory.
     */
    private val teamFilesFor: ((String) -> TeamFiles)? = null,
    /** Whether the guided tour starts by itself on a first sign-in. The apps turn it on; tests and previews leave it off. */
    val guidedTour: Boolean = false,
) {
    private val memoryTeams = mutableMapOf<String, TeamFiles>()

    /** The files team [key] keeps on this device. */
    fun teamFiles(key: String): TeamFiles = teamFilesFor?.invoke(key) ?: memoryTeams.getOrPut(key) {
        if (key.isEmpty()) TeamFiles(readMarks, feedCache, cardFolds, postTarget, MemoryOutboxStorage(), clear = {}) else TeamFiles.inMemory()
    }



    companion object {
        /** Everything in memory: for tests and previews. */
        fun inMemory(
            engine: () -> HttpClientEngine,
            sessions: SessionStore = MemorySessionStore(),
            deviceName: String = "Test device",
            filePicker: FilePicker? = null,
            media: MediaHandler? = null,
            postTarget: TextStore = MemoryTextStore(),
            linksToSignUp: Boolean = true,
            guidedTour: Boolean = false,
            buyingLinks: kotlinx.coroutines.flow.StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(true),
            upsellMarks: TextStore = MemoryTextStore(),
            appStore: AppStorePurchases? = null,
        ) = AppPlatform(
            sessions, MemoryTextStore(), MemoryOutboxStorage(), engine, deviceName, imageCacheDir = null,
            filePicker = filePicker, media = media, postTarget = postTarget, linksToSignUp = linksToSignUp,
            guidedTour = guidedTour, buyingLinks = buyingLinks, upsellMarks = upsellMarks, appStore = appStore,
        )
    }
}

