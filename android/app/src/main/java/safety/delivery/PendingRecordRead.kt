package safety.delivery

import safety.sender.DeliveryState
import safety.sender.QueueEntry
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

/** Files.exists/listFiles may return false/null on access errors. Only absence or a successful empty enumeration means empty. */
internal object QueueDirectoryInspection {
    fun absentOrEmpty(file:File):Boolean {
        val path=file.toPath()
        val attrs=try{Files.readAttributes(path,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)}catch(_:NoSuchFileException){return true}
        check(attrs.isDirectory && !attrs.isSymbolicLink){"queue_directory_invalid"}
        return Files.newDirectoryStream(path).use{!it.iterator().hasNext()}
    }
}

/** Read-only, successful empty is deliberately distinct from unavailable/failed/stale. */
enum class PendingReadState { READY, UNAVAILABLE, FAILED, CHANGED }
data class PendingRecordRead(val state:PendingReadState,val rows:List<QueueEntry> = emptyList()) {
    val message:String get()=when(state) {
        PendingReadState.UNAVAILABLE -> "현재 연결된 출처가 없어 미확인 건수를 확인할 수 없습니다. 기존 기록은 보존됩니다. 기기 설정 또는 비활성 보존 기록을 확인한 뒤 다시 조회해 주세요."
        PendingReadState.FAILED -> "미확인 기록을 읽지 못해 건수를 확인할 수 없습니다. 0건으로 판단하지 않으며 기존 기록은 보존됩니다. 저장소·설정·복구 상태를 확인하고 다시 조회해 주세요."
        PendingReadState.CHANGED -> "조회 중 연결된 출처가 바뀌거나 중지되었습니다. 미확인 건수를 확정하지 않았습니다. 기존 기록을 보존하며 현재 출처에서 다시 조회해 주세요."
        PendingReadState.READY -> if(rows.isEmpty())"현재 출처의 큐를 정상 조회했습니다. 대조할 미확인 큐 기록은 0건입니다. 다른 출처·저널 기록의 수신 확인을 뜻하지 않습니다." else "대조할 미확인 기록 ${rows.size}건을 조회했습니다."
    }
    companion object {
        fun read(available:Boolean,isCurrent:()->Boolean={true},query:()->List<QueueEntry>):PendingRecordRead {
            if(!available)return PendingRecordRead(PendingReadState.UNAVAILABLE)
            return try {
                if(!isCurrent())return PendingRecordRead(PendingReadState.CHANGED)
                val rows=query().filter{it.state!=DeliveryState.DELIVERED}.toList()
                if(!isCurrent())PendingRecordRead(PendingReadState.CHANGED) else PendingRecordRead(PendingReadState.READY,rows)
            }catch(_:Exception){PendingRecordRead(PendingReadState.FAILED)}
        }
    }
}
