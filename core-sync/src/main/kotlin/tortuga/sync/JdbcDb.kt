package tortuga.sync

import java.io.File
import java.sql.DriverManager
import java.sql.PreparedStatement

/** Db over JDBC (sqlite-jdbc on Windows). */
class JdbcDb(f: File) : Db {
    private val c = DriverManager.getConnection("jdbc:sqlite:${f.path}")
    private fun PreparedStatement.bind(a: Array<out Any?>) = a.forEachIndexed { i, v -> setObject(i + 1, v) }
    @Synchronized override fun exec(sql: String, vararg a: Any?) {
        if (sql.startsWith("PRAGMA")) c.createStatement().use { it.execute(sql) } else c.prepareStatement(sql).use { it.bind(a); it.executeUpdate() }
    }
    @Synchronized override fun query(sql: String, vararg a: Any?): List<Array<Any?>> = c.prepareStatement(sql).use { st ->
        st.bind(a)
        st.executeQuery().use { rs -> val n = rs.metaData.columnCount; buildList { while (rs.next()) add(Array(n) { rs.getObject(it + 1) }) } }
    }
    @Synchronized override fun close() = c.close()
}
