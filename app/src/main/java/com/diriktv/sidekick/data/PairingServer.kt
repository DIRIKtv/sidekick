package com.diriktv.sidekick.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.diriktv.sidekick.R
import org.json.JSONObject
import java.net.Socket
import java.security.SecureRandom

/**
 * A tiny web server on the local network so a phone can type the Kick login for the TV.
 * Every request must carry the random [secret] that's only shown in the TV's QR code.
 * Callbacks run on the main thread; [status] is read from the server thread.
 */
class PairingServer(
    private val context: Context,
    private val onCredentials: (user: String, password: String) -> Unit,
    private val onCode: (code: String) -> Unit,
    /** The Sidekick wordmark (PNG bytes) shown at the top of the page. */
    logo: ByteArray? = null,
) {
    private val page = PAGE.render(context, mapOf("LOGO" to
        (logo?.let { "<img class=\"logo\" alt=\"Sidekick\" src=\"data:image/png;base64,${android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)}\">" }
            ?: "<div class=\"logo\">Sidekick</div>")))

    val secret: String = ByteArray(12).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    /** JSON the phone polls, e.g. {"state":"ready","message":"..."} */
    @Volatile var status: JSONObject = JSONObject().put("state", "loading")

    private val main = Handler(Looper.getMainLooper())
    private val server = LocalHttp.Server("pairing-server") { handle(it) }
    /** Sign-in attempts and codes: a person types a few; anything faster isn't a person. */
    private val submits = LocalHttp.RateLimit(max = 10)
    val port get() = server.port

    fun start(): Boolean = server.start(listOf(8787, 8788, 8789, 0))

    fun stop() = server.stop()

    fun url(): String? = lanAddress()?.let { "http://$it:$port/?k=$secret" }

    private fun handle(s: Socket) {
        val req = LocalHttp.read(s) ?: return
        val method = req.method
        val path = req.path
        val body = req.body
        if (!LocalHttp.keyMatches(req.query["k"], secret)) return LocalHttp.respondText(s, 403, context, R.string.phone_link_expired)
        if (method == "POST" && !submits.allow()) return respond(s, 429, "application/json", """{"ok":false}""")

        when {
            method == "GET" && path == "/" -> respond(s, 200, "text/html; charset=utf-8", page)
            method == "GET" && path == "/status" -> respond(s, 200, "application/json", status.toString())
            method == "POST" && path == "/login" -> {
                val o = runCatching { JSONObject(body) }.getOrNull()
                val user = o?.optString("user").orEmpty().trim()
                val pass = o?.optString("password").orEmpty()
                if (user.isEmpty() || pass.isEmpty()) return respond(s, 400, "application/json", """{"ok":false}""")
                main.post { onCredentials(user, pass) }
                respond(s, 200, "application/json", """{"ok":true}""")
            }
            method == "POST" && path == "/code" -> {
                val code = runCatching { JSONObject(body).optString("code") }.getOrNull().orEmpty().trim()
                if (code.isEmpty()) return respond(s, 400, "application/json", """{"ok":false}""")
                main.post { onCode(code) }
                respond(s, 200, "application/json", """{"ok":true}""")
            }
            else -> respond(s, 404, "text/plain", "Not found")
        }
    }

    private fun respond(s: Socket, code: Int, type: String, body: String) = LocalHttp.respond(s, code, type, body)

    companion object {
        fun lanAddress(): String? = LocalHttp.lanAddress()

        // The fields float their label into the outline (Bencho's label input), the button folds
        // into a slim bar while the TV works and opens back out as "Signed in" (pay button), and
        // in-progress status lines carry a sweeping shimmer (shimmer text).
        internal val PAGE = PhonePage("""
<!doctype html><html lang="{{LANG}}" dir="{{DIR}}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>{{title}}</title>
<style>
:root{--g:#53FC18;--bg:#0B0E0F;--s:#16191C;--s2:#24272C;--t:#EFEFF1;--t2:#A9ADB4;--t3:#71767E;--e:#3A3E45}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--t);font:16px/1.4 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;padding:28px 20px}
.wrap{max-width:420px;margin:0 auto}.logo{display:block;color:var(--g);font-weight:900;font-size:34px;letter-spacing:.5px}img.logo{height:52px;width:auto}
h1{font-size:22px;margin:18px 0 4px}p{color:var(--t2);margin:0 0 20px}
.status{display:flex;gap:10px;align-items:center;padding:12px 14px;border-radius:10px;background:var(--s2);margin-bottom:6px;font-size:14px}
.dot{width:9px;height:9px;border-radius:50%;background:var(--g);flex:none}.err{background:#3a1416;color:#ff8a8a}.err .dot{background:#ff5252}
.hide{display:none!important}.small{font-size:13px;color:var(--t2);margin-top:22px}
/* shimmer: the words dimmed, and a copy on top painted only where a band of ink passes */
.shm{position:relative;color:var(--t3)}
.shm::before{content:attr(data-text);position:absolute;inset:0;pointer-events:none;background-image:linear-gradient(90deg,transparent 0,transparent 40%,var(--t) 50%,transparent 60%,transparent 100%);background-size:400% 100%;background-repeat:no-repeat;-webkit-background-clip:text;background-clip:text;color:transparent;-webkit-text-fill-color:transparent;animation:sweep 2s linear infinite}
@keyframes sweep{from{background-position:100% 0}to{background-position:0 0}}
/* label input: the label is the placeholder until you are in the field, then lifts into the
   top edge with a hop along its letters while the outline parts under it from the middle */
.fld{position:relative;height:54px;margin-top:24px}
.fld input{position:absolute;inset:0;width:100%;height:100%;padding:0 14px;border:1px solid var(--e);border-radius:14px;background:transparent;color:var(--t);font:inherit;font-size:17px;outline:none;transition:border-color .22s,box-shadow .22s}
.fld input:focus{border-color:var(--g);box-shadow:inset 0 0 0 .5px var(--g)}
.fld input:-webkit-autofill{-webkit-text-fill-color:var(--t);transition:background-color 99999s}
.fld.pw input{padding-right:50px}[dir=rtl] .fld input{text-align:right}[dir=rtl] .fld.pw input{padding-right:14px;padding-left:50px}
.fld label{position:absolute;inset-inline-start:14px;top:50%;z-index:1;font-size:17px;line-height:1;white-space:pre;color:var(--t3);pointer-events:none;transform-origin:left center;transform:translateY(-50%);transition:transform .42s cubic-bezier(.22,1,.36,1),color .22s}
[dir=rtl] .fld label{transform-origin:right center}.fld label span{display:inline-block}
.fld input:focus~label,.fld input:not(:placeholder-shown)~label{transform:translateY(-50%) translateY(-27px) scale(.78);color:var(--t2)}
.fld input:focus~label{color:var(--g)}
.fld input:focus~label span{animation:hop .46s cubic-bezier(.3,.7,.3,1) both;animation-delay:calc(var(--i)*24ms)}
.gap{position:absolute;top:-1px;inset-inline-start:9px;height:3px;width:calc(var(--lw,60px)*.78 + 10px);background:var(--bg);transform:scaleX(0);transition:transform .42s cubic-bezier(.22,1,.36,1)}
.fld input:focus~.gap,.fld input:not(:placeholder-shown)~.gap{transform:scaleX(1)}
.eye{position:absolute;inset-inline-end:10px;top:50%;width:34px;height:34px;margin-top:-17px;display:grid;place-items:center;padding:0;border:0;border-radius:999px;background:transparent;color:var(--t3);cursor:pointer;z-index:2}
.eye svg{grid-area:1/1;width:18px;height:18px;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round;transition:opacity .22s,transform .22s cubic-bezier(.22,1,.36,1),filter .22s}
.eye svg+svg,.eye.on svg:first-child{opacity:0;transform:scale(.7);filter:blur(2px)}
.eye.on svg+svg{opacity:1;transform:none;filter:none}
.flip{animation:flip .26s ease-out}
/* pay button: the fields sink into the button, which draws in to a slim bar with a stroke
   running along it while the TV works, then opens back out a little past "Signed in" */
.fold{display:grid;grid-template-rows:1fr;transition:grid-template-rows .6s cubic-bezier(.24,1.34,.38,1)}
.fold-in{min-height:0;overflow:hidden;transition:opacity .42s ease .16s,transform .6s cubic-bezier(.22,1,.36,1) .16s,filter .42s ease .16s}
.pay:not([data-phase=idle]) .fold{grid-template-rows:0fr;transition:grid-template-rows .6s cubic-bezier(.22,1,.36,1)}
.pay:not([data-phase=idle]) .fold-in{opacity:0;transform:translateY(18px) scale(.86);filter:blur(4px);transition:opacity .22s,transform .42s cubic-bezier(.22,1,.36,1),filter .22s}
.go{position:relative;display:block;width:100%;height:52px;margin:26px auto 0;padding:0;border:0;border-radius:999px;background:var(--g);color:#000;font:inherit;font-weight:800;font-size:17px;overflow:hidden;cursor:pointer;transition:width .6s cubic-bezier(.22,1,.36,1),transform .16s cubic-bezier(.22,1,.36,1);-webkit-tap-highlight-color:transparent}
.go:active{transform:scale(.96)}
.pay[data-phase=busy] .go{width:104px;cursor:progress}
.pay[data-phase=done] .go{transition:width .6s cubic-bezier(.24,1.34,.38,1)}
.l{position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);display:inline-flex;align-items:center;gap:8px;white-space:nowrap;opacity:0;filter:blur(3px);transition:opacity .16s,filter .16s}
.pay[data-phase=idle] .l-idle,.pay[data-phase=busy] .l-busy,.pay[data-phase=done] .l-done{opacity:1;filter:none;transition:opacity .22s .22s,filter .22s .22s}
.run{stroke-dasharray:.3 1;stroke-dashoffset:.3}
.pay[data-phase=busy] .run{animation:run 1.1s cubic-bezier(.45,0,.35,1) infinite}
.chk path{stroke-dasharray:1;stroke-dashoffset:1;transition:stroke-dashoffset .16s}
.pay[data-phase=done] .chk path{stroke-dashoffset:0;transition:stroke-dashoffset .42s cubic-bezier(.22,1,.36,1) .42s}
@keyframes hop{0%{transform:translateY(0)}38%{transform:translateY(-3px)}100%{transform:translateY(0)}}
@keyframes flip{from{filter:blur(3px);opacity:.5}}
@keyframes run{from{stroke-dashoffset:.3}to{stroke-dashoffset:-1}}
@media (prefers-reduced-motion:reduce){.shm::before,.fld input:focus~label span,.pay[data-phase=busy] .run{animation:none}.fld label,.gap,.go,.fold{transition-duration:.16s}}
</style></head><body><div class="wrap">
{{LOGO}}
<div id="v-form"><h1>{{heading}}</h1><p>{{intro}}</p></div>
<div id="v-code" class="hide"><h1>{{code_heading}}</h1><p id="codemsg">{{code_intro}}</p></div>
<div id="st" class="status"><span class="dot"></span><span id="stt" class="shm" data-text="{{connecting}}">{{connecting}}</span></div>
<form id="f" class="pay" data-phase="idle"><div class="fold"><div class="fold-in">
 <div class="fld"><input id="u" dir="ltr" placeholder=" " autocomplete="username" autocapitalize="none" spellcheck="false" required><label for="u">{{user}}</label><i class="gap"></i></div>
 <div class="fld pw"><input id="p" dir="ltr" type="password" placeholder=" " autocomplete="current-password" required><label for="p">{{password}}</label><i class="gap"></i>
  <button type="button" class="eye" id="eye" aria-label="{{show_password}}"><svg viewBox="0 0 24 24"><path d="M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0"/><circle cx="12" cy="12" r="3"/></svg><svg viewBox="0 0 24 24"><path d="M10.733 5.076a10.744 10.744 0 0 1 11.205 6.575 1 1 0 0 1 0 .696 10.747 10.747 0 0 1-1.444 2.49"/><path d="M14.084 14.158a3 3 0 0 1-4.242-4.242"/><path d="M17.479 17.499a10.75 10.75 0 0 1-15.417-5.151 1 1 0 0 1 0-.696 10.75 10.75 0 0 1 4.446-5.143"/><path d="m2 2 20 20"/></svg></button></div>
</div></div><button class="go"><span class="l l-idle">{{submit}}</span><span class="l l-busy" aria-hidden="true"><svg width="64" height="4" viewBox="0 0 64 4" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"><line x1="2" y1="2" x2="62" y2="2" opacity=".28"/><line class="run" x1="2" y1="2" x2="62" y2="2" pathLength="1"/></svg></span><span class="l l-done"><svg class="chk" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"><path d="M20 6 9 17l-5-5" pathLength="1"/></svg>{{signed_in}}</span></button></form>
<form id="cf" class="pay hide" data-phase="idle"><div class="fold"><div class="fold-in">
 <div class="fld"><input id="c" dir="ltr" inputmode="numeric" autocomplete="one-time-code" placeholder=" " required><label for="c">{{code}}</label><i class="gap"></i></div>
</div></div><button class="go"><span class="l l-idle">{{verify}}</span><span class="l l-busy" aria-hidden="true"><svg width="64" height="4" viewBox="0 0 64 4" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"><line x1="2" y1="2" x2="62" y2="2" opacity=".28"/><line class="run" x1="2" y1="2" x2="62" y2="2" pathLength="1"/></svg></span><span class="l l-done"><svg class="chk" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"><path d="M20 6 9 17l-5-5" pathLength="1"/></svg>{{signed_in}}</span></button></form>
<div class="small" id="note">{{note}}</div>
</div><script>
var T={{STRINGS}};
var k=new URLSearchParams(location.search).get('k'),view='form',sentAt=0;
function g(i){return document.getElementById(i)}
// Each label becomes letters for the hop (whole in a script whose letters join up, like Arabic),
// and the outline's gap is cut to its width. A hidden
// form measures 0 wide, so widths are taken again when a form is shown and when a field is focused.
function fit(){[].forEach.call(document.querySelectorAll('.fld'),function(f){var w=f.querySelector('label').offsetWidth;
 if(w>0)f.style.setProperty('--lw',w+'px');});}
[].forEach.call(document.querySelectorAll('.fld'),function(f){var l=f.querySelector('label'),t=l.textContent;l.textContent='';
 (document.documentElement.dir==='rtl'?[t]:Array.from(t)).forEach(function(ch,i){var s=document.createElement('span');s.textContent=ch;s.style.setProperty('--i',i);l.appendChild(s);});
 f.querySelector('input').addEventListener('focus',fit);});
fit();
g('eye').onpointerdown=function(e){e.preventDefault()};
g('eye').onclick=function(){var p=g('p'),on=p.type==='password';p.type=on?'text':'password';this.classList.toggle('on',on);
 this.setAttribute('aria-label',on?T.hide_password:T.show_password);p.classList.remove('flip');void p.offsetWidth;p.classList.add('flip');};
function form(){return view==='code'?g('cf'):g('f')}
function phase(f,p){f.setAttribute('data-phase',p);var b=f.querySelector('.go');
 b.style.width=p==='done'?(f.querySelector('.l-done').offsetWidth+48)+'px':'';}
function show(v){if(v===view)return;view=v;g('v-form').classList.toggle('hide',v!=='form');g('f').classList.toggle('hide',v!=='form');
 g('v-code').classList.toggle('hide',v!=='code');g('cf').classList.toggle('hide',v!=='code');fit();}
function status(text,state){var st=g('st'),t=g('stt');st.classList.toggle('err',state==='error');st.classList.toggle('hide',state==='done');
 t.classList.toggle('shm',state==='loading'||state==='working');t.textContent=text;t.setAttribute('data-text',text);}
// Just after a submit the TV may not have answered yet; don't unfold the form over it.
function settling(){return Date.now()-sentAt<4000}
function post(p,d){sentAt=Date.now();return fetch(p+'?k='+k,{method:'POST',body:JSON.stringify(d)});}
g('f').onsubmit=function(e){e.preventDefault();phase(g('f'),'busy');status(T.sending,'working');
 post('/login',{user:g('u').value,password:g('p').value});};
g('cf').onsubmit=function(e){e.preventDefault();phase(g('cf'),'busy');status(T.sending_code,'working');
 post('/code',{code:g('c').value});g('c').value='';};
function poll(){fetch('/status?k='+k).then(function(r){return r.json()}).then(function(s){
 if(s.state==='done'){var h=g(view==='code'?'v-code':'v-form');h.querySelector('h1').textContent=T.signed_in_heading;h.querySelector('p').textContent=s.message||'';
  status('','done');phase(form(),'done');g('note').classList.add('hide');return;}
 if(s.state==='code'){if(view!=='code'){show('code');phase(g('cf'),'idle');}else if(!settling())phase(g('cf'),'idle');
  if(s.message)g('codemsg').textContent=s.message;status(T.connected,'ready');}
 else if(s.state==='working'){phase(form(),'busy');status(s.message||T.working,'working');}
 else if(s.state==='error'){show('form');phase(g('f'),'idle');status(s.message||T.went_wrong,'error');}
 else if(!settling()){show('form');phase(g('f'),'idle');
  status(s.message||(s.state==='loading'?T.loading:T.connected),s.state);}
 setTimeout(poll,1500);}).catch(function(){status(T.offline,'offline');setTimeout(poll,3000);});}
poll();
</script></body></html>
""", mapOf(
            "title" to R.string.pairing_page_title,
            "heading" to R.string.pairing_page_heading,
            "intro" to R.string.pairing_page_intro,
            "code_heading" to R.string.pairing_page_code_heading,
            "code_intro" to R.string.pairing_page_code_intro,
            "connecting" to R.string.phone_page_connecting,
            "user" to R.string.pairing_page_user,
            "password" to R.string.pairing_page_password,
            "code" to R.string.pairing_page_code,
            "show_password" to R.string.pairing_page_show_password,
            "hide_password" to R.string.pairing_page_hide_password,
            "submit" to R.string.pairing_page_submit,
            "verify" to R.string.pairing_page_verify,
            "signed_in" to R.string.pairing_page_signed_in,
            "note" to R.string.pairing_page_note,
            "sending" to R.string.pairing_page_sending,
            "sending_code" to R.string.pairing_page_sending_code,
            "signed_in_heading" to R.string.pairing_page_signed_in_heading,
            "working" to R.string.pairing_page_working,
            "went_wrong" to R.string.pairing_page_went_wrong,
            "loading" to R.string.pairing_page_loading,
            "connected" to R.string.pairing_page_connected,
            "offline" to R.string.pairing_page_offline,
        ))
    }
}
