package safety.delivery

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import safety.sender.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Fixtures are new, isolated directories; no existing scope or catalog is mutated. */
object StoredHistoryChecks {
    fun run(context:Context,verify:(String,Boolean)->Unit){
        val root=File(context.noBackupFilesDir,"delivery-check/history-unit-${UUID.randomUUID()}").apply{mkdirs()}
        fun tree()=root.walkTopDown().filter{it.isFile}.associate{it.relativeTo(root).path to MessageDigest.getInstance("SHA-256").digest(it.readBytes()).toList()}
        val reader=StoredHistory(root)
        verify("empty history creates no files",reader.list().getInt("total")==0 && tree().isEmpty())
        val b=SourceBinding(UUID.randomUUID(),UUID.randomUUID(),Modality.VIDEO);val key=AndroidQueueStore.key(b);val dir=AndroidQueueStore.directory(root,b)
        val ids=mutableListOf<UUID>()
        var pendingQuery=""
        AndroidQueueStore(dir,b).use { store->
            repeat(53){val id=UUID.randomUUID();ids.add(id);val body=ObservationEnvelope(id,Modality.VIDEO,null,ObservationStatus.MISSING,null).body();store.enqueue(b,id,body,SenderCore.digest(b,id,body))}
            store.transaction{rows->rows[52]=rows[52].copy(state=DeliveryState.DELIVERED,attempts=1,receiptId=UUID.randomUUID())}
            pendingQuery=store.prepareReconciliation(ids.first()).first.toString()
        }
        val summary=JSONObject().put("scope",key).put("fingerprint","0".repeat(64)).put("pending",0).put("blocked",0).put("journal",0).put("closed",false)
        val catalog=JSONObject().put("version",1).put("generation",1).put("active",JSONObject.NULL).put("intent",JSONObject.NULL).put("scopes",JSONObject().put(key,summary))
        val file=File(root,"delivery/scope-catalog-v034.json");file.writeText(catalog.toString())
        val before=tree();val first=reader.snapshot(key);val next=reader.snapshot(key,50);val all=reader.snapshot(key,50,false)
        verify("pagination reads live counts not stale catalog",first.getInt("unconfirmed")==52 && first.getJSONArray("rows").length()==50 && next.getJSONArray("rows").length()==2 && !next.getBoolean("has_more"))
        verify("confirmed rows visible only with all filter",all.getJSONArray("rows").length()==3 && all.getJSONArray("rows").getJSONObject(2).getString("state")=="DELIVERED")
        verify("pending identity remains exact across reader reopen",StoredHistory(root).snapshot(key).getJSONObject("pending_identity").getString("query_id")==pendingQuery)
        verify("browse changes no database catalog or owner bytes",before==tree())
        verify("history response excludes body and credentials",!first.toString().contains("\"body\"") && !first.toString().contains("\"token\""))
        verify("invalid path cannot select storage",runCatching{reader.snapshot("../outside")}.isFailure)
        val unknown=AndroidQueueStore.key(b.copy(sourceId=UUID.randomUUID()))
        verify("uncatalogued scope rejected without creating it",runCatching{reader.snapshot(unknown)}.isFailure && before==tree())
        catalog.put("active",summary);file.writeText(catalog.toString());val activeBefore=tree()
        verify("active scope is not opened as inactive",runCatching{reader.snapshot(key)}.isFailure && activeBefore==tree())
        catalog.put("active",JSONObject.NULL).put("intent",JSONObject().put("id",UUID.randomUUID()).put("target",key));file.writeText(catalog.toString())
        verify("transition permits read but rejects reconciliation",reader.list().getBoolean("pending_transition") && reader.snapshot(key).getInt("total")==53 && runCatching{reader.inactive(key,true)}.isFailure)
        catalog.put("intent",JSONObject.NULL);file.writeText(catalog.toString())
        val db=File(dir,"queue.sqlite3");val preserved=File(dir,"queue.saved");check(db.renameTo(preserved))
        verify("missing database is not silently recreated",runCatching{reader.snapshot(key)}.isFailure && !db.exists() && preserved.isFile)
        check(preserved.renameTo(db))
        val bak=File(file.path+".bak");bak.writeText(file.readText());val uncertain=tree()
        verify("uncertain catalog not automatically recovered",runCatching{reader.list()}.isFailure && tree()==uncertain)
        // Keep uncertain fixture as evidence; use another new root for corruption.
        val corruptRoot=File(context.noBackupFilesDir,"delivery-check/history-corrupt-${UUID.randomUUID()}")
        val corruptDir=AndroidQueueStore.directory(corruptRoot,b).apply{mkdirs()};File(corruptDir,"owner.lock").writeBytes(byteArrayOf())
        val broken=ByteArray(512){(it%127).toByte()};val badDb=File(corruptDir,"queue.sqlite3");badDb.writeBytes(broken)
        File(corruptRoot,"delivery/scope-catalog-v034.json").writeText(catalog.toString())
        verify("corrupt database retained by nondeleting error handler",runCatching{StoredHistory(corruptRoot).snapshot(key)}.isFailure && badDb.readBytes().contentEquals(broken))
        // Version 2 remains readable and is never migrated by browse.
        val legacyRoot=File(context.noBackupFilesDir,"delivery-check/history-legacy-${UUID.randomUUID()}");val legacyDir=AndroidQueueStore.directory(legacyRoot,b).apply{mkdirs()}
        db.copyTo(File(legacyDir,"queue.sqlite3"));File(legacyDir,"owner.lock").writeBytes(byteArrayOf())
        SQLiteDatabase.openDatabase(File(legacyDir,"queue.sqlite3").path,null,SQLiteDatabase.OPEN_READWRITE).use{it.version=2}
        File(legacyRoot,"delivery/scope-catalog-v034.json").writeText(catalog.toString())
        val legacy=File(legacyDir,"queue.sqlite3");val bytes=legacy.readBytes()
        verify("legacy read leaves schema and database unchanged",StoredHistory(legacyRoot).snapshot(key).getInt("schema_version")==2 && bytes.contentEquals(legacy.readBytes()))
    }
}
