package org.allkapps.metrics.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.split
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.semconv.ServiceAttributes
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.*
import org.allkapps.metrics.github.GitHubApi
import org.allkapps.metrics.cursor.CursorApi
import org.allkapps.metrics.cursor.UserUsageStats
import org.allkapps.metrics.cursor.UserSpendStats
import org.allkapps.metrics.builderio.BuilderApi
import org.allkapps.metrics.builderio.UserBuilderStats
import org.allkapps.metrics.claude.ClaudeApi
import org.allkapps.metrics.claude.ClaudeEnterpriseApi
import org.allkapps.metrics.claude.ClaudeUserStats
import org.allkapps.metrics.claude.getConsolidatedUserStats
import java.util.concurrent.TimeUnit

class CollectMetrics : CliktCommand(help = "Collect engineering metrics and push to Grafana Alloy") {

    // Allow overriding the Alloy endpoint if needed
    private val alloyEndpoint by option("--alloy-url", help = "URL of Grafana Alloy OTLP receiver")

    private val dryRun by option("--dry-run", help = "Collect metrics without sending to Alloy (for testing)")
        .flag(default = false)

    private val org by option("--org", help = "GitHub organization to collect metrics for")
        .default("builderio")

    private val teams by option("--team", help = "GitHub teams to collect metrics for (can specify multiple)")
        .multiple()

    private val skipUserOption by option("--skip-user", help = "GitHub usernames to skip (comma-separated or repeatable)")
        .multiple()

    private val daysOption by option("--days", help = "Lookback window(s) in days, comma-separated or repeatable (e.g. 30,14)")
        .multiple(default = listOf("30"))

    private val dayWindows: List<Int> by lazy {
        daysOption
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { value ->
                value.toIntOrNull()?.takeIf { it > 0 }
                    ?: throw IllegalArgumentException("Invalid --days value '$value': must be a positive integer")
            }
            .distinct()
            .sortedDescending()
            .ifEmpty { listOf(30) }
    }

    private val skippedUsers: Set<String> by lazy {
        skipUserOption
            .flatMap { it.split(",") }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private val providers by option(
        "--providers",
        help = "Comma-separated list of providers to collect from. " +
               "Available: github, cursor, builder, claude. Defaults to all."
    ).split(",").default(listOf("github","cursor","builder","claude"))

    private fun shouldCollect(provider: String) = provider in providers

    override fun run() {
        if (dryRun) {
            echo("=== DRY RUN MODE - No metrics will be sent to Alloy ===")
        } else {
            if (alloyEndpoint == null) {
                throw IllegalArgumentException("--alloy-url is required when not in dry-run mode")
            }
            echo("Initializing OpenTelemetry...")
        }

        echo("Active providers: ${providers.sorted().joinToString(", ")}")
        echo("Lookback windows (days): ${dayWindows.joinToString(", ")}")
        if (skippedUsers.isNotEmpty()) {
            echo("Skipping GitHub users: ${skippedUsers.sorted().joinToString(", ")}")
        }

        // 1. Setup the OTLP Exporter (HTTP or gRPC) - skip in dry-run mode
        val sdkMeterProvider = if (!dryRun) {
            val exporter = OtlpHttpMetricExporter.builder()
                .setEndpoint(alloyEndpoint!!)
                .build()

            // 2. Setup the Provider
            val resource = Resource.getDefault().toBuilder()
                .put(ServiceAttributes.SERVICE_NAME, "engineering-metrics")
                .put(ServiceAttributes.SERVICE_VERSION, "1.0.0")
                .build()

            val metricReader = PeriodicMetricReader.builder(exporter)
                .setInterval(5, TimeUnit.SECONDS)
                .build()

            SdkMeterProvider.builder()
                .registerMetricReader(metricReader)
                .setResource(resource)
                .build()
        } else {
            null
        }

        val meter: Meter? = sdkMeterProvider?.get("engineering.metrics")

        var failed = false
        fun runProvider(label: String, block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                echo("Error collecting $label metrics: ${e.message}")
                e.printStackTrace()
                failed = true
            }
        }

        try {
            // 3. Collect metrics from different sources
            if (shouldCollect("github")) {
                echo("Collecting GitHub metrics...")
                runProvider("GitHub") { collectGithubMetrics(meter) }
            }

            if (shouldCollect("cursor")) {
                echo("Collecting Cursor metrics...")
                runProvider("Cursor") { collectCursorMetrics(meter) }
            }

            if (shouldCollect("builder")) {
                echo("Collecting Builder.io Fusion metrics...")
                runProvider("Builder.io Fusion") { collectBuilderMetrics(meter) }
            }

            if (shouldCollect("claude")) {
                echo("Collecting Claude usage metrics...")
                runProvider("Claude") { collectClaudeMetrics(meter) }
            }

            if (!failed) {
                echo("All metrics collected successfully.")
            }
        } finally {
            // 4. Force Flush / Shutdown - skip in dry-run mode
            if (!dryRun && sdkMeterProvider != null) {
                echo("Flushing metrics to Alloy...")
                sdkMeterProvider.shutdown().join(10, TimeUnit.SECONDS)
            }
            echo("Done.")
        }
        if (failed) throw ProgramResult(1)
    }

