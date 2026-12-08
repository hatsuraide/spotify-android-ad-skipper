package com.bench.spotifyadskip;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Client-side ad-break skipper for the official Spotify Android build.
 *
 * Nothing here touches account state, entitlements, quality flags or downloads.
 * Account attributes and subscription type are never read or written.
 *
 * Trigger contract (rev 3):
 *   - fires ONLY on a track uri that literally starts with "spotify:ad:"
 *   - the AdBreakContext builder is NOT used; proto presence is not a break
 *   - one action per break, >=15 s between actions, in-flight re-entrancy guard
 *
 * Commands go through p.rt10, the model-command -> esperanto translator the app's
 * own player UI uses. It talks straight to the local ContextPlayer, so no
 * MediaSession.Callback context and no browser-client lookup is involved.
 *
 * Symbols are pinned to Spotify 9.2.6.2785 (versionCode 149179431).
 */
public final class AdSkipHook implements IXposedHookLoadPackage {

    private static final String TAG = "SpotifyAdSkip";
    private static final String TARGET_PACKAGE = "com.spotify.music";
    private static final String PROBE_ACTION = "com.bench.spotifyadskip.PROBE";

    /** The only uri prefix that may ever trigger an action. */
    private static final String AD_URI_PREFIX = "spotify:ad:";

    /** model command -> esperanto request translator; the real player entry point. */
    private static final String CLS_CMD_TRANSLATOR = "p.rt10";
    /** the player command impl; holds an rt10 in field "e" (fallback capture). */
    private static final String CLS_CMD_PLAYER = "p.rh51";
    private static final String FLD_PLAYER_TRANSLATOR = "e";

    private static final String CLS_SKIP_CMD =
            "com.spotify.player.model.command.SkipToNextTrackCommand";
    private static final String CLS_SEEK_CMD =
            "com.spotify.player.model.command.SeekToCommand";
    /** player state builder; its track(...) call carries the live track uri. */
    private static final String CLS_STATE_BUILDER =
            "com.spotify.player.model.AutoValue_PlayerState$Builder";

    private static final String M_SKIP_NEXT = "f"; // f(SkipToNextTrackCommand) -> Single
    private static final String M_SEEK = "e";      // e(SeekToCommand) -> Single

    /** Hard floor between any two actions, wall clock. */
    private static final long MIN_ACTION_INTERVAL_MS = 15_000L;
    /** No ad uri for this long ends the break and re-arms the one-shot. */
    private static final long BREAK_IDLE_MS = 20_000L;
    /** Compact state line; low rate on purpose. */
    private static final long HEARTBEAT_MS = 30_000L;
    /** Probe default seek target. */
    private static final long DEFAULT_SEEK_MS = 600_000L;

    private final Object lock = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile Object translator;
    private volatile Object playerImpl;
    private volatile Class<?> skipCommandClass;
    private volatile Class<?> seekCommandClass;
    private volatile Class<?> consumerClass;

