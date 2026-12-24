package com.diriktv.sidekick.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.diriktv.sidekick.R
import org.json.JSONObject
import java.net.Socket
import java.security.SecureRandom

/**
 * A page on the home network for writing feedback on a phone, since typing with a remote is slow.
 * Like [Backup]'s: only while its QR code is on screen, with a new key each time. The phone sends
 * the text to the TV, and the TV sends it on ([Feedback]).
 */
@android.annotation.SuppressLint("StaticFieldLeak") // holds only the application context
object FeedbackPhone {
    /** The longest text allowed still fits when every character of it takes several bytes. */
    private const val MAX_BYTES = 16_000

    private var app: Context? = null
    private val server = LocalHttp.Server("feedback") { handle(it) }
    @Volatile private var key = ""
    private val main by lazy { Handler(Looper.getMainLooper()) }
    /** A person presses Send a few times at most. */
    private val submits = LocalHttp.RateLimit(max = 10)

    /** What the page is for; [crash] is the text shown for "Include the last crash", if there was one. */
    private class Form(val kind: Feedback.Kind, val included: String, val crash: String?, val withCrash: Boolean)
    @Volatile private var form: Form? = null

    enum class State { WRITING, SENDING, SENT, FAILED }
    /** What the phone is told about its message; [message] is why it failed, in the TV's language. */
    class Status(val state: State, val message: String = "")
    @Volatile var status = Status(State.WRITING)

    /** Called on the main thread when the phone sends something that's fine to pass on. */
    @Volatile private var onSend: ((Feedback.Draft, withCrash: Boolean) -> Unit)? = null

    /** Starts the page; returns its address for the QR code, or null without a network. */
    fun start(context: Context, kind: Feedback.Kind, included: String, crash: String?, withCrash: Boolean, onSend: (Feedback.Draft, Boolean) -> Unit): String? {
        app = context.applicationContext
        key = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        form = Form(kind, included, crash, withCrash)
        status = Status(State.WRITING)
        this.onSend = onSend
        val address = LocalHttp.lanAddress()
        if (address == null || !server.running && !server.start(listOf(8795, 8796, 0))) {
            stop()
            return null
        }
        return "http://$address:${server.port}/?k=$key"
    }

    fun stop() {
        server.stop()
        key = ""
        onSend = null
        form = null
    }

    private fun handle(s: Socket) {
        val req = LocalHttp.read(s, maxBody = MAX_BYTES) ?: return
        val context = app ?: return
        val form = form
        fun text(code: Int, id: Int) = LocalHttp.respond(s, code, "text/plain; charset=utf-8", context.getString(id))
        fun json(code: Int, o: JSONObject) = LocalHttp.respond(s, code, "application/json", o.toString())
        if (form == null || !LocalHttp.keyMatches(req.query["k"], key)) return text(403, R.string.feedback_page_expired)
        when {
            req.method == "GET" && req.path == "/" -> LocalHttp.respond(s, 200, "text/html; charset=utf-8", render(context, form))
            req.method == "GET" && req.path == "/status" -> status.let {
                json(200, JSONObject().put("state", it.state.name.lowercase()).put("message", it.message))
            }
            req.method == "POST" && req.path == "/send" -> {
                fun refuse(code: Int, why: Int) = json(code, JSONObject().put("ok", false).put("error", context.getString(why)))
                if (!submits.allow()) return refuse(429, R.string.feedback_page_too_many)
                val o = runCatching { JSONObject(req.body) }.getOrNull() ?: return refuse(400, R.string.feedback_page_empty)
                val draft = Feedback.Draft(Feedback.clean(o.optString("text")), o.optString("email").trim())
                val withCrash = form.crash != null && o.optBoolean("crash")
                when {
                    draft.text.isEmpty() && !withCrash -> return refuse(400, R.string.feedback_page_empty)
                    draft.email.isNotEmpty() && !Feedback.validEmail(draft.email) -> return refuse(400, R.string.feedback_bad_email)
                }
                // One at a time, however often Send is tapped.
                synchronized(this) {
                    if (status.state == State.SENDING) return refuse(429, R.string.feedback_page_busy)
                    status = Status(State.SENDING)
                }
                main.post { onSend?.invoke(draft, withCrash) }
                json(200, JSONObject().put("ok", true))
            }
            else -> LocalHttp.respond(s, 404, "text/plain", "Not found")
        }
    }

    private fun render(context: Context, form: Form): String {
        val bug = form.kind == Feedback.Kind.BUG
        val draft = Feedback.drafts[form.kind] ?: Feedback.Draft()
        val strings = STRINGS + mapOf(
            "heading" to if (bug) R.string.feedback_bug else R.string.feedback_suggest,
            "hint" to if (bug) R.string.feedback_bug_hint else R.string.feedback_suggest_hint,
        )
        return PhonePage(PAGE, strings).render(context, mapOf(
            "DRAFT" to PhonePage.escape(draft.text),
            "EMAIL" to PhonePage.escape(draft.email),
            "INCLUDED" to PhonePage.escape(form.included),
            "CRASH" to PhonePage.escape(form.crash.orEmpty()),
            "CRASH_CLASS" to if (form.crash == null) "hide" else "",
            "CRASH_CHECKED" to if (form.withCrash) "checked" else "",
            "TIP_CLASS" to if (bug) "" else "hide",
            "MAX_TEXT" to Feedback.MAX_TEXT.toString(),
            "MAX_EMAIL" to Feedback.MAX_EMAIL.toString(),
        ))
    }