    private fun collectGithubMetrics(meter: Meter?) {
        val githubApi = GitHubApi()

        try {
            runBlocking {
                val maxDays = dayWindows.max()
                // Fetch once for the widest window, then slice shorter windows locally to avoid duplicate GitHub calls.
                val maxWindowPrs = loadPrsForAllTeams(githubApi, maxDays)

                echo("Loaded PRs for ${maxWindowPrs.size} unique users (${maxDays}d window)")

                val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
                val prsByWindow = dayWindows.associateWith { windowDays ->
                    if (windowDays == maxDays) {
                        maxWindowPrs
                    } else {
                        val cutoff = today.minus(windowDays, DateTimeUnit.DAY)
                        maxWindowPrs.mapNotNull { userPrs ->
                            val filtered = userPrs.prs.filter { pr ->
                                pr.createdAt.toLocalDateTime(TimeZone.UTC).date >= cutoff
                            }
                            if (filtered.isEmpty()) null else UserPrs(userPrs.user, filtered)
                        }
                    }
                }

                if (dryRun) {
                    prsByWindow.forEach { (windowDays, windowPrs) ->
                        echo("\n=== GitHub Metrics (${windowDays}d window) ===")
                        printGithubStats(windowPrs)
                    }
                } else {
                    publishPRActivityMetrics(meter!!, prsByWindow)
                    publishReviewMetrics(meter, prsByWindow)
                }
            }
        } finally {
            githubApi.close()
        }
    }

    private suspend fun loadPrsForAllTeams(githubApi: GitHubApi, lookbackDays: Int): List<UserPrs> {
        if (teams.isEmpty()) {
            echo("Processing entire organization")
            return Github.GithubPRCommand.loadPrsInternal(
                githubApi = githubApi,
                org = org,
                team = null,
                author = null,
                days = lookbackDays,
                filterForOrg = true,
                fullDetails = true,
                fetchReviewsInDetail = true,
                fetchCommentsInDetail = true,
                includeBodies = false,
                skipUsers = skippedUsers
            )
        }

        echo("Processing teams: ${teams.joinToString(", ")}")
        val allPrsByUser = mutableMapOf<String, MutableList<org.allkapps.metrics.github.GitHubIssue>>()

        teams.forEach { team ->
            echo("Loading PRs for team: $team")
            val teamUserPrs = Github.GithubPRCommand.loadPrsInternal(
                githubApi = githubApi,
                org = org,
                team = team,
                author = null,
                days = lookbackDays,
                filterForOrg = true,
                fullDetails = true,
                fetchReviewsInDetail = true,
                fetchCommentsInDetail = true,
                includeBodies = false,
                skipUsers = skippedUsers
            )

            teamUserPrs.forEach { userPr ->
                val userLogin = userPr.user.login
                val existingPrs = allPrsByUser.getOrPut(userLogin) { mutableListOf() }

                userPr.prs.forEach { pr ->
                    if (!existingPrs.any { it.number == pr.number && it.repositoryUrl == pr.repositoryUrl }) {
                        existingPrs.add(pr)
                    }
                }
            }
        }

        return allPrsByUser.map { (_, prs) ->
            UserPrs(prs.first().user, prs)
        }
    }

