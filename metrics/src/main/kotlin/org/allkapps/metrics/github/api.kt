package org.allkapps.metrics.github

import com.russhwolf.settings.Settings
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.auth.*
import io.ktor.client.plugins.auth.providers.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.allkapps.metrics.commands.KEY_GITHUB_DEFAULT
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private val githubJson = Json {
    prettyPrint = true
    isLenient = true
    ignoreUnknownKeys = true
}

fun createGitHubClient(): HttpClient {
    val token = Settings().getString(KEY_GITHUB_DEFAULT, "")
    return HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(githubJson)
        }

        install(Logging) {
            logger = Logger.DEFAULT
            level = LogLevel.NONE
        }

        // Large GraphQL queries and search pages can take well over OkHttp's 10s default.
        install(HttpTimeout) {
            connectTimeoutMillis = 30_000
            socketTimeoutMillis = 120_000
            requestTimeoutMillis = 300_000
        }

        // Retry timeouts, 5xx, and GitHub rate limiting (primary/secondary) with backoff.
        install(HttpRequestRetry) {
            maxRetries = 4
            retryOnExceptionIf { _, cause -> cause is HttpRequestTimeoutException || cause is java.io.IOException }
            retryIf { _, response ->
                response.status.value in 500..599 ||
                    response.status == HttpStatusCode.TooManyRequests ||
                    (response.status == HttpStatusCode.Forbidden && response.headers["Retry-After"] != null)
            }
            exponentialDelay(base = 2.0, maxDelayMs = 60_000, respectRetryAfterHeader = true)
        }

        install(Auth) {
            bearer {
                loadTokens {
                    BearerTokens(accessToken = token, refreshToken = "")
                }
            }
        }

        defaultRequest {
            url {
                protocol = URLProtocol.HTTPS
                host = "api.github.com"
                header(HttpHeaders.Accept, "application/vnd.github.v3+json")
            }
        }
    }
}

class GitHubApi {
    val client = createGitHubClient()

    fun close() {
        client.close()
    }

    suspend fun ratelimit(): String {
        return client.get("/rate_limit").body<String>()
    }

    @Serializable
    data class GraphQLRequest(val query: String)

    @Serializable
    data class GraphQLError(
        val message: String = "",
        val type: String? = null
    )

    @Serializable
    data class GraphQLResponse<T>(
        val data: T? = null,
        val errors: List<GraphQLError>? = null
    )

    private fun parseRepoUrlRegex(url: String): Pair<String, String> {
        val parts = url.removePrefix("https://api.github.com/").split("/")
        return Pair(parts[1], parts[2])
    }

    // Limits concurrent GraphQL requests so a large window doesn't trip secondary rate limits or timeouts.
    private val graphqlPermits = Semaphore(4)

    suspend fun prDetails(
        prs: List<GitHubIssue>,
        includeReviews: Boolean = false,
        includeComments: Boolean = false,
        includeBodies: Boolean = true
    ): List<GraphQLResponse<Map<String, Map<String, GraphQLPullRequestNode?>>>> = coroutineScope {
        prs.groupBy { it.repositoryUrl }.flatMap { (repoUrl, repoPrs) ->
            val (org, repoName) = parseRepoUrlRegex(repoUrl)
            repoPrs.chunked(PR_DETAIL_BATCH_SIZE).map { batch ->
                async {
                    graphqlPermits.withPermit {
                        fetchRepoPrDetails(org, repoName, batch, includeReviews, includeComments, includeBodies)
                    }
                }
            }
        }.awaitAll().flatten()
    }

