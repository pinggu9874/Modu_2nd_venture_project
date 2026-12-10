package safety.delivery

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.Context
import java.io.File
import org.json.JSONObject

/** No raw media or credential in the index. Acknowledgements are authenticated ciphertext. */
internal class FieldLedger private constructor(ctx:Context):SQLiteOpenHelper(ctx,File(ctx.noBackupFilesDir,"field-ledger-v068.sqlite").path,null,1) {
    override fun onCreate(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE items(path TEXT PRIMARY KEY,attempt INTEGER NOT NULL DEFAULT 0,due INTEGER NOT NULL DEFAULT 0,blocked INTEGER NOT NULL DEFAULT 0,single_send INTEGER NOT NULL DEFAULT 0,ack BLOB)")
    }
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int){error("unsupported_field_ledger")}
    private fun key(f:File)=f.absolutePath
    fun retry(f:File):JSONObject?=readableDatabase.rawQuery("SELECT attempt,due,blocked,single_send FROM items WHERE path=?", arrayOf(key(f))).use{
        if(!it.moveToFirst())null else JSONObject().put("attempt",it.getInt(0)).put("next",it.getLong(1)).put("blocked",it.getInt(2)!=0).put("single",it.getInt(3)!=0)
    }
    fun ack(f:File):ByteArray?=readableDatabase.rawQuery("SELECT ack FROM items WHERE path=?",arrayOf(key(f))).use{if(it.moveToFirst()&&!it.isNull(0))it.getBlob(0) else null}
    data class DispatchState(val ack:ByteArray?,val retry:JSONObject)
    fun dispatchState(files:List<File>):Map<File,DispatchState>{
        require(files.size in 1..64)
        val args=files.map{key(it)}.toTypedArray()
        val slots=args.joinToString(","){"?"}
        return readableDatabase.rawQuery("SELECT path,ack,attempt,due,blocked,single_send FROM items WHERE path IN ($slots)",args).use{cursor->
            buildMap{
                while(cursor.moveToNext()){
                    val retry=JSONObject().put("attempt",cursor.getInt(2)).put("next",cursor.getLong(3))
                        .put("blocked",cursor.getInt(4)!=0).put("single",cursor.getInt(5)!=0)
                    put(File(cursor.getString(0)),DispatchState(if(cursor.isNull(1))null else cursor.getBlob(1),retry))
                }
            }
        }
    }
    fun paths(dir:File):List<File> = readableDatabase.rawQuery("SELECT path FROM items WHERE substr(path,1,?)=?",arrayOf((dir.path.length+1).toString(),dir.path+"/")).use{
        val out=mutableListOf<File>();while(it.moveToNext())out.add(File(it.getString(0)));out
    }
    fun retries(rows:List<Pair<File,JSONObject>>)=atomic { db->
        for((f,r) in rows){
            db.execSQL("INSERT OR IGNORE INTO items(path) VALUES(?)",arrayOf(key(f)))
            db.execSQL("UPDATE items SET attempt=?,due=?,blocked=?,single_send=? WHERE path=?",arrayOf(r.getInt("attempt"),r.getLong("next"),if(r.getBoolean("blocked"))1 else 0,if(r.optBoolean("single"))1 else 0,key(f)))
        }
    }
    fun receipt(f:File,sealed:ByteArray,replace:Boolean=false)=atomic{db->
        db.execSQL("INSERT OR IGNORE INTO items(path) VALUES(?)",arrayOf(key(f)))
        check(replace || ack(f)==null)
        db.execSQL("UPDATE items SET ack=? WHERE path=?",arrayOf(sealed,key(f)))
    }
    fun acknowledgeBatch(rows:List<Pair<File,ByteArray>>)=atomic { db->
        for((file,sealed) in rows){
            val values=android.content.ContentValues().apply{put("ack",sealed)}
            check(db.update("items",values,"path=? AND ack IS NULL",arrayOf(key(file)))==1)
        }
    }
    private fun atomic(write:(SQLiteDatabase)->Unit){
        val db=writableDatabase;db.beginTransaction()
        try{write(db);db.setTransactionSuccessful()}finally{db.endTransaction()}
    }
    companion object{
        @Volatile private var instance:FieldLedger?=null
        fun get(ctx:Context)=instance ?: synchronized(this){instance ?: FieldLedger(ctx.applicationContext).also{instance=it}}
    }
}
