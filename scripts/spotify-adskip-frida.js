// Frida ad-skip for Spotify 9.2.6.2785 — no APK modification, stock signature.
// Triggers only on spotify:ad: URIs, one action per break, 15s floor, in-flight guard.

var TAG = "AdSkipF";
var AD_PREFIX = "spotify:ad:";
var MIN_INTERVAL = 15000;
var BREAK_IDLE = 20000;

var translator = null;
var skipClass = null;
var lastAction = 0;
var acted = false;
var inFlight = false;
var lastAdAt = 0;
var currentUri = "";

function log(s) { console.log(TAG + ": " + s); }

function uriOf(obj) {
    try {
        var cls = obj.getClass();
        var methods = cls.getMethods();
        for (var i = 0; i < methods.length; i++) {
            var m = methods[i];
            if (m.getParameterTypes().length === 0 && (m.getName() === "uri" || m.getName() === "getUri")) {
                var v = m.invoke(obj);
                if (v !== null) return String(v);
            }
        }
        var fields = cls.getDeclaredFields();
        for (var j = 0; j < fields.length; j++) {
            var f = fields[j];
            if (f.getType().getName() === "java.lang.String") {
                f.setAccessible(true);
                var sv = f.get(obj);
                if (sv !== null && String(sv).indexOf("spotify:") === 0) return String(sv);
            }
        }
    } catch (e) {
        log("uriOf failed " + e);
    }
    return null;
}

function fire(uri) {
    var now = Date.now();
    if (inFlight) return;
    if (acted && (now - lastAction) < MIN_INTERVAL) return;
    if ((now - lastAction) < MIN_INTERVAL) return;
    if (translator === null || skipClass === null) { log("no translator/command, cannot act"); return; }
    inFlight = true;
    acted = true;
    lastAction = now;
    try {
        var cmd = skipClass.create();
        translator.f(cmd);
        log("ad uri=" + uri + " -> SkipNext dispatched");
        inFlight = false;
    } catch (e) {
        log("dispatch failed: " + e);
        inFlight = false;
    }
}

Java.perform(function () {
    log("attached, pid=" + Process.id);

    try {
        skipClass = Java.use("com.spotify.player.model.command.SkipToNextTrackCommand");
        log("skip command class resolved");
    } catch (e) {
        log("MISSING skip command class: " + e);
    }

    try {
        var T = Java.use("p.rt10");
        T.$init.overloads.forEach(function (overload) {
            overload.implementation = function () {
                var r = overload.call(this, ...arguments);
                if (translator === null) { translator = this; log("captured command translator"); }
                return r;
            };
        });
        log("hooked p.rt10 constructors");
    } catch (e) {
        log("MISSING p.rt10: " + e);
    }

    try {
        var SB = Java.use("com.spotify.player.model.AutoValue_PlayerState$Builder");
        SB.track.overloads.forEach(function (overload) {
            overload.implementation = function () {
                try {
                    var arg = arguments[0];
                    if (arg !== null) {
                        var uri = uriOf(arg);
                        if (uri !== null && uri !== currentUri) {
                            currentUri = uri;
                            if (uri.indexOf(AD_PREFIX) === 0) {
                                lastAdAt = Date.now();
                                log("ad uri seen " + uri);
                                fire(uri);
                            }
                        }
                    }
                } catch (e) { log("track hook error " + e); }
                return overload.call(this, ...arguments);
            };
        });
        log("hooked PlayerState$Builder.track");
    } catch (e) {
        log("MISSING state builder: " + e);
    }

    setInterval(function () {
        if (acted && (Date.now() - lastAdAt) > BREAK_IDLE) {
            acted = false;
            log("break over, re-armed");
        }
    }, 5000);

    log("ready");
});
