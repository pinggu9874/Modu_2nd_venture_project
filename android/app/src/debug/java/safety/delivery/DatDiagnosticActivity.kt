package safety.delivery
import android.app.Activity
import android.os.Bundle
class DatDiagnosticActivity:Activity(){
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        Thread {DatDiagnostics.snapshot(this,"manual_snapshot");runOnUiThread{finish()}}.start()
    }
}
