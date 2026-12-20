package dev.surfloader.manager.network.service

import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.network.dto.Commit
import dev.surfloader.manager.network.dto.User
import kotlinx.datetime.Instant
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches the SurfLoader repository commit feed shown on Home. This mirrors
 * Revenge Manager's commit list without pulling in its Discord-specific
 * Ktor client/serialization stack.
 */
object GitHubService {
    private const val REPO = "maltsoup/SurfLoader"
    private const val COMMITS_URL = "https://api.github.com/repos/$REPO/commits?per_page=30"
    private const val TIMEOUT_MS = 15_000

    fun getCommits(): List<Commit> {
        val connection = (URL(COMMITS_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "${BuildConfig.MANAGER_NAME}/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("GitHub API returned HTTP $code")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONArray(body)
            val commits = ArrayList<Commit>(json.length())
            for (i in 0 until json.length()) {
                val item = json.getJSONObject(i)
                val info = item.getJSONObject("commit")
                val committer = info.getJSONObject("committer")
                val author = item.optJSONObject("author")?.let {
                    User(
                        username = it.optString("login", "ghost"),
                        avatar = it.optString("avatar_url", "https://github.com/ghost.png")
                    )
                }
                val date = runCatching {
                    Instant.parse(committer.getString("date"))
                }.getOrElse { Instant.fromEpochMilliseconds(0) }
                commits.add(
                    Commit(
                        sha = item.getString("sha"),
                        info = Commit.Info(
                            message = info.getString("message"),
                            committer = Commit.Committer(date = date)
                        ),
                        url = item.getString("html_url"),
                        author = author
                    )
                )
            }
            return commits
        } finally {
            connection.disconnect()
        }
    }
}
