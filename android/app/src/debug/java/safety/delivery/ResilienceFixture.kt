package safety.delivery

import android.content.Context
import com.meta.wearable.dat.core.types.PermissionStatus
import org.json.JSONObject
import safety.capture.CallbackJournal
import java.io.File
import java.util.UUID

/** Emulator-only destructive fault injection into newly created synthetic data.
 * Originals are copied/renamed into an explicit fixture preservation directory. */
object ResilienceFixture {
    fun apply(context:Context,mode:String):JSONObject {
        check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        val root=context.noBackupFilesDir.canonicalFile
        val binding=if(mode=="journal_only")ScopeTransition(context).restorable()!!.binding else null
        AndroidDeliveryHub.closeForProcess()
        val preserved=File(root,"delivery-check/fault-preserved-${UUID.randomUUID()}").apply{check(mkdirs())}
        val original=JSONObject();val out=JSONObject().put("mode",mode).put("preserved_at",preserved.relativeTo(root).invariantSeparatorsPath)
        fun save(f:File){RecoveryPaths.safe(root,f);if(f.isFile){val dest=File(preserved,f.name);check(!dest.exists());f.copyTo(dest);check(RecoveryPaths.hash(f.readBytes())==RecoveryPaths.hash(dest.readBytes()));original.put(dest.relativeTo(root).invariantSeparatorsPath,RecoveryPaths.hash(dest.readBytes()))}}
        when(mode){
            "audit_truncated"->{val f=File(root,"storage-capacity-v033.json");check(f.isFile);save(f);f.writeText("{broken-audit");RecoveryPaths.syncDir(f.parentFile!!)}
            "commit_truncated"->{val g=RecoveryPaths.generations(root).last();val f=File(g,"commit.json");save(f);f.writeText("{broken-commit");RecoveryPaths.syncDir(g)}
            "controls_missing"->{val g=RecoveryPaths.generations(root).last();val controls=RecoveryPaths.committedDirectory(root,g);controls.walkTopDown().filter{it.isFile}.forEach{original.put("${preserved.relativeTo(root).invariantSeparatorsPath}/controls-original/${it.relativeTo(controls).invariantSeparatorsPath}",RecoveryPaths.hash(it.readBytes()))};check(controls.renameTo(File(preserved,"controls-original")));RecoveryPaths.syncDir(g);RecoveryPaths.syncDir(preserved)}
            "generation_gap"->{val g=RecoveryPaths.generations(root).last();val target=File(g.parentFile,"%06d".format(g.name.toInt()+2));check(!target.exists());check(g.renameTo(target));RecoveryPaths.syncDir(target.parentFile!!)}
            "journal_only"->{val dir=File(AndroidQueueStore.directory(root,binding!!),"sdk-journal");save(File(dir,"callbacks.bin"));val ticket=UUID.randomUUID();CallbackJournal(dir).use{j->j.begin(ticket);j.permission(ticket,PermissionStatus.Denied);j.cancel(ticket)};out.put("scope",AndroidQueueStore.key(binding))}
            else->error("Unknown synthetic fault")
        }
        val hashes=JSONObject()
        listOf(File(root,"delivery"),File(root,"storage-capacity-v033.json")).forEach{item->if(item.exists())item.walkTopDown().filter{it.isFile}.forEach{hashes.put(it.relativeTo(root).invariantSeparatorsPath,RecoveryPaths.hash(it.readBytes()))}}
        out.put("original_copies",original).put("faulted_source_hashes",hashes)
        return out
    }
}
