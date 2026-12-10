package safety.delivery

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.WeakHashMap

/** Same-process, read-only observer. No collection, acknowledgement, or account mutation. */
class TeacherBanner79:ContentProvider(){
    override fun onCreate():Boolean { (context?.applicationContext as? Application)?.let{TeacherBanners79.install(it)};return true }
    override fun query(u:Uri,p:Array<out String>?,s:String?,a:Array<out String>?,o:String?):Cursor?=null
    override fun getType(u:Uri):String?=null
    override fun insert(u:Uri,v:ContentValues?):Uri?=null
    override fun delete(u:Uri,s:String?,a:Array<out String>?):Int=0
    override fun update(u:Uri,v:ContentValues?,s:String?,a:Array<out String>?):Int=0
}

internal object TeacherBanners79:Application.ActivityLifecycleCallbacks {
    private val main=Handler(Looper.getMainLooper())
    private val entries=WeakHashMap<Activity,Entry>()
    private val resumed=WeakHashMap<Activity,Boolean>()
    private var installed=false
    private var prompted=""
    private data class Entry(val root:LinearLayout,val text:TextView,val warning:TextView,val offline:TextView,val body:FrameLayout,var active:Boolean=false,var fingerprint:String="",var observer:(()->Unit)?=null,var generation:Long=0,val presenter:VisibleCases82=VisibleCases82())
    fun install(app:Application){if(installed)return;installed=true;app.registerActivityLifecycleCallbacks(this)}
    // Student web container can change identities internally. Do not project teacher state into it.
    fun eligible(name:String)=name.startsWith("com.meta.wearable.dat.externalsampleapps.cameraaccess.") ||
        (name.startsWith("safety.delivery.") && name !in setOf("safety.delivery.StudentJoinActivity","safety.delivery.StudentPortalActivity"))
    private fun attach(a:Activity):Entry? {
        if(!eligible(a.javaClass.name))return null
        entries[a]?.let{return it}
        val host=a.findViewById<ViewGroup>(android.R.id.content)?:return null
        val root=LinearLayout(a).apply{orientation=LinearLayout.VERTICAL}
        val text=TextView(a).apply{tag="teacher-sos-banner79";textSize=17f;maxLines=4;ellipsize=android.text.TextUtils.TruncateAt.END;setTextColor(0xff3d0010.toInt());setBackgroundColor(0xffffdfe6.toInt());setPadding(16,10,16,10);minHeight=48;visibility=View.GONE;isClickable=true;setOnClickListener{a.startActivity(Intent(a,TeacherCases79Activity::class.java))}}
        val warning=TextView(a).apply{tag="teacher-output-warning79";textSize=15f;setTextColor(0xff402400.toInt());setBackgroundColor(0xffffefc0.toInt());setPadding(12,6,12,6);visibility=View.GONE;setOnClickListener{OutputSelection79.show(a)}}
        val offline=TextView(a).apply{tag="teacher-offline80";textSize=15f;setPadding(12,6,12,6);setBackgroundColor(0xffffefc0.toInt());setOnClickListener{TeacherOffline80.show(a)}}
        val body=FrameLayout(a)
        while(host.childCount>0){val child=host.getChildAt(0);host.removeViewAt(0);body.addView(child,ViewGroup.LayoutParams(-1,-1))}
        root.addView(text,LinearLayout.LayoutParams(-1,-2));root.addView(warning,LinearLayout.LayoutParams(-1,-2));root.addView(offline,LinearLayout.LayoutParams(-1,-2));root.addView(body,LinearLayout.LayoutParams(-1,0,1f));host.addView(root,ViewGroup.LayoutParams(-1,-1))
        return Entry(root,text,warning,offline,body).also{entries[a]=it}
    }
    private fun render(a:Activity,e:Entry){
        if(!e.active||a.isFinishing||a.isDestroyed)return
        TeacherOffline80.observe(a)
        e.offline.text=TeacherOffline80.banner();e.offline.visibility=if(e.offline.text.isBlank())View.GONE else View.VISIBLE
        val all=FieldRuntime.notices
        val cases=(0 until all.length()).mapNotNull{all.optJSONObject(it)}.filter{it.optString("id").startsWith("case:")}
        val ordered=cases.sortedWith(compareByDescending<JSONObject>{it.optInt("priority")}.thenByDescending{it.optString("created_at")})
        val selected=e.presenter.select(ordered.map{it.optString("id")},android.os.SystemClock.elapsedRealtime())
        val first=ordered.firstOrNull{it.optString("id")==selected}
        val fingerprint=first?.toString().orEmpty()+":"+cases.size
        if(e.fingerprint!=fingerprint){
            e.fingerprint=fingerprint
            e.text.visibility=if(first==null)View.GONE else View.VISIBLE
            e.text.text=if(first==null)"" else "SOS · "+first.optString("text")+if(cases.size>1)"\n총 ${cases.size}건 · 탭하여 사건 보기" else "\n탭하여 사건 보기"
            // Only the displayed case is credited. Hidden backlog is not counted as drawn.
            if(first!=null)e.text.post{if(e.active&&e.fingerprint==fingerprint){UiNoticeProbe77.bind(e.text,JSONArray().put(first));e.text.invalidate()}}
        }
        // The first post can precede layout or window focus. Rebind the CURRENT snapshot
        // on a later foreground tick; never credit a hidden/unmeasured view.
        if(first!=null){
            UiNoticeProbe77.bind(e.text,JSONArray().put(first))
            val observer=e.text.viewTreeObserver
            if(observer.isAlive)observer.addOnPreDrawListener(object:android.view.ViewTreeObserver.OnPreDrawListener{
                override fun onPreDraw():Boolean{
                    if(observer.isAlive)observer.removeOnPreDrawListener(this)
                    if(e.active && e.fingerprint==fingerprint && a.hasWindowFocus() && e.text.isShown &&
                        e.text.getGlobalVisibleRect(android.graphics.Rect()))e.presenter.displayed(first.getString("id"))
                    return true
                }
            })
            e.text.invalidate()
        }
        val warning=OutputSelection79.warning
        e.warning.text=warning;e.warning.visibility=if(warning.isBlank())View.GONE else View.VISIBLE
        if(OutputSelection79.needsSelection&&a.hasWindowFocus()&&prompted!=OutputSelection79.selectionReason){
            prompted=OutputSelection79.selectionReason
            OutputSelection79.show(a)
        }
    }
    override fun onActivityResumed(a:Activity){resumed[a]=true;main.post{
        if(resumed[a]!=true)return@post
        val e=attach(a)?:return@post;e.active=true;e.generation++;val generation=e.generation
        if(e.observer==null){val observer:()->Unit={main.post{render(a,e)};Unit};e.observer=observer;FieldRuntime.addNoticeObserver(observer)}
        render(a,e)
        fun tick(){if(!e.active||e.generation!=generation)return;render(a,e);main.postDelayed({tick()},300)}
        tick()
    }}
    override fun onActivityPaused(a:Activity){resumed[a]=false;entries[a]?.let{it.active=false;it.generation++;it.observer?.let(FieldRuntime::removeNoticeObserver);it.observer=null}}
    override fun onActivityDestroyed(a:Activity){onActivityPaused(a);entries.remove(a);resumed.remove(a)}
    override fun onActivityCreated(a:Activity,s:Bundle?){}
    override fun onActivityStarted(a:Activity){}
    override fun onActivityStopped(a:Activity){}
    override fun onActivitySaveInstanceState(a:Activity,s:Bundle){}
}

