package io.github.mangi.eta.agent.plugin.runtime

import io.github.mangi.eta.agent.plugin.model.InstalledPluginRecord
import io.github.mangi.eta.agent.plugin.model.PendingPluginInstall
import io.github.mangi.eta.agent.plugin.model.PluginAuthSpec
import io.github.mangi.eta.agent.plugin.model.PluginAuthType
import io.github.mangi.eta.agent.plugin.model.PluginManifestParser
import io.github.mangi.eta.agent.plugin.model.PluginToolDeclaration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 原子读写插件安装注册表（`filesDir/plugins/registry.json`），不改动 Room Schema。
 */
internal class PluginRegistryStore(
    private val registryFile: File,
) {
    private val lock = Any()

    fun readAll(): List<InstalledPluginRecord> = synchronized(lock) {
        if (!registryFile.isFile) return emptyList()
        val raw = runCatching { registryFile.readText(Charsets.UTF_8) }.getOrDefault("")
        if (raw.isBlank()) return emptyList()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("plugins") ?: return emptyList()
        val list = mutableListOf<InstalledPluginRecord>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val manifestObj = obj.optJSONObject("manifest") ?: continue
            val parsed = PluginManifestParser.parse(manifestObj.toString())
            val manifest = parsed.manifest ?: continue

            val disabledSurfaces = linkedSetOf<String>()
            val disabledArr = obj.optJSONArray("disabledSurfaces")
            if (disabledArr != null) {
                for (j in 0 until disabledArr.length()) {
                    disabledArr.optString(j, "").takeIf { it.isNotBlank() }?.let(disabledSurfaces::add)
                }
            }

            val tools = mutableListOf<PluginToolDeclaration>()
            val toolsArr = obj.optJSONArray("registeredTools")
            if (toolsArr != null) {
                for (j in 0 until toolsArr.length()) {
                    val tObj = toolsArr.optJSONObject(j) ?: continue
                    val tName = tObj.optString("name", "").trim()
                    if (tName.isNotEmpty()) {
                        tools += PluginToolDeclaration(
                            name = tName,
                            description = tObj.optString("description", ""),
                            parametersJson = tObj.optString("parametersJson", "{\"type\":\"object\",\"properties\":{}}"),
                        )
                    }
                }
            }

            list += InstalledPluginRecord(
                manifest = manifest,
                enabled = obj.optBoolean("enabled", true),
                disabledSurfaces = disabledSurfaces,
                registeredTools = tools,
                installedAtMs = obj.optLong("installedAtMs", 0L),
                source = obj.optString("source", "local"),
                lastError = obj.optString("lastError", "").takeIf { it.isNotEmpty() },
                consecutiveFailures = obj.optInt("consecutiveFailures", 0),
                circuitBroken = obj.optBoolean("circuitBroken", false),
            )
        }
        list
    }

    fun writeAll(records: List<InstalledPluginRecord>) = synchronized(lock) {
        val arr = JSONArray()
        records.forEach { rec ->
            val manifestJson = JSONObject()
                .put("schema_version", rec.manifest.schemaVersion)
                .put("id", rec.manifest.id)
                .put("name", rec.manifest.name)
                .put("description", rec.manifest.description)
                .put("version", rec.manifest.version)
                .put("author", rec.manifest.author)
                .apply {
                    rec.manifest.entry?.let { put("entry", it) }
                    if (rec.manifest.category != "plugin") put("category", rec.manifest.category)
                    if (rec.manifest.builtin) put("builtin", true)
                    rec.manifest.auth?.takeIf { it.type != PluginAuthType.NONE }?.let { authSpec ->
                        put("auth", authToJson(authSpec))
                    }
                    put("permissions", JSONArray(rec.manifest.permissions.map { it.key }))
                    val contributes = JSONObject()
                    if (rec.manifest.contributes.composerActions.isNotEmpty()) {
                        contributes.put(
                            "composer_actions",
                            JSONArray().apply {
                                rec.manifest.contributes.composerActions.forEach { act ->
                                    put(actionToJson(act))
                                }
                            },
                        )
                    }
                    if (rec.manifest.contributes.messageActions.isNotEmpty()) {
                        contributes.put(
                            "message_actions",
                            JSONArray().apply {
                                rec.manifest.contributes.messageActions.forEach { act ->
                                    put(actionToJson(act))
                                }
                            },
                        )
                    }
                    if (rec.manifest.contributes.panels.isNotEmpty()) {
                        contributes.put(
                            "panels",
                            JSONArray().apply {
                                rec.manifest.contributes.panels.forEach { panel ->
                                    put(
                                        JSONObject()
                                            .put("id", panel.id)
                                            .put("title", panel.title)
                                            .apply {
                                                panel.icon?.let { put("icon", it) }
                                                panel.viewPath?.let { put("view", it) }
                                            },
                                    )
                                }
                            },
                        )
                    }
                    rec.manifest.contributes.overlay?.let { ov ->
                        contributes.put(
                            "overlay",
                            JSONObject()
                                .put("enabled", ov.enabled)
                                .put("width", ov.width)
                                .put("height", ov.height)
                                .put("draggable", ov.draggable)
                                .put("click_through", ov.clickThrough),
                        )
                    }
                    put("contributes", contributes)
                }

            val toolsArr = JSONArray().apply {
                rec.registeredTools.forEach { t ->
                    put(
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("parametersJson", t.parametersJson),
                    )
                }
            }

            arr.put(
                JSONObject()
                    .put("manifest", manifestJson)
                    .put("enabled", rec.enabled)
                    .put("disabledSurfaces", JSONArray(rec.disabledSurfaces.toList()))
                    .put("registeredTools", toolsArr)
                    .put("installedAtMs", rec.installedAtMs)
                    .put("source", rec.source)
                    .apply { rec.lastError?.let { put("lastError", it) } }
                    .put("consecutiveFailures", rec.consecutiveFailures)
                    .put("circuitBroken", rec.circuitBroken),
            )
        }

        val payload = JSONObject().put("version", 1).put("plugins", arr).toString(2)
        registryFile.parentFile?.mkdirs()
        val tmp = File(registryFile.parentFile, "${registryFile.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(registryFile)) {
            registryFile.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun authToJson(auth: PluginAuthSpec): JSONObject {
        return JSONObject()
            .put("type", auth.type.key)
            .apply {
                auth.loginUrl?.let { put("login_url", it) }
                if (auth.cookieDomains.isNotEmpty()) put("cookie_domains", JSONArray(auth.cookieDomains))
                auth.checkCookie?.let { put("check_cookie", it) }
                if (auth.desktopMode) put("desktop_mode", true)
                if (auth.hint.isNotEmpty()) put("hint", auth.hint)
                if (auth.fields.isNotEmpty()) {
                    put(
                        "fields",
                        JSONArray().apply {
                            auth.fields.forEach { f ->
                                put(
                                    JSONObject()
                                        .put("key", f.key)
                                        .put("label", f.label)
                                        .put("placeholder", f.placeholder)
                                        .put("secret", f.secret)
                                        .put("required", f.required),
                                )
                            }
                        },
                    )
                }
            }
    }

    private fun actionToJson(act: io.github.mangi.eta.agent.plugin.model.PluginActionContribution): JSONObject {
        return JSONObject()
            .put("id", act.id)
            .put("label", act.label)
            .apply {
                act.icon?.let { put("icon", it) }
                act.effect?.let { eff ->
                    put(
                        "effect",
                        JSONObject()
                            .put("type", eff.type)
                            .apply {
                                if (eff.text.isNotEmpty()) put("text", eff.text)
                                if (eff.target.isNotEmpty()) put("target", eff.target)
                            },
                    )
                }
            }
    }
}

/**
 * 进程内待确认安装队列：由 AI `plugin_stage_install` 写入，UI 确认卡实时消费。
 */
internal object PluginPendingInstallStore {
    private val _pending = MutableStateFlow<List<PendingPluginInstall>>(emptyList())
    val pending: StateFlow<List<PendingPluginInstall>> = _pending.asStateFlow()

    fun enqueue(item: PendingPluginInstall) {
        val current = _pending.value.filterNot { it.manifest.id == item.manifest.id || it.stagingId == item.stagingId }
        _pending.value = listOf(item) + current
    }

    fun get(stagingId: String): PendingPluginInstall? =
        _pending.value.firstOrNull { it.stagingId == stagingId }

    fun dismiss(stagingId: String) {
        val removed = _pending.value.firstOrNull { it.stagingId == stagingId }
        _pending.value = _pending.value.filterNot { it.stagingId == stagingId }
        removed?.let { runCatching { File(it.archivePath).delete() } }
    }
}