    // break state, all guarded by lock
    private long lastAdUriAt;
    private long lastActionAt;
    private long lastHeartbeatAt;
    private int breakSeq;
    private boolean actedThisBreak;
    private boolean inFlight;
    private String currentUri;
    private String lastLoggedAdUri;
    private long actionsTotal;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        log("attached to " + lpparam.packageName + " pid=" + android.os.Process.myPid());
        try {
            installCommandCapture(lpparam.classLoader);
            installTrackTrigger(lpparam.classLoader);
            installProbe();
            log("install complete");
        } catch (Throwable t) {
            logError("install failed", t);
        }
    }

    // ---------------------------------------------------------------- capture

    private void installCommandCapture(ClassLoader loader) {
        skipCommandClass = XposedHelpers.findClassIfExists(CLS_SKIP_CMD, loader);
        seekCommandClass = XposedHelpers.findClassIfExists(CLS_SEEK_CMD, loader);
        if (skipCommandClass == null) {
            log("MISSING " + CLS_SKIP_CMD + " (skip disabled)");
        }
        if (seekCommandClass == null) {
            log("MISSING " + CLS_SEEK_CMD + " (seek disabled)");
        }

        Class<?> translatorCls = XposedHelpers.findClassIfExists(CLS_CMD_TRANSLATOR, loader);
        if (translatorCls != null) {
            XposedBridge.hookAllConstructors(translatorCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    boolean first = translator == null;
                    translator = param.thisObject;
                    if (first) {
                        log("captured command translator " + param.thisObject.getClass().getName());
                    }
                }
            });
            log("hooked " + CLS_CMD_TRANSLATOR + " constructors");
        } else {
            log("MISSING " + CLS_CMD_TRANSLATOR);
        }

        Class<?> playerCls = XposedHelpers.findClassIfExists(CLS_CMD_PLAYER, loader);
        if (playerCls != null) {
            XposedBridge.hookAllConstructors(playerCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    playerImpl = param.thisObject;
                }
            });
            log("hooked " + CLS_CMD_PLAYER + " constructors (fallback)");
        } else {
            log("MISSING " + CLS_CMD_PLAYER + " (fallback only)");
        }
    }

    /** Prefers a captured translator, falls back to the player impl's field. */
    private Object translator() {
        Object direct = translator;
        if (direct != null) {
            return direct;
        }
        Object impl = playerImpl;
        if (impl == null) {
            return null;
        }
        try {
            Object nested = XposedHelpers.getObjectField(impl, FLD_PLAYER_TRANSLATOR);
            if (nested != null) {
                translator = nested;
                log("recovered command translator from " + CLS_CMD_PLAYER);
            }
            return nested;
        } catch (Throwable t) {
            logError("translator recovery failed", t);
            return null;
        }
    }

    // ---------------------------------------------------------------- trigger

    /**
     * Sole trigger. Reads the uri of every track the player state is handed and
     * lets it go unless it is literally an ad uri.
     */
    private void installTrackTrigger(ClassLoader loader) {
        Class<?> builder = XposedHelpers.findClassIfExists(CLS_STATE_BUILDER, loader);
        if (builder == null) {
            log("MISSING " + CLS_STATE_BUILDER + " (ad detection disabled)");
            return;
        }
        XposedBridge.hookAllMethods(builder, "track", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object track = param.args.length > 0 ? param.args[0] : null;
                    if (track == null) {
                        return;
                    }
                    Object uri = XposedHelpers.callMethod(track, "uri");
                    if (!(uri instanceof String)) {
                        return;
                    }
                    onUri((String) uri);
                } catch (Throwable t) {
                    logError("track hook failed", t);
                }
            }
        });
        log("hooked " + CLS_STATE_BUILDER + "#track");
    }

    /** Every uri the player state sees funnels through here. */
    void onUri(String uri) {
        long now = SystemClock.elapsedRealtime();
        heartbeat(now, uri);

        if (!uri.startsWith(AD_URI_PREFIX)) {
            return;
        }

        final int seq;
        synchronized (lock) {
            if (now - lastAdUriAt > BREAK_IDLE_MS) {
                breakSeq++;
                actedThisBreak = false;
            }
            lastAdUriAt = now;

            if (!uri.equals(lastLoggedAdUri)) {
                lastLoggedAdUri = uri;
                log("ad uri=" + uri + " break=" + breakSeq);
            }

            if (actedThisBreak) {
                return; // one action per break
            }
            if (inFlight) {
                return; // re-entrancy: our own command is still landing
            }
            if (now - lastActionAt < MIN_ACTION_INTERVAL_MS) {
                return; // wall-clock floor
            }
            actedThisBreak = true;
            inFlight = true;
            lastActionAt = now;
            actionsTotal++;
            seq = breakSeq;
        }

        log("ad break " + seq + " -> skip-next");
        main.post(() -> {
            try {
                skipNext();
            } finally {
                inFlight = false;
            }
        });
    }

    /** At most one line per HEARTBEAT_MS, so ordinary playback stays quiet. */
    private void heartbeat(long now, String uri) {
        synchronized (lock) {
            currentUri = uri;
            if (now - lastHeartbeatAt < HEARTBEAT_MS) {
                return;
            }
            lastHeartbeatAt = now;
            if (uri.startsWith(AD_URI_PREFIX)) {
                return; // the ad path logs its own line
            }
            log("heartbeat uri=" + uri + " actions=" + actionsTotal + " breaks=" + breakSeq);
        }
    }

    // ---------------------------------------------------------------- commands

    void skipNext() {
        Object target = translator();
        if (target == null) {
            log("skip-next: no command translator captured yet");
            return;
        }
        if (skipCommandClass == null) {
            log("skip-next: command class missing");
            return;
        }
        try {
            Object command = XposedHelpers.callStaticMethod(skipCommandClass, "create");
            Object single = XposedHelpers.callMethod(target, M_SKIP_NEXT, command);
            subscribe(single, "skip-next");
        } catch (Throwable t) {
            logError("skip-next failed", t);
        }
    }

    void seekTo(long positionMs) {
        Object target = translator();
        if (target == null) {
            log("seek: no command translator captured yet");
            return;
        }
        if (seekCommandClass == null) {
            log("seek: command class missing");
            return;
        }
        try {
            Object command = XposedHelpers.callStaticMethod(seekCommandClass, "create", positionMs);
            Object single = XposedHelpers.callMethod(target, M_SEEK, command);
            subscribe(single, "seek(" + positionMs + ")");
        } catch (Throwable t) {
            logError("seek failed", t);
        }
    }

    /** Subscribes to the command Single and reports what the player actually said. */
    private void subscribe(Object single, String label) {
        if (single == null) {
            log(label + " -> translator returned null");
            return;
        }
        try {
            ClassLoader loader = single.getClass().getClassLoader();
            if (consumerClass == null) {
                consumerClass = Class.forName("io.reactivex.rxjava3.functions.Consumer",
                        false, loader);
            }
            Object onSuccess = Proxy.newProxyInstance(loader, new Class<?>[]{consumerClass},
                    new ResultHandler(label, false));
            Object onError = Proxy.newProxyInstance(loader, new Class<?>[]{consumerClass},
                    new ResultHandler(label, true));
            Method method = single.getClass().getMethod("subscribe", consumerClass, consumerClass);
            method.invoke(single, onSuccess, onError);
        } catch (Throwable t) {
            logError(label + " subscribe failed", t);
        }
    }

    private final class ResultHandler implements InvocationHandler {
        private final String label;
        private final boolean error;

        ResultHandler(String label, boolean error) {
            this.label = label;
            this.error = error;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("accept".equals(name) && args != null && args.length == 1) {
                Object value = args[0];
                if (value instanceof Throwable) {
                    log(label + " -> player rejected: " + describe((Throwable) value));
                } else if (error) {
                    log(label + " -> error channel: " + value);
                } else {
                    log(label + " -> player accepted: " + value);
                }
                return null;
            }
            if ("equals".equals(name)) {
                return proxy == (args == null ? null : args[0]);
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("toString".equals(name)) {
                return TAG + "-" + label;
            }
            return null;
        }
    }

    private static String describe(Throwable t) {
        Throwable root = t;
        while (root instanceof InvocationTargetException && root.getCause() != null) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return root.getClass().getName() + (message == null ? "" : ": " + message);
    }

    // ---------------------------------------------------------------- probe

    /**
     * Diagnostic entry points. Nothing here bypasses the trigger rules.
     *
     *   op=skip                    call the player primitive directly
     *   op=seek [pos]              call the seek primitive directly
     *   op=ad [uri=spotify:ad:x]   feed the real trigger path (debounce included)
     *   op=track uri=spotify:...   feed a non-ad uri, must be ignored
     */
    private void installProbe() {
        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Context context = (Context) param.thisObject;
                IntentFilter filter = new IntentFilter(PROBE_ACTION);
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context ctx, Intent intent) {
                        String op = intent.getStringExtra("op");
                        String uri = intent.getStringExtra("uri");
                        long pos = intent.getLongExtra("pos", DEFAULT_SEEK_MS);

                        if ("ad".equals(op) || "track".equals(op)) {
                            String target = uri == null
                                    ? ("ad".equals(op) ? AD_URI_PREFIX + "probe" : "spotify:track:probe")
                                    : uri;
                            log("probe op=" + op + " uri=" + target);
                            main.post(() -> onUri(target));
                            return;
                        }

                        log("probe op=" + op);
                        main.post(() -> {
                            if ("seek".equals(op)) {
                                seekTo(pos);
                            } else if ("both".equals(op)) {
                                skipNext();
                                seekTo(pos);
                            } else {
                                skipNext();
                            }
                        });
                    }
                };
                try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                    } else {
                        context.registerReceiver(receiver, filter);
                    }
                    log("probe receiver registered");
                } catch (Throwable t) {
                    logError("probe register failed", t);
                }
            }
        });
    }

    // ---------------------------------------------------------------- logging

    private static void log(String message) {
        Log.i(TAG, message);
        XposedBridge.log(TAG + ": " + message);
    }

    private static void logError(String message, Throwable t) {
        Log.e(TAG, message, t);
        XposedBridge.log(TAG + " ERROR: " + message + " -> " + t);
    }
}
