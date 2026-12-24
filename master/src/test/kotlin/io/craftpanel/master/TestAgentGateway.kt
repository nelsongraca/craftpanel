package io.craftpanel.master

import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.service.AgentGateway
import io.craftpanel.proto.MasterMessage
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

class TestAgentGateway(
    override val agentEvents: SharedFlow<AgentEvent> = MutableSharedFlow(),
    private val sendResult: Boolean = true,
    /** Fail only `StartRsync` sends, so a test can prepare a receiver and then fail the pass. */
    private val failStartRsync: Boolean = false
) : AgentGateway {

    val sent = mutableListOf<Pair<String, MasterMessage>>()
    val symlinkRebuilds = mutableListOf<String>()
    val emitted = mutableListOf<AgentEvent>()

    override fun sendToNode(nodeId: String, msg: MasterMessage): Boolean {
        sent.add(nodeId to msg)
        return sendResult && !(failStartRsync && msg.hasStartRsync())
    }

    override suspend fun sendToNodeSuspending(nodeId: String, msg: MasterMessage): Boolean {
        sent.add(nodeId to msg)
        return sendResult && !(failStartRsync && msg.hasStartRsync())
    }

    override fun rebuildSymlinks(nodeId: String) {
        symlinkRebuilds.add(nodeId)
    }

    override suspend fun emit(event: AgentEvent) {
        emitted.add(event)
    }
}