    private fun publishPRActivityMetrics(meter: Meter, prsByWindow: Map<Int, List<UserPrs>>) {
        val statsByWindow = prsByWindow.mapValues { (_, userPrs) -> Stats.computeActivityStats(userPrs) }

        fun recordPerWindow(
            name: String,
            description: String,
            unit: String,
            valueOf: (Stats.ActivityStats) -> Double
        ) {
            meter.gaugeBuilder(name)
                .setDescription(description)
                .setUnit(unit)
                .buildWithCallback { result ->
                    statsByWindow.forEach { (windowDays, stats) ->
                        stats.forEach { stat ->
                            result.record(
                                valueOf(stat),
                                Attributes.builder()
                                    .put("user", stat.user.login)
                                    .put("days", windowDays.toString())
                                    .build()
                            )
                        }
                    }
                }
        }

        recordPerWindow("engmetrics_github_prs_total", "Total number of PRs by user", "{pr}") { it.total.toDouble() }
        recordPerWindow("engmetrics_github_prs_open", "Number of open PRs by user", "{pr}") { it.open.toDouble() }
        recordPerWindow("engmetrics_github_prs_merged", "Number of merged PRs by user", "{pr}") { it.merged.toDouble() }
        recordPerWindow("engmetrics_github_prs_avg_days_open", "Average days PRs are open by user", "d") { it.avgDaysOpen.toDoubleOrNull() ?: 0.0 }
        recordPerWindow("engmetrics_github_prs_median_days_open", "Median days PRs are open by user", "d") { it.medianDaysOpen.toDoubleOrNull() ?: 0.0 }
        recordPerWindow("engmetrics_github_prs_comments", "Total comments on PRs by user", "{comment}") { it.comments.toDouble() }
        recordPerWindow("engmetrics_github_prs_lines_added", "Total lines added in PRs by user", "{line}") { it.additions.toDouble() }
        recordPerWindow("engmetrics_github_prs_lines_deleted", "Total lines deleted in PRs by user", "{line}") { it.subtractions.toDouble() }
        recordPerWindow("engmetrics_github_prs_files_changed", "Total files changed in PRs by user", "{file}") { it.filesChanged.toDouble() }

        statsByWindow.forEach { (windowDays, stats) ->
            echo("Published PR activity metrics for ${stats.size} users (${windowDays}d)")
        }
    }

    private fun publishReviewMetrics(meter: Meter, prsByWindow: Map<Int, List<UserPrs>>) {
        val reviewStatsByWindow = prsByWindow.mapValues { (_, userPrs) ->
            Stats.computeReviewStatsForTeam(userPrs, skippedUsers)
        }

        fun recordPerWindow(
            name: String,
            description: String,
            unit: String,
            valueOf: (Stats.ReviewStats) -> Double
        ) {
            meter.gaugeBuilder(name)
                .setDescription(description)
                .setUnit(unit)
                .buildWithCallback { result ->
                    reviewStatsByWindow.forEach { (windowDays, reviewStats) ->
                        reviewStats.forEach { stat ->
                            result.record(
                                valueOf(stat),
                                Attributes.builder()
                                    .put("user", stat.user.login)
                                    .put("days", windowDays.toString())
                                    .build()
                            )
                        }
                    }
                }
        }

        recordPerWindow("engmetrics_github_reviews_prs_reviewed", "Number of PRs reviewed by user", "{pr}") { it.prsReviewed.toDouble() }
        recordPerWindow("engmetrics_github_reviews_comments_left", "Number of review comments left by user", "{comment}") { it.commentsLeft.toDouble() }
        recordPerWindow("engmetrics_github_reviews_prs_approved", "Number of PRs approved by user", "{pr}") { it.prsApproved.toDouble() }
        recordPerWindow("engmetrics_github_reviews_changes_requested", "Number of PRs where changes were requested by user", "{pr}") { it.prsRequestedChanges.toDouble() }

        reviewStatsByWindow.forEach { (windowDays, reviewStats) ->
            echo("Published review metrics for ${reviewStats.size} reviewers (${windowDays}d)")
        }
    }

