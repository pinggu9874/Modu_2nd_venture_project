package safety.delivery

import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/** Append-only generations: directory creation freezes, one atomic commit marker activates a new control directory. */
object RecoveryPaths {
    fun safe(root:File,f:File):File {
        check(f.absoluteFile==f.canonicalFile && f.canonicalPath.startsWith(root.canonicalPath+File.separator)){"recovery_path_invalid"};return f
    }
    fun read(f:File,max:Int):ByteArray {
        check(f.isFile && f.length() in 1..max.toLong())
        val bytes=f.inputStream().use{input->val o=java.io.ByteArrayOutputStream();val b=ByteArray(4096);while(o.size()<=max){val n=input.read(b,0,minOf(b.size,max+1-o.size()));if(n<0)break;o.write(b,0,n)};o.toByteArray()};check(bytes.size<=max);return bytes
    }
    fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
    fun syncDir(dir:File){check(dir.isDirectory);val fd=Os.open(dir.path,OsConstants.O_RDONLY,0);try{Os.fsync(fd)}finally{Os.close(fd)}}
    fun create(f:File,bytes:ByteArray){check(f.createNewFile()){"recovery_file_exists"};FileOutputStream(f).use{it.write(bytes);it.fd.sync()};syncDir(f.parentFile!!)}
    fun generations(root:File):List<File> {
        val base=safe(root,File(root,"delivery/operator-recovery-v038"));if(!base.exists())return emptyList()
        check(base.isDirectory);val files=base.listFiles() ?: error("recovery_unreadable")
        check(files.size<=100);val sorted=files.sortedBy{it.name}
        // Enumeration does not activate anything. Explicit repair may bridge a preserved generation gap.
        sorted.forEach{f->safe(root,f);check(f.isDirectory && f.name.matches(Regex("[0-9]{6}")) && f.name.toInt()>0)};return sorted
    }
    fun committedDirectory(root:File,g:File):File {
        val marker=safe(root,File(g,"commit.json"));val j=JSONObject(String(read(marker,4096),Charsets.UTF_8))
        check(j.getInt("version") in 1..2 && j.getString("generation")==g.name)
        if(j.getInt("version")==1)generations(root).forEachIndexed{i,f->check(f.name=="%06d".format(i+1)){"recovery_generation_gap"}}
        else {
            check(UUID.fromString(j.getString("plan")).toString()==j.getString("plan"))
            check(j.getString("source_fingerprint").matches(Regex("[a-f0-9]{64}")))
        }
        val name=j.getString("controls");check(name.startsWith("controls-") && UUID.fromString(name.removePrefix("controls-")).toString()==name.removePrefix("controls-"))
        return safe(root,File(g,name)).also{check(it.isDirectory);validateCurrentCatalog(root,it)}
    }
    /** Validate current mutable catalog shape, never compare it to the initial commit hash. */
    private fun validateCurrentCatalog(root:File,controls:File) {
        val catalog=safe(root,File(controls,"scope-catalog-v034.json"))
        check(catalog.isFile){"recovery_catalog_missing"}
        for(suffix in listOf(".bak",".new"))check(!java.nio.file.Files.exists(safe(root,File(catalog.path+suffix)).toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)){"recovery_catalog_unconfirmed"}
        val c=JSONObject(String(read(catalog,262144),Charsets.UTF_8))
        check(c.get("version")==1 && c.has("active") && c.has("intent"))
        fun nonnegative(j:JSONObject,key:String,maximum:Long=Long.MAX_VALUE):Long {
            val n=j.get(key);check(n is Int || n is Long);val value=(n as Number).toLong();check(value>=0 && value<=maximum);return value
        }
        nonnegative(c,"generation")
        fun summary(s:JSONObject){
            StoredHistory.binding(s.getString("scope"));check(s.getString("fingerprint").matches(Regex("[a-f0-9]{64}")))
            for(key in listOf("pending","blocked","journal"))nonnegative(s,key,Int.MAX_VALUE.toLong())
            check(s.get("closed") is Boolean)
            if(s.has("recovery_hold"))check(s.get("recovery_hold") is Boolean)
        }
        val scopes=c.getJSONObject("scopes");check(scopes.length()<=1000)
        scopes.keys().forEach{key->StoredHistory.binding(key);val s=scopes.getJSONObject(key);summary(s);check(s.getString("scope")==key)}
        if(!c.isNull("active")){
            val active=c.getJSONObject("active");summary(active);val known=scopes.getJSONObject(active.getString("scope"))
            check(listOf("scope","fingerprint","pending","blocked","journal","closed").all{known.get(it)==active.get(it)})
            check(!known.optBoolean("recovery_hold",false)){"recovery_scope_held"}
        }
        if(!c.isNull("intent")){
            val intent=c.getJSONObject("intent");check(UUID.fromString(intent.getString("id")).toString()==intent.getString("id"))
            StoredHistory.binding(intent.getString("target"));check(intent.getString("fingerprint").matches(Regex("[a-f0-9]{64}")))
            check(intent.getString("phase") in setOf("intent","stopped","staged") && intent.get("preservation_confirmed")==true)
        }
    }
    fun controlDirectory(rawRoot:File):File {
        val root=rawRoot.canonicalFile;val last=generations(root).lastOrNull() ?: run{
            check(!File(root,"delivery/operator-recovery-v038").exists() && !File(root,"delivery/operator-recovery-required-v040").exists()){"operator_recovery_pending"}
            return File(root,"delivery")
        }
        check(File(last,"commit.json").isFile){"operator_recovery_pending"};return committedDirectory(root,last)
    }
    fun requireReady(root:File){controlDirectory(root)}
    fun status(rawRoot:File):JSONObject {
        val root=rawRoot.canonicalFile;val last=generations(root).lastOrNull()
        if(last==null)return JSONObject().put("phase",if(File(root,"delivery/operator-recovery-v038").exists() || File(root,"delivery/operator-recovery-required-v040").exists())"pending" else "none")
        val phase=if(File(last,"commit.json").exists())runCatching{committedDirectory(root,last);"complete"}.getOrDefault("damaged") else "pending"
        return JSONObject().put("phase",phase).put("generation",last.name).put("collection_allowed",false)
    }
}

