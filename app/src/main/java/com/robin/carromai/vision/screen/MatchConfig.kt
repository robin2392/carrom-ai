package com.robin.carromai.vision.screen

import android.content.Context
import com.robin.carromai.vision.objects.DiscOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * The match's **manual** coin configuration: the player telling CarromAI which coins are theirs.
 *
 * ### Two ways to say it, one authority
 * The primary interface is the written coin description ([PlayerCoinProfile]) - "white and green" -
 * optionally backed by visual samples pinned from a captured frame. The older
 * [PuckColour.BRIGHTER_GROUP] / [PuckColour.DARKER_GROUP] answer is kept because it is a valid way to
 * say "the brighter of the two groups", but it is no longer the panel's main control.
 *
 * A manual setting is authoritative: it is used *instead of* the HUD reading, never merged with it, and
 * an uncertain HUD classification can never override it.
 */
internal data class ManualColors(
    val user: PuckColour = PuckColour.UNKNOWN,
    val opponent: PuckColour = PuckColour.UNKNOWN,
) {

    /** True when the player has configured at least one side. */
    val active: Boolean
        get() = user != PuckColour.UNKNOWN || opponent != PuckColour.UNKNOWN

    /** True when both sides are configured with different groups - a complete answer. */
    val complete: Boolean
        get() = user != PuckColour.UNKNOWN &&
            opponent != PuckColour.UNKNOWN &&
            user != opponent

    fun describe(): String = String.format(
        Locale.ROOT,
        "manual user=%s opponent=%s",
        user.label(),
        opponent.label(),
    )
}

/**
 * Process-wide, persisted match configuration.
 *
 * It lives outside any UI so the floating panel, the app screen and the vision pipeline all read the
 * same value: the pipeline consults it per frame, and the panel is just a view of it. Every change is
 * written straight to `SharedPreferences`, so closing the bubble, the app or the whole process keeps
 * the player's answer.
 */
internal object MatchConfig {

    private const val PREFS = "carromai_match_config"
    private const val KEY_USER = "manual_user_colour"
    private const val KEY_OPPONENT = "manual_opponent_colour"
    private const val KEY_MY_DESCRIPTION = "profile_my_description"
    private const val KEY_OPPONENT_DESCRIPTION = "profile_opponent_description"
    private const val KEY_MY_SAMPLES = "profile_my_samples"
    private const val KEY_OPPONENT_SAMPLES = "profile_opponent_samples"
    private const val KEY_PROFILE_VERSION = "profile_version"

    /** Descriptions are hints, not paragraphs: a long string only slows the panel down. */
    private const val MAX_DESCRIPTION = 80

    private var appContext: Context? = null

    private val state = MutableStateFlow(ManualColors())

    /** The current legacy group answer; read once per frame by the pipeline. */
    val colors: StateFlow<ManualColors> = state.asStateFlow()

    private val profileState = MutableStateFlow(PlayerCoinProfile())

    /** The player's written descriptions and pinned samples; read once per frame. */
    val profile: StateFlow<PlayerCoinProfile> = profileState.asStateFlow()

    /** Loads the saved configuration once. Safe to call from every entry point. */
    fun attach(context: Context) {
        if (appContext != null) return
        val application = context.applicationContext ?: return
        appContext = application
        val prefs = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        state.value = ManualColors(
            user = parse(prefs.getString(KEY_USER, null)),
            opponent = parse(prefs.getString(KEY_OPPONENT, null)),
        )
        profileState.value = PlayerCoinProfile(
            myDescription = prefs.getString(KEY_MY_DESCRIPTION, null).orEmpty(),
            opponentDescription = prefs.getString(KEY_OPPONENT_DESCRIPTION, null).orEmpty(),
            mySamples = decodeSamples(prefs.getString(KEY_MY_SAMPLES, null)),
            opponentSamples = decodeSamples(prefs.getString(KEY_OPPONENT_SAMPLES, null)),
            version = prefs.getInt(KEY_PROFILE_VERSION, 0),
        )
    }

    fun setUser(colour: PuckColour) {
        update { it.copy(user = sanitize(colour)) }
    }

    fun setOpponent(colour: PuckColour) {
        update { it.copy(opponent = sanitize(colour)) }
    }

    /** Back to automatic (HUD icon) ownership for the legacy group answer. */
    fun clear() {
        update { ManualColors() }
    }

    // --- Written coin descriptions -------------------------------------------------------------

    fun setMyDescription(text: String) {
        updateProfile { it.copy(myDescription = clean(text)) }
    }

    fun setOpponentDescription(text: String) {
        updateProfile { it.copy(opponentDescription = clean(text)) }
    }

    /** Pins one disc's measured colour signature to a player, as user-confirmed evidence. */
    fun addSample(owner: DiscOwner, sample: VisualSample) {
        if (owner != DiscOwner.MINE && owner != DiscOwner.OPPONENT) return
        updateProfile { current ->
            val target = if (owner == DiscOwner.MINE) current.mySamples else current.opponentSamples
            // The same colour signature pinned twice is one sample, not two.
            val merged = (target.filterNot { it.encode() == sample.encode() } + sample).takeLast(MAX_SAMPLES)
            if (owner == DiscOwner.MINE) {
                current.copy(mySamples = merged)
            } else {
                current.copy(opponentSamples = merged)
            }
        }
    }

    /** Removes every description and sample: classification returns to the HUD puck icons. */
    fun clearProfile() {
        updateProfile {
            PlayerCoinProfile(
                myDescription = "",
                opponentDescription = "",
                resetToken = it.resetToken + 1,
            )
        }
    }

    private fun update(transform: (ManualColors) -> ManualColors) {
        val next = transform(state.value)
        state.value = next
        val prefs = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
        prefs.edit()
            .putString(KEY_USER, next.user.name)
            .putString(KEY_OPPONENT, next.opponent.name)
            .apply()
    }

    private fun updateProfile(transform: (PlayerCoinProfile) -> PlayerCoinProfile) {
        val current = profileState.value
        val transformed = transform(current)
        val next = transformed.copy(version = current.version + 1)
        profileState.value = next
        val prefs = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
        prefs.edit()
            .putString(KEY_MY_DESCRIPTION, next.myDescription)
            .putString(KEY_OPPONENT_DESCRIPTION, next.opponentDescription)
            .putString(KEY_MY_SAMPLES, next.mySamples.joinToString("|") { it.encode() })
            .putString(KEY_OPPONENT_SAMPLES, next.opponentSamples.joinToString("|") { it.encode() })
            .putInt(KEY_PROFILE_VERSION, next.version)
            .apply()
    }

    /** Only the two coin groups are selectable; the queen is never a player's colour. */
    private fun sanitize(colour: PuckColour): PuckColour = when (colour) {
        PuckColour.BRIGHTER_GROUP, PuckColour.DARKER_GROUP, PuckColour.UNKNOWN -> colour
        PuckColour.QUEEN -> PuckColour.UNKNOWN
    }

    private fun parse(value: String?): PuckColour = when (value) {
        PuckColour.BRIGHTER_GROUP.name -> PuckColour.BRIGHTER_GROUP
        PuckColour.DARKER_GROUP.name -> PuckColour.DARKER_GROUP
        else -> PuckColour.UNKNOWN
    }

    private fun clean(text: String): String = text.trim().take(MAX_DESCRIPTION)

    private fun decodeSamples(text: String?): List<VisualSample> {
        if (text.isNullOrBlank()) return emptyList()
        return text.split('|').mapNotNull { VisualSample.decode(it) }
    }

    /** One sample per visible coin is plenty; a full board is 20 discs. */
    private const val MAX_SAMPLES = 6
}
