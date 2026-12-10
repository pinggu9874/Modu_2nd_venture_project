package safety.delivery

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.*
import android.widget.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** Same-origin service portal. The bridge only accepts a foreground user-confirmed share. */
class StudentPortalActivity:Activity(){
    private lateinit var web:WebView
    private lateinit var origin:String
    private val io=Executors.newSingleThreadExecutor()
    private var foreground=false
    private var pending:JSONObject?=null
    private var scanner:WebView?=null

    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if(intent.getBooleanExtra("student_entry",false)){chooseOrigin();return}
        val cfg=FieldStore(this).config()
        val supplied=intent.getStringExtra("origin") ?: cfg?.optString("origin")
        if(supplied.isNullOrBlank()){chooseOrigin();return}
        open(supplied)
    }
    private fun chooseOrigin(){
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;FieldUi.panel(this)}
        layout.addView(TextView(this).apply{FieldUi.text(this,24f);text="학생안전망 열기"})
        layout.addView(Button(this).apply{FieldUi.button(this,true);text="선생님 QR 찍기";setOnClickListener{
            runCatching{startActivityForResult(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE),741)}
                .onFailure{Toast.makeText(this@StudentPortalActivity,"카메라를 열지 못했습니다. 고급 메뉴를 확인하세요.",Toast.LENGTH_LONG).show()}
        }})
        val advanced=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;visibility=android.view.View.GONE}
        layout.addView(Button(this).apply{text="고급";setOnClickListener{advanced.visibility=if(advanced.visibility==android.view.View.GONE)android.view.View.VISIBLE else android.view.View.GONE}})
        layout.addView(advanced)
        val address=EditText(this).apply{FieldUi.text(this);minimumHeight=(52*resources.displayMetrics.density).toInt();setHintTextColor(FieldUi.ink);inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI;hint="행사 주소 (https://)"}
        advanced.addView(address)
        advanced.addView(Button(this).apply{FieldUi.button(this,true);text="로그인 화면 열기";setOnClickListener{runCatching{open(address.text.toString())}.onFailure{Toast.makeText(this@StudentPortalActivity,"HTTPS 주소를 확인하세요",Toast.LENGTH_LONG).show()}}})
        FieldUi.scroll(this,layout)
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=741 || resultCode!=RESULT_OK)return
        val bitmap=data?.extras?.get("data") as? android.graphics.Bitmap
        if(bitmap==null || bitmap.width.toLong()*bitmap.height !in 1L..1048576L){qrFailed();return}
        val colors=IntArray(bitmap.width*bitmap.height);bitmap.getPixels(colors,0,bitmap.width,0,0,bitmap.width,bitmap.height)
        val rgba=ByteArray(colors.size*4);colors.forEachIndexed{i,c->rgba[i*4]=(c shr 16).toByte();rgba[i*4+1]=(c shr 8).toByte();rgba[i*4+2]=c.toByte();rgba[i*4+3]=(-1).toByte()}
        val encoded=android.util.Base64.encodeToString(rgba,android.util.Base64.NO_WRAP)
        scanner?.destroy()
        val decoder=WebView(this);scanner=decoder
        decoder.settings.javaScriptEnabled=true;decoder.settings.blockNetworkLoads=true;decoder.settings.allowFileAccess=false;decoder.settings.allowContentAccess=false
        decoder.webViewClient=object:WebViewClient(){
            override fun onPageFinished(view:WebView,url:String){
                if(scanner!==view)return
                val script=assets.open("join-jsQR.js").bufferedReader().use{it.readText()}
                view.evaluateJavascript(script){
                    view.evaluateJavascript("jsQR(Uint8ClampedArray.from(atob('$encoded'),c=>c.charCodeAt(0)),${bitmap.width},${bitmap.height})?.data || null"){result->
                        if(scanner!==view)return@evaluateJavascript
                        scanner=null;view.destroy()
                        runCatching{
                            val link=Uri.parse(org.json.JSONTokener(result).nextValue() as String)
                            require(link.path=="/" && link.query==null)
                            val base=StudentTransport.origin(link.buildUpon().fragment(null).build().toString())
                            val trusted=assets.open("join-origins.txt").bufferedReader().use{it.readLines()}
                            require(base in trusted)
                            val fragment=link.fragment.orEmpty();require(fragment.startsWith("join="))
                            val token=fragment.removePrefix("join=");require(Regex("SSJOIN1:[0-9a-f-]{36}:[A-Za-z0-9_-]{43}").matches(token))
                            open(base,token)
                        }.onFailure{qrFailed()}
                    }
                }
            }
        }
        decoder.loadDataWithBaseURL(null,"<html></html>","text/html","utf-8",null)
    }
    private fun qrFailed(){Toast.makeText(this,"참가 QR을 읽지 못했습니다. QR에 가까이 대고 다시 찍어 주세요.",Toast.LENGTH_LONG).show()}
    private fun open(value:String,token:String?=null){
        origin=StudentTransport.origin(value)
        web=WebView(this)
        web.settings.javaScriptEnabled=true
        web.settings.domStorageEnabled=true
        web.settings.allowFileAccess=false
        web.settings.allowContentAccess=false
        web.settings.mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
        CookieManager.getInstance().setAcceptThirdPartyCookies(web,false)
        web.webViewClient=object:WebViewClient(){
            override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean{
                val u=request.url
                return u.scheme!=Uri.parse(origin).scheme || u.host!=Uri.parse(origin).host || u.port!=Uri.parse(origin).port
            }
            override fun onReceivedSslError(view:WebView,handler:android.webkit.SslErrorHandler,error:android.net.http.SslError){handler.cancel()}
        }
        web.addJavascriptInterface(Bridge(),"StudentSafetyNative")
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        val actions=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        val gap=(6*resources.displayMetrics.density).toInt()
        actions.setPadding(gap,gap,gap,gap)
        actions.addView(Button(this).apply{FieldUi.button(this);text="홈으로";setOnClickListener{finish()}},LinearLayout.LayoutParams(0,-2,1f))
        actions.addView(Button(this).apply{FieldUi.button(this);text="학생 공유 즉시 중지";setOnClickListener{StudentShareService.requestStop(this@StudentPortalActivity,"student_stop")}},LinearLayout.LayoutParams(0,-2,2f).apply{marginStart=gap})
        layout.addView(actions)
        layout.addView(web,LinearLayout.LayoutParams(-1,0,1f))
        FieldUi.present(this,layout)
        web.loadUrl(origin+"/"+(token?.let{"#join="+Uri.encode(it)}?:""))
    }
    inner class Bridge{
        @JavascriptInterface fun status():String=StudentShareService.status
        @JavascriptInterface fun stopSharing(){runOnUiThread{if(foreground)StudentShareService.requestStop(this@StudentPortalActivity,"student_stop")}}
        @JavascriptInterface fun recoverShare(json:String){
            if(json.length>2048)return
            runOnUiThread{
                if(!foreground)return@runOnUiThread
                try{
                    val value=JSONObject(json)
                    UUID.fromString(value.getString("event_id"));UUID.fromString(value.getString("share_id"))
                    check(value.getLong("actor_id")>0)
                    value.put("origin",origin)
                    startForegroundService(Intent(this@StudentPortalActivity,StudentShareService::class.java).putExtra("share",value.toString()).putExtra("replay_only",true))
                }catch(_:Exception){Toast.makeText(this@StudentPortalActivity,"보존 자료 대조 확인 필요",Toast.LENGTH_LONG).show()}
            }
        }
        @JavascriptInterface fun startShare(json:String){
            if(json.length>2048)return
            runOnUiThread{
                if(!foreground || !::web.isInitialized || web.url?.startsWith(origin+"/")!=true)return@runOnUiThread
                try{
                    val value=JSONObject(json)
                    UUID.fromString(value.getString("event_id"));UUID.fromString(value.getString("share_id"))
                    check(value.getLong("actor_id")>0)
                    android.app.AlertDialog.Builder(this@StudentPortalActivity)
                        .setTitle("학생 위치·음성 공유")
                        .setMessage("선택한 공유 채널을 백그라운드에서도 수집합니다. 고정 알림에서 즉시 중지할 수 있습니다. 서버 허용 확인이 끊기면 수집을 멈춥니다.")
                        .setNegativeButton("취소",null).setPositiveButton("공유 시작"){_,_->
                            pending=value
                            val permissions=mutableListOf<String>()
                            val channels=value.optJSONArray("channels")?.toString() ?: "[]"
                            if(channels.contains("location")&&checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED)
                                permissions.addAll(listOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION))
                            if(channels.contains("audio")&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.RECORD_AUDIO)
                            if(android.os.Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.POST_NOTIFICATIONS)
                            if(permissions.isNotEmpty())requestPermissions(permissions.toTypedArray(),70) else startPending()
                        }.show()
                }catch(_:Exception){Toast.makeText(this@StudentPortalActivity,"공유 요청 확인 필요",Toast.LENGTH_LONG).show()}
            }
        }
    }
    private fun startPending(){
        val value=pending ?: return
        pending=null
        if(!foreground)return
        io.execute{
            val result=runCatching{
                val session=StudentTransport.session(origin,value.getLong("actor_id"))
                val path="/api/work/events/${value.getString("event_id")}/shares/${value.getString("share_id")}/feed/"
                val feed=StudentTransport.request(origin,path,session.actor)
                check(feed.getBoolean("allowed"))
                value.put("origin",origin).put("channels",feed.getJSONArray("channels"))
                runOnUiThread{
                    val channels=feed.getJSONArray("channels").toString()
                    val permitted=(!channels.contains("audio")||checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)&&
                        (!channels.contains("location")||checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED)
                    if(foreground&&permitted)startForegroundService(Intent(this,StudentShareService::class.java).putExtra("share",value.toString()))
                    else Toast.makeText(this,"선택한 채널의 권한을 허용한 뒤 다시 시작하세요",Toast.LENGTH_LONG).show()
                }
            }
            if(result.isFailure)runOnUiThread{Toast.makeText(this,"현재 계정·공유 권한을 확인하세요",Toast.LENGTH_LONG).show()}
        }
    }
    override fun onRequestPermissionsResult(code:Int,permissions:Array<out String>,results:IntArray){
        super.onRequestPermissionsResult(code,permissions,results)
        if(code==70)startPending()
    }
    override fun onResume(){super.onResume();foreground=true}
    override fun onPause(){foreground=false;super.onPause()}
    override fun onDestroy(){scanner?.destroy();scanner=null;if(::web.isInitialized){web.removeJavascriptInterface("StudentSafetyNative");web.destroy()};io.shutdown();super.onDestroy()}
}

class StudentJoinActivity:Activity(){
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        startActivity(Intent(this,StudentPortalActivity::class.java).putExtra("student_entry",true))
        finish()
    }
}
