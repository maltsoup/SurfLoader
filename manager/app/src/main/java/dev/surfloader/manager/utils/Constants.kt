package dev.surfloader.manager.utils

import dev.surfloader.manager.BuildConfig

/**
 * Credits inherited from Revenge Manager (the upstream project this manager is
 * forked from) plus fork-specific helpers.
 */
object Constants {
    val TEAM_MEMBERS = listOf(
        TeamMember("Palm", "Lead developer (Revenge Manager)", "palmdevs"),
        TeamMember("oSumAtrIX", "Developer (Revenge Manager)", "osumatrix"),
        TeamMember("Nexpid", "Developer (Revenge Manager)", "nexpid"),
    )

    val SPECIAL_THANKS = listOf(
        TeamMember("Pylix", "Past developer of Bunny", "pylixonly"),
        TeamMember("Fiery", "Past developer of the iOS tweak", "FieryFlames"),
        TeamMember("Maisy", "Past developer of Vendetta", "maisymoe"),
        TeamMember("Wing", "Past developer of Manager", "wingio"),
        TeamMember("Kasi", "Past developer of the Xposed Module", "redstonekasi"),
        TeamMember("rushii", "Developer of the installer, zip library, and portions of patching", "rushiiMachine"),
        TeamMember("Xinto", "Developer of the preference manager", "X1nto"),
    )
}

object Intents {

    object Actions {
        const val INSTALL = "${BuildConfig.APPLICATION_ID}.intents.actions.INSTALL"
    }

    object Extras {
        const val VERSION = "${BuildConfig.APPLICATION_ID}.intents.extras.VERSION"
    }
}

object Channels {
    const val UPDATE = "${BuildConfig.APPLICATION_ID}.notifications.UPDATE"
}

data class TeamMember(
    val name: String,
    val role: String,
    val username: String = name,
)
