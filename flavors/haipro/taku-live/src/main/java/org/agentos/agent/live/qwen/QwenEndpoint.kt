package org.agentos.agent.live.qwen

/** Alibaba Cloud Model Studio in Beijing. */
internal object QwenEndpoint {
    const val MODEL = "qwen3.8-omni-flash-realtime"

    /** According to the documentation this model wants the host of the key's workspace. The shared one works too, for now. */
    fun url(workspace: String?): String {
        val host = if (workspace.isNullOrEmpty()) "dashscope.aliyuncs.com" else "$workspace.cn-beijing.maas.aliyuncs.com"
        return "wss://$host/api-ws/v1/realtime?model=$MODEL"
    }

    /** The workspace in what the user pasted: the ID itself or an address that begins with it. Null when there is none. */
    fun workspace(text: String): String? {
        val host = text.trim().lowercase().substringAfter("://").substringBefore('/')
        val id = if ('.' in host) host.substringBefore('.').takeIf { host.endsWith(".maas.aliyuncs.com") } else host
        // An API key in the wrong field must not end up in a host name, which travels in the clear.
        return id?.takeIf { WORKSPACE.matches(it) && !it.startsWith("sk-") }
    }

    private val WORKSPACE = Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
}
