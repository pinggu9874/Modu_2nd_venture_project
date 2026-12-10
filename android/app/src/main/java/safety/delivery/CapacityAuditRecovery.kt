package safety.delivery

import org.json.JSONObject
import java.io.File
import java.util.UUID

/** New audit epochs only. The legacy audit and every earlier epoch remain byte-for-byte intact. */
internal class CapacityAuditRecovery(rawRoot:File,rawAudit:File) {
    private val root=rawRoot.canonicalFile
    private val original=File(rawAudit.parentFile!!.canonicalFile,rawAudit.name)
    private val base=File(original.parentFile,original.name+"-recovery-v040")
    private val required=File(original.parentFile,original.name+"-recovery-required-v040")
    private fun safe(f:File)=RecoveryPaths.safe(root,f)
    private fun generations():List<File> {
        safe(base);if(!base.exists())return emptyList();check(base.isDirectory)
        val all=base.listFiles() ?: error("capacity_recovery_unreadable");check(all.size<=100)
        return all.sortedBy{it.name}.also{list->list.forEach{safe(it);check(it.isDirectory && it.name.matches(Regex("[0-9]{6}")) && it.name.toInt()>0)}}
    }
    private fun marker(g:File):JSONObject {
        val m=JSONObject(String(RecoveryPaths.read(safe(File(g,"commit.json")),4096),Charsets.UTF_8))
        check(m.getInt("version")==1 && m.getString("generation")==g.name && m.getString("audit")=="audit.json")
        check(UUID.fromString(m.getString("plan")).toString()==m.getString("plan"))
        check(m.getString("source_fingerprint").matches(Regex("[a-f0-9]{64}")))
        return m
    }
    fun selected():File {
        val last=generations().lastOrNull() ?: run{check(!base.exists() && !required.exists()){"capacity_recovery_pending"};return safe(original)}
        marker(last);return safe(File(last,"audit.json")).also{check(it.isFile)}
    }
    private fun inventory(excluded:File)=PreservedInventory.read(root,
        listOf(original,File(original.path+".bak"),File(original.path+".new"),required)+generations().filter{it!=excluded})
    fun matches(id:String):Boolean=runCatching {
        val last=generations().lastOrNull() ?: return@runCatching false
        marker(last).getString("plan")==id && selected().isFile
    }.getOrDefault(false)
    fun create(id:String,space:()->Unit,checkpoint:(String)->Unit):File {
        require(UUID.fromString(id).toString()==id);space()
        val all=generations();check(all.size<100)
        safe(required);check(required.parentFile!!.mkdirs() || required.parentFile!!.isDirectory)
        if(!required.exists())RecoveryPaths.create(required,"v040 explicit audit recovery required\n".toByteArray(Charsets.UTF_8))
        check(base.mkdirs() || base.isDirectory);RecoveryPaths.syncDir(base.parentFile!!)
        val number=(all.lastOrNull()?.name?.toInt() ?: 0)+1;check(number<=999999)
        val g=safe(File(base,"%06d".format(number)));check(g.mkdir());RecoveryPaths.syncDir(base)
        checkpoint("capacity_recovery_after_freeze")
        val before=inventory(g);val fingerprint=RecoveryPaths.hash(before.toString().toByteArray(Charsets.UTF_8))
        val plan=JSONObject().put("version",1).put("plan",id).put("generation",g.name).put("inventory",before).put("fingerprint",fingerprint)
        val bytes=plan.toString().toByteArray(Charsets.UTF_8);check(bytes.size<=8*1024*1024)
        RecoveryPaths.create(File(g,"plan.json"),bytes);checkpoint("capacity_recovery_after_plan")
        space()
        val audit=safe(File(g,"audit.json"));RecoveryPaths.create(audit,JSONObject().put("version",1).put("generation",0)
            .put("blocks",0).put("resumes",0).put("reason","operator_recovery_hold").toString().toByteArray(Charsets.UTF_8))
        checkpoint("capacity_recovery_after_audit")
        check(before.toString()==inventory(g).toString()){"capacity_recovery_source_changed"}
        checkpoint("capacity_recovery_before_commit");space()
        check(before.toString()==inventory(g).toString()){"capacity_recovery_source_changed"}
        val m=JSONObject().put("version",1).put("generation",g.name).put("audit",audit.name).put("plan",id).put("source_fingerprint",fingerprint)
        // New file only; a torn marker is a blocked newest epoch, never a fallback to an old one.
        RecoveryPaths.create(File(g,"commit.json"),m.toString().toByteArray(Charsets.UTF_8))
        checkpoint("capacity_recovery_after_commit");return audit
    }
}