    private fun collectCursorMetrics(meter: Meter?) {
        val cursorApi = CursorApi()

        try {
            runBlocking {
                val endDate = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
                val usageByWindow = dayWindows.associateWith { windowDays ->
                    val since = endDate.minus(windowDays, DateTimeUnit.DAY)
                    echo("Fetching Cursor usage data from $since to $endDate...")

                    val response = cursorApi.getDailyUsage(
                        startDate = since,
                        endDate = endDate
                    )

                    echo("Received ${response.data.size} daily usage records (${windowDays}d)")

                    val userDataMap = mutableMapOf<String, MutableList<org.allkapps.metrics.cursor.DailyUsageData>>()
                    response.data.forEach { dailyData ->
                        userDataMap.getOrPut(dailyData.email) { mutableListOf() }.add(dailyData)
                    }

                    userDataMap.map { (email, dailyDataList) ->
                        val activeDays = dailyDataList.count { it.isActive }
                        val totalAccepts = dailyDataList.sumOf { it.totalAccepts }
                        val totalRejects = dailyDataList.sumOf { it.totalRejects }
                        val totalApplies = dailyDataList.sumOf { it.totalApplies }
                        val acceptanceRate = if (totalApplies > 0) (totalAccepts.toDouble() / totalApplies.toDouble()) * 100 else 0.0

                        val totalTabsShown = dailyDataList.sumOf { it.totalTabsShown }
                        val totalTabsAccepted = dailyDataList.sumOf { it.totalTabsAccepted }
                        val tabAcceptanceRate = if (totalTabsShown > 0) (totalTabsAccepted.toDouble() / totalTabsShown.toDouble()) * 100 else 0.0

                        val mostCommonModel = dailyDataList.groupBy { it.mostUsedModel }
                            .maxByOrNull { it.value.size }?.key ?: "N/A"
                        val mostCommonApplyExt = dailyDataList.groupBy { it.applyMostUsedExtension }
                            .maxByOrNull { it.value.size }?.key ?: "N/A"
                        val mostCommonTabExt = dailyDataList.groupBy { it.tabMostUsedExtension }
                            .maxByOrNull { it.value.size }?.key ?: "N/A"
                        val latestVersion = dailyDataList.maxByOrNull { it.date }?.clientVersion ?: "N/A"

                        UserUsageStats(
                            email = email,
                            totalDaysActive = activeDays,
                            totalLinesAdded = dailyDataList.sumOf { it.totalLinesAdded },
                            totalLinesDeleted = dailyDataList.sumOf { it.totalLinesDeleted },
                            acceptedLinesAdded = dailyDataList.sumOf { it.acceptedLinesAdded },
                            acceptedLinesDeleted = dailyDataList.sumOf { it.acceptedLinesDeleted },
                            totalApplies = totalApplies,
                            totalAccepts = totalAccepts,
                            totalRejects = totalRejects,
                            acceptanceRate = acceptanceRate,
                            totalTabsShown = totalTabsShown,
                            totalTabsAccepted = totalTabsAccepted,
                            tabAcceptanceRate = tabAcceptanceRate,
                            composerRequests = dailyDataList.sumOf { it.composerRequests },
                            chatRequests = dailyDataList.sumOf { it.chatRequests },
                            agentRequests = dailyDataList.sumOf { it.agentRequests },
                            totalAiRequests = dailyDataList.sumOf { it.composerRequests + it.chatRequests + it.agentRequests },
                            cmdkUsages = dailyDataList.sumOf { it.cmdkUsages },
                            subscriptionIncludedReqs = dailyDataList.sumOf { it.subscriptionIncludedReqs },
                            apiKeyReqs = dailyDataList.sumOf { it.apiKeyReqs },
                            usageBasedReqs = dailyDataList.sumOf { it.usageBasedReqs },
                            bugbotUsages = dailyDataList.sumOf { it.bugbotUsages },
                            mostCommonModel = mostCommonModel,
                            mostCommonApplyExtension = mostCommonApplyExt,
                            mostCommonTabExtension = mostCommonTabExt,
                            latestClientVersion = latestVersion
                        )
                    }.sortedByDescending { it.totalAiRequests }
                }

                if (dryRun) {
                    usageByWindow.forEach { (windowDays, userStats) ->
                        echo("\n=== Cursor Usage Metrics (${windowDays}d window) ===")
                        printCursorStats(userStats)
                    }
                } else {
                    publishCursorMetrics(meter!!, usageByWindow)
                }

                echo("Fetching Cursor billing-cycle spend...")

                val spendResponse = cursorApi.getTeamSpend()

                echo("Received spend data for ${spendResponse.teamMemberSpend.size} users")

                val spendStats = spendResponse.teamMemberSpend.map { userSpend ->
                    UserSpendStats(
                        userId = userSpend.userId,
                        name = userSpend.name,
                        email = userSpend.email,
                        role = userSpend.role,
                        spendCents = userSpend.spendCents,
                        overallSpendCents = userSpend.overallSpendCents,
                        fastPremiumRequests = userSpend.fastPremiumRequests,
                        hardLimitOverrideDollars = userSpend.hardLimitOverrideDollars,
                        monthlyLimitDollars = userSpend.monthlyLimitDollars,
                        subscriptionCycleStart = spendResponse.subscriptionCycleStart
                    )
                }.sortedByDescending { it.overallSpendCents }

                if (dryRun) {
                    printCursorSpendStats(spendStats)
                } else {
                    publishCursorSpendMetrics(meter!!, spendStats)
                }
            }
        } finally {
            cursorApi.close()
        }
    }

