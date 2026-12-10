package safety.delivery

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.media.AudioManager
import com.meta.wearable.dat.core.Wearables

internal object OutputSelection79 {
    @Volatile var needsSelection=false
    @Volatile var selectionReason=""
    @Volatile var warning=""
    private val explicitIds=java.util.concurrent.ConcurrentHashMap<Int,Int>()
    fun explicitId(mode:Int)=explicitIds[mode]
    fun sdkConnected()=runCatching {
        Wearables.registrationState.value.name=="REGISTERED" && Wearables.devices.value.any{
            Wearables.devicesMetadata[it]?.value?.linkState?.name=="CONNECTED"
        }
    }.getOrDefault(false).also{if(!it)explicitIds.clear()}
    fun selected(ctx:Context,mode:Int)=ctx.getSharedPreferences("audio-route79",Context.MODE_PRIVATE).getString("selected_name_hash_$mode",null)
    fun remember(ctx:Context,mode:Int,device:OutputPolicy79.Device){
        check(ctx.getSharedPreferences("audio-route79",Context.MODE_PRIVATE).edit().putString("selected_name_hash_$mode",OutputPolicy79.nameHash(device.name)).putInt("selected_type_$mode",device.type).commit())
        explicitIds[mode]=device.id
        needsSelection=false;selectionReason="explicit_selection_saved"
    }
    fun devices(ctx:Context,mode:Int):List<OutputPolicy79.Device>{
        val manager=ctx.getSystemService(AudioManager::class.java)
        val rows=if(mode==1)manager.availableCommunicationDevices else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        return rows.filter{it.type==if(mode==1)OutputPolicy79.SCO else OutputPolicy79.A2DP}.map{OutputPolicy79.Device(it.id,it.productName.toString(),it.type)}
    }
    fun request(reason:String){needsSelection=true;selectionReason=reason;warning="안내음 출력 장치 선택 필요 · 안경 청취 미확인"}
    fun show(activity:Activity,mode:Int=0,fixture:List<OutputPolicy79.Device>?=null):AlertDialog {
        if(fixture!=null)check(com.meta.wearable.dat.externalsampleapps.cameraaccess.BuildConfig.DEBUG && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        val rows=fixture?:runCatching{devices(activity,mode)}.getOrDefault(emptyList())
        val builder=AlertDialog.Builder(activity).setTitle("안내음 출력 장치 선택")
        if(rows.isEmpty())builder.setMessage("감지된 지원 장치가 없습니다. Meta AI 연결과 Bluetooth 오디오 연결을 확인한 뒤 이 화면을 다시 여세요. 임의 장치를 선택하지 않습니다.").setPositiveButton("확인",null)
        else builder.setSingleChoiceItems(rows.map{it.name+" · 유형 "+it.type}.toTypedArray(),rows.indexOfFirst{OutputPolicy79.nameHash(it.name)==selected(activity,mode)}){dialog,index->
            remember(activity,mode,rows[index]);dialog.dismiss()
        }.setNegativeButton("취소",null)
        return builder.create().also{it.show()}
    }
}
