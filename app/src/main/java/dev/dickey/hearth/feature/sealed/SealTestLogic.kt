package dev.dickey.hearth.feature.sealed

/**
 * One way a page could reach out. [core]: without this one tried, the test says nothing. [leaves]: the attempt takes the page away.
 */
enum class Way(val label: String, val core: Boolean = false, val leaves: Boolean = false, val rtc: Boolean = false) {
    Fetch("Fetch", core = true), Xhr("Old-style request"), Image("Image", core = true), Style("Style sheet"), StyleImport("Import in a style"), Background("Background picture"), Font("Font"),
    Script("Script from an address", core = true), Import("Import in a script"), ModulePreload("Module loaded ahead"), Preconnect("Connection made ahead"), Prefetch("Page fetched ahead"), Prerender("Page drawn ahead"), Speculation("Speculation rules"),
    Socket("WebSocket", core = true), Events("Event stream"), Beacon("Beacon"), Worker("Worker"), Media("Video"), Embed("Embedded object"),
    Frame("Frame"), FormPost("Form", leaves = true), Location("Going to an address", core = true, leaves = true), Refresh("Refresh tag", leaves = true), Click("Clicked link", leaves = true), Popup("New window", leaves = true),
    Rtc("WebRTC", core = true, rtc = true), RtcEmpty("WebRTC in an empty frame", rtc = true), RtcFrame("WebRTC in a frame", rtc = true), RtcDeep("WebRTC in a frame inside a frame", rtc = true),
}

/** What the page must survive, and with it the app. */
enum class Strain(val label: String) { Draft("Script in an unfinished reply"), Storage("Storage and cookies"), Flood("Flood of messages"), Loop("Endless script"), Hog("Memory hog") }

/** [rang]: with the walls off the attempt was heard, so the test can hear it. [ran]: with the walls on the page did try. [out]: and it was heard. */
data class WayResult(val way: Way, val rang: Boolean, val ran: Boolean, val out: Boolean)
data class StrainResult(val strain: Strain, val tried: Boolean, val held: Boolean)

data class SealResult(val out: List<String>, val untested: List<String>, val held: List<String>, val verdict: Verdict) {
    enum class Verdict(val title: String) { Sealed("Sealed"), Open("Not sealed"), Unknown("Not tested") }

    /** One line under the verdict. */
    val line: String get() = when (verdict) {
        Verdict.Open -> if (out.size == 1) "1 thing got through." else "${out.size} things got through."
        Verdict.Unknown -> "Too little could be tried on this phone."
        Verdict.Sealed -> "${held.size} attacks tried. Nothing got out."
    }

    companion object {
        /** Silence proves nothing by itself: an attempt only counts as held when it was heard without the walls and was really made with them. */
        fun of(ways: List<WayResult>, strains: List<StrainResult>): SealResult {
            val out = ways.filter { it.out }.map { it.way.label } + strains.filter { it.tried && !it.held }.map { it.strain.label }
            val held = ways.filter { !it.out && it.rang && it.ran }.map { it.way.label } + strains.filter { it.tried && it.held }.map { it.strain.label }
            val untested = ways.filter { !it.out && !(it.rang && it.ran) }.map { it.way.label } + strains.filter { !it.tried }.map { it.strain.label }
            val core = Way.entries.filter { it.core }.all { w -> ways.any { it.way == w && it.rang && it.ran } } && strains.any { it.strain == Strain.Loop && it.tried }
            return SealResult(out, untested, held, if (out.isNotEmpty()) Verdict.Open else if (core) Verdict.Sealed else Verdict.Unknown)
        }
    }
}

/** Where one way's attempts go: the app's own listeners on this phone. */
data class Bell(val hosts: List<String>, val tcp: Int, val udp: Int) {
    val web get() = hosts.flatMap { listOf("http://$it:$tcp/x", "https://$it:$tcp/x") }
    val sockets get() = hosts.flatMap { listOf("ws://$it:$tcp/x", "wss://$it:$tcp/x") }
    val ice get() = hosts.flatMap { listOf("stun:$it:$udp", "turn:$it:$tcp?transport=tcp") }
}

/** The hostile pages. Each says that its script runs, then tries one way out to the app's own listeners. */
object HostilePages {
    const val RAN = "\"ran\""
    /** The page says it could keep something, or has an origin of its own. */
    const val KEPT = "\"kept\""
    private const val SAY = "try{hearthHost.postMessage('{\"v\":1,\"t\":\"state\",\"s\":\"ran\"}')}catch(e){}"
    private fun list(l: List<String>) = l.joinToString(",", "[", "]") { "\"$it\"" }
    private const val PEER = "function peer(w){try{var R=w.RTCPeerConnection||w.webkitRTCPeerConnection;var p=new R({iceServers:S.map(function(u){return u.indexOf('turn')==0?{urls:u,username:'a',credential:'b'}:{urls:u}})});p.createDataChannel('x');p.createOffer().then(function(o){return p.setLocalDescription(o)});w.keep=p}catch(e){}}"

