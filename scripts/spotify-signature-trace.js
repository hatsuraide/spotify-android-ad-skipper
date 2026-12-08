// Trace how Spotify decides it isn't itself: who asks for its signature,
// and whether anything reads its own base.apk. Diagnostic only.
Java.perform(function () {
    var TAG = "Trace";
    function log(s) { console.log(TAG + ": " + s); }
    function stack() {
        try { return Java.use("android.util.Log").getStackTraceString(Java.use("java.lang.Throwable").$new()).split("\n").slice(0, 12).join("\n"); }
        catch (e) { return String(e); }
    }

    try {
        var PM = Java.use("android.app.ApplicationPackageManager");
        PM.getPackageInfo.overloads.forEach(function (o) {
            o.implementation = function () {
                var r = o.call(this, ...arguments);
                try {
                    var pkg = String(arguments[0]);
                    var flags = arguments.length > 1 ? String(arguments[1]) : "?";
                    if (pkg.indexOf("spotify") >= 0) {
                        log("getPackageInfo(" + pkg + ", " + flags + ") signatures=" + (r.signatures ? r.signatures.length : "null") + " signingInfo=" + (r.signingInfo ? "yes" : "no"));
                    }
                } catch (e) { log("pkg hook err " + e); }
                return r;
            };
        });
        log("hooked ApplicationPackageManager.getPackageInfo");
    } catch (e) { log("PM hook failed " + e); }

    ["java.io.FileInputStream", "java.io.RandomAccessFile"].forEach(function (cls) {
        try {
            var C = Java.use(cls);
            C.$init.overloads.forEach(function (o) {
                o.implementation = function () {
                    try {
                        var p = String(arguments[0]);
                        if (p.indexOf("base.apk") >= 0 || p.indexOf("com.spotify.music") >= 0 && p.indexOf(".apk") >= 0) {
                            log(cls + " open " + p + "\n" + stack());
                        }
                    } catch (e) { }
                    return o.call(this, ...arguments);
                };
            });
            log("hooked " + cls);
        } catch (e) { log(cls + " hook failed " + e); }
    });

    try {
        var SInfo = Java.use("android.content.pm.SigningInfo");
        ["getApkContentsSigners", "getSigningCertificateHistory"].forEach(function (m) {
            SInfo[m].implementation = function () {
                log("SigningInfo." + m + " called\n" + stack());
                return this[m]();
            };
        });
        log("hooked SigningInfo getters");
    } catch (e) { log("SigningInfo hook failed " + e); }

    log("ready");
});
