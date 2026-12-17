package dev.pipedeck.application.diagnostics

import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.application.settings.DataSource
import dev.pipedeck.domain.ports.ProviderCapabilities
import dev.pipedeck.infrastructure.fly.parseTeams

/**
 * Safe capability report for support requests. Versions and feature availability only; target, team names and
 * custom paths are left out unless the user explicitly includes them. Never contains tokens, URLs or pipeline data.
 */
object CapabilityReport {
    data class Input(
        val pluginVersion: String,
        val ideBuild: String,
        val os: String,
        val java: String,
        val settings: AppSettings.State,
        val capabilities: ProviderCapabilities,
        val flyVersion: String?,
    )

    fun build(i: Input, includeIdentities: Boolean): String {
        val s = i.settings
        val teams = parseTeams(s.flyTeam)
        fun identity(value: String, hidden: String) = if (value.isBlank()) "not set" else if (includeIdentities) value else hidden
        return buildString {
            appendLine("PipeDeck capability report")
            appendLine("Plugin: ${i.pluginVersion} (job/build monitor beta)")
            appendLine("IDE: ${i.ideBuild}")
            appendLine("OS: ${i.os}; Java: ${i.java}")
            appendLine("Data source: ${s.dataSource.label}")
            if (s.dataSource == DataSource.FLY) {
                appendLine("Fly CLI: ${i.flyVersion ?: "not found"} (${if (s.flyPath.isBlank()) "auto-detected" else identity(s.flyPath, "custom path")})")
                appendLine("Target: ${identity(s.flyTarget, "set")}")
                appendLine("Teams: ${if (teams.isEmpty()) "target's team" else if (includeIdentities) teams.joinToString(", ") else "${teams.size} selected"}")
            }
            appendLine("Structured steps: ${yes(i.capabilities.structuredSteps)}; per-step logs: ${yes(i.capabilities.stepLogAttribution)}")
            appendLine("Monitoring: ${if (s.monitoringEnabled) "every ${s.refreshSeconds}s" else "off"}; notifications: ${s.notificationMode.label}")
            appendLine("Kubernetes: ${if (s.kubernetesEnabled) "on (read-only kubectl, ${if (s.kubectlPath.isBlank()) "auto-detected" else identity(s.kubectlPath, "custom path")})" else "off"}")
            appendLine("AI summary: ${if (s.aiEnabled) "on (${s.aiPreset.label}, model ${if (s.aiModel.isBlank()) "CLI default" else "set"})" else "off"}")
            append("Logs: ${s.maxRetainedLines} lines, ${s.maxLiveSessions} live")
        }
    }

    private fun yes(b: Boolean) = if (b) "yes" else "no"

    /** Version patched into plugin.xml by the build (read as a resource to avoid internal plugin-manager APIs). */
    fun pluginVersion(): String =
        CapabilityReport::class.java.getResource("/META-INF/plugin.xml")?.readText()
            ?.let { Regex("<version>([^<]+)</version>").find(it)?.groupValues?.get(1) } ?: "unknown"
}
