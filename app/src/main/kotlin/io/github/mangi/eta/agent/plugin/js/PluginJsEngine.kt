package io.github.mangi.eta.agent.plugin.js

import org.json.JSONObject

internal data class JsEvalResult(
    val ok: Boolean,
    val valueJson: String? = null,
    val error: String? = null,
    val interrupted: Boolean = false,
)

internal data class JsSyntaxResult(
    val ok: Boolean,
    val error: String? = null,
)

/**
 * 可测试的 JS 沙箱执行接口。
 */
internal interface PluginJsEngine {
    val isNativeAvailable: Boolean

    fun runSession(
        memoryLimitBytes: Long = DEFAULT_MEMORY_LIMIT_BYTES,
        maxStackBytes: Long = DEFAULT_MAX_STACK_BYTES,
        block: (PluginJsSession) -> Unit,
    )

    fun checkSyntax(code: String, filename: String): JsSyntaxResult

    companion object {
        const val DEFAULT_MEMORY_LIMIT_BYTES = 16L * 1024L * 1024L
        const val DEFAULT_MAX_STACK_BYTES = 1024L * 1024L
        const val DEFAULT_UI_TIMEOUT_MS = 3_000L
        const val DEFAULT_TOOL_TIMEOUT_MS = 15_000L
    }
}

internal interface PluginJsSession {
    fun eval(
        code: String,
        filename: String,
        bridge: QuickJsNativeBridge.HostBridge?,
        timeoutMs: Long = PluginJsEngine.DEFAULT_UI_TIMEOUT_MS,
    ): JsEvalResult
}

internal object EtaJsPrelude {
    /**
     * 全同步阻塞模型的 JS 宿主引导胶水。
     * 所有网络/存储/文件调用均在后台线程同步返回，避免微任务排空遗漏。
     */
    val SOURCE: String = """
        (function () {
          "use strict";
          if (globalThis.Eta && globalThis.__eta_prelude_installed) return;
          var listeners = Object.create(null);
          var toolRegistry = Object.create(null);

          function invoke(method, args) {
            var raw = __eta_host_call(String(method), JSON.stringify(args || []));
            if (raw === null || raw === undefined || raw === "") return null;
            var envelope;
            try { envelope = JSON.parse(raw); } catch (e) { return raw; }
            if (envelope && envelope.ok === false) {
              throw new Error(envelope.error || ("宿主调用失败: " + method));
            }
            if (envelope && envelope.ok === true) {
              return envelope.value === undefined ? null : envelope.value;
            }
            return envelope;
          }

          globalThis.Eta = {
            version: 1,
            log: function (message) {
              invoke("log", [String(message)]);
            },
            permission: function (key) {
              return invoke("permission.has", [String(key)]) === true;
            },
            include: function (relPath) {
              return invoke("include", [String(relPath)]);
            },
            storage: {
              get: function (key, fallback) {
                var raw = invoke("storage.get", [String(key)]);
                if (raw === null || raw === undefined) {
                  return fallback === undefined ? null : fallback;
                }
                return raw;
              },
              set: function (key, value) {
                invoke("storage.set", [String(key), value === undefined ? null : value]);
                return true;
              },
              remove: function (key) {
                invoke("storage.remove", [String(key)]);
                return true;
              }
            },
            fs: {
              read: function (path) { return invoke("fs.read", [String(path)]); },
              write: function (path, text) {
                return invoke("fs.write", [String(path), String(text)]) === true;
              },
              exists: function (path) { return invoke("fs.exists", [String(path)]) === true; },
              list: function (path) { return invoke("fs.list", [path ? String(path) : ""]) || []; },
              remove: function (path) { return invoke("fs.remove", [String(path)]) === true; },
              mkdir: function (path) { return invoke("fs.mkdir", [String(path)]) === true; },
              readJson: function (path, fallback) {
                var text = invoke("fs.read", [String(path)]);
                if (text === null || text === undefined) {
                  return fallback === undefined ? null : fallback;
                }
                try { return JSON.parse(text); } catch (e) {
                  return fallback === undefined ? null : fallback;
                }
              },
              writeJson: function (path, value) {
                return invoke("fs.write", [String(path), JSON.stringify(value, null, 2)]) === true;
              }
            },
            http: {
              request: function (options) {
                return invoke("http.request", [options || {}]);
              },
              get: function (url, headers) {
                return invoke("http.request", [{ method: "GET", url: String(url), headers: headers || {} }]);
              },
              post: function (url, body, headers) {
                return invoke("http.request", [{ method: "POST", url: String(url), body: body, headers: headers || {} }]);
              },
              download: function (optionsOrUrl, targetPath) {
                if (typeof optionsOrUrl === "string") {
                  return invoke("http.download", [{ url: optionsOrUrl, path: targetPath || "" }]);
                }
                return invoke("http.download", [optionsOrUrl || {}]);
              }
            },
            auth: {
              isConnected: function () {
                return invoke("auth.isConnected", []) === true;
              },
              getField: function (key) {
                return invoke("auth.getField", [String(key)]);
              }
            },
            tools: {
              register: function (spec, handler) {
                var tool;
                if (typeof spec === "string") {
                  var rest = handler && typeof handler === "object" ? handler : {};
                  tool = {
                    name: String(spec),
                    description: rest.description ? String(rest.description) : "",
                    parameters: rest.parameters
                  };
                  handler = arguments.length > 2 ? arguments[2] : null;
                } else if (spec && typeof spec === "object") {
                  tool = {
                    name: String(spec.name || ""),
                    description: spec.description ? String(spec.description) : "",
                    parameters: spec.parameters
                  };
                  handler = typeof handler === "function" ? handler : spec.handler;
                } else {
                  throw new Error("Eta.tools.register 需要描述对象");
                }
                var name = tool.name.replace(/^\s+|\s+$/g, "");
                if (!name) throw new Error("Eta.tools.register 缺少工具名 name");
                toolRegistry[name] = {
                  handler: typeof handler === "function" ? handler : null
                };
                invoke("tools.register", [{
                  name: name,
                  description: tool.description || "",
                  parameters: tool.parameters || { type: "object", properties: {} }
                }]);
                return true;
              }
            },
            ui: {
              render: function (tree) {
                invoke("ui.render", [tree]);
              }
            },
            on: function (name, fn) {
              var key = String(name);
              if (!listeners[key]) listeners[key] = [];
              if (typeof fn === "function") listeners[key].push(fn);
            }
          };

          globalThis.__eta_prelude_installed = true;

          globalThis.__eta_event = function (name, payload) {
            var list = listeners[String(name)] || [];
            var lastOut = null;
            for (var i = 0; i < list.length; i += 1) {
              lastOut = list[i](payload || {});
            }
            return lastOut === undefined ? null : lastOut;
          };

          globalThis.__eta_tool = function (name, argsJson) {
            var entry = toolRegistry[String(name || "")];
            if (!entry) {
              return { ok: false, error: "插件未注册工具: " + name };
            }
            if (!entry.handler) {
              return { ok: false, error: "工具 " + name + " 缺少处理函数" };
            }
            var input = {};
            if (argsJson && typeof argsJson === "string") {
              input = JSON.parse(argsJson);
            }
            var out = entry.handler(input);
            if (out === undefined || out === null) return { ok: true };
            if (typeof out === "string") return { ok: true, content: out };
            return out;
          };
        })();
    """.trimIndent()
}

