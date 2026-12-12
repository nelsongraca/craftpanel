package io.craftpanel.master.service

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.service.repo.AlertRepository
import io.craftpanel.master.service.repo.AlertThresholdRow
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Evaluates alert thresholds and opens/resolves alert events.
 *
 * Two threshold shapes exist, enforced by [AlertService]:
 * - numeric ([AlertThresholdRow.thresholdValue]) — compared against a sampled metric snapshot
 *   ([evaluate]);
 * - state ([AlertThresholdRow.thresholdState]) — matched against a discrete value such as a
 *   server's reported status ([evaluateState], metric `server_health`), which is the crash-loop
 *   alert.
 *
 * Side effects are limited to [AlertRepository] writes — callers emit the returned notifications.
 */
class AlertEvaluator(private val alertRepository: AlertRepository, private val clock: Clock = Clock.System) {

    companion object {

        /** Metric name for state thresholds on a server's agent-reported status (`server_health`). */
        const val SERVER_HEALTH_METRIC = "server_health"
    }

    fun evaluate(scopeType: ScopeType, scopeId: Uuid, scopeLabel: String, metricValues: Map<String, Double>): List<AgentEvent.AlertFiredEvent> {
        val now = clock.now()
        val notifications = mutableListOf<AgentEvent.AlertFiredEvent>()
        val thresholds = alertRepository.listThresholds(scopeType.name, scopeId)
            .filter { it.thresholdValue != null }

        for (threshold in thresholds) {
            val limitValue = threshold.thresholdValue ?: continue
            val currentValue = metricValues[threshold.metric] ?: continue
            val fired = apply(
                threshold = threshold,
                triggered = currentValue > limitValue,
                fireMessage = "$scopeLabel: ${threshold.metric} at ${"%.1f".format(currentValue)}%",
                resolveMessage = "$scopeLabel: ${threshold.metric} normalised",
                scopeType = scopeType,
                scopeId = scopeId,
                now = now
            )
            if (fired != null) notifications += fired
        }

        return notifications
    }

    /**
     * Evaluates the state thresholds for [metric] against [state]: fires when the configured state
     * matches, resolves the open event on any other observed state.
     */
    fun evaluateState(scopeType: ScopeType, scopeId: Uuid, scopeLabel: String, metric: String, state: String): List<AgentEvent.AlertFiredEvent> {
        val now = clock.now()
        val notifications = mutableListOf<AgentEvent.AlertFiredEvent>()
        val thresholds = alertRepository.listThresholds(scopeType.name, scopeId)
            .filter { it.metric == metric && it.thresholdState != null }

        for (threshold in thresholds) {
            val configured = threshold.thresholdState ?: continue
            val fired = apply(
                threshold = threshold,
                triggered = configured == state,
                fireMessage = "$scopeLabel: $metric = $state",
                resolveMessage = "$scopeLabel: $metric no longer $configured",
                scopeType = scopeType,
                scopeId = scopeId,
                now = now
            )
            if (fired != null) notifications += fired
        }

        return notifications
    }

    /** Opens or resolves the threshold's single open event, returning the notification if it changed. */
    private fun apply(threshold: AlertThresholdRow, triggered: Boolean, fireMessage: String, resolveMessage: String, scopeType: ScopeType, scopeId: Uuid, now: Instant): AgentEvent.AlertFiredEvent? {
        val thresholdId = threshold.id
        val openEvent = alertRepository.findOpenEvent(thresholdId)
        return when {
            triggered && openEvent == null -> {
                val newEvent = alertRepository.createEvent(thresholdId, fireMessage)
                AgentEvent.AlertFiredEvent(
                    eventId = newEvent.id.toString(),
                    thresholdId = thresholdId.toString(),
                    scopeType = scopeType.name,
                    scopeId = scopeId.toString(),
                    metric = threshold.metric,
                    message = fireMessage,
                    firedAt = newEvent.firedAt,
                    resolvedAt = null
                )
            }

            !triggered && openEvent != null -> {
                alertRepository.resolveEventsForThreshold(thresholdId, now)
                AgentEvent.AlertFiredEvent(
                    eventId = openEvent.id.toString(),
                    thresholdId = thresholdId.toString(),
                    scopeType = scopeType.name,
                    scopeId = scopeId.toString(),
                    metric = threshold.metric,
                    message = resolveMessage,
                    firedAt = openEvent.firedAt,
                    resolvedAt = now.toString()
                )
            }

            else -> null
        }
    }
}
