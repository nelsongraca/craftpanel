package io.craftpanel.master.notifications.providers

import io.craftpanel.master.notifications.NotificationChannelType

/** The one lookup from a stored channel type to its provider rules. */
class ChannelProviders(providers: List<ChannelProvider> = defaultProviders()) {

    private val byType: Map<NotificationChannelType, ChannelProvider> = providers.associateBy { it.type }

    fun providerFor(type: NotificationChannelType): ChannelProvider = byType[type] ?: error("No notification channel provider for $type")

    companion object {

        fun defaultProviders(): List<ChannelProvider> = listOf(
            GenericChannelProvider(),
            DiscordChannelProvider(),
            SlackChannelProvider(),
            GotifyChannelProvider(),
            NtfyChannelProvider()
        )
    }
}