internal object QuickJsPluginJsEngine : PluginJsEngine {
    override val isNativeAvailable: Boolean
        get() = QuickJsNativeBridge.isAvailable()

    override fun runSession(
        memoryLimitBytes: Long,
        maxStackBytes: Long,
        block: (PluginJsSession) -> Unit,
    ) {
        check(QuickJsNativeBridge.ensureLoaded()) {
            "QuickJS 原生运行库不可用: ${QuickJsNativeBridge.unavailableReason() ?: "未加载"}"
        }
        val handle = QuickJsNativeBridge.nativeCreate(memoryLimitBytes, maxStackBytes)
        check(handle != 0L) { "无法创建 QuickJS Runtime" }
        try {
            val session = object : PluginJsSession {
                override fun eval(
                    code: String,
                    filename: String,
                    bridge: QuickJsNativeBridge.HostBridge?,
                    timeoutMs: Long,
                ): JsEvalResult {
                    QuickJsNativeBridge.nativeSetTimeoutMs(handle, timeoutMs)
                    val raw = QuickJsNativeBridge.nativeEval(handle, code, filename, bridge)
                    return parseEvalEnvelope(raw)
                }
            }
            val preludeRes = session.eval(EtaJsPrelude.SOURCE, "<eta-prelude>", null, 2_000L)
            check(preludeRes.ok) { "JS 胶水初始化失败: ${preludeRes.error}" }
            block(session)
        } finally {
            QuickJsNativeBridge.nativeDestroy(handle)
        }
    }

    override fun checkSyntax(code: String, filename: String): JsSyntaxResult {
        if (!QuickJsNativeBridge.ensureLoaded()) {
            return JsSyntaxResult(ok = true)
        }
        val raw = QuickJsNativeBridge.nativeCheckSyntax(code, filename)
        val parsed = parseEvalEnvelope(raw)
        return JsSyntaxResult(ok = parsed.ok, error = parsed.error)
    }

    fun parseEvalEnvelope(raw: String): JsEvalResult {
        val obj = runCatching { JSONObject(raw) }.getOrNull()
            ?: return JsEvalResult(ok = false, error = "非法 JS 返回信封")
        val ok = obj.optBoolean("ok", false)
        return if (ok) {
            val valueNode = obj.opt("value")
            val valueJson = when (valueNode) {
                null, JSONObject.NULL -> null
                is String -> JSONObject.quote(valueNode)
                else -> valueNode.toString()
            }
            JsEvalResult(ok = true, valueJson = valueJson)
        } else {
            JsEvalResult(
                ok = false,
                error = obj.optString("error", "JS 执行异常"),
                interrupted = obj.optBoolean("interrupted", false),
            )
        }
    }
}