    private fun publishCursorMetrics(meter: Meter, usageByWindow: Map<Int, List<UserUsageStats>>) {
        fun recordPerWindow(
            name: String,
            description: String,
            unit: String,
            valueOf: (UserUsageStats) -> Double
        ) {
            meter.gaugeBuilder(name)
                .setDescription(description)
                .setUnit(unit)
                .buildWithCallback { result ->
                    usageByWindow.forEach { (windowDays, userStats) ->
                        userStats.forEach { stat ->
                            result.record(
                                valueOf(stat),
                                Attributes.builder()
                                    .put("user", stat.email)
                                    .put("days", windowDays.toString())
                                    .build()
                            )
                        }
                    }
                }
        }

        recordPerWindow("engmetrics_cursor_days_active", "Number of days user was active in Cursor", "d") { it.totalDaysActive.toDouble() }
        recordPerWindow("engmetrics_cursor_chat_requests", "Total chat requests by user", "{request}") { it.chatRequests.toDouble() }
        recordPerWindow("engmetrics_cursor_agent_requests", "Total agent requests by user", "{request}") { it.agentRequests.toDouble() }
        recordPerWindow("engmetrics_cursor_lines_added", "Total lines added via Cursor by user", "{line}") { it.totalLinesAdded.toDouble() }
        recordPerWindow("engmetrics_cursor_lines_deleted", "Total lines deleted via Cursor by user", "{line}") { it.totalLinesDeleted.toDouble() }

        usageByWindow.forEach { (windowDays, userStats) ->
            echo("Published Cursor metrics for ${userStats.size} users (${windowDays}d)")
        }
    }

    private fun publishCursorSpendMetrics(meter: Meter, spendStats: List<UserSpendStats>) {
        meter.gaugeBuilder("engmetrics_cursor_spend_overall_usd")
            .setDescription("Total billing-cycle spend in USD per user in Cursor (including included usage)")
            .setUnit("USD")
            .buildWithCallback { result ->
                spendStats.forEach { stat ->
                    result.record(
                        stat.overallSpendUsd,
                        Attributes.builder()
                            .put("user", stat.email)
                            .put("name", stat.name)
                            .build()
                    )
                }
            }

        meter.gaugeBuilder("engmetrics_cursor_spend_on_demand_usd")
            .setDescription("On-demand billing-cycle spend in USD per user in Cursor (excludes included usage)")
            .setUnit("USD")
            .buildWithCallback { result ->
                spendStats.forEach { stat ->
                    result.record(
                        stat.spendUsd,
                        Attributes.builder()
                            .put("user", stat.email)
                            .put("name", stat.name)
                            .build()
                    )
                }
            }

        echo("Published Cursor spend metrics for ${spendStats.size} users")
    }

    private fun printCursorSpendStats(spendStats: List<UserSpendStats>) {
        echo("\n=== Cursor Billing-Cycle Spend (Dry Run) ===")
        spendStats.forEach { stat ->
            echo("\nUser: ${stat.email} (${stat.name}, ${stat.role})")
            echo("  Overall Spend:           $${"%.2f".format(stat.overallSpendUsd)}")
            echo("  On-Demand Spend:         $${"%.2f".format(stat.spendUsd)}")
            echo("  Fast Premium Requests:   ${stat.fastPremiumRequests}")
            if (stat.hardLimitOverrideDollars > 0) {
                echo("  Hard Limit Override:     \$${stat.hardLimitOverrideDollars}")
            }
            if (stat.monthlyLimitDollars != null) {
                echo("  Monthly Limit:           \$${stat.monthlyLimitDollars}")
            }
        }
    }

    private fun collectBuilderMetrics(meter: Meter?) {
        val builderApi = BuilderApi()

        try {
            runBlocking {
                val endDate = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
                val statsByWindow = dayWindows.associateWith { windowDays ->
                    val startDate = endDate.minus(windowDays, DateTimeUnit.DAY)
                    echo("Fetching Builder.io Fusion usage data from $startDate to $endDate...")

                    val response = builderApi.getOrganizationUserMetrics(
                        startDate = startDate,
                        endDate = endDate
                    )

                    echo("Received metrics for ${response.data.size} users (${windowDays}d)")

                    response.data.map { userMetric ->
                        UserBuilderStats(
                            userId = userMetric.userId,
                            userEmail = userMetric.userEmail,
                            lastActive = userMetric.lastActive,
                            designExports = userMetric.designExports,
                            linesAdded = userMetric.metrics.linesAdded,
                            linesRemoved = userMetric.metrics.linesRemoved,
                            linesAccepted = userMetric.metrics.linesAccepted,
                            totalLines = userMetric.metrics.totalLines,
                            events = userMetric.metrics.events,
                            userPrompts = userMetric.metrics.userPrompts,
                            creditsUsed = userMetric.metrics.creditsUsed.toDoubleOrNull() ?: 0.0,
                            prsMerged = userMetric.metrics.prsMerged,
                            tokensTotal = userMetric.metrics.tokens.total,
                            tokensInput = userMetric.metrics.tokens.input,
                            tokensOutput = userMetric.metrics.tokens.output,
                            tokensCacheWrite = userMetric.metrics.tokens.cacheWrite,
                            tokensCacheInput = userMetric.metrics.tokens.cacheInput
                        )
                    }.sortedByDescending { it.events }.filter { it.userEmail.isNotBlank() }
                }

                if (dryRun) {
                    statsByWindow.forEach { (windowDays, userStats) ->
                        echo("\n=== Builder.io Fusion Metrics (${windowDays}d window) ===")
                        printBuilderStats(userStats)
                    }
                } else {
                    publishBuilderMetrics(meter!!, statsByWindow)
                }
            }
        } finally {
            builderApi.close()
        }
    }

