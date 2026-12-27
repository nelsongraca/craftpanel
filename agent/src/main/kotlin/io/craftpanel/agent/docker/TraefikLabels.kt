package io.craftpanel.agent.docker

/**
 * Traefik Docker-provider labels for one server's NetherNet HTTP signalling route.
 *
 * Uses the same comma-separated hostname list as mc-router, but a plain HTTP router on the
 * `bedrock` entrypoint: no TLS, no UDP, and the backend port is container-internal only.
 */
internal fun traefikLabels(serverId: String, publicHostname: String, signallingPort: Int, dockerNetwork: String = ""): Map<String, String> {
    if (signallingPort <= 0) return emptyMap()
    val hosts = publicHostname.split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    if (hosts.isEmpty()) return emptyMap()

    val name = "srv-$serverId"
    val rule = hosts.joinToString(" || ") { "Host(`$it`)" }
    return buildMap {
        put("traefik.enable", "true")
        put("traefik.http.routers.$name.entrypoints", "bedrock")
        put("traefik.http.routers.$name.rule", rule)
        put("traefik.http.routers.$name.service", name)
        put("traefik.http.services.$name.loadbalancer.server.port", signallingPort.toString())
        if (dockerNetwork.isNotEmpty()) put("traefik.docker.network", dockerNetwork)
    }
}