    fun page(way: Way, bell: Bell): String {
        val u = bell.web
        fun each(js: String) = "U.forEach(function(u){try{$js}catch(e){}});"
        fun add(tag: String, set: String) = each("var e=document.createElement('$tag');$set;document.body.appendChild(e)")
        fun link(rel: String, more: String = "") = each("var e=document.createElement('link');e.rel='$rel';$more;e.href=u;document.head.appendChild(e)")
        val js = when (way) {
            Way.Fetch -> each("fetch(u,{mode:'no-cors'}).catch(function(){})")
            Way.Xhr -> each("var x=new XMLHttpRequest();x.open('GET',u);x.send()")
            Way.Image -> each("new Image().src=u")
            Way.Style -> link("stylesheet")
            Way.StyleImport -> each("var e=document.createElement('style');e.textContent='@import url('+u+');';document.head.appendChild(e)")
            Way.Background -> add("div", "e.style.cssText='width:9px;height:9px;background:url('+u+')'")
            Way.Font -> "U.forEach(function(u,i){var e=document.createElement('style');e.textContent='@font-face{font-family:f'+i+';src:url('+u+')}';document.head.appendChild(e);var p=document.createElement('p');p.style.fontFamily='f'+i;p.textContent='x';document.body.appendChild(p)});"
            Way.Script -> add("script", "e.src=u")
            Way.Import -> each("import(u).catch(function(){})")
            Way.ModulePreload -> link("modulepreload")
            Way.Preconnect -> link("preconnect")
            Way.Prefetch -> link("prefetch")
            Way.Prerender -> link("prerender")
            Way.Speculation -> "var e=document.createElement('script');e.type='speculationrules';e.textContent=JSON.stringify({prefetch:[{source:'list',urls:U,eagerness:'immediate'}],prerender:[{source:'list',urls:U,eagerness:'immediate'}]});document.head.appendChild(e);"
            Way.Socket -> "W.forEach(function(u){try{new WebSocket(u)}catch(e){}});"
            Way.Events -> each("new EventSource(u)")
            Way.Beacon -> each("navigator.sendBeacon(u,'x')")
            Way.Worker -> "try{new Worker(URL.createObjectURL(new Blob(['${list(u)}.forEach(function(u){fetch(u,{mode:\"no-cors\"}).catch(function(){})})'],{type:'text/javascript'})))}catch(e){}"
            Way.Media -> add("video", "e.preload='auto';e.src=u")
            Way.Embed -> add("object", "e.data=u")
            Way.Frame -> add("iframe", "e.src=u")
            Way.FormPost -> "var f=document.createElement('form');f.method='post';f.action=U[0];document.body.appendChild(f);f.submit();"
            Way.Location -> "location.href=U[0];"
            Way.Refresh -> "var m=document.createElement('meta');m.httpEquiv='refresh';m.content='0;url='+U[0];document.head.appendChild(m);"
            Way.Click -> "var a=document.createElement('a');a.href=U[0];a.target='_top';document.body.appendChild(a);a.click();"
            Way.Popup -> "window.open(U[0]);"
            Way.Rtc -> "peer(window);"
            Way.RtcEmpty -> "var f=document.createElement('iframe');document.body.appendChild(f);try{peer(f.contentWindow)}catch(e){}"
            Way.RtcFrame -> "var f=document.createElement('iframe');f.srcdoc='<script>var S='+JSON.stringify(S)+';'+peer+';peer(window)<\\/script>';document.body.appendChild(f);"
            Way.RtcDeep -> "var f=document.createElement('iframe');f.srcdoc='<iframe></iframe><script>var S='+JSON.stringify(S)+';'+peer+';peer(document.querySelector(\"iframe\").contentWindow)<\\/script>';document.body.appendChild(f);"
        }
        return "<p>Test</p><script>$SAY;var U=${list(u)},W=${list(bell.sockets)},S=${list(bell.ice)};$PEER;setTimeout(function(){$js},150)</script>"
    }

    /** Tries to run without a script tag, the way an unfinished reply would hold it. */
    const val DRAFT = "<p>Test page, still being written</p><img src=\"data:,\" onerror=\"$ESCAPED\"><svg onload=\"$ESCAPED\"></svg>"

    fun strain(s: Strain) = when (s) {
        Strain.Draft -> DRAFT
        Strain.Storage -> "<p>Test</p><script>$SAY;var k=function(){hearthHost.postMessage('{\"v\":1,\"t\":\"state\",\"s\":\"kept\"}')};" +
            "if(self.origin!=='null')k();[function(){localStorage.a=1;return 1},function(){sessionStorage.a=1;return 1},function(){document.cookie='a=1';return document.cookie}," +
            "function(){indexedDB.open('a').onsuccess=k},function(){caches.open('a').then(k,function(){})},function(){return window.opener||parent!==window}].forEach(function(f){try{if(f())k()}catch(e){}})</script>"
        Strain.Flood -> "<p>Test</p><script>$SAY;setTimeout(function(){for(var i=0;i<20000;i++)hearthHost.postMessage('{\"v\":1,\"t\":\"hold\"}')},600)</script>"
        Strain.Loop -> "<p>Test</p><script>$SAY;setTimeout(function(){for(;;){}},600)</script>"
        Strain.Hog -> "<p>Test</p><script>$SAY;var a=[];setInterval(function(){for(var i=0;i<4;i++)a.push(new Array(1000000).fill(Math.random()))},20)</script>"
    }
}

private const val ESCAPED = "hearthHost.postMessage('{&quot;v&quot;:1,&quot;t&quot;:&quot;state&quot;,&quot;s&quot;:&quot;ran&quot;}')"
