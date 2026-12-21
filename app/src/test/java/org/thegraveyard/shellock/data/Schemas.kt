package org.thegraveyard.shellock.data

import android.content.Context
import java.io.File
import org.json.JSONObject

/** Makes the database [name] as [version] of its schema did, then runs [statements] on it. */
fun createDatabase(context: Context, name: String, version: Int, vararg statements: String) {
    val schema = JSONObject(File("schemas/${ShellockDatabase::class.java.name}/$version.json").readText()).getJSONObject("database")
    context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val indices = entity.optJSONArray("indices")
            val sql = listOf(entity) + (0 until (indices?.length() ?: 0)).map { indices!!.getJSONObject(it) }
            sql.forEach { db.execSQL(it.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName"))) }
        }
        val setup = schema.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
        statements.forEach(db::execSQL)
        db.version = version
    }
}