    private val STRINGS = mapOf(
        "title" to R.string.feedback_page_title,
        "tip" to R.string.feedback_page_tip,
        "email" to R.string.feedback_email,
        "crash" to R.string.feedback_crash_include,
        "crash_show" to R.string.feedback_page_crash_show,
        "never" to R.string.feedback_never,
        "send" to R.string.feedback_send,
        "sending" to R.string.feedback_sending,
        "sent" to R.string.feedback_sent,
        "sent_about" to R.string.feedback_sent_about,
        "empty" to R.string.feedback_page_empty,
        "expired" to R.string.feedback_page_expired,
        "unreachable" to R.string.feedback_page_unreachable,
    )

    internal const val PAGE = """
<!doctype html><html lang="{{LANG}}" dir="{{DIR}}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>{{title}}</title>
<style>
:root{--g:#53FC18;--bg:#0B0E0F;--s:#16191C;--t:#EFEFF1;--t2:#A9ADB4;--e:#3A3E45}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--t);font:16px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif;padding:24px 20px}
h1{font-size:22px;margin:0 0 6px}p{color:var(--t2);margin:0 0 18px}
textarea,input[type=email]{display:block;width:100%;margin:0 0 12px;padding:14px;border:1px solid var(--e);border-radius:14px;background:var(--s);color:var(--t);font:inherit;outline:none}
textarea{min-height:170px;resize:vertical}textarea:focus,input:focus{border-color:var(--g)}
.card{background:var(--s);border-radius:16px;padding:14px 18px;margin-bottom:12px;font-size:14px;color:var(--t2)}
label.c{display:flex;gap:10px;align-items:center;color:var(--t);font-size:16px}label.c input{width:20px;height:20px;accent-color:var(--g);flex:none}
summary{margin-top:8px;cursor:pointer}pre{white-space:pre-wrap;word-break:break-word;font-size:12px;margin:8px 0 0}
button{display:block;width:100%;height:50px;border:0;border-radius:25px;background:var(--g);color:#000;font:inherit;font-weight:800;margin-top:18px}
button:disabled{opacity:.5}#msg{margin-top:12px;color:var(--t2)}#msg.err{color:#ff8a8a}.hide{display:none}
</style></head><body>
<div id="done" class="hide"><h1>{{sent}}</h1><p>{{sent_about}}</p></div>
<form id="f">
<h1>{{heading}}</h1>
<p class="{{TIP_CLASS}}">{{tip}}</p>
<textarea id="t" maxlength="{{MAX_TEXT}}" aria-label="{{hint}}" placeholder="{{hint}}">{{DRAFT}}</textarea>
<input id="e" type="email" maxlength="{{MAX_EMAIL}}" autocomplete="email" aria-label="{{email}}" placeholder="{{email}}" value="{{EMAIL}}">
<div class="card {{CRASH_CLASS}}"><label class="c"><input id="c" type="checkbox" {{CRASH_CHECKED}}>{{crash}}</label>
<details><summary>{{crash_show}}</summary><pre>{{CRASH}}</pre></details></div>
<div class="card">{{INCLUDED}}<br>{{never}}</div>
<button id="b">{{send}}</button><div id="msg" role="status"></div>
</form>
<script>
var T={{STRINGS}},k=new URLSearchParams(location.search).get('k');
function g(i){return document.getElementById(i)}
function msg(t,err){g('msg').textContent=t;g('msg').className=err?'err':''}
function busy(on){g('b').disabled=on}
function fail(t){busy(false);msg(t,true)}
function poll(){fetch('/status?k='+k).then(function(r){if(r.status===403)return fail(T.expired);return r.json().then(function(s){
 if(s.state==='sent'){g('f').className='hide';g('done').className='';return}
 if(s.state==='failed')return fail(s.message);
 setTimeout(poll,1000)})}).catch(function(){fail(T.unreachable)})}
g('f').onsubmit=function(e){e.preventDefault();
 if(!g('t').value.trim()&&!g('c').checked)return msg(T.empty,true);
 busy(true);msg(T.sending);
 fetch('/send?k='+k,{method:'POST',body:JSON.stringify({text:g('t').value,email:g('e').value,crash:g('c').checked})})
 .then(function(r){if(r.status===403)return fail(T.expired);return r.json().then(function(o){if(o.ok)poll();else fail(o.error)})})
 .catch(function(){fail(T.unreachable)})};
</script></body></html>
"""
}