class TeacherCases79Activity:Activity(){
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var text:TextView
    private val observer:()->Unit={handler.post{render()};Unit}
    private fun render(){if(!isFinishing&&!isDestroyed){val rows=FieldRuntime.notices;text.text=(0 until rows.length()).mapNotNull{rows.optJSONObject(it)}.filter{it.optString("id").startsWith("case:")}.joinToString("\n\n"){it.optString("text")}.ifBlank{"수신한 사건 없음 · 최신 서버 상태는 운영 화면에서 확인하세요."}}}
    override fun onCreate(s:Bundle?){super.onCreate(s);val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;FieldUi.panel(this)};FieldUi.scroll(this,root)
        text=TextView(this).apply{FieldUi.text(this)};root.addView(text)
        root.addView(Button(this).apply{text="교사 운영 화면에서 인지·조치";FieldUi.button(this,true);setOnClickListener{startActivity(Intent(this@TeacherCases79Activity,StudentPortalActivity::class.java))}})
        root.addView(Button(this).apply{text="닫기";FieldUi.button(this);setOnClickListener{finish()}})
    }
    override fun onResume(){super.onResume();FieldRuntime.addNoticeObserver(observer);render()}
    override fun onPause(){FieldRuntime.removeNoticeObserver(observer);handler.removeCallbacksAndMessages(null);super.onPause()}
}
