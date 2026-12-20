package dev.surfloader.manager.network.dto

import kotlinx.datetime.Instant

data class Commit(
    val sha: String,
    val info: Info,
    val url: String,
    val author: User?
) {

    data class Info(
        val message: String,
        val committer: Committer
    )

    data class Committer(
        val date: Instant
    )

}