    private fun publishBuilderMetrics(meter: Meter, statsByWindow: Map<Int, List<UserBuilderStats>>) {
        fun recordPerWindow(
            name: String,
            description: String,
            unit: String,
            valueOf: (UserBuilderStats) -> Double
        ) {
            meter.gaugeBuilder(name)
                .setDescription(description)
                .setUnit(unit)
                .buildWithCallback { result ->
                    statsByWindow.forEach { (windowDays, userStats) ->
                        userStats.forEach { stat ->
                            result.record(
                                valueOf(stat),
                                Attributes.builder()
                                    .put("user", stat.userEmail)
                                    .put("days", windowDays.toString())
                                    .build()
                            )
                        }
                    }
                }
        }

        recordPerWindow("engmetrics_builder_design_exports", "Number of design exports by user in Builder.io Fusion", "{export}") { it.designExports.toDouble() }
        recordPerWindow("engmetrics_builder_lines_added", "Total lines added by user in Builder.io Fusion", "{line}") { it.linesAdded.toDouble() }
        recordPerWindow("engmetrics_builder_lines_removed", "Total lines removed by user in Builder.io Fusion", "{line}") { it.linesRemoved.toDouble() }
        recordPerWindow("engmetrics_builder_lines_accepted", "Total lines accepted by user in Builder.io Fusion", "{line}") { it.linesAccepted.toDouble() }
        recordPerWindow("engmetrics_builder_total_lines", "Total lines by user in Builder.io Fusion", "{line}") { it.totalLines.toDouble() }
        recordPerWindow("engmetrics_builder_events", "Total events by user in Builder.io Fusion", "{event}") { it.events.toDouble() }
        recordPerWindow("engmetrics_builder_user_prompts", "Total user prompts in Builder.io Fusion", "{prompt}") { it.userPrompts.toDouble() }
        recordPerWindow("engmetrics_builder_credits_used", "Total credits used by user in Builder.io Fusion", "{credit}") { it.creditsUsed }
        recordPerWindow("engmetrics_builder_prs_merged", "Total PRs merged by user in Builder.io Fusion", "{pr}") { it.prsMerged.toDouble() }
        recordPerWindow("engmetrics_builder_tokens_total", "Total tokens used by user in Builder.io Fusion", "{token}") { it.tokensTotal.toDouble() }

        statsByWindow.forEach { (windowDays, userStats) ->
            echo("Published Builder.io Fusion metrics for ${userStats.size} users (${windowDays}d)")
        }
    }

    private fun collectClaudeMetrics(meter: Meter?) {
        val codeApi       = ClaudeApi()
        val enterpriseApi = ClaudeEnterpriseApi()

        try {
            runBlocking {
                val endDate = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
                val statsByWindow = dayWindows.associateWith { windowDays ->
                    val startDate = endDate.minus(windowDays, DateTimeUnit.DAY)
                    echo("Fetching Claude Code + Enterprise usage data from $startDate to $endDate...")

                    val userStats = getConsolidatedUserStats(
                        startDate     = startDate,
                        endDate       = endDate,
                        codeApi       = codeApi,
                        enterpriseApi = enterpriseApi
                    )

                    echo("Consolidated Claude usage data for ${userStats.size} users (${windowDays}d)")
                    userStats
                }

                if (dryRun) {
                    statsByWindow.forEach { (windowDays, userStats) ->
                        echo("\n=== Claude Usage Metrics (${windowDays}d window) ===")
                        printClaudeStats(userStats)
                    }
                } else {
                    publishClaudeMetrics(meter!!, statsByWindow)
                }
            }
        } finally {
            codeApi.close()
            enterpriseApi.close()
        }
    }

