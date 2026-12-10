package safety.delivery

object LinkHint82 {
    fun describe(reason:String, fallback:String):String {
        val known=Regex("""\b1058\b""").containsMatchIn(reason) || reason.contains("Link switch timed out",true)
        return if(known)"안경 재연결 필요 · Meta AI에서 연결 상태를 확인한 뒤 세션을 다시 시작하세요." else fallback
    }
    /** DAT can report 1058 inside this process without emitting a public stream error.
     * Inspect only a bounded error ring once at loss; never retain or expose log lines. */
    fun checkOwnProcess(onConfirmed:()->Unit) {
        if(!com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG)return
        Thread({
            var proc:Process?=null
            try {
                val since=java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS",java.util.Locale.US)
                    .format(java.util.Date(System.currentTimeMillis()-30000))
                proc=ProcessBuilder("/system/bin/logcat","-d","-T",since,"--pid=${android.os.Process.myPid()}","*:E")
                    .redirectErrorStream(true).start()
                val found=proc.inputStream.bufferedReader().useLines{lines->lines.take(1000).any {
                    it.contains("resultCode=1058") && it.contains("Link switch",ignoreCase=true)
                }}
                if(found)android.os.Handler(android.os.Looper.getMainLooper()).post{onConfirmed()}
            }catch(_:java.io.IOException){}finally{proc?.destroy()}
        },"dat-link-error-check").apply{isDaemon=true;start()}
    }
}
