package app.vela.web

import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import app.vela.core.data.MenuPhotos
import app.vela.core.model.Place
import app.vela.core.model.PlaceMenu
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.math.BigInteger
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fetches a restaurant's full Menu tab content (explicit Menu link, named/Popular dish highlights,
 * menu scan photos, provider attribution, and structured menu sections with prices, descriptions,
 * and dish thumbnails) through a hidden Chromium [WebView] on Google's public desktop Search
 * Knowledge Panel (`?ludocid=<cid>&hl=en`).
 *
 * Anonymous / no-login, keyless (no Play Services or API key required). Verifies that the rendered
 * Knowledge Panel matches the requested [Place.featureId] / CID before returning any data so
 * unrelated venues can never leak in. Image/font/media subresources are blocked because only the
 * DOM attributes (`src` / `data-src`) and text are read.
 */
@Singleton
class WebMenuFetcher @Inject constructor(
    @ApplicationContext context: Context,
) : HiddenWebView(context, "menu") {
    private val partials = ConcurrentHashMap<String, (String) -> Unit>()
    private val injected = java.util.Collections.synchronizedSet(HashSet<String>())
    private val targets = ConcurrentHashMap<String, Pair<String, String>>() // reqId -> (featureId, cid)

    private val redirectClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val cache = object : LinkedHashMap<String, PlaceMenu>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlaceMenu>) = size > 32
    }

    override fun bridge(): Any = MenuBridge()

    private inner class MenuBridge {
        @JavascriptInterface
        fun onResult(id: String, payload: String) = deliver(id, payload)

        @JavascriptInterface
        fun onPartial(id: String, payload: String) {
            partials[id]?.invoke(payload)
        }

        @JavascriptInterface
        fun onInfo(id: String, json: String) {
            Log.i(TAG, "$id $json")
        }
    }

    /** Returns cached menu data immediately if present, otherwise loads the place's public Search
     *  Knowledge Panel, opens its Menu overlay, and extracts the full menu structure. */
    suspend fun fetch(
        place: Place,
        onPartial: ((PlaceMenu) -> Unit)? = null,
    ): PlaceMenu {
        val fid = place.featureId?.takeIf { it.contains(":") } ?: return PlaceMenu()
        val cid = cidOf(fid) ?: return PlaceMenu()
        synchronized(cache) { cache[fid] }?.let { return it }

        val query = MenuPhotos.buildSearchMenuQuery(place.name, place.address)
        if (query.isBlank()) return PlaceMenu()
        val url = "https://www.google.com/search?q=${URLEncoder.encode(query, "UTF-8")}&ludocid=$cid&hl=en"

        val raw = session {
            var reqId = ""
            try {
                request(TOTAL_TIMEOUT_MS) { id ->
                    reqId = id
                    targets[id] = fid to cid
                    if (onPartial != null) {
                        partials[id] = { partialJson ->
                            val parsed = MenuPhotos.parseSearchMenuPayload(partialJson)
                            if (!parsed.isEmpty) onPartial(parsed)
                        }
                    }
                    evaluate("try{document.documentElement.innerHTML=''}catch(e){}")
                    load(url, id)
                    main.postDelayed({ inject(id) }, MAX_LOAD_MS)
                }
            } finally {
                partials.remove(reqId)
                injected.remove(reqId)
                targets.remove(reqId)
            }
        } ?: return PlaceMenu()

        var parsed = MenuPhotos.parseSearchMenuPayload(raw)
        val rawMenuUrl = parsed.menuUrl
        if (rawMenuUrl != null) {
            val resolved = resolveMenuRedirect(rawMenuUrl)
            if (resolved != null && resolved != rawMenuUrl) {
                parsed = parsed.copy(menuUrl = resolved)
            }
        }
        Log.i(
            TAG,
            "parsed fid=$fid link=${parsed.menuUrl != null} pages=${parsed.menuPages.size} " +
                "highlights=${parsed.highlights.size} sections=${parsed.sections.size}",
        )
        if (!parsed.isEmpty) {
            synchronized(cache) { cache[fid] = parsed }
        }
        return parsed
    }

    /** Resolves Google's `/goto?url=...` or `/url?...` menu redirect wrapper to the restaurant's
     *  clean menu URL without loading the target page. */
    private suspend fun resolveMenuRedirect(url: String): String? = withContext(Dispatchers.IO) {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return@withContext url
        val host = uri.host.orEmpty().lowercase()
        val isGoogle = host == "google.com" || host.endsWith(".google.com")
        if (!isGoogle) return@withContext url
        val path = uri.path.orEmpty()
        if (path == "/url") {
            val direct = uri.getQueryParameter("q") ?: uri.getQueryParameter("url")
            MenuPhotos.validHttpUrl(direct)?.takeIf { !isGoogleHost(it) }?.let { return@withContext it }
        }
        if (path != "/goto" && path != "/url") return@withContext null
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", app.vela.core.config.CalibrationStore.latest.userAgent)
                .get()
                .build()
            redirectClient.newCall(req).execute().use { resp ->
                val loc = resp.header("Location")
                MenuPhotos.validHttpUrl(loc)?.takeIf { !isGoogleHost(it) }
            }
        }.getOrNull() ?: url
    }

    private fun isGoogleHost(url: String): Boolean {
        val h = runCatching { Uri.parse(url).host.orEmpty().lowercase() }.getOrDefault("")
        return h == "google.com" || h.endsWith(".google.com")
    }

    override fun allowNavigation(url: Uri): Boolean {
        val host = url.host.orEmpty().lowercase()
        return host == "google.com" || host.endsWith(".google.com")
    }

    override fun shouldBlockResource(request: WebResourceRequest): Boolean {
        val url = request.url ?: return false
        val host = url.host.orEmpty().lowercase()
        val path = url.path.orEmpty().lowercase()
        if (host.endsWith(".googleusercontent.com") || host == "googleusercontent.com") return true
        if (host.startsWith("encrypted-tbn")) return true
        if (path.endsWith(".woff2") || path.endsWith(".woff") || path.endsWith(".ttf") ||
            path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
            path.endsWith(".webp") || path.endsWith(".mp4") || path.endsWith(".webm")
        ) return true
        if (path.startsWith("/maps/vt")) return true
        return false
    }

    override fun configure(view: WebView) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setCookie("https://www.google.com", "SOCS=CAESHAgBEhJnd3NfMjAyNDAxMDEtMF9SQzEaAmVuIAEaBgiA_LyaBg; path=/; domain=.google.com")
        cm.setCookie("https://www.google.com", "CONSENT=YES+; path=/; domain=.google.com")
        cm.setAcceptThirdPartyCookies(view, true)
        val density = view.resources.displayMetrics.density.coerceAtLeast(1f)
        val w = (WV_WIDTH_DP * density).toInt().coerceIn(1280, 4096)
        val h = (WV_HEIGHT_DP * density).toInt().coerceIn(1800, 4800)
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, w, h)
    }

    override fun onPageFinished(view: WebView, url: String?, requestId: String) {
        main.postDelayed({ inject(requestId) }, SETTLE_MS)
    }

    private fun inject(id: String) {
        val target = targets[id] ?: return
        if (!isPending(id) || !injected.add(id)) return
        webView?.evaluateJavascript(JsNames.of(extractScript(id, target.first, target.second)), null)
    }

    private fun cidOf(featureId: String): String? {
        val low = featureId.substringAfter(":", "").removePrefix("0x").ifBlank { return null }
        return runCatching { BigInteger(low, 16).toString() }.getOrNull()
    }

    internal fun extractScript(id: String, featureId: String, cid: String): String {
        val idj = jsStr(id)
        val fidj = jsStr(featureId.lowercase())
        val cidj = jsStr(cid)
        return """
            (function(){
              var ID=$idj, FID=$fidj, CID=$cidj;
              var tries=0, consentClicked=false, expandedMore=false, menuClicked=false;
              var rhsSeenAt=0, clickedAt=0, overlaySeenAt=0, menuUrl='', partialSent=false;
              var MENU_ROW_RE=/^menu\s*:/i;
              var MENU_BTN_RE=/^menu$/i;
              var MORE_BTN_RE=/^\+\d+$/;
              var POPULAR_RE=/^popular$/i;
              var HIGHLIGHTS_RE=/^menu highlights$/i;
              var VIEW_MENU_RE=/^view the menu$/i;
              var PROVIDED_RE=/^provided by\b/i;

              function txt(el){ return (el && el.textContent || '').replace(/\u00a0/g,' ').replace(/\s+/g,' ').trim(); }
              function leavesOf(el){
                var out=[];
                var all=el.querySelectorAll('*');
                for(var i=0;i<all.length;i++){
                  if(all[i].children.length===0){
                    var t=txt(all[i]);
                    if(t) out.push(t);
                  }
                }
                if(!out.length){ var t0=txt(el); if(t0) out.push(t0); }
                return out;
              }
              function imgUrl(img){
                if(!img) return '';
                var cands=[img.getAttribute('data-src'), img.getAttribute('data-iurl'), img.currentSrc, img.src];
                for(var i=0;i<cands.length;i++){
                  var u=(cands[i]||'').trim();
                  if(u && u.indexOf('https://')===0 && u.indexOf('googleusercontent.com')>=0) return u;
                }
                return '';
              }
              function insideCenter(el){ return !!(el && el.closest && el.closest('#center_col')); }
              function findLeaf(re, root){
                var scope=root || document;
                var all=scope.querySelectorAll('*');
                for(var i=0;i<all.length;i++){
                  var el=all[i];
                  if(el.children.length===0 && re.test(txt(el))) return el;
                }
                return null;
              }
              function kpRoot(){
                var rhs=document.querySelector('#rhs');
                if(rhs && (rhs.querySelector('[data-fid]') || txt(rhs).length>200)) return rhs;
                return document.body;
              }
              function verifyKp(root){
                var fids=root.querySelectorAll('[data-fid]');
                if(fids.length>0){
                  for(var i=0;i<fids.length;i++){
                    var f=(fids[i].getAttribute('data-fid')||'').toLowerCase();
                    if(f===FID) return 1;
                  }
                  var html=(root.innerHTML||'').toLowerCase();
                  if(html.indexOf(FID)>=0 || html.indexOf(CID)>=0) return 1;
                  return -1;
                }
                var h=(root.innerHTML||'').toLowerCase();
                if(h.indexOf(FID)>=0 || h.indexOf(CID)>=0) return 1;
                return 0;
              }
              function findMenuUrl(root){
                if(menuUrl) return;
                var rows=root.querySelectorAll('div,span,li');
                for(var i=0;i<rows.length;i++){
                  var t=txt(rows[i]);
                  if(t.length>4 && t.length<90 && MENU_ROW_RE.test(t)){
                    var a=rows[i].querySelector('a[href]');
                    if(a && a.href){
                      var h=a.href;
                      if(h.indexOf('http')===0 && h.indexOf('/search?')<0 && h.indexOf('support.google.com')<0 && h.indexOf('#')!==h.length-1){
                        menuUrl=h;
                        if(!partialSent){
                          partialSent=true;
                          try{ VelaBridge.onPartial(ID, JSON.stringify({menuUrl:menuUrl})); }catch(e){}
                        }
                        return;
                      }
                    }
                  }
                }
              }
              function clickConsent(){
                if(consentClicked) return false;
                var bs=document.querySelectorAll('button,[role="button"]');
                for(var i=0;i<bs.length;i++){
                  var t=txt(bs[i]);
                  if(/^(reject all|alle ablehnen|refuser tout)$/i.test(t)){
                    consentClicked=true;
                    try{ bs[i].click(); }catch(e){}
                    return true;
                  }
                }
                return false;
              }
              function findMenuButton(root){
                var bs=root.querySelectorAll('button,[role="button"]');
                for(var i=0;i<bs.length;i++){
                  if(bs[i].tagName==='A') continue;
                  if(MENU_BTN_RE.test(txt(bs[i]))) return bs[i];
                }
                return null;
              }
              function clickExpandMore(root){
                if(expandedMore) return false;
                var bs=root.querySelectorAll('button,[role="button"]');
                for(var i=0;i<bs.length;i++){
                  if(MORE_BTN_RE.test(txt(bs[i]))){
                    expandedMore=true;
                    try{ bs[i].click(); }catch(e){}
                    return true;
                  }
                }
                return false;
              }
              function extractOverlay(){
                var highlights=[], menuPages=[], sections=[], provider='';
                var seenHi={}, seenPages={};
                var hiRoot=null, vmRoot=null;

                var mhHead=findLeaf(HIGHLIGHTS_RE);
                if(mhHead){
                  var box=mhHead.parentElement;
                  while(box && box!==document.body && box.querySelectorAll('button,[role="button"]').length===0) box=box.parentElement;
                  if(box && box!==document.body){
                    hiRoot=box;
                    var cards=box.querySelectorAll('button,[role="button"]');
                    for(var i=0;i<cards.length;i++){
                      var img=cards[i].querySelector('img');
                      var u=imgUrl(img);
                      if(!u) continue;
                      var k=u.split('=')[0];
                      if(seenHi[k]) continue;
                      seenHi[k]=1;
                      var lvs=leavesOf(cards[i]);
                      var pop=false, names=[];
                      for(var j=0;j<lvs.length;j++){
                        if(POPULAR_RE.test(lvs[j])) pop=true;
                        else names.push(lvs[j]);
                      }
                      highlights.push({name:names.join(' ').trim(), popular:pop, img:u});
                    }
                  }
                }

                var vmHead=findLeaf(VIEW_MENU_RE);
                if(vmHead){
                  var vbox=vmHead.parentElement;
                  while(vbox && vbox!==document.body && vbox.querySelectorAll('img').length===0) vbox=vbox.parentElement;
                  if(vbox && vbox!==document.body){
                    vmRoot=vbox;
                    var imgs=vbox.querySelectorAll('img');
                    for(var i2=0;i2<imgs.length;i2++){
                      var u2=imgUrl(imgs[i2]);
                      if(!u2) continue;
                      var k2=u2.split('=')[0];
                      if(!seenPages[k2]){ seenPages[k2]=1; menuPages.push(u2); }
                    }
                  }
                }

                var provLeaf=findLeaf(PROVIDED_RE);
                if(provLeaf && provLeaf.parentElement){
                  var pt=txt(provLeaf.parentElement);
                  if(pt.length<=80) provider=pt;
                }

                var groups=document.querySelectorAll('[role="group"]');
                var seenSec={};
                for(var g=0;g<groups.length;g++){
                  var grp=groups[g];
                  if(hiRoot && (hiRoot===grp || hiRoot.contains(grp))) continue;
                  if(vmRoot && (vmRoot===grp || vmRoot.contains(grp))) continue;
                  var heading=grp.querySelector('[role="heading"],h1,h2,h3,h4');
                  var title=txt(heading);
                  if(!title || title.length>180 || HIGHLIGHTS_RE.test(title) || VIEW_MENU_RE.test(title)) continue;
                  var btns=grp.querySelectorAll('button,[role="button"]');
                  if(!btns.length) continue;
                  var items=[];
                  for(var b=0;b<btns.length;b++){
                    var btn=btns[b];
                    var aria=btn.getAttribute('aria-label')||'';
                    if(/^(go to |close|open menu photo|more|previous|next)/i.test(aria)) continue;
                    var lvs2=leavesOf(btn);
                    if(!lvs2.length) continue;
                    var u3=imgUrl(btn.querySelector('img'));
                    items.push({leaves:lvs2, img:u3});
                  }
                  if(items.length && !seenSec[title]){
                    seenSec[title]=1;
                    sections.push({title:title, items:items});
                  }
                }
                return {menuUrl:menuUrl, provider:provider, menuPages:menuPages, highlights:highlights, sections:sections};
              }

              function finish(data, reason){
                try{ VelaBridge.onInfo(ID, JSON.stringify({reason:reason, tries:tries, menuClicked:menuClicked?1:0, link:data.menuUrl?1:0, hi:data.highlights.length, pages:data.menuPages.length, secs:data.sections.length})); }catch(e){}
                try{ VelaBridge.onResult(ID, JSON.stringify(data)); }catch(e){ try{ VelaBridge.onResult(ID, '{}'); }catch(e2){} }
              }

              function tick(){
                tries++;
                if(clickConsent()){ setTimeout(tick, 500); return; }
                var root=kpRoot();
                if(!menuClicked){
                  if(root && txt(root).length>20){
                    var v=verifyKp(root);
                    if(v===-1){
                      finish({menuUrl:'', provider:'', menuPages:[], highlights:[], sections:[]}, 'wrong-place');
                      return;
                    }
                    if(v===1){
                      if(!rhsSeenAt) rhsSeenAt=tries;
                      findMenuUrl(root);
                      var btn=findMenuButton(root);
                      if(btn){
                        menuClicked=true;
                        clickedAt=tries;
                        try{ btn.click(); }catch(e){}
                      } else if(!expandedMore){
                        clickExpandMore(root);
                      } else if(tries>=rhsSeenAt+6){
                        finish({menuUrl:menuUrl, provider:'', menuPages:[], highlights:[], sections:[]}, 'no-menu-btn');
                        return;
                      }
                    }
                  }
                  if(tries>=20){
                    finish({menuUrl:menuUrl, provider:'', menuPages:[], highlights:[], sections:[]}, 'kp-timeout');
                    return;
                  }
                } else {
                  var data=extractOverlay();
                  var hasData=data.highlights.length>0 || data.menuPages.length>0 || data.sections.length>0;
                  if(hasData && !overlaySeenAt) overlaySeenAt=tries;
                  if((overlaySeenAt && tries>=overlaySeenAt+2) || tries>=clickedAt+18){
                    finish(data, hasData ? 'overlay-ok' : 'overlay-empty');
                    return;
                  }
                }
                setTimeout(tick, 300);
              }
              tick();
            })();
        """.trimIndent()
    }

    private fun jsStr(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

    private companion object {
        const val TAG = "VelaMenu"
        const val TOTAL_TIMEOUT_MS = 18_000L
        const val SETTLE_MS = 700L
        const val MAX_LOAD_MS = 5_000L
        const val WV_WIDTH_DP = 1280
        const val WV_HEIGHT_DP = 1800
    }
}
