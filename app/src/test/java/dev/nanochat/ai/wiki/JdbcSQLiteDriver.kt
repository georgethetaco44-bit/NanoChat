package dev.nanochat.ai.wiki

import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/** Test-only [SQLiteDriver] adapter backed by `org.xerial:sqlite-jdbc` for JVM unit tests. */
class JdbcSQLiteDriver : SQLiteDriver {
    override fun open(fileName: String): SQLiteConnection {
        val conn = DriverManager.getConnection("jdbc:sqlite:$fileName")
        return JdbcSQLiteConnection(conn)
    }

    private class JdbcSQLiteConnection(private val conn: Connection) : SQLiteConnection {
        override fun inTransaction(): Boolean = !conn.autoCommit

        override fun prepare(sql: String): SQLiteStatement =
            JdbcSQLiteStatement(conn.prepareStatement(sql))

        override fun close() {
            conn.close()
        }
    }

    private class JdbcSQLiteStatement(private val ps: PreparedStatement) : SQLiteStatement {
        private var executed = false
        private var rs: ResultSet? = null

        override fun bindBlob(index: Int, value: ByteArray) = ps.setBytes(index, value)
        override fun bindDouble(index: Int, value: Double) = ps.setDouble(index, value)
        override fun bindLong(index: Int, value: Long) = ps.setLong(index, value)
        override fun bindText(index: Int, value: String) = ps.setString(index, value)
        override fun bindNull(index: Int) = ps.setNull(index, Types.NULL)

        override fun getBlob(index: Int): ByteArray = requireRs().getBytes(index + 1) ?: ByteArray(0)
        override fun getDouble(index: Int): Double = requireRs().getDouble(index + 1)
        override fun getLong(index: Int): Long = requireRs().getLong(index + 1)
        override fun getText(index: Int): String = requireRs().getString(index + 1).orEmpty()
        override fun isNull(index: Int): Boolean {
            val result = requireRs()
            result.getObject(index + 1)
            return result.wasNull()
        }

        override fun getColumnCount(): Int = requireRs().metaData.columnCount
        override fun getColumnName(index: Int): String = requireRs().metaData.getColumnName(index + 1)

        override fun getColumnType(index: Int): Int {
            val result = requireRs()
            val value = result.getObject(index + 1) ?: return SQLITE_DATA_NULL
            return when (value) {
                is ByteArray -> SQLITE_DATA_BLOB
                is Float, is Double -> SQLITE_DATA_FLOAT
                is Int, is Long -> SQLITE_DATA_INTEGER
                else -> SQLITE_DATA_TEXT
            }
        }

        override fun step(): Boolean {
            if (!executed) {
                executed = true
                val hasResultSet = ps.execute()
                if (!hasResultSet) return false
                rs = ps.resultSet
            }
            return rs?.next() ?: false
        }

        override fun reset() {
            rs?.close()
            rs = null
            executed = false
        }

        override fun clearBindings() {
            ps.clearParameters()
        }

        override fun close() {
            runCatching { rs?.close() }
            rs = null
            ps.close()
        }

        private fun requireRs(): ResultSet =
            rs ?: throw IllegalStateException("No active ResultSet row. Call step() first.")
    }
}
