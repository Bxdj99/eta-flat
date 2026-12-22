package io.github.mangi.eta.hook.bridge

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import io.github.libxposed.api.XposedModule
import io.github.mangi.eta.agent.inspect.AppInspectPolicy
import io.github.mangi.eta.core.ModuleLogger
import io.github.mangi.eta.hook.support.HookInstallation
import io.github.mangi.eta.hook.support.HookRegistrar
import java.io.File
import android.util.Log
import java.lang.ref.WeakReference
import java.util.Collections

/**
 * LSPosed 内桥真 DOM：仅在用户于 LSPosed 管理器勾选作用域的目标应用进程内运行。
 * 捕获 WebView/XWalk/UC WebView 实例，evaluateJavascript 读真 DOM，
 * 快照写 /data/local/tmp/eta_bridge_<pkg>.json 供 eta 侧 root 读取。
 * UC 内核 capture-only：绝不调用其 setWebContentsDebuggingEnabled（白屏教训）。
 * 敏感包直接拒绝安装。
 */
internal object WebViewBridgeHooks {
    private val hookedClasses = Collections.synchronizedSet(mutableSetOf<String>())
    private val captured = Collections.synchronizedList(mutableListOf<WeakReference<View>>())
    @Volatile private var pkg: String = ""
    @Volatile private var mlog: ModuleLogger? = null
    @Volatile private var registrar: HookRegistrar? = null
    @Volatile private var appCtx: android.content.Context? = null
    private val main = Handler(Looper.getMainLooper())

