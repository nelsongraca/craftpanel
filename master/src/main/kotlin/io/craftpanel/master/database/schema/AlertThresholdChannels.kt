package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

/** Direct many-to-many link: a threshold notifies exactly the channels attached to it. */
object AlertThresholdChannels : Table("alert_threshold_channels") {

    val thresholdId = reference("threshold_id", AlertThresholds, onDelete = ReferenceOption.CASCADE)
    val channelId = reference("channel_id", NotificationChannels, onDelete = ReferenceOption.CASCADE)

    override val primaryKey = PrimaryKey(thresholdId, channelId)
}