    private fun publishClaudeMetrics(meter: Meter, statsByWindow: Map<Int, List<ClaudeUserStats>>) {
        fun recordPerWindow(
            name: String,
            description: String,
            unit: String,
            valueOf: (ClaudeUserStats) -> Double
        ) {
            meter.gaugeBuilder(name)
                .setDescription(description)
                .setUnit(unit)
                .buildWithCallback { result ->
                    statsByWindow.forEach { (windowDays, userStats) ->
                        userStats.forEach { stat ->
                            result.record(
                                valueOf(stat),
                                Attributes.builder()
                                    .put("user", stat.email)
                                    .put("days", windowDays.toString())
                                    .build()
                            )
                        }
                    }
                }
        }

        recordPerWindow("engmetrics_claude_active_days", "Number of days the user was active in Claude Code", "d") { it.activeDays.toDouble() }
        recordPerWindow("engmetrics_claude_sessions", "Total Claude Code sessions by user", "{session}") { it.sessions.toDouble() }
        recordPerWindow("engmetrics_claude_lines_added", "Total lines of code added via Claude Code by user", "{line}") { it.linesAdded.toDouble() }
        recordPerWindow("engmetrics_claude_lines_removed", "Total lines of code removed via Claude Code by user", "{line}") { it.linesRemoved.toDouble() }
        recordPerWindow("engmetrics_claude_commits", "Total commits made via Claude Code by user", "{commit}") { it.commits.toDouble() }
        recordPerWindow("engmetrics_claude_pull_requests", "Total pull requests created via Claude Code by user", "{pr}") { it.pullRequests.toDouble() }
        recordPerWindow("engmetrics_claude_tool_accepted", "Total tool actions accepted by user in Claude Code", "{action}") { it.toolAccepted.toDouble() }
        recordPerWindow("engmetrics_claude_tool_rejected", "Total tool actions rejected by user in Claude Code", "{action}") { it.toolRejected.toDouble() }
        recordPerWindow("engmetrics_claude_input_tokens", "Total input tokens used by user in Claude Code", "{token}") { it.inputTokens.toDouble() }
        recordPerWindow("engmetrics_claude_output_tokens", "Total output tokens used by user in Claude Code", "{token}") { it.outputTokens.toDouble() }
        recordPerWindow("engmetrics_claude_total_tokens", "Total tokens (input + output + cache) used by user in Claude Code", "{token}") { it.totalTokens.toDouble() }
        recordPerWindow("engmetrics_claude_estimated_cost_usd", "Estimated cost in USD for Claude usage by user across all products (discounted)", "USD") { it.estimatedCostUsd }
        recordPerWindow("engmetrics_claude_list_cost_usd", "List-price cost in USD for Claude usage by user across all products (pre-discount)", "USD") { it.listCostUsd }
        recordPerWindow("engmetrics_claude_chat_conversations", "Distinct Claude.ai conversations by user", "{conversation}") { it.chatConversations.toDouble() }
        recordPerWindow("engmetrics_claude_chat_messages", "Total Claude.ai messages sent by user (chat, Chat and Cowork unified, Cowork, Claude Design)", "{message}") { it.chatMessages.toDouble() }
        recordPerWindow("engmetrics_claude_chat_projects_used", "Distinct Claude.ai projects used by user", "{project}") { it.chatProjectsUsed.toDouble() }
        recordPerWindow("engmetrics_claude_chat_artifacts_created", "Distinct artifacts created in Claude.ai by user", "{artifact}") { it.chatArtifactsCreated.toDouble() }
        recordPerWindow("engmetrics_claude_web_searches", "Total web search invocations by user (chat + code)", "{search}") { it.webSearchCount.toDouble() }

        statsByWindow.forEach { (windowDays, userStats) ->
            echo("Published Claude metrics for ${userStats.size} users (${windowDays}d)")
        }
    }

    private fun printClaudeStats(userStats: List<ClaudeUserStats>) {
        echo("\n=== Claude Usage Metrics (Dry Run) ===")
        userStats.forEach { stat ->
            echo("\nUser: ${stat.email}")
            echo("  Active Days:          ${stat.activeDays}")
            echo("  Sessions (Code):      ${stat.sessions}")
            echo("  Lines Added:          ${stat.linesAdded}")
            echo("  Lines Removed:        ${stat.linesRemoved}")
            echo("  Commits:              ${stat.commits}")
            echo("  Pull Requests:        ${stat.pullRequests}")
            echo("  Tool Accepted:        ${stat.toolAccepted}")
            echo("  Tool Rejected:        ${stat.toolRejected}")
            echo("  Input Tokens:         ${stat.inputTokens}")
            echo("  Output Tokens:        ${stat.outputTokens}")
            echo("  Total Tokens:         ${stat.totalTokens}")
            echo("  Est. Cost (USD):      ${"%.4f".format(stat.estimatedCostUsd)}")
            echo("  List Cost (USD):      ${"%.4f".format(stat.listCostUsd)}")
            echo("  Chat Conversations:   ${stat.chatConversations}")
            echo("  Chat Messages:        ${stat.chatMessages}")
            echo("  Chat Projects Used:   ${stat.chatProjectsUsed}")
            echo("  Artifacts Created:    ${stat.chatArtifactsCreated}")
            echo("  Thinking Messages:    ${stat.chatThinkingMessages}")
            echo("  Web Searches:         ${stat.webSearchCount}")
            if (stat.modelBreakdown.isNotEmpty()) {
                echo("  Model Breakdown:")
                stat.modelBreakdown.forEach { m ->
                    echo("    %-45s  tokens: %,d  (in: %,d  out: %,d  cache_r: %,d  cache_w: %,d)  cost: \$%s".format(
                        m.model,
                        m.totalTokens,
                        m.inputTokens,
                        m.outputTokens,
                        m.cacheReadTokens,
                        m.cacheCreationTokens,
                        "%.4f".format(m.estimatedCostUsd)
                    ))
                }
            }
        }
//
//        // CSV model breakdown
//        val allRows = userStats.flatMap { stat -> stat.modelBreakdown.map { stat.email to it } }
//        if (allRows.isNotEmpty()) {
//            echo("\n=== Claude Model Breakdown CSV ===")
//            echo("user,model_name,tokens_in,tokens_out,tokens_cache_r,tokens_cache_w,cost_usd")
//            allRows.forEach { (email, m) ->
//                echo("${email.csvQuote()},${m.model.csvQuote()},${m.inputTokens},${m.outputTokens},${m.cacheReadTokens},${m.cacheCreationTokens},${"%.4f".format(m.estimatedCostUsd)}")
//            }
//        }
    }