    private suspend fun fetchRepoPrDetails(
        org: String,
        repoName: String,
        prs: List<GitHubIssue>,
        includeReviews: Boolean,
        includeComments: Boolean,
        includeBodies: Boolean
    ): List<GraphQLResponse<Map<String, Map<String, GraphQLPullRequestNode?>>>> {
        val prQueries = prs.mapIndexed { index, pr ->
            "pullRequest${index + 1}: pullRequest(number: ${pr.number}) { number additions deletions changedFiles totalCommentsCount title author { login } url ${if (includeComments) comments(includeBodies) else ""} ${if (includeComments) reviewThreads(includeBodies) else ""} ${if (includeReviews) reviews(includeBodies) else ""} }"
        }.joinToString("\n")
        val query = "query { repo1: repository(owner:\"$org\", name: \"$repoName\") { \n $prQueries \n} }"

        var rateLimitAttempts = 0
        var transientAttempts = 0
        while (true) {
            val response = client.post("/graphql") {
                contentType(ContentType.Application.Json)
                setBody(GraphQLRequest(query))
            }
            val body = response.bodyAsText()
            if (response.status.isSuccess()) {
                val parsed = runCatching {
                    githubJson.decodeFromString<GraphQLResponse<Map<String, Map<String, GraphQLPullRequestNode?>>>>(body)
                }.getOrNull()

                if (parsed == null) {
                    if (prs.size > 1) {
                        val half = prs.size / 2
                        return fetchRepoPrDetails(org, repoName, prs.take(half), includeReviews, includeComments, includeBodies) +
                            fetchRepoPrDetails(org, repoName, prs.drop(half), includeReviews, includeComments, includeBodies)
                    }
                    if (transientAttempts < 3) {
                        transientAttempts++
                        delay(5_000L * transientAttempts)
                        continue
                    }
                    error("PR details returned non-JSON response for $org/$repoName PRs ${prs.map { it.number }}: ${response.status} ${body.take(500)}")
                }

                val errors = parsed.errors.orEmpty()
                val graphqlRateLimited = errors.any {
                    it.type.equals("RATE_LIMITED", ignoreCase = true) ||
                        it.message.contains("rate limit", ignoreCase = true)
                }
                if (graphqlRateLimited && rateLimitAttempts < 5) {
                    rateLimitAttempts++
                    delay(rateLimitWaitMillis(response))
                    continue
                }

                val hasTransientGraphqlError = errors.any {
                    it.message.contains("timeout", ignoreCase = true) ||
                        it.message.contains("something went wrong", ignoreCase = true)
                }
                if (parsed.data == null || hasTransientGraphqlError) {
                    if (prs.size > 1) {
                        val half = prs.size / 2
                        return fetchRepoPrDetails(org, repoName, prs.take(half), includeReviews, includeComments, includeBodies) +
                            fetchRepoPrDetails(org, repoName, prs.drop(half), includeReviews, includeComments, includeBodies)
                    }
                    if (parsed.data == null && transientAttempts < 3) {
                        transientAttempts++
                        delay(5_000L * transientAttempts)
                        continue
                    }
                    if (parsed.data == null) {
                        error("PR details GraphQL error for $org/$repoName PRs ${prs.map { it.number }}: ${errors.joinToString { it.message }.ifBlank { body.take(500) }}")
                    }
                }

                if (response.headers["x-ratelimit-remaining"] == "0") delay(rateLimitWaitMillis(response))
                return listOf(parsed)
            }
            val rateLimited = (response.status == HttpStatusCode.Forbidden || response.status == HttpStatusCode.TooManyRequests) &&
                (response.headers["x-ratelimit-remaining"] == "0" || body.contains("rate limit", ignoreCase = true))
            if (rateLimited && rateLimitAttempts < 5) {
                rateLimitAttempts++
                delay(rateLimitWaitMillis(response))
                continue
            }
            // GitHub's GraphQL API returns 502 when a query is too expensive to finish in time, so retry in smaller pieces.
            if (response.status.value in 500..599) {
                if (prs.size > 1) {
                    val half = prs.size / 2
                    return fetchRepoPrDetails(org, repoName, prs.take(half), includeReviews, includeComments, includeBodies) +
                        fetchRepoPrDetails(org, repoName, prs.drop(half), includeReviews, includeComments, includeBodies)
                }
                if (transientAttempts < 3) {
                    transientAttempts++
                    delay(5_000L * transientAttempts)
                    continue
                }
            }
            error("PR details request failed for $org/$repoName PRs ${prs.map { it.number }}: ${response.status} ${body.take(500)}")
        }
    }