class OperatorRecovery(rawRoot:File,private val checkpoint:(String)->Unit={}) {
    private val root=rawRoot.canonicalFile
    private fun safe(f:File)=RecoveryPaths.safe(root,f)
    private fun begin():File {
        val all=RecoveryPaths.generations(root);val last=all.lastOrNull()
        val required=safe(File(root,"delivery/operator-recovery-required-v040"));check(required.parentFile!!.mkdirs() || required.parentFile!!.isDirectory)
        if(!required.exists())RecoveryPaths.create(required,"v040 explicit operator recovery required\n".toByteArray(Charsets.UTF_8))
        if(last!=null && !File(last,"commit.json").exists())return last
        val base=safe(File(root,"delivery/operator-recovery-v038"));check(base.mkdirs() || base.isDirectory)
        RecoveryPaths.syncDir(base.parentFile!!)
        check(all.size<100);val number=(last?.name?.toInt() ?: 0)+1;check(number<=999999)
        val g=File(base,"%06d".format(number));check(g.mkdir());RecoveryPaths.syncDir(base)
        checkpoint("recovery_after_freeze");return g
    }
    private fun inventory(g:File):JSONArray {
        val sources=mutableListOf(safe(File(root,"delivery/queues")))
        // Include all historical control generations, even broken commits and orphaned controls.
        // This generation's newly created plans/controls are excluded so retries never rewrite them.
        sources.addAll(RecoveryPaths.generations(root).filter{it!=g})
        val control=File(root,"delivery")
        for(name in listOf("scope-catalog-v034.json","credential.enc","transition-staged.enc","operator-recovery-required-v040"))for(suffix in listOf("",".bak",".new")){
            sources.add(safe(File(control,name+suffix)))
        }
        return PreservedInventory.read(root,sources)
    }
    private fun scan():JSONArray {
        val queues=safe(File(root,"delivery/queues"));val rows=JSONArray();if(QueueDirectoryInspection.absentOrEmpty(queues))return rows
        check(queues.isDirectory)
        fun children(f:File):List<File>{safe(f);check(f.isDirectory);val a=f.listFiles() ?: error("recovery_unreadable");check(a.size<=1000);return a.sortedBy{it.name}}
        for(e in children(queues))for(s in children(e))for(m in children(s)){
            safe(m);check(rows.length()<1000);val key="${e.name}/${s.name}/${m.name}";StoredHistory.binding(key)
            val snapshot=StoredHistory(root).inspectExisting(key)
            check(snapshot.getBoolean("queue_available")){"recovery_queue_unavailable"}
            val journal=snapshot.getJSONObject("journal");check(journal.getString("status")!="unreadable"){"recovery_journal_unreadable"}
            rows.put(JSONObject().put("scope",key).put("total",snapshot.getInt("total")).put("unconfirmed",snapshot.getInt("unconfirmed"))
                .put("schema_version",snapshot.getInt("schema_version")).put("pending",!snapshot.isNull("pending_identity")).put("journal",journal))
        }
        return rows
    }
    /** Available even when preparation cannot proceed. Does not create a generation or open queues writable. */
    fun diagnose():JSONObject {
        val rows=JSONArray();val queues=safe(File(root,"delivery/queues"));var complete=true
        if(QueueDirectoryInspection.absentOrEmpty(queues))return JSONObject().put("phase","diagnostic").put("scopes",rows).put("complete",true).put("collection_allowed",false)
        fun children(f:File):List<File>{safe(f);check(f.isDirectory);val a=f.listFiles() ?: error("recovery_unreadable");check(a.size<=1000);return a.sortedBy{it.name}}
        for(e in children(queues))for(s in children(e))for(m in children(s)){
            check(rows.length()<1000);val key="${e.name}/${s.name}/${m.name}";val binding=StoredHistory.binding(key)
            val r=runCatching{StoredHistory(root).inspectExisting(key)}
            val snapshot=r.getOrNull();val available=snapshot?.optBoolean("queue_available",false)==true
            val journal=snapshot?.optJSONObject("journal") ?: JournalInspection.inspect(root,binding,null)
            if(!available || journal.getString("status")=="unreadable")complete=false
            rows.put(JSONObject().put("scope",key).put("queue_available",available)
                .put("error",if(available)JSONObject.NULL else "queue_unavailable_or_invalid")
                .put("total",snapshot?.opt("total") ?: JSONObject.NULL).put("unconfirmed",snapshot?.opt("unconfirmed") ?: JSONObject.NULL).put("journal",journal))
        }
        return JSONObject().put("phase","diagnostic").put("scopes",rows).put("complete",complete).put("collection_allowed",false)
    }
    fun prepare(confirmed:Boolean):JSONObject {
        check(confirmed){"operator_confirmation_required"};val g=begin();val before=inventory(g);val scopes=scan();val after=inventory(g)
        check(before.toString()==after.toString()){"recovery_source_changed"}
        val id=UUID.randomUUID().toString();val plan=JSONObject().put("version",1).put("generation",g.name).put("plan",id)
            .put("inventory",after).put("scopes",scopes).put("fingerprint",RecoveryPaths.hash(after.toString().toByteArray(Charsets.UTF_8)))
        val raw=plan.toString().toByteArray(Charsets.UTF_8);check(raw.size<=8*1024*1024)
        RecoveryPaths.create(File(g,"plan-$id.json"),raw);checkpoint("recovery_after_plan")
        return JSONObject().put("generation",g.name).put("plan",id).put("scopes",scopes).put("fingerprint",plan.getString("fingerprint")).put("phase","review")
    }
    fun commit(id:String,confirmed:Boolean):JSONObject {
        check(confirmed);require(UUID.fromString(id).toString()==id)
        val g=RecoveryPaths.generations(root).lastOrNull() ?: error("recovery_plan_missing")
        if(File(g,"commit.json").exists()){
            val committed=JSONObject(String(RecoveryPaths.read(File(g,"commit.json"),4096),Charsets.UTF_8));check(committed.getString("plan")==id)
            RecoveryPaths.committedDirectory(root,g)
            val status=RecoveryPaths.status(root);check(status.getString("phase")=="complete"){"operator_recovery_damaged"}
            return status.put("already_committed",true)
        }
        val plan=JSONObject(String(RecoveryPaths.read(safe(File(g,"plan-$id.json")),8*1024*1024),Charsets.UTF_8))
        check(plan.getString("generation")==g.name && plan.getString("plan")==id && plan.getInt("version")==1)
        val inventory=inventory(g);check(inventory.toString()==plan.getJSONArray("inventory").toString()){"recovery_source_changed"}
        check(RecoveryPaths.hash(inventory.toString().toByteArray(Charsets.UTF_8))==plan.getString("fingerprint"))
        val scopes=scan();check(scopes.toString()==plan.getJSONArray("scopes").toString())
        val values=JSONObject()
        for(i in 0 until scopes.length()){
            val s=scopes.getJSONObject(i);val key=s.getString("scope");val terminal=File(AndroidQueueStore.directory(root,StoredHistory.binding(key)),"event-closed")
            values.put(key,JSONObject().put("scope",key).put("fingerprint","0".repeat(64)).put("pending",s.getInt("unconfirmed")).put("blocked",0).put("journal",s.getJSONObject("journal").getInt("journal_total"))
                .put("closed",listOf("",".bak",".new").any{File(terminal.path+it).exists()}).put("recovery_hold",true))
        }
        val catalog=JSONObject().put("version",1).put("generation",0).put("active",JSONObject.NULL).put("intent",JSONObject.NULL).put("scopes",values)
        val bytes=catalog.toString().toByteArray(Charsets.UTF_8);check(bytes.size<=262144)
        val controls=safe(File(g,"controls-${UUID.randomUUID()}"));check(controls.mkdir());RecoveryPaths.syncDir(g)
        RecoveryPaths.create(File(controls,"scope-catalog-v034.json"),bytes);checkpoint("recovery_after_catalog")
        check(inventory(g).toString()==plan.getJSONArray("inventory").toString()){"recovery_source_changed"}
        checkpoint("recovery_before_commit")
        check(inventory(g).toString()==plan.getJSONArray("inventory").toString()){"recovery_source_changed"}
        val marker=JSONObject().put("version",2).put("generation",g.name).put("controls",controls.name).put("plan",id)
            .put("initial_catalog_sha256",RecoveryPaths.hash(bytes)).put("source_fingerprint",plan.getString("fingerprint"))
        val tmp=File(g,"commit-${UUID.randomUUID()}.pending");RecoveryPaths.create(tmp,marker.toString().toByteArray(Charsets.UTF_8))
        check(!File(g,"commit.json").exists() && tmp.renameTo(File(g,"commit.json")));RecoveryPaths.syncDir(g)
        checkpoint("recovery_after_commit");return RecoveryPaths.status(root)
    }
}
