// Works around WebKit bug 329421, which Safari 27.2.x and every iOS 27.2.x browser ship:
// once JavaScriptCore has optimised skiko.mjs's forwarders, `(...a) => (f = loadedWasm._.f)(...a)`,
// a JS tail call into a Wasm export loses its float arguments (0 and 1 arrive as NaN), Skia is
// handed broken sizes and Compose draws a white page. Routing every "./skiko.mjs" import through
// a plain function of this script before the module is instantiated restores drawing; checked on
// an iPhone with iOS 27.2.1 over https.
//
// This file is a classic script on purpose: no "use strict", no module.
// Remove it once iOS 27.3 is widespread or skiko ships its own fix (JetBrains/skiko#1371).
// https://bugs.webkit.org/show_bug.cgi?id=329421
// https://youtrack.jetbrains.com/issue/CMP-10986
(function () {
    var ua = navigator.userAgent;
    if (!/AppleWebKit/.test(ua) || /Chrome\/|Android/.test(ua)) return;

    function routeSkikoImports(imports) {
        var skiko = imports && imports["./skiko.mjs"];
        if (!skiko) return imports;
        var routed = {};
        Object.keys(skiko).forEach(function (name) {
            var fn = skiko[name];
            routed[name] = typeof fn === "function"
                ? function () { return fn.apply(this, arguments); }
                : fn;
        });
        var copy = Object.assign({}, imports);
        copy["./skiko.mjs"] = routed;
        return copy;
    }

    ["instantiate", "instantiateStreaming"].forEach(function (method) {
        var original = WebAssembly[method];
        if (typeof original !== "function") return;
        WebAssembly[method] = function (source, imports) {
            var args = Array.prototype.slice.call(arguments);
            args[1] = routeSkikoImports(imports);
            return original.apply(WebAssembly, args);
        };
    });
})();
