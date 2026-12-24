package io.github.mangi.eta.agent.inspect;
import android.content.Context;
import java.lang.reflect.Method;
public class MuseInspectProbe {
    public long magicA = 0x4d55534541525431L;
    public long magicB = 0x4d55534541525432L;
    public int sentinel = 0x4d555345;
    public String ascii = "MUSE_ART_PROBE_ASCII";
    public String chinese = "Muse透视探针";
    public String className = "io.github.mangi.eta.agent.inspect.MuseInspectProbe";
    public String[] array = {"MUSE", "ART", "PROBE"};
    public Object windowManager;
    public Object windowManagerGlobal;
    public static long STATIC_MAGIC = 0x4d55534553544154L;
    public static MuseInspectProbe instance;
    public MuseInspectProbe() {}
    public static synchronized MuseInspectProbe ensure(Context ctx) {
        if (instance == null) instance = new MuseInspectProbe();
        try { if (ctx != null) instance.windowManager = ctx.getApplicationContext().getSystemService(Context.WINDOW_SERVICE); } catch (Throwable ignored) {}
        if (instance.windowManagerGlobal == null) {
            try { Class<?> g = Class.forName("android.view.WindowManagerGlobal");
                Method m = g.getDeclaredMethod("getInstance"); m.setAccessible(true);
                instance.windowManagerGlobal = m.invoke(null);
            } catch (Throwable ignored) {}
        }
        return instance;
    }
}