    suspend fun searchPRs(
        org: String?,
        team: String? = null,
        author: String? = null,
        startDate: LocalDate? = null,
        page: Int = 1,
        perPage: Int = 100,
        mergedOnly: Boolean = false,
        endDate: LocalDate? = null,
        repo: String? = null,
        skipUsers: Set<String> = emptySet()
    ): HttpResponse {
        val normalizedSkipped = skipUsers.map { it.lowercase() }.toSet()
        val queryTerms = mutableListOf<String>().apply {
            add("is:pr")
            if (org != null && repo == null) {
                add("org:$org")
            }
            if (repo != null) {
                add("repo:$org/$repo")
            }
            if (team != null && org != null && author == null) {
                val teamMembers = getTeamMembers(org, team)
                    .filterNot { it.login.lowercase() in normalizedSkipped }
                teamMembers.forEach {
                    add("author:${it.login}")
                }
            }
            if (author != null) {
                add("author:$author")
            }
            if (team == null && author == null) {
                normalizedSkipped.forEach { skipped ->
                    add("-author:$skipped")
                }
            }

            val createdOrMerged = if (mergedOnly) "merged" else "created"
            if (startDate != null && endDate != null) {
                add("$createdOrMerged:$startDate..$endDate")
            } else if (startDate != null) {
                add("$createdOrMerged:$startDate..*")
            } else if (endDate != null) {
                add("$createdOrMerged:<$endDate")
            }
            if (mergedOnly) {
                add("is:merged")
            }
        }
        return client.get("/search/issues") {
            url {
                parameters.apply {
                    append("q", queryTerms.joinToString(" "))
                    // Default "best match" ordering isn't stable between pages, which drops and duplicates results.
                    append("sort", "created")
                    append("order", "asc")
                    append("page", page.toString())
                    append("per_page", perPage.toString())
                }
            }
        }
    }

    /**
     * Search results are capped at 1000 per query, so a wide window is bisected by creation date
     * until every slice fits, then each slice is paged through and the results are merged.
     */
    suspend fun searchAllPRs(
        org: String?,
        team: String? = null,
        author: String? = null,
        startDate: LocalDate,
        endDate: LocalDate,
        perPage: Int = 100,
        mergedOnly: Boolean = false,
        repo: String? = null,
        skipUsers: Set<String> = emptySet()
    ): List<GitHubIssue> {
        val normalizedSkipped = skipUsers.map { it.lowercase() }.toSet()
        if (author != null && author.lowercase() in normalizedSkipped) {
            return emptyList()
        }
        if (team != null && org != null && author == null) {
            val remainingMembers = getTeamMembers(org, team)
                .filterNot { it.login.lowercase() in normalizedSkipped }
            if (remainingMembers.isEmpty()) {
                return emptyList()
            }
        }

        val results = LinkedHashMap<String, GitHubIssue>()
        var expected = 0

        suspend fun fetchPage(start: LocalDate, end: LocalDate, page: Int): GithubIssueSearch {
            var incompleteAttempts = 0
            var rateLimitAttempts = 0
            while (true) {
                val response = searchPRs(
                    org,
                    team = team,
                    author = author,
                    startDate = start,
                    endDate = end,
                    page = page,
                    perPage = perPage,
                    mergedOnly = mergedOnly,
                    repo = repo,
                    skipUsers = skipUsers
                )
                // Error bodies would otherwise deserialize into an empty result and silently drop the page.
                if (!response.status.isSuccess()) {
                    val body = response.bodyAsText()
                    val rateLimited = (response.status == HttpStatusCode.Forbidden || response.status == HttpStatusCode.TooManyRequests) &&
                        (response.headers["x-ratelimit-remaining"] == "0" || body.contains("rate limit", ignoreCase = true))
                    if (rateLimited && rateLimitAttempts < 5) {
                        rateLimitAttempts++
                        delay(rateLimitWaitMillis(response))
                        continue
                    }
                    error("PR search failed for ${team ?: author ?: org} ($start..$end page $page): ${response.status} $body")
                }
                val result = response.body<GithubIssueSearch>()
                if (response.headers["x-ratelimit-remaining"] == "0") {
                    delay(rateLimitWaitMillis(response))
                }
                if (!result.incompleteResults || incompleteAttempts >= 2) return result
                incompleteAttempts++
                delay(5_000L * incompleteAttempts)
            }
        }

        suspend fun searchRange(start: LocalDate, end: LocalDate) {
            val first = fetchPage(start, end, 1)
            if (first.totalCount > SEARCH_RESULT_CAP) {
                if (start < end) {
                    val mid = start.plus(start.daysUntil(end) / 2, DateTimeUnit.DAY)
                    searchRange(start, mid)
                    searchRange(mid.plus(1, DateTimeUnit.DAY), end)
                    return
                }
                System.err.println("WARNING: ${first.totalCount} PRs created on $start exceeds the search cap of $SEARCH_RESULT_CAP; results for this day are truncated")
            }
            expected += minOf(first.totalCount, SEARCH_RESULT_CAP)
            first.items.forEach { results[it.htmlUrl] = it }
            val pages = (minOf(first.totalCount, SEARCH_RESULT_CAP) + perPage - 1) / perPage
            for (page in 2..pages) {
                fetchPage(start, end, page).items.forEach { results[it.htmlUrl] = it }
            }
        }

        searchRange(startDate, endDate)
        // New PRs created mid-run only add to the end, so fewer results than GitHub reported means pages were dropped.
        check(results.size >= expected * 0.99) {
            "PR search returned ${results.size} of $expected results for ${team ?: author ?: org} ($startDate..$endDate)"
        }
        return results.values.toList()
    }

