package jp.nuits.muse.protocol

import org.json.JSONObject

data class DeviceDescription(
    val nodeId: String,
    val displayName: String,
    val version: String,
    val modelId: String = "android",
    val modelName: String = "Android",
    val guide: String? = null,
    val capabilities: JSONObject? = null,
) {
    init {
        require(modelId.matches(Regex("[a-z0-9-]{1,64}")))
        require(modelName.length in 1..128 && modelName.all { it in ' '..'~' && it != '"' && it != '\\' })
        require(guide == null || guide.toByteArray().size in 1..4096)
        require(capabilities == null || guide != null) { "Capabilities are part of device.guide" }
    }

    internal fun guidePayload() = JSONObject().put("format", "markdown").put("guide", guide)
        .put("capabilities", capabilities)

    internal fun registerMessage(requestId: String): JSONObject {
        val cmds = JSONObject()
        cmds.put("device.health", JSONObject()
            .put("description", "Device uptime, load, memory, storage, temperature and software version.")
            .put("required", JSONObject()).put("optional", JSONObject()))
        if (guide != null) cmds.put(
            "device.guide",
            JSONObject()
                .put("description", "Return the Markdown guide describing this Muse gadget.")
                .put("required", JSONObject())
                .put("optional", JSONObject())
        )
        val params = JSONObject()
            .put("node_id", nodeId)
            .put("display_name", displayName)
            .put("platform", "android")
            .put("version", version)
            .put("device_family", "gadget")
            .put("model_id", modelId)
            .put("metadata", JSONObject().put("model_name", modelName))
            .put("is_wakeup_supported", false)
            .put("commands_v2", cmds)
        return JSONObject()
            .put("type", "req")
            .put("id", requestId)
            .put("method", "link.register")
            .put("params", params)
    }
}
