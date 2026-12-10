package safety.capture

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.camera.types.StreamState
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout

/** A single journal writer serializes append, ACK pruning and recovery. Memory commands are not durable. */
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidCallbackDiagnostics(application:Application,private val onStop:()->Unit={},private val onPolicyStop:()->Unit=onStop,private val onError:(String)->Unit) {
    // Admission can change between Activity navigation and ViewModel creation.
    // Keep the rejection local to this worker, never crash the Activity constructor.
    private val delivery=runCatching{safety.delivery.AndroidDeliveryHub.attach()}.getOrNull()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private data class Command(val cost:Int,val terminal:Boolean,val receipt:CompletableDeferred<Unit>?,val action:(CallbackJournal)->Unit)
    private val commands=Channel<Command>(64,onUndeliveredElement={
        it.receipt?.completeExceptionally(IllegalStateException("Callback command was not committed"))
    })
    private val completion=CompletableDeferred<Unit>()
    private var ticket:UUID?=null
    @Volatile private var stopped=false
    private var committed=0
    private var reserved=0
    private val handler=Handler(Looper.getMainLooper())
    private val diagnosticFile=android.util.AtomicFile(File(application.noBackupFilesDir,"callback-worker-v048.json"))
    private var accepted=0
    private var completed=0
    @Synchronized private fun diagnostic(stage:String,error:Exception?=null){
        runCatching {
            val data=org.json.JSONObject().put("stage",stage).put("accepted",accepted).put("completed",completed)
                .put("committed",committed).put("reserved",reserved).put("bound",delivery!=null)
                .put("error_type",error?.javaClass?.simpleName ?: "")
            val out=diagnosticFile.startWrite()
            try{out.write(data.toString().toByteArray());diagnosticFile.finishWrite(out)}catch(e:Exception){diagnosticFile.failWrite(out);throw e}
        }
    }
    private fun policyPause(){
        handler.post{if(!safety.delivery.AndroidDeliveryHub.canCollect()){
            safety.delivery.StopTrace81.note("journal_requests_session_stop",
                safety.delivery.FieldRuntime.traceGate81()+" control="+safety.delivery.AndroidDeliveryHub.current()?.traceControl81())
            onPolicyStop();onError(safety.delivery.AndroidDeliveryHub.collectionMessage())
        }}
    }
    private fun failure(message:String){handler.post{safety.delivery.StopTrace81.note("journal_failure_requests_stop");onStop();onError(message)}}
    init {
        scope.launch {
            var stoppedForPolicy=false
            var warned=false
            while(isActive){
                delay(250)
                if(!safety.delivery.AndroidDeliveryHub.canCollect() && !stoppedForPolicy){
                    policyPause();stoppedForPolicy=true
                }else if(safety.delivery.AndroidDeliveryHub.canCollect())stoppedForPolicy=false
                val warning=safety.delivery.AndroidDeliveryHub.current()?.storageStatus()?.level=="WARNING"
                if(warning && !warned)handler.post{onError("저장량이 경고 기준에 도달했습니다. 저장 상태를 확인해 주세요. 기존 미확인 기록은 자동 삭제하지 않습니다.")}
                warned=warning
            }
        }
        val directory=delivery?.directory ?: File(application.noBackupFilesDir,"safety-callback-diagnostics-v011")
        scope.launch {
            try {
                check(delivery!=null){"Capture scope unavailable"}
                diagnostic("opening")
                CallbackJournal(directory,recoverOnOpen=false).use { journal ->
                    // A single writer owns this journal. Replay once on open and after a
                    // new or changed record. Identity checks still run at the queue boundary.
                    val mirrored=mutableSetOf<String>()
                    fun mirror(){
                        val records=journal.records()
                        val delta=records.filterNot{it in mirrored}
                        if(delta.isNotEmpty())safety.delivery.AndroidDeliveryHub.record(delivery,delta)
                        mirrored.retainAll(records.toSet());mirrored.addAll(records)
                    }
                    fun prune(){
                        journal.pruneConfirmed({safety.delivery.AndroidDeliveryHub.confirmed(delivery,it)})
                        synchronized(this@AndroidCallbackDiagnostics){committed=journal.records().size}
                    }
                    // Full legacy journals can free confirmed slots before recovery appends its marker.
                    repeat(4){prune()};journal.recoverInterrupted()
                    synchronized(this@AndroidCallbackDiagnostics){committed=journal.records().size}
                    mirror()
                    diagnostic("ready")
                    while(true){
                        // Select the timeout OR receive atomically. A timeout around receive can
                        // cancel after removing a command from the channel and silently lose it.
                        val received=select<ChannelResult<Command>?> {
                            commands.onReceiveCatching { it }
                            onTimeout(1000){null}
                        }
                        if(received==null){prune();continue}
                        val command=received.getOrNull() ?: break
                        try {
                            val write={
                                diagnostic("appending")
                                command.action(journal)
                                diagnostic("journal_committed")
                                synchronized(this@AndroidCallbackDiagnostics){committed=journal.records().size}
                                mirror()
                                synchronized(this@AndroidCallbackDiagnostics){completed++}
                                diagnostic("queued")
                            }
                            if(command.cost==0)write() else safety.delivery.AndroidDeliveryHub.journalWrite(delivery,command.terminal,write)
                            command.receipt?.complete(Unit)
                            if(synchronized(this@AndroidCallbackDiagnostics){committed>=96})prune()
                        }catch(e:safety.delivery.JournalAdmissionExpired){
                            // Nothing was appended. Terminal records and the next verified session still use this writer.
                            command.receipt?.completeExceptionally(e)
                            policyPause()
                        }catch(e:Exception){
                            command.receipt?.completeExceptionally(e)
                            throw e
                        }finally{synchronized(this@AndroidCallbackDiagnostics){reserved-=command.cost}}
                    }
                    prune()
                }
            }catch(e:Exception){diagnostic("failed",e);failure("시험용 수집 기록 저장을 중단했습니다. 미확인 기록은 자동 삭제하지 않습니다. 기록 공간·파일 상태를 확인해 주세요.")}
            finally{
                synchronized(this@AndroidCallbackDiagnostics){stopped=true}
                safety.delivery.AndroidDeliveryHub.release(delivery)
                commands.cancel();completion.complete(Unit);scope.cancel()
            }
        }
    }
    @Synchronized private fun submit(cost:Int=1,terminal:Boolean=false,receipt:CompletableDeferred<Unit>?=null,command:(CallbackJournal)->Unit):Boolean {
        fun reject():Boolean{receipt?.completeExceptionally(IllegalStateException("Callback writer unavailable"));return false}
        if(stopped)return reject()
        val ceiling=if(terminal)128 else 120
        if(cost>0 && !terminal && !safety.delivery.AndroidDeliveryHub.canCollect()){
            // Reject this new input. Keep the writer available for terminal records and
            // a later independently admitted session on the same bound runtime.
            policyPause();return reject()
        }
        if(committed+reserved+cost>ceiling || !commands.trySend(Command(cost,terminal,receipt,command)).isSuccess){
            stopped=true;commands.close();failure("기록 공간이 부족해 새 수집을 중단했습니다. 기존 미확인 기록은 보존됩니다.");return reject()
        }
        reserved+=cost;accepted++;return true
    }
    @Synchronized fun begin():UUID {
        val previous=ticket;val next=UUID.randomUUID()
        check(submit(if(previous==null)1 else 2){if(previous!=null)it.cancel(previous);it.begin(next)}){"Callback writer unavailable"}
        ticket=next;return next
    }
    /** Camera admission requires a durable journal AND its matching queue entry. */
    suspend fun beginCommitted():UUID {
        val receipt=CompletableDeferred<Unit>()
        val next=synchronized(this){
            val previous=ticket;val id=UUID.randomUUID()
            check(submit(if(previous==null)1 else 2,receipt=receipt){if(previous!=null)it.cancel(previous);it.begin(id)}){"Callback writer unavailable"}
            ticket=id;id
        }
        try{withTimeout(15000){receipt.await()};return next}
        catch(e:Exception){
            synchronized(this){if(ticket==next)cancel()}
            if(e is safety.delivery.JournalAdmissionExpired)policyPause()
            else if(e is TimeoutCancellationException)handler.post{onError("시작 기록 대기 시간이 지나 프리뷰를 열지 않았습니다. 기존 기록은 보존됩니다.")}
            else failure("시작 기록 저장을 확인하지 못해 카메라를 시작하지 않았습니다. 기존 기록은 보존됩니다.")
            throw e
        }
    }
    @Synchronized fun permission(id:UUID?,status:PermissionStatus){if(id!=null)submit{it.permission(id,status)}}
    @Synchronized fun stream(id:UUID?,state:StreamState){if(id!=null)submit(terminal=state==StreamState.CLOSED || state==StreamState.STOPPED){it.stream(id,state)}}
    @Synchronized fun fail(id:UUID?){if(id!=null)submit(terminal=true){it.fail(id)}}
    @Synchronized fun cancel(){val old=ticket;ticket=null;if(old!=null)submit(terminal=true){it.cancel(old)}}
    @Synchronized fun close(){cancel();stopped=true;commands.close()}
    suspend fun awaitClosed(){completion.await()}
    suspend fun recordsForTest():List<String> {
        val reply=CompletableDeferred<List<String>>()
        synchronized(this){check(!stopped);check(submit(0){reply.complete(it.records())})}
        return reply.await()
    }
}