    fun install(module: XposedModule, rootLogger: ModuleLogger, packageName: String, classLoader: ClassLoader? = null): HookInstallation {
        val hooks = HookRegistrar(module, rootLogger, "WebViewBridge")
        val logger = hooks.logger; mlog = logger; registrar = hooks
        if (AppInspectPolicy.DEFAULT_SENSITIVE_PACKAGES.contains(packageName)) {
            return hooks.install { skipped("bridge.sensitive", "敏感应用拒绝内桥", packageName) }
        }
        pkg = packageName
        return hooks.install {
            val onResume = Activity::class.java.getDeclaredMethod("onResume")
            intercept("bridge.activity.resume", onResume, "Activity.onResume 捕获 WebView") { chain ->
                val r = chain.proceed()
                runCatching {
                    val act = chain.thisObject as Activity
                    appCtx = act.applicationContext
                    retryCandidates(act.classLoader)
                    for (d in longArrayOf(600,2000,4000,8000,15000)) main.postDelayed({ scan(act.window?.decorView) }, d)
                }
                r
            }
            runCatching {
                val ctor = WebView::class.java.getDeclaredConstructor(
                    android.content.Context::class.java)
                intercept("bridge.webview.ctor", ctor, "WebView 构造捕获") { chain ->
                    val r = chain.proceed()
                    runCatching { capture(chain.thisObject as View) }
                    r
                }
            }
            for (cn in listOf("com.tenta.xwalk.refactor.XWalkView",
                    "org.xwalk.core.XWalkView", "com.uc.webview.export.WebView",
                    "com.uc.webview.export.extension.UCCore")) {
                runCatching {
                    val cls = Class.forName(cn, false, classLoader)
                    for (ctor in cls.declaredConstructors) {
                        intercept("bridge.ctor." + cn.lowercase(), ctor, "捕获 $cn") { chain ->
                            val r = chain.proceed()
                            runCatching { (chain.thisObject as? View)?.let { capture(it) } }
                            r
                        }
                    }
                    logger.info("ctor hook $cn")
                }
            }
            runCatching {
                val m = View::class.java.getDeclaredMethod("onAttachedToWindow")
                intercept("bridge.view.attach", m, "View attach 捕获 WebViewLike") { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val v = chain.thisObject as View
                        if (isWebViewLike(v)) capture(v)
                    }
                    r
                }
            }
            runCatching {
                val m = ClassLoader::class.java.getDeclaredMethod("loadClass", String::class.java, Boolean::class.javaPrimitiveType)
                intercept("bridge.loadclass", m, "loadClass 捕获 XWalk/UC") { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val name = chain.args[0] as? String ?: ""
                        if (name.contains("XWalkView") || name.contains("uc.webview")) {
                            val cls = r as? Class<*>
                            if (cls != null && hookedClasses.add(name)) {
                                for (ctor in cls.declaredConstructors) {
                                    intercept("bridge.ctor." + name.lowercase(), ctor, "捕获 $name") { c2 ->
                                        val r2 = c2.proceed()
                                        runCatching { (c2.thisObject as? View)?.let { capture(it) } }
                                        r2
                                    }
                                }
                                logger.info("loadClass ctor hook $name")
                            }
                        }
                    }
                    r
                }
            }
            logger.info("内桥已安装 pkg=$packageName")
        }
    }

    private fun retryCandidates(loader: ClassLoader?) {
        val reg = registrar ?: return
        for (cn in listOf("com.tenta.xwalk.refactor.XWalkView", "org.xwalk.core.XWalkView",
                "com.uc.webview.export.WebView",
                "com.ucpro.feature.webwindow.webview.WebViewImpl",
                "com.ucpro.feature.searchweb.webview.CompassContentWebView")) {
            if (!hookedClasses.add(cn)) continue
            val cls = runCatching { Class.forName(cn, false, loader) }.getOrNull()
            if (cls == null) { hookedClasses.remove(cn); continue }
            mlog?.info("retry ctor hook $cn")
            for (ctor in cls.declaredConstructors) {
                runCatching {
                    reg.intercept("bridge.ctor." + cn.lowercase(), ctor, "捕获 $cn") { chain ->
                        val r = chain.proceed()
                        runCatching { (chain.thisObject as? View)?.let { capture(it) } }
                        r
                    }
                }
            }
        }
    }

    private fun scan(root: View?) {
        mlog?.info("scan root=${root?.javaClass?.name}")
        if (root == null) return
        val stack = ArrayDeque<View>(); stack.add(root); var n = 0
        while (stack.isNotEmpty() && n++ < 2000) {
            val v = stack.removeLast()
            if (isWebViewLike(v)) capture(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
        }
        snapshot()
    }

    private fun isWebViewLike(v: View): Boolean {
        val n = v.javaClass.name
        return v is WebView || n.contains("XWalkView") || n.contains("webview", true)
    }

    private fun capture(v: View) {
        mlog?.info("capture ${v.javaClass.name}")
        synchronized(captured) {
            if (captured.none { it.get() === v }) captured.add(WeakReference(v))
        }
        // 非 UC 才开调试；UC capture-only
        if (v is WebView && !pkg.contains("quark") && !pkg.contains("ucmobile")) {
            runCatching { WebView.setWebContentsDebuggingEnabled(true) }
        }
        main.postDelayed({ snapshot() }, 800)
    }

    private fun evaluate(v: View, js: String, cb: (String?) -> Unit) {
        // 标准 WebView
        if (v is WebView) { v.evaluateJavascript(js) { cb(it) }; return }
        // UC/XWalk：反射找 evaluateJavascript(String, ValueCallback)
        runCatching {
            var c: Class<*>? = v.javaClass
            while (c != null) {
                val m = c.declaredMethods.firstOrNull {
                    (it.name == "evaluateJavascript" || it.name == "evaluateJavaScript") &&
                    it.parameterTypes.size == 2 }
                if (m != null) {
                    m.isAccessible = true
                    val cbType = m.parameterTypes[1]
                    val proxy = java.lang.reflect.Proxy.newProxyInstance(
                        v.javaClass.classLoader, arrayOf(cbType)
                    ) { _, _, args -> cb(args?.getOrNull(0)?.toString()); null }
                    mlog?.info("reflective eval ${v.javaClass.name}.${m.name} cb=${cbType.name}")
                    m.invoke(v, js, proxy); return
                }
                c = c.superclass
            }
            // BFS 解包 delegate/container/coreView
            for (f in v.javaClass.declaredFields) {
                f.isAccessible = true
                val inner = runCatching { f.get(v) }.getOrNull()
                if (inner is View && inner !== v && isWebViewLike(inner)) {
                    evaluate(inner, js, cb); return
                }
            }
            cb(null)
        }.onFailure { mlog?.warn("evaluate failed: $it"); cb(null) }
    }

    private fun snapshot() {
        val views = synchronized(captured) { captured.mapNotNull { it.get() } }
        val v = views.lastOrNull() ?: return
        val js = """(function(){var els=[];var all=document.querySelectorAll('a,button,input,textarea,select,h1,h2,h3,p,span,div,li,img');for(var i=0;i<all.length&&els.length<200;i++){var e=all[i];var t=(e.innerText||e.value||e.alt||'').trim().slice(0,120);if(!t&&e.tagName!=='INPUT')continue;var r=e.getBoundingClientRect();els.push({tag:e.tagName.toLowerCase(),text:e.type==='password'?'[REDACTED_PASSWORD]':t,href:e.href||'',bounds:[r.left,r.top,r.right,r.bottom]});}return JSON.stringify({url:location.href,title:document.title,elements:els});})()"""
        mlog?.info("snapshot evaluate pkg=$pkg view=${v.javaClass.name}")
        evaluate(v, js) { result ->
            mlog?.info("evaluate cb pkg=$pkg len=${result?.length}")
            if (result.isNullOrBlank() || result == "null") return@evaluate
            runCatching {
                val inner = org.json.JSONTokener(result).nextValue()?.toString() ?: return@runCatching
                val out = org.json.JSONObject(inner)
                    .put("source", "bridge_eval").put("package_name", pkg)
                    .put("captured_at_ms", System.currentTimeMillis())
                writeSnapshot(out.toString())
            }
        }
    }

    private fun writeSnapshot(text: String) {
        val dirs = listOfNotNull(
            appCtx?.getExternalFilesDir(null),
            File("/sdcard/Android/data/$pkg/files"),
            File("/data/local/tmp"))
        for (d in dirs) {
            val r = runCatching { d.mkdirs(); File(d, "eta_bridge.json").writeText(text);
                File("/data/local/tmp/eta_bridge_$pkg.json").writeText(text) }
            mlog?.info("write ${d.absolutePath} ok=${r.isSuccess} err=${r.exceptionOrNull()}")
            if (r.isSuccess) return
        }
    }
}