    private fun rateLimitWaitMillis(response: HttpResponse): Long {
        response.headers["Retry-After"]?.toLongOrNull()?.let { return it * 1000 }
        val reset = response.headers["x-ratelimit-reset"]?.toLongOrNull() ?: return 60_000
        return ((reset * 1000 - System.currentTimeMillis()) + 1_000).coerceIn(1_000, 120_000)
    }

    private val teamMembersCache = mutableMapOf<String, List<User>>()

    // Cached because searchPRs is called once per page/date slice; paginated so teams over 30 members aren't cut off.
    suspend fun getTeamMembers(org: String, team: String): List<User> {
        return teamMembersCache.getOrPut("$org/$team") {
            val members = mutableListOf<User>()
            var page = 1
            while (true) {
                val batch = client.get("/orgs/$org/teams/$team/members") {
                    url {
                        parameters.append("per_page", "100")
                        parameters.append("page", page.toString())
                    }
                }.body<List<User>>()
                members.addAll(batch)
                if (batch.size < 100) break
                page++
            }
            members
        }
    }

    suspend fun getRepos(org: String): List<Repository> {
        return client.get("/orgs/$org/repos") {
            url {
                parameters.append("sort", "updated")
            }
        }.body()
    }

    suspend fun getCommitsForRepo(org: String, repo: String, since: LocalDate): List<Commit> {
        return client.get("/repos/$org/$repo/commits") {
            url {
                parameters.append("since", since.toString())
            }
        }.body()
    }

    companion object {
        private const val SEARCH_RESULT_CAP = 1000
        private const val PR_DETAIL_BATCH_SIZE = 10

        internal fun comments(includeBody: Boolean = true) = """
            comments(first: 100) {
        nodes {
          author {
            login
          }
          ${if (includeBody) "body" else ""}
          createdAt
        }
      }
        """.trimIndent()

        internal fun reviews(includeBody: Boolean = true) = """
            reviews(first: 100) {
        nodes {
          author {
            login
          }
          ${if (includeBody) "body" else ""}
          state
          createdAt
        }
      }
        """.trimIndent()

        internal fun reviewThreads(includeBody: Boolean = true) = """
            reviewThreads(first: 20) {
        nodes {
              comments(first: 10) {
                nodes {
                  author {
                    login
                  }
                  ${if (includeBody) "id\nbody\nbodyText" else ""}
                  createdAt
                }
              }
            }
      }
        """.trimIndent()
    }
}
