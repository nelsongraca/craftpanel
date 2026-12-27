package io.craftpanel.master.service

import io.craftpanel.common.PortProtocols
import io.craftpanel.master.domain.ServerType

/** Extra-port slice needed to reject collisions with the NetherNet signalling TCP port. */
data class BedrockPortMapping(val containerPort: Int, val protocol: String)

/**
 * Validates the per-server Bedrock/NetherNet signalling configuration. The signalling port is a
 * container-internal TCP port routed by the node's managed Traefik; it must not collide with the
 * Java listener or with a published TCP/BOTH extra port on the same container.
 */
fun validateBedrockSignalling(enabled: Boolean, signallingPort: Int?, listenPort: Int, extraPorts: List<BedrockPortMapping>) {
    if (!enabled) return
    val port = signallingPort
        ?: throw UnprocessableException("bedrock_signalling_port is required when bedrock_enabled is true")
    if (port !in 1..65535) {
        throw UnprocessableException("bedrock_signalling_port must be between 1 and 65535")
    }
    if (port == listenPort) {
        throw UnprocessableException(
            "bedrock_signalling_port must differ from the Java listen port ($listenPort): " +
                "NetherNet signalling needs its own TCP port"
        )
    }
    val clash = extraPorts.firstOrNull { it.containerPort == port && PortProtocols.hasTcp(it.protocol) }
    if (clash != null) {
        throw UnprocessableException(
            "bedrock_signalling_port ($port) conflicts with TCP extra port '${clash.protocol}' on the same container port. " +
                "Traefik owns the public TCP ingress; expose only the gameplay UDP port."
        )
    }
}

internal fun defaultContainerListenPort(serverType: ServerType): Int = if (serverType.isProxy) 25577 else 25565