    private fun String.csvQuote(): String {
        return if (contains(',') || contains('"') || contains('\n')) "\"${replace("\"", "\"\"")}\"" else this
    }

    private fun printGithubStats(userPrs: List<UserPrs>) {
        echo("\n=== GitHub PR Activity Metrics (Dry Run) ===")
        val activityStats = Stats.computeActivityStats(userPrs)
        activityStats.forEach { stat ->
            echo("\nUser: ${stat.user.login}")
            echo("  Total PRs: ${stat.total}")
            echo("  Open PRs: ${stat.open}")
            echo("  Merged PRs: ${stat.merged}")
            echo("  Avg Days Open: ${stat.avgDaysOpen}")
            echo("  Median Days Open: ${stat.medianDaysOpen}")
            echo("  Comments: ${stat.comments}")
            echo("  Lines Added: ${stat.additions}")
            echo("  Lines Deleted: ${stat.subtractions}")
            echo("  Files Changed: ${stat.filesChanged}")
        }

        echo("\n=== GitHub Review Metrics (Dry Run) ===")
        val reviewStats = Stats.computeReviewStatsForTeam(userPrs, skippedUsers)
        reviewStats.forEach { stat ->
            echo("\nReviewer: ${stat.user.login}")
            echo("  PRs Reviewed: ${stat.prsReviewed}")
            echo("  Comments Left: ${stat.commentsLeft}")
            echo("  PRs Approved: ${stat.prsApproved}")
            echo("  Changes Requested: ${stat.prsRequestedChanges}")
        }
    }

    private fun printCursorStats(userStats: List<UserUsageStats>) {
        echo("\n=== Cursor Usage Metrics (Dry Run) ===")
        userStats.forEach { stat ->
            echo("\nUser: ${stat.email}")
            echo("  Days Active: ${stat.totalDaysActive}")
            echo("  Total AI Requests: ${stat.totalAiRequests}")
            echo("  Chat Requests: ${stat.chatRequests}")
            echo("  Agent Requests: ${stat.agentRequests}")
            echo("  Composer Requests: ${stat.composerRequests}")
            echo("  Lines Added: ${stat.totalLinesAdded}")
            echo("  Lines Deleted: ${stat.totalLinesDeleted}")
            echo("  Acceptance Rate: ${"%.2f".format(stat.acceptanceRate)}%")
            echo("  Tab Acceptance Rate: ${"%.2f".format(stat.tabAcceptanceRate)}%")
            echo("  Most Common Model: ${stat.mostCommonModel}")
            echo("  Latest Version: ${stat.latestClientVersion}")
        }
    }

    private fun printBuilderStats(userStats: List<UserBuilderStats>) {
        echo("\n=== Builder.io Fusion Metrics (Dry Run) ===")
        userStats.forEach { stat ->
            echo("\nUser: ${stat.userEmail}")
            echo("  Design Exports: ${stat.designExports}")
            echo("  Events: ${stat.events}")
            echo("  User Prompts: ${stat.userPrompts}")
            echo("  Lines Added: ${stat.linesAdded}")
            echo("  Lines Removed: ${stat.linesRemoved}")
            echo("  Lines Accepted: ${stat.linesAccepted}")
            echo("  Total Lines: ${stat.totalLines}")
            echo("  PRs Merged: ${stat.prsMerged}")
            echo("  Credits Used: ${"%.2f".format(stat.creditsUsed)}")
            echo("  Total Tokens: ${stat.tokensTotal}")
            echo("  Last Active: ${stat.lastActive}")
        }
    }
}
